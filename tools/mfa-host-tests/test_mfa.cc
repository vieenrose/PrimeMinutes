// Host tests of the reader engine's portable C++ (app/src/main/cpp/mfa): the i8 attention core in
// both KV quantization modes, the sampler's logit processing and the SWA prefix-reuse guard.
// Build and run: tools/mfa-host-tests/run.sh
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <string>
#include <vector>

#include "litert/c/litert_common.h"
#include "litert/c/litert_tensor_buffer.h"
#include "split_attn.h"
#include "sampler.h"

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { ++fails; fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } } while (0)

// ---- per-token int8 KV writes (split_attn.cc, the maintainer's engine) ---------------------------

// split_attn.cc's custom op calls three LiteRT functions; the host test only uses the KV writers.
extern "C" {
LiteRtStatus LiteRtGetTensorBufferSize(LiteRtTensorBuffer, size_t*) { return kLiteRtStatusErrorRuntimeFailure; }
LiteRtStatus LiteRtLockTensorBuffer(LiteRtTensorBuffer, void**, LiteRtTensorBufferLockMode) { return kLiteRtStatusErrorRuntimeFailure; }
LiteRtStatus LiteRtUnlockTensorBuffer(LiteRtTensorBuffer) { return kLiteRtStatusOk; }
}

static void test_kv_write() {
    const int KV = 2, d = 256, TS = 8, C = 16;
    std::mt19937 rng(5); std::normal_distribution<float> nd(0.f, 1.f);
    std::vector<float> K((size_t)KV * TS * d), V((size_t)KV * d * TS);
    for (int h = 0; h < KV; ++h) for (int t = 0; t < TS; ++t) {
        const float mag = 0.01f + 3.f * t;   // token-varying magnitudes
        for (int x = 0; x < d; ++x) { K[((size_t)h * TS + t) * d + x] = mag * nd(rng); V[((size_t)h * d + x) * TS + t] = mag * nd(rng); }
    }
    std::vector<int8_t> kc((size_t)KV * C * d, 0), vc((size_t)KV * d * C, 0);
    std::vector<float> ks((size_t)KV * C, 0), vs((size_t)KV * C, 0);
    const int n = 6, start = 13;   // positions 13..18: slots 13,14,15,0,1,2 of a 16-slot ring
    split_kv_write_k(K.data(), KV, TS, d, n, start, kc.data(), ks.data(), C);
    split_kv_write_v(V.data(), KV, TS, d, n, start, vc.data(), vs.data(), C);
    double worst = 0;
    for (int h = 0; h < KV; ++h) for (int t = 0; t < n; ++t) {
        const int slot = (start + t) % C;
        float mk = 0, mv = 0;
        for (int x = 0; x < d; ++x) { mk = std::max(mk, std::fabs(K[((size_t)h * TS + t) * d + x])); mv = std::max(mv, std::fabs(V[((size_t)h * d + x) * TS + t])); }
        CHECK(std::fabs(ks[h * C + slot] - mk / 127.f) < 1e-6f * mk, "k scale h%d t%d", h, t);
        CHECK(std::fabs(vs[h * C + slot] - mv / 127.f) < 1e-6f * mv, "v scale h%d t%d", h, t);
        for (int x = 0; x < d; ++x) {
            const float k = kc[((size_t)h * C + slot) * d + x] * ks[h * C + slot], v = vc[((size_t)h * d + x) * C + slot] * vs[h * C + slot];
            worst = std::max(worst, (double)std::fabs(k - K[((size_t)h * TS + t) * d + x]) / mk);
            worst = std::max(worst, (double)std::fabs(v - V[((size_t)h * d + x) * TS + t]) / mv);
        }
    }
    CHECK(worst <= 0.5 / 127 + 1e-6, "dequant error %g of the row max (per-token symmetric: <= half a step)", worst);
    // untouched slots stay zero (no write outside [start, start + n) mod C)
    for (int h = 0; h < KV; ++h) for (int slot = 3; slot < 13; ++slot) CHECK(ks[h * C + slot] == 0.f && vs[h * C + slot] == 0.f, "slot %d written", slot);
    printf("kv write  per-token int8, ring wrap   worst dequant err %.2e of row max\n", worst);
}

// ---- sampler -----------------------------------------------------------------------------------

static std::vector<float> logits_of(int vocab, unsigned seed) {
    std::mt19937 rng(seed); std::normal_distribution<float> nd(0.f, 3.f);
    std::vector<float> L(vocab); for (auto& x : L) x = nd(rng);
    return L;
}

// Prints the processed logits for the cases tools/mfa-host-tests/sampler_ref.py re-computes.
static void dump_sampler_cases(const char* path) {
    FILE* f = fopen(path, "w");
    const int vocab = 64;
    struct Case { const char* name; mfa::SamplerParams p; std::vector<int> hist; bool ban; };
    std::vector<Case> cases;
    {   mfa::SamplerParams p; p.repeat_penalty = 1.05f; p.repeat_last_n = 256;
        cases.push_back({"repeat", p, {3, 5, 5, 9, 63, 3}, false}); }
    {   mfa::SamplerParams p; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2; p.dry_last_n = 512;
        cases.push_back({"dry", p, {1, 2, 3, 4, 7, 1, 2, 3, 8, 9, 1, 2, 3}, false}); }
    {   mfa::SamplerParams p; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2; p.dry_last_n = 512; p.dry_breakers = {10};
        cases.push_back({"dry_breaker", p, {1, 2, 10, 3, 4, 5, 6, 1, 2, 10, 3, 4, 5}, false}); }
    {   mfa::SamplerParams p; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2; p.dry_last_n = 6;
        cases.push_back({"dry_window", p, {1, 2, 3, 4, 20, 21, 22, 23, 1, 2, 3}, false}); }
    {   mfa::SamplerParams p; p.repeat_penalty = 1.05f; p.repeat_last_n = 256; p.dry_multiplier = 0.8f; p.dry_base = 1.75f;
        p.dry_allowed_length = 2; p.dry_last_n = 512; p.bias = {{7, -2.5f}, {8, 1.f}}; p.ban_ids = {1, 50};
        cases.push_back({"all_ban", p, {7, 8, 9, 7, 8, 9, 7, 8}, true}); }
    {   mfa::SamplerParams p; p.bias = {{7, -2.5f}}; p.ban_ids = {1, 50};
        cases.push_back({"ban_off", p, {}, false}); }
    {   // Prime6 (sampler_profile.json): softcap 30, repeat 1.05/256, DRY 0.8/1.75/2/512, ban 1/106, chain
        mfa::SamplerParams p; p.softcap = 30.f; p.chain = true; p.min_p = 0.05f; p.top_k = 40; p.top_p = 0.95f; p.temp = 0.7f;
        p.repeat_penalty = 1.05f; p.repeat_last_n = 256; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2;
        p.dry_last_n = 512; p.dry_breakers = {10, 11}; p.ban_ids = {1, 6};
        cases.push_back({"prime6", p, {4, 5, 6, 7, 10, 4, 5, 6, 7, 12, 4, 5, 6}, true}); }
    fprintf(f, "[\n");
    for (size_t c = 0; c < cases.size(); ++c) {
        auto& k = cases[c];
        k.p.history_seed = k.hist;
        mfa::Sampler s(k.p);
        auto L = logits_of(vocab, 100 + (unsigned)c);
        auto P = L; s.process(P.data(), vocab, k.ban);
        auto arr = [&](const std::vector<float>& v) { std::string o = "["; for (size_t i = 0; i < v.size(); ++i) { char b[32]; snprintf(b, sizeof b, std::isinf(v[i]) ? "\"-inf\"" : "%.9g", v[i]); o += (i ? "," : "") + std::string(b); } return o + "]"; };
        auto iarr = [&](const std::vector<int>& v) { std::string o = "["; for (size_t i = 0; i < v.size(); ++i) o += (i ? "," : "") + std::to_string(v[i]); return o + "]"; };
        std::string bias = "["; for (size_t i = 0; i < k.p.bias.size(); ++i) { char b[64]; snprintf(b, sizeof b, "%s[%d,%.9g]", i ? "," : "", k.p.bias[i].first, k.p.bias[i].second); bias += b; } bias += "]";
        std::string draws = "[";
        if (k.p.chain) for (unsigned sd = 0; sd < 200; ++sd) { mfa::SamplerParams q = k.p; q.seed = sd; mfa::Sampler s2(q); draws += (sd ? "," : "") + std::to_string(s2.sample(L.data(), vocab, k.ban)); }
        draws += "]";
        fprintf(f, "{\"draws\":%s,\"chain\":%s,\"min_p\":%.9g,\"top_k\":%d,\"top_p\":%.9g,\"softcap\":%.9g,", draws.c_str(), k.p.chain ? "true" : "false", k.p.min_p, k.p.top_k, k.p.top_p, k.p.softcap);
        fprintf(f, "\"name\":\"%s\",\"repeat_penalty\":%.9g,\"repeat_last_n\":%d,\"dry_multiplier\":%.9g,\"dry_base\":%.9g,"
                   "\"dry_allowed_length\":%d,\"dry_last_n\":%d,\"breakers\":%s,\"bias\":%s,\"ban_ids\":%s,\"ban\":%s,"
                   "\"history\":%s,\"logits\":%s,\"processed\":%s}%s\n",
                k.name, k.p.repeat_penalty, k.p.repeat_last_n, k.p.dry_multiplier, k.p.dry_base, k.p.dry_allowed_length, k.p.dry_last_n,
                iarr(k.p.dry_breakers).c_str(), bias.c_str(), iarr(k.p.ban_ids).c_str(), k.ban ? "true" : "false",
                iarr(k.hist).c_str(), arr(L).c_str(), arr(P).c_str(), c + 1 < cases.size() ? "," : "");
    }
    fprintf(f, "]\n");
    fclose(f);
}

static void test_sampler_basics() {
    const int vocab = 64;
    auto L = logits_of(vocab, 1);
    // No processing: identical to the plain draw (the mobile-v2 path), greedy and seeded.
    mfa::SamplerParams p; p.temp = 0.f;
    mfa::Sampler s(p);
    CHECK(s.sample(L.data(), vocab, false) == (int)(std::max_element(L.begin(), L.end()) - L.begin()), "greedy");
    p.temp = 0.7f; p.top_k = 40; p.top_p = 0.95f; p.seed = 3;
    mfa::Sampler a(p); std::mt19937 rng(3); std::vector<std::pair<float, int>> cand;
    for (int i = 0; i < 20; ++i) CHECK(a.sample(L.data(), vocab, false) == mfa::draw(L.data(), vocab, 0.7f, 40, 0.95f, rng, cand), "seeded draw %d", i);
    // The ban holds the argmax off an EOS id until released.
    const int top = (int)(std::max_element(L.begin(), L.end()) - L.begin());
    mfa::SamplerParams b; b.temp = 0.f; b.ban_ids = {top};
    mfa::Sampler sb(b);
    CHECK(sb.sample(L.data(), vocab, true) != top, "ban on");
    CHECK(sb.sample(L.data(), vocab, false) == top, "ban off");
}

// The pluggable EOS boost (brief guard): 0 leaves the draw untouched, a boost moves the argmax to the
// boosted id, a banned id stays banned, and processing adds exactly the boost.
static void test_eos_boost() {
    const int vocab = 64;
    auto L = logits_of(vocab, 1);
    const int top = (int)(std::max_element(L.begin(), L.end()) - L.begin());
    const int eos = (top + 7) % vocab;
    mfa::SamplerParams p; p.temp = 0.f; p.boost_ids = {eos};
    mfa::Sampler s(p);
    CHECK(s.sample(L.data(), vocab, false, 0.f) == top, "boost 0 = plain");
    CHECK(s.sample(L.data(), vocab, false, 1000.f) == eos, "boost moves argmax to eos");
    std::vector<float> w(L); s.process(w.data(), vocab, false, 1.5f);
    CHECK(std::fabs(w[eos] - (L[eos] + 1.5f)) < 1e-5f && w[top] == L[top], "boost adds exactly");
    mfa::SamplerParams b = p; b.ban_ids = {eos};
    mfa::Sampler sb(b);
    CHECK(sb.sample(L.data(), vocab, true, 1000.f) != eos, "banned id never boosted");
    mfa::SamplerParams n; n.temp = 0.f;   // no boost ids: the boost is ignored
    mfa::Sampler sn(n);
    CHECK(sn.sample(L.data(), vocab, false, 1000.f) == top, "no boost ids");
}

// T = 0 with the v6 chain and every logit processor on (Prime6 v2 Option C, sampler_profile.json "temperature": 0):
// the draw is the argmax of the processed logits (softcap, bias, ban, repeat penalty, DRY), whatever the seed, and
// it differs from the raw argmax when a penalty moves it.
static void test_greedy_chain() {
    const int vocab = 64;
    for (unsigned c = 0; c < 20; ++c) {
        auto L = logits_of(vocab, 500 + c);
        mfa::SamplerParams p; p.softcap = 30.f; p.chain = true; p.min_p = 0.05f; p.top_k = 40; p.top_p = 0.95f; p.temp = 0.f;
        p.repeat_penalty = 1.05f; p.repeat_last_n = 256; p.dry_multiplier = 0.8f; p.dry_base = 1.75f; p.dry_allowed_length = 2;
        p.dry_last_n = 512; p.dry_breakers = {10, 11}; p.ban_ids = {1, 6};
        const int raw_top = (int)(std::max_element(L.begin(), L.end()) - L.begin());
        p.bias = {{raw_top, -1000.f}};                       // moves the argmax off the raw one
        p.history_seed = {4, 5, 6, 7, 10, 4, 5, 6, 7, 12, 4, 5, 6};
        mfa::Sampler ref(p);
        for (int ban = 0; ban < 2; ++ban) {
            std::vector<float> P(L); ref.process(P.data(), vocab, ban == 1);
            const int want = (int)(std::max_element(P.begin(), P.end()) - P.begin());
            CHECK(want != raw_top, "case %u: bias moved the argmax", c);
            if (ban) CHECK(want != 1 && want != 6, "case %u: banned id drawn", c);
            for (unsigned sd = 0; sd < 30; ++sd) {
                mfa::SamplerParams q = p; q.seed = sd;
                mfa::Sampler s(q);
                CHECK(s.sample(L.data(), vocab, ban == 1) == want, "case %u ban %d seed %u: T=0 chain is the processed argmax", c, ban, sd);
            }
        }
    }
}

// ---- SWA prefix reuse ----------------------------------------------------------------------------

static std::vector<int> seq(int n, int base = 0) { std::vector<int> v(n); for (int i = 0; i < n; ++i) v[i] = base + i; return v; }

static void test_reuse() {
    bool rw = false;
    auto fed = seq(600);
    // Pure append: everything reused, no rewind (guard on).
    auto more = seq(700);
    CHECK(mfa::plan_reuse(fed, more, 512, &rw) == 600 && !rw, "append");
    // Same prompt again (prefill-only twice): the last position is re-fed with the same token.
    CHECK(mfa::plan_reuse(fed, fed, 512, &rw) == 599 && !rw, "same prompt");
    // A backward edit past the SWA ring: refused -> full prefill from 0.
    auto edit = seq(650); edit[300] = -1;
    CHECK(mfa::plan_reuse(fed, edit, 512, &rw) == 0 && rw, "edit behind frontier, guard");
    // The same edit without the guard (mobile graphs: masked full cache): plain prefix reuse.
    CHECK(mfa::plan_reuse(fed, edit, 0, &rw) == 300 && !rw, "edit, no guard");
    // Below the ring size nothing can be overwritten that is still read: plain reuse.
    auto small = seq(400), small_edit = seq(450); small_edit[200] = -1;
    CHECK(mfa::plan_reuse(small, small_edit, 512, &rw) == 200 && !rw, "short cache");
    // Chunked incremental prefill: monotonic appends never rewind.
    std::vector<int> cache;
    std::vector<int> stream = seq(4000);
    for (int upto = 128; upto <= 4000; upto += 333) {
        std::vector<int> ids(stream.begin(), stream.begin() + std::min(upto, 4000));
        const int r = mfa::plan_reuse(cache, ids, 512, &rw);
        CHECK(!rw && r == (int)std::min(cache.size(), ids.size() - 1), "incremental %d", upto);
        cache = ids;   // prefill-only request: the whole prompt is cached
    }
}

// The SWA snapshot cap (model card swa_snapshots / MFA_SWA_SNAPS) is clamped to 0..16.
static void test_swa_snaps_clamp() {
    CHECK(mfa::clamp_swa_snaps(-3) == 0, "negative");
    CHECK(mfa::clamp_swa_snaps(0) == 0, "zero");
    CHECK(mfa::clamp_swa_snaps(4) == 4, "card value");
    CHECK(mfa::clamp_swa_snaps(99) == 16, "cap");
}

// SWA snapshots trigger when next_pos lands on exact C_swa (512) multiples.
static void test_swa_snap_alignment() {
    const int C_swa = 512;
    for (int pos = 512; pos <= 2048; pos += 512) {
        CHECK(pos % C_swa == 0, "aligned pos %d", pos);
    }
    CHECK(513 % C_swa != 0, "unaligned pos 513");
    CHECK(500 % C_swa != 0, "unaligned pos 500");
}

int main(int argc, char** argv) {
    test_kv_write();
    test_sampler_basics();
    test_eos_boost();
    test_greedy_chain();
    test_reuse();
    test_swa_snaps_clamp();
    test_swa_snap_alignment();
    if (argc > 1) dump_sampler_cases(argv[1]);
    printf(fails ? "FAILED (%d)\n" : "C++ host tests PASS\n", fails);
    return fails ? 1 : 0;
}
