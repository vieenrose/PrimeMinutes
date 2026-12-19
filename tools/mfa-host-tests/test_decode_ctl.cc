// Replays tools/mfa-host-tests/decode_ctl_ref.py's cases (lt_server_v2_1.py's Ctl over a synthetic vocabulary)
// against app/src/main/cpp/mfa/decode_ctl.cc. usage: test_decode_ctl cases.txt
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <limits>
#include <sstream>
#include <string>
#include <vector>

#include "decode_ctl.h"

static int fails = 0;
#define CHECK(c, ...) do { if (!(c)) { if (++fails < 40) { fprintf(stderr, "FAIL %d: ", __LINE__); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } } } while (0)

static std::string unhex(const std::string& h) {
    std::string o;
    for (size_t i = 0; i + 1 < h.size(); i += 2) o.push_back((char)strtol(h.substr(i, 2).c_str(), nullptr, 16));
    return o;
}
static std::vector<int> ints(std::istringstream& is) { std::vector<int> v; int x; while (is >> x) v.push_back(x); return v; }

int main(int argc, char** argv) {
    std::ifstream f(argv[1]);
    std::string line;
    int V = 0;
    std::vector<std::string> texts; std::vector<int> stops, dividers, exempt, script, kana;
    std::shared_ptr<const mfa::TokenTables> tables;
    long steps = 0; int cases = 0;
    mfa::DecodeCtl* ctl = nullptr; int feats = 0, minp = 0, mt = 0, ctx = 0, startpos = 0;
    const float NEG = -std::numeric_limits<float>::infinity();
    while (std::getline(f, line)) {
        std::istringstream is(line.substr(2));
        const char tag = line[0];
        if (tag == 'V') is >> V;
        else if (tag == 'T') texts.push_back(unhex(line.substr(2)));
        else if (tag == 'P') stops = ints(is);
        else if (tag == 'D') dividers = ints(is);
        else if (tag == 'X') exempt = ints(is);
        else if (tag == 'R') script = ints(is);
        else if (tag == 'K') kana = ints(is);
        else if (tag == 'C') {
            if (!tables) {
                auto t = std::make_shared<mfa::TokenTables>(texts, V, stops, dividers);
                for (int i = 0; i < V; ++i) CHECK(t->repeat_exempt[i] == exempt[i], "exempt[%d] %d vs %d", i, t->repeat_exempt[i], exempt[i]);
                CHECK(t->script_ids == script, "script ids %zu vs %zu", t->script_ids.size(), script.size());
                CHECK(t->kana_ids == kana, "kana ids %zu vs %zu", t->kana_ids.size(), kana.size());
                tables = t;
            }
            std::string name; int n;
            is >> name >> feats >> minp >> mt >> ctx >> startpos >> n;
            delete ctl;
            ctl = new mfa::DecodeCtl(tables, feats, minp, stops);
            ++cases;
        } else if (tag == 'S') {
            int tok, pos, nout, masked, lgn; long lgsum; int body;
            is >> tok >> pos >> nout >> masked >> lgn >> lgsum >> body;
            std::vector<float> L(V, 0.f);
            ctl->mask(L.data(), V, pos, nout, mt, ctx);
            for (int s : stops) CHECK((L[s] == NEG) == (masked == 1), "case step %d: stop %d masked=%d want %d", nout, s, L[s] == NEG, masked);
            if (feats & mfa::V21_DIVIDER_BAN) {
                const std::u32string& g = ctl->generated();
                const std::u32string tail = g.size() > 24 ? g.substr(g.size() - 24) : g;
                std::vector<int> ids; ctl->line_guard_ids(tail, ids);
                long sum = 0; for (int i : ids) sum += i;
                CHECK((int)ids.size() == lgn && sum % 1000003 == lgsum, "step %d: line guard %zu/%ld vs %d/%ld", nout, ids.size(), sum % 1000003, lgn, lgsum);
                for (int i : ids) CHECK(L[i] == NEG, "line guard id %d not masked", i);
                for (int i : dividers) CHECK(L[i] == NEG, "divider %d not masked", i);
            }
            if (feats & mfa::V21_SCRIPT_BAN) for (int i : script) CHECK(L[i] == NEG, "script %d not masked", i);
            if (feats & mfa::V21_KANA_BAN) for (int i : kana) CHECK(L[i] == NEG, "kana %d not masked", i);
            CHECK(ctl->body_chars() == body, "step %d: body %d vs %d", nout, ctl->body_chars(), body);
            ctl->push(tok);
            ++steps;
        } else if (tag == 'E') {
            int body, checks, an; float mx;
            is >> body >> checks >> mx >> an;
            CHECK(ctl->body_chars() == body, "final body %d vs %d", ctl->body_chars(), body);
            CHECK(ctl->stats().rep_stall_checks == checks, "rep_stall_checks %d vs %d", ctl->stats().rep_stall_checks, checks);
            CHECK(std::fabs(ctl->stats().rep_stall_max - mx) < 1e-4, "rep_stall_max %f vs %f", ctl->stats().rep_stall_max, mx);
            CHECK(ctl->stats().anchor_stall_max == an, "anchor_stall_max %d vs %d", ctl->stats().anchor_stall_max, an);
        }
    }
    delete ctl;
    printf("decode_ctl  %d cases, %ld steps, %d failures\n", cases, steps, fails);
    return fails ? 1 : 0;
}
