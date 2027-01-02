// logit_rec.h - Gate B of the RC2 parity work (item 164): the engine's RAW logits, step by step, for a same-ISA comparison
// of the app's mfa::Engine with the reference engine (tools/rc2-parity/gateb_cli.cc drives the reference build).
//
// <dir>/req_NNN.rph, one file per generating request (little endian): "RPH1", int32 n_prompt, int32 V, int32 K,
// int32 prompt[n_prompt]; then per step int32 token_fed, int32 pos, uint64 fnv1a64(the V float32 logits, raw bytes),
// int32 ids[K], float32 vals[K] (the top K, largest first, ties by lower id). Identical files = bit-identical logits.
#pragma once

#include <stdio.h>

#include <algorithm>
#include <cstdint>
#include <numeric>
#include <string>
#include <vector>

namespace mfa {

class LogitRecorder {
public:
    explicit LogitRecorder(std::string dir, int k = 64) : dir_(std::move(dir)), k_(k) {}
    ~LogitRecorder() { close(); }

    void begin(const std::vector<int>& prompt, int vocab) {
        close();
        char name[64]; snprintf(name, sizeof name, "/req_%03d.rph", req_++);
        f_ = fopen((dir_ + name).c_str(), "wb");
        if (!f_) return;
        const int32_t hdr[3] = {(int32_t)prompt.size(), vocab, k_};
        fwrite("RPH1", 1, 4, f_); fwrite(hdr, 4, 3, f_);
        std::vector<int32_t> p(prompt.begin(), prompt.end());
        fwrite(p.data(), 4, p.size(), f_);
    }

    void step(int tok, int pos, const float* l, int vocab) {
        if (!f_) return;
        uint64_t h = 1469598103934665603ULL;
        const unsigned char* b = reinterpret_cast<const unsigned char*>(l);
        for (size_t i = 0; i < (size_t)vocab * 4; ++i) { h ^= b[i]; h *= 1099511628211ULL; }
        idx_.resize(vocab); std::iota(idx_.begin(), idx_.end(), 0);
        const int k = std::min(k_, vocab);
        std::partial_sort(idx_.begin(), idx_.begin() + k, idx_.end(), [l](int a, int c) { return l[a] > l[c] || (l[a] == l[c] && a < c); });
        const int32_t hd[2] = {tok, pos};
        fwrite(hd, 4, 2, f_); fwrite(&h, 8, 1, f_);
        std::vector<int32_t> ids(k_, -1); std::vector<float> vals(k_, 0.f);
        for (int i = 0; i < k; ++i) { ids[i] = idx_[i]; vals[i] = l[idx_[i]]; }
        fwrite(ids.data(), 4, k_, f_); fwrite(vals.data(), 4, k_, f_);
    }

    void close() { if (f_) { fclose(f_); f_ = nullptr; } }

private:
    std::string dir_;
    int k_, req_ = 0;
    FILE* f_ = nullptr;
    std::vector<int> idx_;
};

}  // namespace mfa
