// decode_ctl.cc - see decode_ctl.h. Portable C++17, no platform headers.
#include "decode_ctl.h"

#include <algorithm>
#include <limits>
#include <map>
#include <unordered_set>

namespace mfa {

// ---- UTF-8 ---------------------------------------------------------------------------------------

std::u32string utf8_to_u32(const std::string& s) {
    std::u32string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        const unsigned char c = (unsigned char)s[i];
        char32_t cp = 0xFFFD; size_t n = 1;
        if (c < 0x80) cp = c;
        else if ((c >> 5) == 0x6 && i + 1 < s.size()) { cp = ((c & 0x1F) << 6) | (s[i + 1] & 0x3F); n = 2; }
        else if ((c >> 4) == 0xE && i + 2 < s.size()) { cp = ((c & 0x0F) << 12) | ((s[i + 1] & 0x3F) << 6) | (s[i + 2] & 0x3F); n = 3; }
        else if ((c >> 3) == 0x1E && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) | ((s[i + 1] & 0x3F) << 12) | ((s[i + 2] & 0x3F) << 6) | (s[i + 3] & 0x3F); n = 4;
        }
        out.push_back(cp);
        i += n;
    }
    return out;
}

std::string u32_to_utf8(const std::u32string& s) {
    std::string out;
    for (char32_t c : s) {
        if (c < 0x80) out.push_back((char)c);
        else if (c < 0x800) { out.push_back((char)(0xC0 | (c >> 6))); out.push_back((char)(0x80 | (c & 0x3F))); }
        else if (c < 0x10000) {
            out.push_back((char)(0xE0 | (c >> 12))); out.push_back((char)(0x80 | ((c >> 6) & 0x3F))); out.push_back((char)(0x80 | (c & 0x3F)));
        } else {
            out.push_back((char)(0xF0 | (c >> 18))); out.push_back((char)(0x80 | ((c >> 12) & 0x3F)));
            out.push_back((char)(0x80 | ((c >> 6) & 0x3F))); out.push_back((char)(0x80 | (c & 0x3F)));
        }
    }
    return out;
}

bool py_isspace(char32_t c) {
    switch (c) {
        case 0x09: case 0x0A: case 0x0B: case 0x0C: case 0x0D: case 0x1C: case 0x1D: case 0x1E: case 0x1F: case 0x20:
        case 0x85: case 0xA0: case 0x1680: case 0x2028: case 0x2029: case 0x202F: case 0x205F: case 0x3000:
            return true;
        default:
            return c >= 0x2000 && c <= 0x200A;
    }
}

namespace {

// Python's \d (Unicode Nd), for the decimal ranges a summary can contain.
bool py_isdigit(char32_t c) {
    return (c >= '0' && c <= '9') || (c >= 0xFF10 && c <= 0xFF19) || (c >= 0x0660 && c <= 0x0669) || (c >= 0x06F0 && c <= 0x06F9) ||
           (c >= 0x0966 && c <= 0x096F) || (c >= 0x0E50 && c <= 0x0E59);
}

bool in_ranges(char32_t c, const std::pair<char32_t, char32_t>* r, size_t n) {
    for (size_t i = 0; i < n; ++i) if (c >= r[i].first && c <= r[i].second) return true;
    return false;
}

const std::pair<char32_t, char32_t> kScripts[] = {
    {0xAC00, 0xD7AF}, {0x1100, 0x11FF}, {0x3130, 0x318F}, {0xA960, 0xA97F}, {0xD7B0, 0xD7FF}, {0xFFA0, 0xFFDC},   // Hangul
    {0x0400, 0x052F}, {0x0600, 0x06FF}, {0x0E00, 0x0E7F}, {0x0900, 0x097F},                                        // Cyrillic, Arabic, Thai, Devanagari
};
// Katakana middle dot U+30FB '・' is spared (used in zh-TW foreign names).
const std::pair<char32_t, char32_t> kKana[] = {
    {0x3040, 0x30FA}, {0x30FC, 0x30FF}, {0x31F0, 0x31FF}, {0xFF66, 0xFF9F},
};

// NUM_ANCHOR_CHARS of lt_server_v2_1.py
bool num_anchor_char(char32_t c) {
    static const std::u32string s = U"[]0123456789０１２３４５６７８９%％.,:/億萬千百元年月日號倍成點";
    return s.find(c) != std::u32string::npos;
}

bool is_plan_prefix(const std::u32string& g) {
    return g.rfind(U"# 計畫", 0) == 0 || g.rfind(U"#計畫", 0) == 0;
}

}  // namespace

// ---- tables --------------------------------------------------------------------------------------

TokenTables::TokenTables(std::vector<std::string> texts, int vocab_, const std::vector<int>& stop_ids, std::vector<int> dividers)
    : vocab(vocab_), text(std::move(texts)), divider_ids(std::move(dividers)) {
    text.resize(vocab);
    repeat_exempt.assign(vocab, 0);
    const std::unordered_set<int> stops(stop_ids.begin(), stop_ids.end());
    for (int i = 0; i < vocab; ++i) {
        if (stops.count(i)) { repeat_exempt[i] = 1; continue; }
        const std::u32string u = utf8_to_u32(text[i]);
        size_t b = 0; while (b < u.size() && u[b] == U' ') ++b;
        if (b < u.size()) {
            bool all = true;
            for (size_t k = b; k < u.size() && all; ++k) all = num_anchor_char(u[k]);
            repeat_exempt[i] = all ? 1 : 0;
        }
        bool script = false, kana = false;
        for (char32_t c : u) {
            if (c < 0x0400) continue;
            if (in_ranges(c, kScripts, sizeof kScripts / sizeof *kScripts)) script = true;
            if (in_ranges(c, kKana, sizeof kKana / sizeof *kKana)) kana = true;
        }
        if (script) script_ids.push_back(i);
        if (kana) kana_ids.push_back(i);
        // leading run of '-', '*', '_' (the markdown divider alphabet)
        static const char32_t runc[3] = {U'-', U'*', U'_'};
        for (int ci = 0; ci < 3; ++ci) {
            if (u.empty() || u[0] != runc[ci]) continue;
            size_t k = 0; while (k < u.size() && u[k] == runc[ci]) ++k;
            for (size_t m = 1; m <= std::min<size_t>(k, 3); ++m) lead_ge[ci][m].push_back(i);   // ids already ascending
        }
    }
}

// ---- controller ----------------------------------------------------------------------------------

DecodeCtl::DecodeCtl(std::shared_ptr<const TokenTables> t, int features, int min_prose_chars, std::vector<int> stops, int t_start, int t_end)
    : t_(std::move(t)), exempt_on_((features & V21_EXEMPT) != 0), script_((features & V21_SCRIPT_BAN) != 0),
      kana_((features & V21_KANA_BAN) != 0), divider_((features & V21_DIVIDER_BAN) != 0), minp_(min_prose_chars),
      t_start_(t_start), t_end_(t_end), stops_(std::move(stops)) {}

void DecodeCtl::line_guard_ids(const std::u32string& tail, std::vector<int>& out) const {
    const size_t nl = tail.rfind(U'\n');
    const std::u32string last = nl == std::u32string::npos ? tail : tail.substr(nl + 1);
    static const char32_t runc[3] = {U'-', U'*', U'_'};
    for (int ci = 0; ci < 3; ++ci) {
        size_t r;
        if (last.empty()) r = 0;
        else {
            bool pure = true;
            for (char32_t c : last) if (c != runc[ci]) { pure = false; break; }
            if (!pure) continue;
            r = last.size();
        }
        if (r >= 3) continue;
        const auto& v = t_->lead_ge[ci][3 - r];
        out.insert(out.end(), v.begin(), v.end());
    }
}

bool DecodeCtl::loop() const {
    const std::u32string& g = gen_;
    if (g.size() <= 200) return false;
    const std::u32string needle = g.substr(g.size() - 64);
    int n = 0;
    for (size_t pos = g.find(needle); pos != std::u32string::npos; pos = g.find(needle, pos + needle.size())) ++n;   // non-overlapping, as str.count
    return n >= 3;
}

int DecodeCtl::stall() {
    // re.sub(r"\s+", "", gen[-420:])[-320:]
    const size_t from = gen_.size() > 420 ? gen_.size() - 420 : 0;
    std::u32string g;
    for (size_t i = from; i < gen_.size(); ++i) if (!py_isspace(gen_[i])) g.push_back(gen_[i]);
    if (g.size() > 320) g = g.substr(g.size() - 320);
    if (g.size() >= 200) {
        std::unordered_set<std::u32string> set;
        const size_t n4 = g.size() - 3;
        for (size_t i = 0; i < n4; ++i) set.insert(g.substr(i, 4));
        const float r = (float)(1.0 - (double)set.size() / (double)n4);
        ++st_.rep_stall_checks; st_.rep_stall_max = std::max(st_.rep_stall_max, r);
        if (r >= 0.25) return 4;
    }
    // re.findall(r"\[\d+(?::\d+)+\]", gen[-400:])
    const size_t f2 = gen_.size() > 400 ? gen_.size() - 400 : 0;
    const std::u32string h = gen_.substr(f2);
    std::map<std::u32string, int> count;
    for (size_t i = 0; i < h.size(); ++i) {
        if (h[i] != U'[') continue;
        size_t j = i + 1, groups = 0;
        while (true) {
            const size_t s = j;
            while (j < h.size() && py_isdigit(h[j])) ++j;
            if (j == s) { groups = 0; break; }
            ++groups;
            if (j < h.size() && h[j] == U':') { ++j; continue; }
            break;
        }
        // groups >= 2 digit groups and a closing bracket (the last ':' consumed only when digits follow)
        if (groups >= 2 && j < h.size() && h[j] == U']') ++count[h.substr(i, j + 1 - i)];
    }
    int m = 0;
    for (const auto& kv : count) m = std::max(m, kv.second);
    if (!count.empty()) { st_.anchor_stall_max = std::max(st_.anchor_stall_max, m); if (m >= 5) return 5; }
    return 0;
}

bool DecodeCtl::eos_masked(int pos, int nout, int max_new, int ctx) {
    if (!minp_ || body_ >= minp_) return false;
    if (covered_) { st_.released = 6; return false; }
    if (pos >= ctx - 64) { st_.released = 1; return false; }
    if (nout >= max_new - 32) { st_.released = 2; return false; }
    if (nout % 16 == 0 && loop()) { st_.released = 3; return false; }
    if (nout % 16 == 0 && body_ >= 750) {
        const int r = stall();
        if (r) { st_.released = r; return false; }
    }
    return true;
}

void DecodeCtl::mask(float* L, size_t vocab, int pos, int nout, int max_new, int ctx) {
    const float NEG = -std::numeric_limits<float>::infinity();
    auto ban = [&](const std::vector<int>& v) { for (int id : v) if (id >= 0 && (size_t)id < vocab) L[id] = NEG; };
    if (script_) ban(t_->script_ids);
    if (kana_) ban(t_->kana_ids);
    if (divider_) {
        ban(t_->divider_ids);
        std::vector<int> g;
        line_guard_ids(tail_, g);
        if (!g.empty()) { ban(g); ++st_.line_guard_hits; }
    }
    if (eos_masked(pos, nout, max_new, ctx)) { ban(stops_); ++st_.eos_masked_steps; }
    st_.body_chars = body_;
}

void DecodeCtl::push(int tok) {
    if (tok < 0 || (size_t)tok >= t_->text.size()) return;
    const std::u32string s = utf8_to_u32(t_->text[tok]);
    tail_ += s;
    if (tail_.size() > 24) tail_ = tail_.substr(tail_.size() - 24);
    gen_ += s;
    for (char32_t ch : s) {
        if (in_plan_ < 0) {   // undecided until 3 non-space characters of the generation are known
            size_t b = 0; while (b < gen_.size() && py_isspace(gen_[b])) ++b;
            const std::u32string g = gen_.substr(b);
            if (g.size() < 3) continue;
            in_plan_ = is_plan_prefix(g) ? 1 : 0;
        }
        if (in_plan_ == 1) {
            if (ch == U'\n') { in_plan_ = 0; line_buf_.clear(); }
            continue;
        }
        if (ch == U'\n') {
            line_buf_.clear();
        } else if (line_buf_.size() < 4) {
            line_buf_.push_back(ch);
            if (line_buf_ == U"## ") { sec_max_ts_ = -1; covered_ = false; }
        }
        if (ch == U'[') { in_anchor_ = true; anchor_buf_.clear(); }
        if (in_anchor_) {
            if (ch == U']') {
                in_anchor_ = false;
                if (t_end_ > t_start_ && !anchor_buf_.empty()) {
                    // Parse [d:dd] or [d:dd:dd] (1..3 leading digits, then 1..2 groups of 2 digits)
                    int groups = 0, digits = 0, sec = 0, part = 0;
                    bool ok = true;
                    for (char32_t a : anchor_buf_) {
                        if (a >= U'0' && a <= U'9') { part = part * 10 + (int)(a - U'0'); ++digits; }
                        else if (a == U':') {
                            if (digits == 0 || (groups == 0 && digits > 3) || (groups > 0 && digits != 2)) { ok = false; break; }
                            sec = sec * 60 + part; part = 0; ++groups; digits = 0;
                        } else { ok = false; break; }
                    }
                    if (ok && (groups == 1 || groups == 2) && digits == 2) {
                        sec = sec * 60 + part;
                        if (sec > sec_max_ts_) sec_max_ts_ = sec;
                        const int64_t span = (int64_t)t_end_ - (int64_t)t_start_;
                        if (((int64_t)sec_max_ts_ - (int64_t)t_start_) * 100 >= span * 88 || sec_max_ts_ + 30 >= t_end_) {
                            covered_ = true;
                        }
                    }
                }
                anchor_buf_.clear();
            } else if (ch != U'[') {
                if (anchor_buf_.size() < 12) anchor_buf_.push_back(ch);
            }
            continue;
        }
        if (!py_isspace(ch)) ++body_;
    }
    st_.body_chars = body_;
}

}  // namespace mfa
