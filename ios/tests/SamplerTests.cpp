// Host test of the shared engine sampler (native/mfa/sampler.cc, the same file as Android cpp/mfa): bias, the
// min-length ban, repeat penalty, DRY, and the SWA reuse guard. Hand-computed llama.cpp values.
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <limits>
#include "sampler.h"
using namespace mfa;
static int fails = 0;
static void check(bool c, const char* w) { if (!c) { ++fails; std::printf("FAIL %s\n", w); } }
static bool near(float a, float b) { return std::fabs(a - b) < 1e-5f; }
int main() {
    const float NEG = -std::numeric_limits<float>::infinity();
    {   // default profile: untouched, greedy draw = argmax
        SamplerParams p; Sampler s(p); float L[4] = {1, 3, 2, 0};
        check(!p.processes(), "default profile does not process");
        check(s.sample(L, 4, false) == 1, "greedy argmax");
    }
    {   // ban on/off + bias
        SamplerParams p; p.ban_ids = {1}; p.bias = {{2, -1.f}}; Sampler s(p);
        float L[4] = {1, 3, 2, 0};
        s.process(L, 4, true); check(L[1] == NEG && near(L[2], 1.f), "ban -inf while on, bias added");
        float M[4] = {1, 3, 2, 0}; check(s.sample(M, 4, false) == 1, "ban lifted: stop token allowed");
        float N[4] = {1, 3, 2, 0}; check(s.sample(N, 4, true) == 0 || s.sample(N, 4, true) == 2, "ban on: never the banned id");
    }
    {   // repeat penalty 1.05 over the window, once per distinct token
        SamplerParams p; p.repeat_penalty = 1.05f; p.repeat_last_n = 2; p.history_seed = {0, 1, 1}; Sampler s(p);
        float L[3] = {2, 2, -2};
        s.process(L, 3, false);
        check(near(L[0], 2.f), "token outside the window untouched");
        check(near(L[1], 2.f / 1.05f), "positive logit divided once");
        SamplerParams q = p; q.history_seed = {2}; Sampler t(q); float M[3] = {2, 2, -2}; t.process(M, 3, false);
        check(near(M[2], -2.f * 1.05f), "negative logit multiplied");
    }
    {   // DRY: history 5 6 7 | 5 6 -> token 7 extends a repeat of length 2: 0.8 * 1.75^(2-2) = 0.8
        SamplerParams p; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2; p.dry_last_n = 512;
        p.history_seed = {5, 6, 7, 5, 6}; Sampler s(p);
        float L[8] = {0, 0, 0, 0, 0, 0, 0, 0}; s.process(L, 8, false);
        check(near(L[7], -0.8f) && near(L[5], 0.f), "DRY length 2 penalty");
        SamplerParams q = p; q.history_seed = {4, 5, 6, 7, 4, 5, 6}; Sampler t(q);
        float M[8] = {0}; t.process(M, 8, false); check(near(M[7], -0.8f * 1.75f), "DRY length 3 penalty");
        SamplerParams r = q; r.dry_breakers = {5}; Sampler u(r);
        float N[8] = {0}; u.process(N, 8, false); check(near(N[7], 0.f), "repeat never spans a breaker");
        SamplerParams w = p; w.history_seed = {5, 7, 5}; Sampler v(w);
        float O[8] = {0}; v.process(O, 8, false); check(near(O[7], 0.f), "below allowed length: no penalty");
    }
    {   // reuse plan + SWA guard
        std::vector<int> fed(600, 1), ids = fed; ids.push_back(2); bool rw = true;
        check(plan_reuse(fed, ids, 512, &rw) == 600 && !rw, "forward append reuses all");
        check(plan_reuse(fed, fed, 512, &rw) == 599 && !rw, "same sequence: last token re-fed by decode, allowed");
        std::vector<int> back(fed.begin(), fed.begin() + 300); back.push_back(9);
        check(plan_reuse(fed, back, 512, &rw) == 0 && rw, "backward edit past the window: re-prefill from 0");
        check(plan_reuse(fed, back, 0, &rw) == 300 && !rw, "guard off: plain prefix reuse (mobile-v2)");
    }
    {   // v6: softcap on every logit (-inf -> -cap), chain draw greedy at T 0, min-p prunes
        SamplerParams p; p.softcap = 30.f; p.chain = true; Sampler s(p);
        check(p.processes(), "softcap/chain processes");
        float L[3] = {60.f, NEG, 0.f}; s.process(L, 3, false);
        check(near(L[0], 30.f * std::tanh(2.f)) && near(L[1], -30.f) && near(L[2], 0.f), "softcap 30·tanh(x/30)");
        float M[3] = {1.f, 5.f, 2.f}; check(s.sample(M, 3, false) == 1, "chain greedy at temp 0");
        SamplerParams q; q.chain = true; q.temp = 1.f; q.min_p = 0.5f; q.seed = 3; Sampler t(q);
        bool only = true; for (int i = 0; i < 50; ++i) { float N[3] = {0.f, 10.f, 0.f}; only &= t.sample(N, 3, false) == 1; }
        check(only, "min-p 0.5 keeps only the dominant token");
    }
    {   // SWA snapshot cap clamp (0..16)
        check(clamp_swa_snaps(-3) == 0, "swa snaps negative");
        check(clamp_swa_snaps(0) == 0, "swa snaps zero");
        check(clamp_swa_snaps(4) == 4, "swa snaps card value");
        check(clamp_swa_snaps(99) == 16, "swa snaps cap");
    }
    {   // pluggable EOS boost (brief guard)
        SamplerParams p; p.temp = 0.f; p.boost_ids = {2};
        Sampler s(p);
        float L[4] = {1.f, 5.f, 2.f, 0.f};
        check(s.sample(L, 4, false, 0.f) == 1, "boost 0 = plain");
        check(s.sample(L, 4, false, 100.f) == 2, "boost moves argmax to eos");
        float W[4] = {1.f, 5.f, 2.f, 0.f};
        s.process(W, 4, false, 1.5f);
        check(near(W[2], 3.5f) && near(W[1], 5.f), "boost adds exactly");
        SamplerParams b = p; b.ban_ids = {2};
        Sampler sb(b);
        check(sb.sample(L, 4, true, 100.f) != 2, "banned id never boosted");
        SamplerParams n; n.temp = 0.f;
        Sampler sn(n);
        check(sn.sample(L, 4, false, 100.f) == 1, "no boost ids");
    }
    {   // Option C: temperature 0 with the whole Prime6 chain = deterministic argmax of the processed logits
        SamplerParams p; p.chain = true; p.temp = 0.f; p.top_k = 40; p.top_p = 0.95f; p.min_p = 0.05f; p.softcap = 30.f;
        p.repeat_penalty = 1.05f; p.repeat_last_n = 256; p.dry_multiplier = 0.8f; p.dry_last_n = 512; p.seed = 1;
        p.history_seed = {5, 6, 7, 5, 6};
        // token 1 leads before the penalties; DRY (-0.8 on 7) and the repeat penalty (/1.05 on 5, 6, 7) move the lead to token 2
        const float base[8] = {0.f, 10.f, 9.9f, 0.f, 0.f, 3.f, 3.f, 3.f};
        Sampler a(p), b(p);
        float L[8], M[8]; std::copy(base, base + 8, L); std::copy(base, base + 8, M);
        const int ta = a.sample(L, 8, false), tb = b.sample(M, 8, false);
        check(ta == tb && ta == 1, "T 0 chain: same token every time, the argmax (no division by zero, no draw)");
        for (int i = 0; i < 20; ++i) { float N[8]; std::copy(base, base + 8, N); check(a.sample(N, 8, false) == 1, "T 0 chain repeated draws are identical"); }
        // a penalty that overturns the raw argmax: the greedy pick follows the processed logits, not the raw ones
        SamplerParams q = p; q.history_seed = {1}; q.repeat_penalty = 2.f; q.softcap = 0.f; Sampler c(q);
        float R[8]; std::copy(base, base + 8, R);
        check(c.sample(R, 8, false) == 2, "T 0: greedy after the repeat penalty (token 1 is penalized below token 2)");
        // a different seed does not matter at T 0
        SamplerParams r = p; r.seed = 12345; Sampler d(r); float S[8]; std::copy(base, base + 8, S);
        check(d.sample(S, 8, false) == 1, "T 0: the seed does not matter");
        // top_k 0 (no cap) at T 0 is still the argmax
        SamplerParams t = p; t.top_k = 0; Sampler e(t); float U[8]; std::copy(base, base + 8, U);
        check(e.sample(U, 8, false) == 1, "T 0, top_k 0");
        // the non-chain path (mobile cards) at T 0 is greedy too
        SamplerParams u; u.temp = 0.f; u.repeat_penalty = 1.1f; u.repeat_last_n = 8; u.history_seed = {3}; Sampler f(u);
        float V[4] = {1.f, 3.f, 2.f, 0.f}; check(f.sample(V, 4, false) == 1, "T 0 non-chain with a penalty: greedy");
    }
    std::printf(fails ? "sampler: %d failed\n" : "sampler: all passed\n", fails);
    return fails ? 1 : 0;
}
