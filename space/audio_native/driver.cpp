// Host driver for the app's streaming ASR + diarization engine (same Config as nemo_jni.cpp, file path:
// push 2048-sample blocks, finish). Output: JSON [{spk,start,end,text,ms}], ms = codepoint starts.
//   driver xasr_host.bin diar_host.bin in.wav out.json threads xasr.tflite diar.tflite pre_encode.f32
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <string>
#include "engine.h"
#include "preprocess.h"
#include "wav.h"

static std::string esc(const std::string& s) {
    std::string o;
    for (char c : s) {
        if (c == '"' || c == '\\') o += '\\';
        if ((unsigned char)c < 0x20) { o += ' '; continue; }
        o += c;
    }
    return o;
}

static void write_seg(FILE* f, const nemo::Segment& s, const nemo::SilenceSkipper& skipper) {
    const double start_orig = skipper.to_original(s.start_s);
    const double end_orig = skipper.to_original(s.end_s);
    std::fprintf(f, "{\"spk\":%d,\"start\":%.3f,\"end\":%.3f,\"text\":\"%s\",\"ms\":[",
                 s.speaker, start_orig, end_orig, esc(s.text).c_str());
    for (size_t i = 0; i < s.char_starts.size(); i++)
        std::fprintf(f, "%s%lld", i ? "," : "",
                     (long long)std::llround((skipper.to_original(s.char_starts[i]) - start_orig) * 1000.0));
    std::fprintf(f, "]}");
}

int main(int argc, char** argv) {
    if (argc != 9) return 2;
    nemo::Config cfg;
    cfg.xasr_model = argv[1];
    cfg.diar_model = argv[2];
    cfg.threads = std::atoi(argv[5]);
    cfg.backend = "litert_host";
    cfg.xasr_tflite = argv[6];
    cfg.diar_tflite = argv[7];
    cfg.diar_pre_f32 = argv[8];
    cfg.max_segment_s = 10.0;
    cfg.token_offset_ms = 300.0;
    nemo::Wav wav;
    std::string err;
    if (!nemo::Wav::load(argv[3], wav, err)) { std::fprintf(stderr, "%s\n", err.c_str()); return 1; }
    if (wav.rate != 16000) wav.to_16k();
    const float gain = nemo::normalize_gain(wav.pcm);
    if (gain != 1.0f) std::fprintf(stderr, "quiet source: applied input gain x%.1f\n", gain);
    nemo::SilenceSkipper skipper(16000, 8.0, 0.01f);
    nemo::Engine eng(cfg);
    if (!eng.init(err)) { std::fprintf(stderr, "init: %s\n", err.c_str()); return 1; }
    eng.begin();
    double next_fed = 2.0;
    double last_emit_wall = nemo::now_s();
    std::string last_tail_sig;
    for (size_t off = 0; off < wav.pcm.size(); off += 4096) {
        const size_t n = std::min<size_t>(4096, wav.pcm.size() - off);
        if (skipper.should_emit(wav.pcm.data() + off, n)) {
            if (!eng.push(wav.pcm.data() + off, n, err)) {
                std::fprintf(stderr, "push: %s\n", err.c_str()); return 1; }
        }
        const double orig_s = skipper.fed_s() + skipper.skipped_s();
        const double now = nemo::now_s();
        if (now - last_emit_wall >= 0.35 || orig_s >= next_fed) {
            std::vector<nemo::Segment> add, tail;
            eng.live(add, tail);
            std::string sig;
            for (const auto& s : tail) {
                sig += std::to_string(s.speaker);
                sig.push_back(':');
                sig += s.text;
                sig.push_back('|');
            }
            if (!add.empty() || sig != last_tail_sig) {
                std::printf("live {\"fed\":%.1f,\"add\":[", orig_s);
                for (size_t i = 0; i < add.size(); i++) {
                    if (i) std::printf(",");
                    write_seg(stdout, add[i], skipper);
                }
                std::printf("],\"tail\":[");
                for (size_t i = 0; i < tail.size(); i++) {
                    if (i) std::printf(",");
                    write_seg(stdout, tail[i], skipper);
                }
                std::printf("]}\n");
                std::fflush(stdout);
                last_tail_sig = std::move(sig);
                last_emit_wall = now;
                next_fed = orig_s + 2.0;
            } else if (orig_s >= next_fed) {
                std::printf("fed %.1f\n", orig_s);
                std::fflush(stdout);
                next_fed = orig_s + 2.0;
            }
        }
    }
    FILE* f = std::fopen(argv[4], "w");
    if (!f) return 1;
    std::fprintf(f, "[");
    bool first = true;
    if (!eng.finish([&](const nemo::Segment& s) {
            std::fprintf(f, "%s\n", first ? "" : ",");
            write_seg(f, s, skipper);
            first = false;
        }, err)) { std::fprintf(stderr, "finish: %s\n", err.c_str()); return 1; }
    std::fprintf(f, "\n]\n");
    std::fclose(f);
    const auto& st = eng.stats();
    std::printf("stats %.1f %.1f %zu\n", st.audio_s, st.wall_s, st.speakers);
    return 0;
}
