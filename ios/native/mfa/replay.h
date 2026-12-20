// replay.h - Gate A of the RC2 parity work (item 164): the engine driven by RECORDED logits.
//
// The reference server (lt_server_v2_1_rec.py, tools/rc2-parity/) writes, for every request of a part (pass 1, each continuation round),
// the raw (pre-softcap) logits of every decode step: the top-K values and ids, plus the prompt ids and the token fed at each step.
// With MFA_REPLAY_DIR=<dir of one part> the engine skips the model: prefill only moves the `fed` bookkeeping, and every step returns the
// recorded logits (-inf outside the top-K). Everything downstream of the logits (the C++ sampler and decode controls, the Kotlin /
// Swift decoder, the restart guard, the continuation rounds, the post-processing) then runs unchanged, and its output must be the
// reference's, token for token and character for character, on every ISA. The same recorded logits on a phone, an emulator and a
// simulator isolate the orchestration from the engine's numerical noise (which no port can remove: different kernels per ISA).
//
// Format of <dir>/req_NNN.bin (little endian): "RPL1", int32 n_prompt, int32 V, int32 K, int32 prompt[n_prompt]; then per step
// int32 token_fed, int32 pos, int32 ids[K], float32 vals[K]. Every mismatch (prompt of a request, fed token, position, an exhausted
// recording) is appended to <dir>/replay_report.txt; a prompt/step mismatch does not stop the run (the next recorded logits are served).
#pragma once

#include <math.h>
#include <stdio.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include <string>
#include <vector>

namespace mfa {

class Replay {
public:
    explicit Replay(std::string dir) : dir_(std::move(dir)) {}
    ~Replay() { finish(); }

    // A new generating request: open the next recorded one and compare the prompt.
    void begin(const std::vector<int>& ids) {
        close_req();
        ++req_;
        char name[64]; snprintf(name, sizeof name, "/req_%03d.bin", req_);
        f_ = fopen((dir_ + name).c_str(), "rb");
        if (!f_) { note("request " + std::to_string(req_) + ": no recording (" + dir_ + name + ")"); ++mismatches_; throw std::runtime_error("replay: no recording for request " + std::to_string(req_)); }
        char magic[4]; int32_t hdr[3];
        if (fread(magic, 1, 4, f_) != 4 || memcmp(magic, "RPL1", 4) || fread(hdr, 4, 3, f_) != 3) throw std::runtime_error("replay: bad header");
        n_prompt_ = hdr[0]; V_ = hdr[1]; K_ = hdr[2];
        prompt_.resize(n_prompt_);
        if (n_prompt_ && fread(prompt_.data(), 4, n_prompt_, f_) != (size_t)n_prompt_) throw std::runtime_error("replay: short prompt");
        step_ = 0;
        dense_.assign(V_, -INFINITY); ids_.resize(K_); vals_.resize(K_);
        bool same = (int)ids.size() == n_prompt_;
        int first = -1;
        for (int i = 0; i < n_prompt_ && i < (int)ids.size(); ++i) if (ids[i] != prompt_[i]) { first = i; same = false; break; }
        if (same) note("request " + std::to_string(req_) + ": prompt " + std::to_string(n_prompt_) + " tokens identical");
        else {
            ++mismatches_;
            note("request " + std::to_string(req_) + ": PROMPT MISMATCH app " + std::to_string(ids.size()) + " tokens, recorded " + std::to_string(n_prompt_) +
                 (first >= 0 ? ", first difference at " + std::to_string(first) + " (app " + std::to_string(ids[first]) + ", recorded " + std::to_string(prompt_[first]) + ")"
                             : ", common prefix identical"));
        }
    }

    // The recorded logits of the next step (valid until the next call).
    const float* next(int tok, int pos) {
        if (!f_) throw std::runtime_error("replay: step without a request");
        int32_t hd[2];
        if (fread(hd, 4, 2, f_) != 2) {
            ++mismatches_;
            note("request " + std::to_string(req_) + " step " + std::to_string(step_) + ": RECORDING EXHAUSTED (the app wants more steps than the reference ran)");
            throw std::runtime_error("replay: recording exhausted");
        }
        if (fread(ids_.data(), 4, K_, f_) != (size_t)K_ || fread(vals_.data(), 4, K_, f_) != (size_t)K_) throw std::runtime_error("replay: short step");
        if (hd[0] != tok || hd[1] != pos) {
            ++mismatches_;
            if (step_mismatches_++ < 20)
                note("request " + std::to_string(req_) + " step " + std::to_string(step_) + ": STEP MISMATCH fed app (" + std::to_string(tok) + "@" + std::to_string(pos) +
                     ") recorded (" + std::to_string(hd[0]) + "@" + std::to_string(hd[1]) + ")");
        }
        std::fill(dense_.begin(), dense_.end(), -INFINITY);
        for (int k = 0; k < K_; ++k) if (ids_[k] >= 0 && ids_[k] < V_) dense_[ids_[k]] = vals_[k];
        ++step_; ++steps_;
        return dense_.data();
    }

    int unused() const { return unused_; }   // recorded steps the app did not consume (informational: an online guard stops pass 1 before the reference's post-hoc cut)
    int requests() const { return req_ + 1; }
    int steps() const { return steps_; }
    int mismatches() const { return mismatches_; }
    const std::string& report() const { return report_; }

    void finish() {
        close_req();
        if (!written_summary_) {
            written_summary_ = true;
            note("summary: " + std::to_string(requests()) + " requests, " + std::to_string(steps_) + " steps, " + std::to_string(mismatches_) + " mismatches, " + std::to_string(unused_) + " recorded steps unused");
        }
    }

private:
    void close_req() {
        if (!f_) return;
        // Steps the reference ran but the app did not (the app stopped earlier): count them.
        int32_t hd[2]; int extra = 0;
        while (fread(hd, 4, 2, f_) == 2) { fseek(f_, (long)K_ * 8, SEEK_CUR); ++extra; }
        if (extra) { unused_ += extra; note("request " + std::to_string(req_) + ": app stopped after " + std::to_string(step_) + " steps, " + std::to_string(extra) + " recorded steps unused"); }
        fclose(f_); f_ = nullptr;
    }
    void note(const std::string& s) {
        report_ += s + "\n";
        if (FILE* w = fopen((dir_ + "/replay_report.txt").c_str(), "a")) { fputs((s + "\n").c_str(), w); fclose(w); }
    }

    std::string dir_;
    FILE* f_ = nullptr;
    int unused_ = 0;
    int req_ = -1, step_ = 0, steps_ = 0, mismatches_ = 0, step_mismatches_ = 0, n_prompt_ = 0, V_ = 0, K_ = 0;
    bool written_summary_ = false;
    std::vector<int32_t> prompt_, ids_;
    std::vector<float> vals_, dense_;
    std::string report_;
};

}  // namespace mfa
