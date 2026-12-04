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

#include "i8_attn_core.h"
#include "sampler.h"

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { ++fails; fprintf(stderr, "FAIL %s:%d: ", __FILE__, __LINE__); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } } while (0)

// ---- i8 attention ------------------------------------------------------------------------------

// Naive reference over dequantized floats. per_token: x = q * s[h,t]; else x = (q - z) * s.
static void naive(int KV, int R, int d, int T, int C, const std::vector<float>& q, const std::vector<int8_t>& K,
                  const std::vector<int8_t>& V, const std::vector<uint8_t>& mask, int end, const float* mf,
                  const float* ksc, const float* vsc, std::vector<double>& out) {
    out.assign((size_t)KV * R * d, 0.0);
    for (int h = 0; h < KV; ++h)
        for (int r = 0; r < R; ++r) {
            const int t = r % T;
            std::vector<double> s(C, -INFINITY);
            double mx = -INFINITY;
            for (int j = 0; j < end; ++j) {
                if (!mask[(size_t)t * C + j]) continue;
                double dot = 0;
                for (int x = 0; x < d; ++x) {
                    const double kq = ksc ? K[((size_t)h * C + j) * d + x] * (double)ksc[h * C + j]
                                          : (K[((size_t)h * C + j) * d + x] - mf[2]) * (double)mf[1];
                    dot += q[((size_t)h * R + r) * d + x] * kq;
                }
                s[j] = mf[0] * dot; mx = std::max(mx, s[j]);
            }
            double sum = 0;
            for (int j = 0; j < end; ++j) if (s[j] > -INFINITY) { s[j] = std::exp(s[j] - mx); sum += s[j]; } else s[j] = 0;
            for (int x = 0; x < d; ++x) {
                double acc = 0;
                for (int j = 0; j < end; ++j) {
                    const double vq = vsc ? V[((size_t)h * d + x) * C + j] * (double)vsc[h * C + j]
                                          : (V[((size_t)h * d + x) * C + j] - mf[4]) * (double)mf[3];
                    acc += s[j] * vq;
                }
                out[((size_t)h * R + r) * d + x] = sum > 0 ? acc / sum : 0;
            }
        }
}

// Symmetric per-token quantization of float K/V (the export's §11 rule): s = max|x| / 127, floor 1e-12.
static void quant_per_token(int KV, int C, int d, const std::vector<float>& Kf, const std::vector<float>& Vf,
                            std::vector<int8_t>& K, std::vector<int8_t>& V, std::vector<float>& ks, std::vector<float>& vs) {
    K.assign((size_t)KV * C * d, 0); V.assign((size_t)KV * d * C, 0); ks.assign((size_t)KV * C, 0); vs.assign((size_t)KV * C, 0);
    for (int h = 0; h < KV; ++h)
        for (int t = 0; t < C; ++t) {
            float mk = 0, mv = 0;
            for (int x = 0; x < d; ++x) { mk = std::max(mk, std::fabs(Kf[((size_t)h * C + t) * d + x])); mv = std::max(mv, std::fabs(Vf[((size_t)h * d + x) * C + t])); }
            const float sk = std::max(mk / 127.f, 1e-12f), sv = std::max(mv / 127.f, 1e-12f);
            ks[h * C + t] = sk; vs[h * C + t] = sv;
            for (int x = 0; x < d; ++x) {
                K[((size_t)h * C + t) * d + x] = (int8_t)std::lround(Kf[((size_t)h * C + t) * d + x] / sk);
                V[((size_t)h * d + x) * C + t] = (int8_t)std::lround(Vf[((size_t)h * d + x) * C + t] / sv);
            }
        }
}

static void test_attn(bool per_token, int R, int T, const char* what) {
    const int KV = 2, d = 64, C = 96, start = 40;
    std::mt19937 rng(7);
    std::normal_distribution<float> nd(0.f, 1.f);
    std::vector<float> q((size_t)KV * R * d), Kf((size_t)KV * C * d), Vf((size_t)KV * d * C);
    for (auto& x : q) x = nd(rng);
    // Token-varying magnitudes: what per-tensor scales lose and per-token scales keep.
    for (int h = 0; h < KV; ++h) for (int t = 0; t < C; ++t) {
        const float mag = 0.05f + 4.f * (t % 7) / 7.f;
        for (int x = 0; x < d; ++x) { Kf[((size_t)h * C + t) * d + x] = mag * nd(rng); Vf[((size_t)h * d + x) * C + t] = mag * nd(rng); }
    }
    std::vector<int8_t> K, V; std::vector<float> ks, vs;
    float mf[5] = {0.125f, 0.03f, 1.f, 0.03f, -2.f};
    if (per_token) quant_per_token(KV, C, d, Kf, Vf, K, V, ks, vs);
    else {
        K.resize(Kf.size()); V.resize(Vf.size());
        for (size_t i = 0; i < K.size(); ++i) K[i] = (int8_t)((rng() % 255) - 127);
        for (size_t i = 0; i < V.size(); ++i) V[i] = (int8_t)((rng() % 255) - 127);
    }
    const int n = std::min(T, 5);
    const int end = start + n;
    std::vector<uint8_t> mask((size_t)T * C, 0);
    for (int t = 0; t < n; ++t) for (int j = 0; j <= start + t; ++j) mask[(size_t)t * C + j] = 1;
    // a sliding window on row 1: its first 10 columns hidden
    if (n > 1) for (int j = 0; j < 10; ++j) mask[(size_t)1 * C + j] = 0;
    int32_t param[7] = {start, end, end, 0, 0, 0, 0};
    int32_t mi[4] = {KV, R, d, T};
    std::vector<float> out((size_t)KV * R * d, 0.f);
    i8_attn_compute(q.data(), K.data(), V.data(), mask.data(), param, mf, mi,
                    per_token ? ks.data() : nullptr, per_token ? vs.data() : nullptr, out.data(), C, 2);
    std::vector<double> ref;
    naive(KV, R, d, T, C, q, K, V, mask, end, mf, per_token ? ks.data() : nullptr, per_token ? vs.data() : nullptr, ref);
    double worst = 0;
    for (int h = 0; h < KV; ++h) for (int r = 0; r < R; ++r) {
        if (r % T >= n) continue;   // padding rows: unspecified
        for (int x = 0; x < d; ++x) {
            const size_t i = ((size_t)h * R + r) * d + x;
            worst = std::max(worst, std::fabs(out[i] - ref[i]) / (1e-3 + std::fabs(ref[i])));
        }
    }
    CHECK(worst < 2e-3, "%s: worst relative error %g", what, worst);
    printf("attn %-28s worst rel err %.2e\n", what, worst);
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
        fprintf(f, "{\"name\":\"%s\",\"repeat_penalty\":%.9g,\"repeat_last_n\":%d,\"dry_multiplier\":%.9g,\"dry_base\":%.9g,"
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

int main(int argc, char** argv) {
    test_attn(false, 4, 4, "per-tensor decode (direct)");
    test_attn(false, 128, 32, "per-tensor prefill");
    test_attn(true, 4, 4, "per-token decode (direct)");
    test_attn(true, 128, 32, "per-token prefill");
    test_sampler_basics();
    test_reuse();
    if (argc > 1) dump_sampler_cases(argv[1]);
    printf(fails ? "FAILED (%d)\n" : "C++ host tests PASS\n", fails);
    return fails ? 1 : 0;
}
