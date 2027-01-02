// mfa_engine.h - the forked LiteRT-LM CPU engine for Gemma-4 mobile graphs (E2B, E4B), as a
// resident in-process library. Refactored from contrib/mobile_fused_attention/cpp/mfa_engine.cc
// (github.com/vieenrose/LiteRT-LM, branch mobile-fused-attention): the --serve loop's prefill /
// step / sample and its "fed" prefix became this class; every fatal path throws instead of
// exit()ing, because the engine now lives in the app's process. See PROVENANCE.md.
#pragma once

#include <atomic>
#include <functional>
#include <memory>
#include <string>
#include <vector>

#include "decode_ctl.h"   // PM
#include "sampler.h"   // PM

namespace mfa {

struct Stats {
    int prefilled = 0;     // tokens prefilled by this request
    int reused = 0;        // prompt tokens already in the KV cache
    int generated = 0;
    double prefill_s = 0, decode_s = 0;
    std::string reason;    // stop | length | cancel | ctx
    bool rewound = false;  // PM: the SWA guard refused a backward edit (snapshot or prefill from 0)
    CtlStats ctl;          // PM: SamplerProfile v2.1 controller counters (zero without the controls)
};

// PM diagnostic: a step where the sampler would not have drawn the forced token (Engine::set_forced).
struct ForcedMiss { int step; int sampled; int forced; float gap; };
// Teacher-forced trace, one per step: raw (softcapped, unpenalized) top-1 id/value, raw value of the forced token, processed best id/value, processed value of the forced token.
struct ForcedStep { int raw_id; float raw_v; float raw_f; int proc_id; float proc_v; float proc_f; };

class Engine {
public:
    // dir: the model folder (Section2 embedder, Section3 per-layer embedder); main: the fused
    // prefill/decode graph. weight_cache: XNNPACK weight-cache file, built on first load.
    // Throws std::runtime_error on any failure.
    Engine(const std::string& dir, const std::string& main, int ctx, int threads,
           const std::string& weight_cache, int backend = 0);
    ~Engine();

    int context() const;

    // Generate after [ids] (which includes <bos>), reusing the longest prefix already in the
    // cache. max_new = 0 only prefills. on_token returns false to stop. Throws on a bad request.
    std::vector<int> generate(const std::vector<int>& ids, int max_new, float temp, int top_k,
                              float top_p, unsigned seed, const std::function<bool(int)>& on_token,
                              Stats* stats);

    // PM: the same with the full sampler (sampler.h: repeat penalty, DRY, logit bias, softcap, min-p, ban).
    // The ban (params.ban_ids) holds from the start when non-empty, until set_ban_active(false).
    std::vector<int> generate(const std::vector<int>& ids, int max_new, const SamplerParams& params,
                              const std::function<bool(int)>& on_token, Stats* stats);
    void set_ban_active(bool on) { ban_ = on; }
    // PM: the per-step EOS boost of the running generate (pluggable app-side guard, e.g. the brief guard);
    // added to the stop ids' logits from the next step on. Reset to 0 by every generate().
    void set_eos_boost(float b) { boost_ = b; }
    // PM: a mask-layout graph whose sliding-window layers are a ring of `window` positions (the split
    // graph's ring is found at load and always guarded). 0: off.
    void set_swa_guard(int window) { swa_guard_ = window; }
    // PM: how many SWA ring snapshots the split graph keeps (clamped 0..16; overrides MFA_SWA_SNAPS).
    void set_swa_snapshots(int n);
    // PM: forget the cache (next request prefills from 0), zero the kv_scale_* buffers, drop SWA snapshots.
    void reset();
    // PM diagnostic (the on-device parity run): the next generate() feeds these tokens instead of its draws (teacher forcing)
    // and records every step where the draw differed, with the processed-logit gap. Cleared by that generate().
    void set_forced(std::vector<int> f) { forced_ = std::move(f); }
    const std::vector<ForcedMiss>& forced_misses() const { return forced_miss_; }
    const std::vector<ForcedStep>& forced_trace() const { return forced_trace_; }
    // PM (Gate A, replay.h): serve the recorded logits of the part in [dir] instead of running the model; "" = back to the model.
    // The summary (requests, steps, mismatches) is written to <dir>/replay_report.txt when the replay is replaced or the engine closes.
    void set_replay(const std::string& dir);
    std::string replay_report() const;
    // PM (Gate B, logit_rec.h): write the raw logits of every step of the next requests to <dir>/req_NNN.rph; "" = off.
    void set_record(const std::string& dir);
    // PM diagnostic: sizes of the v2.1 tables (exempt, script ban, kana, dividers, lead runs ge1..3 of - * _) and a hash of the token texts.
    std::vector<long long> table_stats() const;
    // PM: the graph is the int8 split-cache layout with per-token KV scales (Prime6).
    bool per_token_kv() const;

    // Teacher-forced agreement: prefill [ids], then feed [forced] one token at a time and count the
    // steps where the greedy choice is the next forced token. A backend that computes wrong (a
    // corrupted KV cache gets the first token right, then garbage) scores near 0 against the CPU's
    // greedy reply; a correct one near forced.size().
    int agree(const std::vector<int>& ids, const std::vector<int>& forced);

    // Low-level access for an external sampler (grammar, DRY): prefill ids[0, n-1) reusing the cached
    // prefix (returns the tokens reused), then step() feeds one token at pos and returns the logits
    // (valid until the next call). vocab(): logits length.
    int prefill_prefix(const std::vector<int>& ids);
    const float* step(int tok, int pos);
    int vocab() const;

    // Callable from any thread: the running generate() stops after its current step.
    void cancel() { cancel_ = true; }

    // Token ids that end a reply (the model's chat template). Set before generate(); the default is
    // Gemma 4's (<turn|>, <eos>, 50) so an old caller keeps working.
    void set_stops(std::vector<int> stops) { stops_ = std::move(stops); }

    // PM: the tokenizer's token texts and derived masks (SamplerProfile v2.1 controls, decode_ctl.h). The sampler
    // uses them when a request sets v21_features / min_prose_chars and carries no tables of its own.
    void set_token_tables(std::shared_ptr<const TokenTables> t) { tables_ = std::move(t); }

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
    std::atomic<bool> cancel_{false};
    std::vector<int> forced_;
    std::vector<ForcedMiss> forced_miss_;
    std::vector<ForcedStep> forced_trace_;
    std::atomic<bool> ban_{false};   // PM
    std::atomic<float> boost_{0.f};  // PM
    int swa_guard_ = 0;              // PM
    std::vector<int> stops_{106, 1, 50};
    std::shared_ptr<const TokenTables> tables_;   // PM
};

}  // namespace mfa
