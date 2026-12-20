// C surface of the mobile reader engine and its SentencePiece tokenizer — the iOS twin of mfa_jni.cpp.
#ifndef MFA_C_H
#define MFA_C_H
#ifdef __cplusplus
extern "C" {
#endif

typedef struct mfa_engine mfa_engine;
typedef struct mfa_tok mfa_tok;

// NULL on failure; the reason is copied into err. backend: 0 CPU (XNNPACK, weight_cache), 1 GPU
// (ML Drift Metal; main_graph must be the GPU graph, weight_cache is ignored).
mfa_engine* mfa_load(const char* dir, const char* main_graph, int ctx, int threads, const char* weight_cache,
                     int backend, char* err, int err_len);
int mfa_context(mfa_engine* e);
void mfa_set_stops(mfa_engine* e, const int* ids, int n);  // the model's end-of-reply tokens
void mfa_cancel(mfa_engine* e);                 // any thread
void mfa_free(mfa_engine* e);

// Prefill `ids` (starting with <bos>) and generate up to max_new tokens (0 = prefill only).
// on_token(id, user) returns 0 to stop. The generated ids go to *out (free with mfa_ids_free);
// returns their count, or -1 with the reason in err. stats = {prefilled, reused, generated, prefill_s, decode_s}.
int mfa_generate(mfa_engine* e, const int* ids, int n, int max_new, float temp, int top_k, float top_p,
                 unsigned seed, int (*on_token)(int, void*), void* user, int** out, double stats[5],
                 char* err, int err_len);
void mfa_ids_free(int* ids);

// ---- v6 (Prime6): the full sampler, the min-length ban, the one-pass session's cache control. Twin of the Android JNI
// (mfa_jni.cpp: nativeGenerateEx / nativeSetBan / nativeSetSwaGuard / nativeReset / nativePerTokenKv) over the same
// shared engine code (sampler.h, mfa_engine.h). A profile from mfa_sampler_default samples exactly like mfa_generate.
typedef struct mfa_sampler {
    float temp; int top_k; float top_p;
    // Repeat penalty (llama.cpp): a token seen in the last repeat_last_n tokens of the history has its logit divided
    // by the penalty when positive, multiplied when negative. 1 = off.
    float repeat_penalty; int repeat_last_n;
    // DRY (llama.cpp): a token extending a repeat of the history's suffix of length n >= allowed_length gets
    // multiplier * base^(n - allowed_length) subtracted, searching the last dry_last_n tokens. multiplier 0 = off.
    float dry_multiplier; float dry_base; int dry_allowed_length; int dry_last_n;
    const int* dry_breakers; int n_dry_breakers;    // token ids a repeat never spans (single-token breakers)
    const int* bias_ids; const float* bias_values; int n_bias;   // static additive logit bias (-INFINITY bans)
    const int* ban_ids; int n_ban;                  // -inf while the engine's ban is on (from the start of the call)
    const int* history_seed; int n_history_seed;    // tokens counted as history before the first sampled one
    // v6 (lt_server.py chain; the JNI's f[5..6] / i[5..6]): min-p, the logit softcap (0 = off), the chain order (top-k,
    // top-p and min-p at T 1, then temperature), and the prompt tail the penalties see when history_seed is empty.
    float min_p; float softcap; int chain; int history_prompt_tail;
    // SamplerProfile v2.1 (decode_ctl.h; the JNI's i[7..8]): feature bits (1 repeat exemption, 2 script ban, 4 Kana ban,
    // 8 divider ban) and the dynamic <eos> mask's minimum body characters (0 = off). Needs mfa_set_token_tables.
    int v21_features; int min_prose_chars;
    // Optional transcript span (s) for EOS unlock by time coverage (item 245; 0,0 = off).
    int t_start; int t_end;
} mfa_sampler;
void mfa_sampler_default(mfa_sampler* s);   // temp 0, top_k 40, top_p 0.95, every extension off, all arrays NULL

// mfa_generate with the full sampler. stats = {prefilled, reused, generated, prefill_s, decode_s, rewound}
// (rewound 1: the SWA guard refused a backward edit and the prompt was prefilled from 0).
// stats = {..., rewound, eos_masked_steps, line_guard_hits, body_chars, released, rep_stall_checks, rep_stall_max,
// anchor_stall_max} (13 doubles).
int mfa_generate_ex(mfa_engine* e, const int* ids, int n, int max_new, const mfa_sampler* s, unsigned seed,
                    int (*on_token)(int, void*), void* user, int** out, double stats[13], char* err, int err_len);
// The token texts (blob + vocab+1 offsets, as mfa_tok_token_texts gives them), the stop ids and the profile's divider
// ids: the tables of the v2.1 controls. Call once per load before a v2.1 request.
void mfa_set_token_tables(mfa_engine* e, const char* blob, const int* offsets, int vocab, const int* stops, int n_stops,
                          const int* dividers, int n_dividers);
int mfa_vocab(mfa_engine* e);
// Diagnostics of the on-device parity run (App/Reader/Rc2Parity.swift): teacher-force the next mfa_generate_ex with `ids`
// (the draws are recorded, not used), then read back (step, sampled, forced, processed-logit gap) x n; sizes of the v2.1 tables
// (exempt, script ban, kana, dividers, lead runs ge1..3 of - * _) and a hash of the token texts.
void mfa_set_forced(mfa_engine* e, const int* ids, int n);
int mfa_forced_misses(mfa_engine* e, float* out, int cap);   // number of misses; writes up to cap/4 of them
int mfa_table_stats(mfa_engine* e, long long* out, int cap); // count written
// Gate A: serve the recorded logits in `dir` instead of running the model ("" = back to the model); the report is the replay summary.
void mfa_set_replay(mfa_engine* e, const char* dir);
void mfa_set_record(mfa_engine* e, const char* dir);   // Gate B (logit_rec.h): raw logits of every step to <dir>/req_NNN.rph, "" = off
int mfa_replay_report(mfa_engine* e, char* out, int cap);   // bytes written (NUL-terminated)
// The min-length ban: on at the start of every mfa_generate_ex with n_ban > 0; mfa_set_ban(e, 0) from on_token once
// the reply is long enough (any thread).
void mfa_set_ban(mfa_engine* e, int on);
// Per-step EOS boost of the running mfa_generate_ex (pluggable app-side guard, e.g. the brief guard). Reset to 0 per call.
void mfa_set_eos_boost(mfa_engine* e, float boost);
// > 0: the graph's sliding-window layers keep a ring of this many positions; a request that edits the cache behind
// its frontier then re-prefills from position 0 instead of overwriting ring slots still read. 0 (default): off.
void mfa_set_swa_guard(mfa_engine* e, int window);
// How many SWA ring snapshots the split graph keeps (clamped 0..16; overrides MFA_SWA_SNAPS).
void mfa_set_swa_snapshots(mfa_engine* e, int n);
// Forget the cache (the next request prefills from 0) and zero the per-token KV scale state. -1 with err on failure.
int mfa_reset(mfa_engine* e, char* err, int err_len);
// 1 when the graph carries per-token int8 KV scales (k_scale / v_scale state, v6 exports), else 0.
int mfa_per_token_kv(mfa_engine* e);
// Ids whose piece contains any byte of `chars` (DRY sequence breakers, lt_server.py BRK; the JNI's
// nativeIdsContaining). *out freed with mfa_ids_free; returns the count.
int mfa_tok_ids_containing(mfa_tok* t, const char* chars, int** out);
// Ids whose piece contains the substring `sub` (the DRY breaker "##"); *out freed with mfa_ids_free.
int mfa_tok_ids_containing_text(mfa_tok* t, const char* sub, int** out);
// The text of every id as HF decode([id]) gives it, UTF-8 blob (free()); offsets_out receives piece_count+1 ints
// (free with mfa_ids_free); *nbytes = blob size.
char* mfa_tok_token_texts(mfa_tok* t, int** offsets_out, int* nbytes);
int mfa_tok_piece_count(mfa_tok* t);

// Teacher-forced agreement: prefill ids, feed forced token by token and count the steps whose greedy
// choice is the next forced token (a backend that computes wrong scores near 0). -1 on failure.
int mfa_agree(mfa_engine* e, const int* ids, int n, const int* forced, int nf, char* err, int err_len);

mfa_tok* mfa_tok_load(const char* path, char* err, int err_len);
int mfa_tok_encode(mfa_tok* t, const char* text, int** out);          // count; free with mfa_ids_free
char* mfa_tok_decode(mfa_tok* t, const int* ids, int n, int* nbytes); // UTF-8 bytes (may end mid-character); free()
void mfa_tok_free(mfa_tok* t);

#ifdef __cplusplus
}
#endif
#endif
