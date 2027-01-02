// decode_ctl.h - SamplerProfile v2.1 decoding controls of the reader engine (Prime6 v2 Option C RC2,
// item 164), portable C++17 like sampler.h: the same file builds for Android, iOS (ios/native/mfa) and the
// host tests (tools/mfa-host-tests). Port of the reference server `lt_server_v2_1.py` (`Ctl`, `_exempt`,
// `line_guard_ids`, script ban, divider ban) with the same per-step semantics:
//
//   - repeat-penalty exemption: tokens made only of digits (ASCII / fullwidth), `[` `]` and the numeric
//     separators / units (% . , : / 億 萬 千 百 元 年 月 日 號 倍 成 點), plus the stop ids. DRY exempts nothing.
//   - script ban (-inf): Hangul, Cyrillic, Arabic, Thai, Devanagari; Kana too when the prompt holds < 3 Kana.
//   - divider ban (-inf): the divider token ids of the profile for the whole generation, plus a line-start guard:
//     while the current line is empty or a run of 1-2 of `-` `*` `_`, the tokens that would complete a run of 3.
//   - dynamic <eos> mask: while the generated BODY (plan line `# 計畫：`, `[m:ss]` anchors and whitespace excluded)
//     is shorter than min_prose_chars, the stop ids are -inf; released at pos >= ctx-64, nout >= max_new-32, and,
//     on every 16th step, when the last 64 characters already occurred 3 times (loop) or, once the body is >= 750
//     characters, on repetition (4-gram ratio >= 0.25 over the last 320 non-space characters) or when one `[m:ss]`
//     anchor occurs >= 5 times in the last 400 characters.
//
// Token texts are what the HF tokenizer's decode([id]) gives (`▁` is a space, byte pieces < 0x80 their character,
// the other byte pieces U+FFFD): the table is built by the tokenizer side (SpTokenizer.tokenTexts).
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace mfa {

struct TokenTables {
    int vocab = 0;                         // logits length (texts beyond the tokenizer's size are empty)
    std::vector<std::string> text;         // UTF-8 text of each id
    std::vector<uint8_t> repeat_exempt;    // 1 = exempt from the repeat penalty
    std::vector<int> script_ids;           // Hangul / Cyrillic / Arabic / Thai / Devanagari
    std::vector<int> kana_ids;
    std::vector<int> divider_ids;          // the profile's divider ids (set by the caller)
    // lead_ge[c][m] (c: 0 '-', 1 '*', 2 '_'; m: 1..3): ids whose text starts with a run of >= m of that character
    std::vector<int> lead_ge[3][4];

    // texts: one UTF-8 string per id (size <= vocab); stop_ids are exempt from the repeat penalty.
    TokenTables(std::vector<std::string> texts, int vocab, const std::vector<int>& stop_ids, std::vector<int> divider_ids);
};

// Feature bits of SamplerParams::v21 (JNI `i[7]`).
enum : int {
    V21_EXEMPT = 1,        // repeat-penalty exemption
    V21_SCRIPT_BAN = 2,
    V21_KANA_BAN = 4,      // Kana banned too (the prompt holds < 3 Kana)
    V21_DIVIDER_BAN = 8,   // divider ids + line-start guard
};

struct CtlStats {
    int eos_masked_steps = 0;
    int line_guard_hits = 0;
    int body_chars = 0;
    int released = 0;          // 0 none, 1 ctx, 2 max_tokens, 3 loop, 4 rep_stall, 5 anchor_stall, 6 coverage (the last release)
    int rep_stall_checks = 0;
    float rep_stall_max = 0.f;
    int anchor_stall_max = 0;
};

class DecodeCtl {
public:
    // features: V21_* bits; min_prose_chars 0 = no <eos> mask; stops: the ids masked while the body is short.
    // t_start / t_end: optional transcript span (s); when t_end > t_start, EOS unlocks once a section cites >= 88 % of the span or within 30 s of t_end.
    DecodeCtl(std::shared_ptr<const TokenTables> t, int features, int min_prose_chars, std::vector<int> stops, int t_start = 0, int t_end = 0);

    // Mask [L] (vocab entries) for the coming step. pos: the reference server's `pos` (index of the token the
    // step will produce, = position of the fed token + 1), nout: tokens generated so far, max_new: the request's
    // token budget, ctx: the engine's context.
    void mask(float* L, size_t vocab, int pos, int nout, int max_new, int ctx);

    // The sampled token joins the generation (not called for a stop id).
    void push(int tok);

    bool exempt(int tok) const { return exempt_on_ && tok >= 0 && (size_t)tok < t_->repeat_exempt.size() && t_->repeat_exempt[tok]; }
    bool exempt_on() const { return exempt_on_; }
    const CtlStats& stats() const { return st_; }
    int body_chars() const { return body_; }

    // The generated text as UTF-32 (tests).
    const std::u32string& generated() const { return gen_; }
    // The ids the line-start guard would mask for [tail] (tests; appended to out).
    void line_guard_ids(const std::u32string& tail, std::vector<int>& out) const;

private:
    bool eos_masked(int pos, int nout, int max_new, int ctx);
    bool loop() const;
    int stall();   // 0 none, 4 rep_stall, 5 anchor_stall

    std::shared_ptr<const TokenTables> t_;
    bool exempt_on_, script_, kana_, divider_;
    int minp_;
    int t_start_, t_end_;
    std::vector<int> stops_;
    std::u32string tail_, gen_, anchor_buf_, line_buf_;
    int body_ = 0;
    int in_plan_ = -1;        // -1 undecided, 0 no, 1 yes
    bool in_anchor_ = false;
    int sec_max_ts_ = -1;
    bool covered_ = false;
    CtlStats st_;
};

// UTF-8 helpers (tests, JNI).
std::u32string utf8_to_u32(const std::string& s);
std::string u32_to_utf8(const std::u32string& s);
// Python str.isspace() for one code point.
bool py_isspace(char32_t c);

}  // namespace mfa
