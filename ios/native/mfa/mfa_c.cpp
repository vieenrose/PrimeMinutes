#include "mfa_c.h"

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "mfa_engine.h"
#include "sentencepiece_processor.h"

namespace {
void set_err(char* err, int len, const std::string& m) {
    if (err && len > 0) { std::snprintf(err, (size_t)len, "%s", m.c_str()); }
}
}  // namespace

struct mfa_engine { mfa::Engine* e; };
struct mfa_tok { sentencepiece::SentencePieceProcessor sp; };

extern "C" {

mfa_engine* mfa_load(const char* dir, const char* main_graph, int ctx, int threads, const char* cache, int backend,
                     char* err, int err_len) {
    try {
        return new mfa_engine{new mfa::Engine(dir, main_graph, ctx, threads, cache, backend)};
    } catch (const std::exception& ex) {
        set_err(err, err_len, ex.what());
        return nullptr;
    }
}

int mfa_context(mfa_engine* h) { return h ? h->e->context() : 0; }
void mfa_set_stops(mfa_engine* h, const int* ids, int n) { if (h && ids && n > 0) h->e->set_stops(std::vector<int>(ids, ids + n)); }
void mfa_cancel(mfa_engine* h) { if (h) h->e->cancel(); }
void mfa_free(mfa_engine* h) { if (h) { delete h->e; delete h; } }

int mfa_generate(mfa_engine* h, const int* ids, int n, int max_new, float temp, int top_k, float top_p, unsigned seed,
                 int (*on_token)(int, void*), void* user, int** out, double stats[5], char* err, int err_len) {
    if (!h) { set_err(err, err_len, "engine not loaded"); return -1; }
    mfa::Stats st;
    try {
        std::vector<int> r = h->e->generate(std::vector<int>(ids, ids + n), max_new, temp, top_k, top_p, seed,
                                            [&](int t) -> bool { return !on_token || on_token(t, user) != 0; }, &st);
        if (stats) { stats[0] = st.prefilled; stats[1] = st.reused; stats[2] = st.generated; stats[3] = st.prefill_s; stats[4] = st.decode_s; }
        *out = static_cast<int*>(std::malloc(sizeof(int) * (r.size() + 1)));
        std::memcpy(*out, r.data(), sizeof(int) * r.size());
        return static_cast<int>(r.size());
    } catch (const std::exception& ex) {
        set_err(err, err_len, ex.what());
        return -1;
    }
}

void mfa_ids_free(int* ids) { std::free(ids); }

void mfa_sampler_default(mfa_sampler* s) {
    if (!s) return;
    std::memset(s, 0, sizeof *s);
    s->top_k = 40; s->top_p = 0.95f; s->repeat_penalty = 1.f; s->dry_base = 1.75f; s->dry_allowed_length = 2;
}

int mfa_generate_ex(mfa_engine* h, const int* ids, int n, int max_new, const mfa_sampler* s, unsigned seed,
                    int (*on_token)(int, void*), void* user, int** out, double stats[6], char* err, int err_len) {
    if (!h) { set_err(err, err_len, "engine not loaded"); return -1; }
    if (!s) { set_err(err, err_len, "no sampler"); return -1; }
    auto vec = [](const int* p, int k) { return p && k > 0 ? std::vector<int>(p, p + k) : std::vector<int>(); };
    mfa::SamplerParams p;
    p.temp = s->temp; p.top_k = s->top_k; p.top_p = s->top_p; p.seed = seed;
    p.repeat_penalty = s->repeat_penalty; p.repeat_last_n = s->repeat_last_n;
    p.dry_multiplier = s->dry_multiplier; p.dry_base = s->dry_base; p.dry_allowed_length = s->dry_allowed_length;
    p.dry_last_n = s->dry_last_n; p.dry_breakers = vec(s->dry_breakers, s->n_dry_breakers);
    if (s->bias_ids && s->bias_values) for (int i = 0; i < s->n_bias; ++i) p.bias.emplace_back(s->bias_ids[i], s->bias_values[i]);
    p.ban_ids = vec(s->ban_ids, s->n_ban);
    p.history_seed = vec(s->history_seed, s->n_history_seed);
    p.min_p = s->min_p; p.softcap = s->softcap; p.chain = s->chain != 0; p.history_prompt_tail = s->history_prompt_tail;
    mfa::Stats st;
    try {
        std::vector<int> r = h->e->generate(std::vector<int>(ids, ids + n), max_new, p,
                                            [&](int t) -> bool { return !on_token || on_token(t, user) != 0; }, &st);
        if (stats) {
            stats[0] = st.prefilled; stats[1] = st.reused; stats[2] = st.generated; stats[3] = st.prefill_s;
            stats[4] = st.decode_s; stats[5] = st.rewound ? 1 : 0;
        }
        *out = static_cast<int*>(std::malloc(sizeof(int) * (r.size() + 1)));
        std::memcpy(*out, r.data(), sizeof(int) * r.size());
        return static_cast<int>(r.size());
    } catch (const std::exception& ex) {
        set_err(err, err_len, ex.what());
        return -1;
    }
}

void mfa_set_ban(mfa_engine* h, int on) { if (h) h->e->set_ban_active(on != 0); }
void mfa_set_eos_boost(mfa_engine* h, float boost) { if (h) h->e->set_eos_boost(boost); }
void mfa_set_swa_guard(mfa_engine* h, int window) { if (h) h->e->set_swa_guard(window); }
void mfa_set_swa_snapshots(mfa_engine* h, int n) { if (h) h->e->set_swa_snapshots(n); }
int mfa_reset(mfa_engine* h, char* err, int err_len) {
    if (!h) { set_err(err, err_len, "engine not loaded"); return -1; }
    try { h->e->reset(); return 0; } catch (const std::exception& ex) { set_err(err, err_len, ex.what()); return -1; }
}
int mfa_per_token_kv(mfa_engine* h) { return h && h->e->per_token_kv() ? 1 : 0; }

int mfa_agree(mfa_engine* h, const int* ids, int n, const int* forced, int nf, char* err, int err_len) {
    if (!h) { set_err(err, err_len, "engine not loaded"); return -1; }
    try {
        return h->e->agree(std::vector<int>(ids, ids + n), std::vector<int>(forced, forced + nf));
    } catch (const std::exception& ex) {
        set_err(err, err_len, ex.what());
        return -1;
    }
}

mfa_tok* mfa_tok_load(const char* path, char* err, int err_len) {
    auto* t = new mfa_tok;
    const auto st = t->sp.Load(path);
    if (!st.ok()) { set_err(err, err_len, "tokenizer: " + st.ToString()); delete t; return nullptr; }
    return t;
}

int mfa_tok_encode(mfa_tok* t, const char* text, int** out) {
    std::vector<int> ids;
    t->sp.Encode(text, &ids);
    *out = static_cast<int*>(std::malloc(sizeof(int) * (ids.size() + 1)));
    std::memcpy(*out, ids.data(), sizeof(int) * ids.size());
    return static_cast<int>(ids.size());
}

char* mfa_tok_decode(mfa_tok* t, const int* ids, int n, int* nbytes) {
    std::string s;
    t->sp.Decode(std::vector<int>(ids, ids + n), &s);
    char* p = static_cast<char*>(std::malloc(s.size() + 1));
    std::memcpy(p, s.c_str(), s.size() + 1);
    *nbytes = static_cast<int>(s.size());
    return p;
}

int mfa_tok_ids_containing(mfa_tok* t, const char* chars, int** out) {
    const std::string cs = chars ? chars : "";
    std::vector<int> ids;
    const int n = t->sp.GetPieceSize();
    for (int i = 0; i < n; ++i)
        if (t->sp.IdToPiece(i).find_first_of(cs) != std::string::npos) ids.push_back(i);
    *out = static_cast<int*>(std::malloc(sizeof(int) * (ids.size() + 1)));
    std::memcpy(*out, ids.data(), sizeof(int) * ids.size());
    return static_cast<int>(ids.size());
}

void mfa_tok_free(mfa_tok* t) { delete t; }

}  // extern "C"
