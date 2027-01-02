// Pure C++17 ports of GainNormalizer.kt and SilenceSkipper.kt (Prime Minutes for Android).
// Zero LiteRT dependency so they can be unit-tested standalone.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <utility>
#include <vector>

namespace nemo {

struct GainConfig {
    static constexpr int kSampleRate = 16000;
    static constexpr int kFrameMs = 100;
    static constexpr int kFrameSamples = kSampleRate * kFrameMs / 1000;  // 1600
    static constexpr int kMinVoicedFrames = 100;
    static constexpr int kMaxLeadSec = 180;
    static constexpr size_t kMaxLeadSamples = static_cast<size_t>(kMaxLeadSec) * kSampleRate;
    static constexpr float kTargetRms = 0.1f;
    static constexpr float kGateRms = 0.045f;
    static constexpr float kSilenceRms = 0.001f;
    static constexpr float kPeakCeiling = 0.79f;
};

inline float compute_gain(const std::vector<float>& pcm) {
    if (pcm.empty()) return 1.0f;
    const size_t limit = std::min(pcm.size(), GainConfig::kMaxLeadSamples);
    std::vector<float> frame_rms;
    frame_rms.reserve(GainConfig::kMaxLeadSec * 1000 / GainConfig::kFrameMs + 1);
    int voiced_frames = 0;
    double sum_sq = 0.0;
    int in_frame = 0;
    size_t lead_count = 0;
    bool decided = false;

    for (size_t i = 0; i < limit; ++i) {
        const float v = pcm[i];
        ++lead_count;
        sum_sq += static_cast<double>(v) * v;
        if (++in_frame == GainConfig::kFrameSamples) {
            const float r = static_cast<float>(std::sqrt(sum_sq / in_frame));
            frame_rms.push_back(r);
            if (r > GainConfig::kSilenceRms) ++voiced_frames;
            sum_sq = 0.0;
            in_frame = 0;
            if (voiced_frames >= GainConfig::kMinVoicedFrames) {
                decided = true;
                break;
            }
        }
    }
    if (!decided && in_frame >= GainConfig::kFrameSamples / 4) {
        const float r = static_cast<float>(std::sqrt(sum_sq / in_frame));
        frame_rms.push_back(r);
    }
    if (lead_count == 0 || frame_rms.empty()) return 1.0f;

    std::vector<float> voiced;
    voiced.reserve(frame_rms.size());
    for (float r : frame_rms) {
        if (r > GainConfig::kSilenceRms) voiced.push_back(r);
    }
    if (voiced.empty()) {
        const float floor_low = GainConfig::kSilenceRms / 5.0f;
        for (float r : frame_rms) {
            if (r > floor_low) voiced.push_back(r);
        }
        if (voiced.empty()) return 1.0f;
    }

    std::sort(voiced.begin(), voiced.end());
    const size_t v = voiced.size();
    const size_t rank = (v * 95 + 99) / 100;
    const size_t idx = rank > 0 ? std::min(v - 1, rank - 1) : 0;
    const float level = voiced[idx];
    if (level >= GainConfig::kGateRms) return 1.0f;

    std::vector<float> abs_buf(lead_count);
    for (size_t i = 0; i < lead_count; ++i) {
        abs_buf[i] = pcm[i] < 0.0f ? -pcm[i] : pcm[i];
    }
    const size_t p_idx = (lead_count - 1) * 999 / 1000;
    std::nth_element(abs_buf.begin(), abs_buf.begin() + p_idx, abs_buf.end());
    const float peak_ref = abs_buf[p_idx];
    if (peak_ref <= 0.0f) return 1.0f;

    return std::max(1.0f, std::min(GainConfig::kTargetRms / level, GainConfig::kPeakCeiling / peak_ref));
}

inline float normalize_gain(std::vector<float>& pcm) {
    const float gain = compute_gain(pcm);
    if (gain == 1.0f) return 1.0f;  // healthy audio stays bit-identical
    for (float& v : pcm) {
        v = std::max(-1.0f, std::min(1.0f, v * gain));
    }
    return gain;
}

class SilenceSkipper {
public:
    SilenceSkipper(int sample_rate = 16000, double keep_sec = 8.0, float threshold = 0.01f)
        : sample_rate_(sample_rate),
          keep_samples_(static_cast<size_t>(keep_sec * sample_rate)),
          threshold_(threshold) {}

    bool should_emit(const float* pcm, size_t n) {
        float peak = 0.0f;
        for (size_t i = 0; i < n; ++i) {
            const float a = pcm[i] < 0.0f ? -pcm[i] : pcm[i];
            if (a > peak) peak = a;
        }
        if (peak < threshold_) {
            silent_run_ += n;
            if (silent_run_ > keep_samples_) {
                skipped_ += n;
                const double at = static_cast<double>(fed_samples_) / sample_rate_;
                const double tot = skipped_s();
                if (cut_open_) cuts_.back() = {at, tot};
                else {
                    cuts_.push_back({at, tot});
                    cut_open_ = true;
                }
                return false;
            }
        } else {
            silent_run_ = 0;
            cut_open_ = false;
        }
        fed_samples_ += n;
        return true;
    }

    double to_original(double fed_sec) const {
        double add = 0.0;
        for (const auto& c : cuts_) {
            if (c.first <= fed_sec + 1e-6) add = c.second;
            else break;
        }
        return fed_sec + add;
    }

    double skipped_s() const { return static_cast<double>(skipped_) / sample_rate_; }
    double fed_s() const { return static_cast<double>(fed_samples_) / sample_rate_; }

private:
    int sample_rate_;
    size_t keep_samples_;
    float threshold_;
    std::vector<std::pair<double, double>> cuts_;
    size_t fed_samples_ = 0;
    size_t silent_run_ = 0;
    size_t skipped_ = 0;
    bool cut_open_ = false;
};

}  // namespace nemo
