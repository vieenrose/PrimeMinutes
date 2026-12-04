// sampler.h - the reader engine's token sampler and its prefix-reuse policy, kept free of LiteRT,
// JNI and platform types so the same file builds for Android, iOS (ios/native/mfa) and the host
// tests (tools/mfa-host-tests).
//
// Order of the logit processing (llama.cpp's default chain, which the upstream evaluation used):
//   logit bias (+ the min-length EOS ban) -> repeat penalty -> DRY -> top-k -> top-p -> temperature
//   -> draw. temp <= 0 (or top_k == 1) is greedy over the processed logits.
#pragma once

#include <cstdint>
#include <random>
#include <utility>
#include <vector>

namespace mfa {

struct SamplerParams {
    float temp = 0.f;
    int top_k = 40;
    float top_p = 0.95f;
    unsigned seed = 0;
    // Repeat penalty (llama.cpp / CTRL): a token seen in the last repeat_last_n tokens of the history
    // has its logit divided by repeat_penalty when positive, multiplied when negative. 1 = off.
    float repeat_penalty = 1.f;
    int repeat_last_n = 0;
    // DRY (llama.cpp's port of koboldcpp's sampler): a token that would extend a repeat of the
    // history's suffix of length n >= dry_allowed_length is penalized by
    // dry_multiplier * dry_base^(n - dry_allowed_length). multiplier 0 = off.
    float dry_multiplier = 0.f;
    float dry_base = 1.75f;
    int dry_allowed_length = 2;
    int dry_last_n = 0;                 // history window searched; 0 = off
    std::vector<int> dry_breakers;      // token ids a repeat never spans (single-token breakers)
    // Static additive logit bias (-inf bans a token).
    std::vector<std::pair<int, float>> bias;
    // Banned (-inf) while the engine's ban flag is set (the min-length EOS ban: the caller clears it
    // once the reply is long enough). Usually the stop ids.
    std::vector<int> ban_ids;
    // History seed: these tokens (the tail of the prompt) count as history before the first sampled
    // token. Empty = history is the generated turn only.
    std::vector<int> history_seed;

    bool processes() const {
        return repeat_penalty != 1.f || dry_multiplier > 0.f || !bias.empty() || !ban_ids.empty();
    }
};

class Sampler {
public:
    explicit Sampler(const SamplerParams& p);

    // Apply bias, ban (when ban_active), repeat penalty and DRY to [logits] in place (vocab entries).
    void process(float* logits, size_t vocab, bool ban_active) const;

    // Process a copy of L and draw a token.
    int sample(const float* L, size_t vocab, bool ban_active);

    // The sampled (and fed) token joins the history.
    void accept(int tok) { hist_.push_back(tok); }

    const std::vector<int>& history() const { return hist_; }

private:
    SamplerParams p_;
    std::vector<int> hist_;
    std::mt19937 rng_;
    std::vector<float> work_;
    std::vector<std::pair<float, int>> cand_;
};

// Top-k / top-p / temperature draw over already processed logits (the original Impl::sample).
int draw(const float* L, size_t vocab, float temp, int top_k, float top_p, std::mt19937& rng,
         std::vector<std::pair<float, int>>& cand);

// Prefix reuse for a request [ids] against the tokens already in the cache [fed]: how many leading
// tokens are kept (never the request's last token, which a decode step feeds).
//
// swa_guard > 0: the graph keeps a sliding-window ring of that many positions (split-cache /
// SWA-ring graphs). Rewriting positions behind the frontier once fed.size() > swa_guard would
// overwrite ring slots still read by later positions, so a request that is not a pure forward
// continuation of [fed] (reuse < fed.size() - 1) gets reuse = 0: the whole prompt is prefilled
// again, in order (slow but never corrupt). *rewound reports that. swa_guard 0: plain prefix reuse
// (the mobile graphs keep the whole cache and mask the window).
int plan_reuse(const std::vector<int>& fed, const std::vector<int>& ids, int swa_guard, bool* rewound);

}  // namespace mfa
