// sampler.h - the reader engine's token sampler and its prefix-reuse policy, kept free of LiteRT,
// JNI and platform types so the same file builds for Android, iOS (ios/native/mfa) and the host
// tests (tools/mfa-host-tests).
//
// Order of the logit processing, as the maintainer's evaluation server (meeting-summarizer
// eval/lt_server.py `step` + `chain`, integration note §12 Q7):
//   softcap 30·tanh(x/30) (applied to every logit, the -inf of the reduced vocabulary included: -30)
//   -> logit bias (+ the min-length ban) -> repeat penalty -> DRY -> top-k -> top-p (at T 1) -> min-p
//   -> temperature -> draw. temp <= 0 (or one candidate left) is greedy.
// chain = false keeps the original Prime Minutes draw (top-k, then top-p on the tempered
// probabilities) for the mobile-v1/v2 cards, so they sample exactly as before.
#pragma once

#include <algorithm>
#include <cstdint>
#include <memory>
#include <random>
#include <utility>
#include <cmath>
#include <vector>

namespace mfa {

class DecodeCtl;
struct TokenTables;
struct CtlStats;

struct SamplerParams {
    float temp = 0.f;
    int top_k = 40;
    float top_p = 0.95f;
    float min_p = 0.f;                  // chain only
    float softcap = 0.f;                // 0 = off
    bool chain = false;                 // the v6 (lt_server.py) order and top-p/min-p at T 1
    unsigned seed = 0;
    // The engine seeds the history with the last history_prompt_tail tokens of the prompt (lt_server: 1024)
    // when history_seed is empty.
    int history_prompt_tail = 0;
    // Repeat penalty (llama.cpp / CTRL): a token seen in the last repeat_last_n tokens of the history
    // has its logit divided by repeat_penalty when positive, multiplied when negative. 1 = off.
    float repeat_penalty = 1.f;
    int repeat_last_n = 0;
    // DRY (lt_server.py `dry`, llama.cpp semantics): a token that would extend a repeat of the
    // history's suffix of length n >= dry_allowed_length is penalized by
    // dry_multiplier * dry_base^(n - dry_allowed_length). multiplier 0 = off.
    float dry_multiplier = 0.f;
    float dry_base = 1.75f;
    int dry_allowed_length = 2;
    int dry_last_n = 0;                 // history window searched; 0 = off
    std::vector<int> dry_breakers;      // token ids a repeat never spans (lt_server: every token whose piece
                                        // contains \n : " or *)
    // Static additive logit bias (-inf bans a token).
    std::vector<std::pair<int, float>> bias;
    // Banned (-inf) while the engine's ban flag is set (the min-length EOS ban: the caller clears it
    // once the reply is long enough). Usually the stop ids.
    std::vector<int> ban_ids;
    // Pluggable EOS boost (the app-side brief guard, model card `brief.guard`): a per-step additive bias
    // the caller sets while generating (Engine::set_eos_boost); applied to these ids (the engine fills
    // them with its stop ids when empty) after the ban, never to a banned id. 0 = off.
    std::vector<int> boost_ids;
    // History seed: these tokens (the tail of the prompt) count as history before the first sampled
    // token. Empty = history is the generated turn only.
    std::vector<int> history_seed;
    // SamplerProfile v2.1 controls (decode_ctl.h): the token-text tables of the tokenizer, the V21_* feature bits
    // (repeat-penalty exemption, script ban, Kana ban, divider ban + line guard) and the dynamic <eos> mask
    // (min_prose_chars body characters; 0 = off). tables null or both zero: the sampler is the one above.
    std::shared_ptr<const TokenTables> tables;
    int v21_features = 0;
    int min_prose_chars = 0;
    int t_start = 0;                    // optional transcript span (s) for EOS unlock by time coverage (0,0 = off)
    int t_end = 0;
    std::vector<int> eos_mask_ids;      // ids masked while the body is short (the engine fills its stop ids when empty)

    bool v21() const { return tables && (v21_features != 0 || min_prose_chars > 0); }
    bool processes() const {
        return repeat_penalty != 1.f || dry_multiplier > 0.f || !bias.empty() || !ban_ids.empty() || softcap > 0.f || chain || v21();
    }
};

class Sampler {
public:
    explicit Sampler(const SamplerParams& p);
    ~Sampler();

    // Apply bias, ban (when ban_active), repeat penalty and DRY to [logits] in place (vocab entries).
    void process(float* logits, size_t vocab, bool ban_active, float boost = 0.f) const;

    // Process a copy of L and draw a token.
    // [boost]: the per-step EOS boost (boost_ids), 0 = none (the path is then unchanged).
    int sample(const float* L, size_t vocab, bool ban_active, float boost = 0.f);

    // The sampled (and fed) token joins the history (and the v2.1 controller's generated text).
    void accept(int tok);

    // v2.1: the step about to be sampled (reference-server semantics: pos = index of the token it produces,
    // nout = tokens generated so far, max_new = the request's budget, ctx = the engine's context).
    void set_step(int pos, int nout, int max_new, int ctx) { pos_ = pos; nout_ = nout; max_new_ = max_new; ctx_ = ctx; }
    // Diagnostic (teacher forcing, Engine::set_forced): how far the processed logit of [f] is below the best one of the last
    // sample() (NaN when that call used the plain path).
    float gap_to(int f) const {
        if (work_.empty() || f < 0 || f >= (int)work_.size()) return std::nanf("");
        float best = -INFINITY;
        for (float v : work_) if (v > best) best = v;
        return best - work_[f];
    }
    // Diagnostic: the processed logit at [i] / the processed argmax of the last sample() (plain path: not available).
    float proc_at(int i) const { return (i >= 0 && i < (int)work_.size()) ? work_[i] : std::nanf(""); }
    int proc_best() const { return work_.empty() ? -1 : (int)(std::max_element(work_.begin(), work_.end()) - work_.begin()); }
    const CtlStats* ctl_stats() const;

    const std::vector<int>& history() const { return hist_; }

private:
    SamplerParams p_;
    std::vector<int> hist_;
    std::mt19937 rng_;
    std::vector<float> work_;
    std::vector<std::pair<float, int>> cand_;
    std::unique_ptr<DecodeCtl> ctl_;    // v2.1 only
    int pos_ = 0, nout_ = 0, max_new_ = 0, ctx_ = 0;
};

// The v6 draw (lt_server.py `chain` after DRY): top-k, top-p and min-p on the T-1 probabilities, then
// temperature. Greedy at temp <= 0 or with one candidate.
int draw_chain(const float* L, size_t vocab, float temp, int top_k, float top_p, float min_p, std::mt19937& rng,
               std::vector<std::pair<float, int>>& cand);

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
// The SWA snapshot cap as the engine takes it (card value or MFA_SWA_SNAPS): clamped to 0..16.
inline int clamp_swa_snaps(int n) { return n < 0 ? 0 : (n > 16 ? 16 : n); }

int plan_reuse(const std::vector<int>& fed, const std::vector<int>& ids, int swa_guard, bool* rewound);

}  // namespace mfa
