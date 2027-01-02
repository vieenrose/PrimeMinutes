// sampler.cc - see sampler.h. Portable C++17, no platform headers.
#pragma STDC FP_CONTRACT OFF
#include "sampler.h"

#include "decode_ctl.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <unordered_map>
#include <unordered_set>

namespace mfa {

Sampler::Sampler(const SamplerParams& p) : p_(p), hist_(p.history_seed), rng_(p.seed) {
    if (p_.v21()) ctl_.reset(new DecodeCtl(p_.tables, p_.v21_features, p_.min_prose_chars, p_.eos_mask_ids, p_.t_start, p_.t_end));
}

Sampler::~Sampler() = default;

void Sampler::accept(int tok) {
    hist_.push_back(tok);
    if (ctl_) ctl_->push(tok);
}

const CtlStats* Sampler::ctl_stats() const { return ctl_ ? &ctl_->stats() : nullptr; }

void Sampler::process(float* L, size_t vocab, bool ban_active, float boost) const {
    const float NEG = -std::numeric_limits<float>::infinity();
    if (p_.softcap > 0.f)   // lt_server.step: every logit, -inf -> -softcap
        for (size_t i = 0; i < vocab; ++i) L[i] = p_.softcap * std::tanh(L[i] / p_.softcap);
    for (const auto& b : p_.bias)
        if (b.first >= 0 && (size_t)b.first < vocab) L[b.first] += b.second;
    if (ban_active)
        for (int id : p_.ban_ids)
            if (id >= 0 && (size_t)id < vocab) L[id] = NEG;
    if (boost != 0.f)
        for (int id : p_.boost_ids)
            if (id >= 0 && (size_t)id < vocab && L[id] != NEG) L[id] += boost;

    const int n = (int)hist_.size();
    // Repeat penalty: once per distinct token of the window (llama.cpp penalties sampler).
    if (p_.repeat_penalty != 1.f && p_.repeat_last_n > 0 && n > 0) {
        std::unordered_set<int> seen;
        for (int i = std::max(0, n - p_.repeat_last_n); i < n; ++i) {
            const int t = hist_[i];
            if (t < 0 || (size_t)t >= vocab || !seen.insert(t).second) continue;
            if (L[t] == NEG) continue;
            if (ctl_ && ctl_->exempt(t)) continue;   // v2.1: numeric / [m:ss]-anchor tokens
            L[t] = L[t] > 0.f ? L[t] / p_.repeat_penalty : L[t] * p_.repeat_penalty;
        }
    }

    // DRY over the last dry_last_n tokens. For each earlier position i, the length of the repeat
    // ending at i that equals the history's suffix (never spanning a breaker); the token that
    // followed it, hist[i + 1], would continue the repeat. Penalty by the longest such repeat.
    if (p_.dry_multiplier > 0.f && p_.dry_last_n > 0 && n >= 2) {
        const int lo = std::max(0, n - p_.dry_last_n);
        auto breaker = [&](int t) {
            return std::find(p_.dry_breakers.begin(), p_.dry_breakers.end(), t) != p_.dry_breakers.end();
        };
        if (!breaker(hist_[n - 1])) {
            // The suffix's length before a breaker bounds every repeat.
            int maxlen = 0;
            while (maxlen < n - lo && !breaker(hist_[n - 1 - maxlen])) ++maxlen;
            std::unordered_map<int, int> best;   // token -> longest repeat it would extend
            for (int i = n - 2; i >= lo; --i) {
                int k = 0;
                while (k < maxlen && i - k >= lo && hist_[i - k] == hist_[n - 1 - k]) ++k;
                if (k == 0) continue;
                const int next = hist_[i + 1];
                auto it = best.find(next);
                if (it == best.end() || it->second < k) best[next] = k;
            }
            for (const auto& [tok, len] : best) {
                if (len < p_.dry_allowed_length || tok < 0 || (size_t)tok >= vocab) continue;
                const int e = std::min(len - p_.dry_allowed_length, 60);   // lt_server caps the exponent at 60
                L[tok] -= p_.dry_multiplier * std::pow(p_.dry_base, (float)e);
            }
        }
    }
}

int draw(const float* L, size_t vocab, float temp, int top_k, float top_p, std::mt19937& rng,
         std::vector<std::pair<float, int>>& cand) {
    if (temp <= 0.f || top_k == 1) return (int)(std::max_element(L, L + vocab) - L);
    const int k = std::min<int>(top_k > 0 ? top_k : 64, (int)vocab);
    cand.resize(vocab);
    for (size_t i = 0; i < vocab; ++i) cand[i] = {L[i], (int)i};
    std::partial_sort(cand.begin(), cand.begin() + k, cand.end(),
                      [](const auto& a, const auto& b) { return a.first != b.first ? a.first > b.first : a.second < b.second; });
    double sum = 0; std::vector<double> p(k);
    for (int i = 0; i < k; ++i) sum += p[i] = std::exp((cand[i].first - cand[0].first) / temp);
    int keep = k; double acc = 0;
    for (int i = 0; i < k; ++i) { acc += p[i] / sum; if (acc >= top_p) { keep = i + 1; break; } }
    double tot = 0; for (int i = 0; i < keep; ++i) tot += p[i];
    double r = std::uniform_real_distribution<double>(0, tot)(rng);
    for (int i = 0; i < keep; ++i) { r -= p[i]; if (r <= 0) return cand[i].second; }
    return cand[keep - 1].second;
}

int draw_chain(const float* L, size_t vocab, float temp, int top_k, float top_p, float min_p, std::mt19937& rng,
               std::vector<std::pair<float, int>>& cand) {
    const int k = top_k > 0 ? std::min<int>(top_k, (int)vocab) : (int)vocab;
    cand.resize(vocab);
    for (size_t i = 0; i < vocab; ++i) cand[i] = {L[i], (int)i};
    std::partial_sort(cand.begin(), cand.begin() + k, cand.end(),
                      [](const auto& a, const auto& b) { return a.first != b.first ? a.first > b.first : a.second < b.second; });
    // top-p at T 1: keep = #(cumsum < top_p) + 1
    std::vector<double> p(k); double sum = 0;
    for (int i = 0; i < k; ++i) sum += p[i] = std::exp((double)cand[i].first - cand[0].first);
    int keep = 0; double acc = 0;
    for (int i = 0; i < k; ++i) { acc += p[i] / sum; if (acc < top_p) ++keep; else break; }
    keep = std::min(k, keep + 1);
    // min-p over the kept ones (renormalized: the ratio to the first is unchanged)
    int n = 0;
    for (int i = 0; i < keep; ++i) if (p[i] >= min_p * p[0]) cand[n++] = cand[i];
    if (temp <= 0.f || n == 1) return cand[0].second;
    std::vector<double> q(n); double tot = 0;
    for (int i = 0; i < n; ++i) tot += q[i] = std::exp(((double)cand[i].first - cand[0].first) / temp);
    double r = std::uniform_real_distribution<double>(0, tot)(rng);
    for (int i = 0; i < n; ++i) { r -= q[i]; if (r <= 0) return cand[i].second; }
    return cand[n - 1].second;
}

int Sampler::sample(const float* L, size_t vocab, bool ban_active, float boost) {
    if (boost != 0.f && p_.boost_ids.empty()) boost = 0.f;
    if (!p_.processes() && boost == 0.f)   // the mobile-v2 cards: no copy, the original path
        return draw(L, vocab, p_.temp, p_.top_k, p_.top_p, rng_, cand_);
    work_.assign(L, L + vocab);
    process(work_.data(), vocab, ban_active, boost);
    // v2.1 masks: -inf after the softcap; the penalties above leave a -inf logit at -inf, so the order is the reference's.
    if (ctl_) ctl_->mask(work_.data(), vocab, pos_, nout_, max_new_, ctx_);
    if (p_.chain) return draw_chain(work_.data(), vocab, p_.temp, p_.top_k, p_.top_p, p_.min_p, rng_, cand_);
    return draw(work_.data(), vocab, p_.temp, p_.top_k, p_.top_p, rng_, cand_);
}

int plan_reuse(const std::vector<int>& fed, const std::vector<int>& ids, int swa_guard, bool* rewound) {
    const int n = (int)ids.size();
    int reuse = 0;
    while (reuse < (int)fed.size() && reuse < n - 1 && fed[reuse] == ids[reuse]) ++reuse;
    bool rw = false;
    if (swa_guard > 0 && (int)fed.size() > swa_guard && reuse < (int)fed.size() - 1) { reuse = 0; rw = true; }
    if (rewound) *rewound = rw;
    return reuse;
}

}  // namespace mfa
