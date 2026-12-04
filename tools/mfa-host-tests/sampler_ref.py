#!/usr/bin/env python3
"""Python reference of the engine sampler's logit processing (app/src/main/cpp/mfa/sampler.cc), in
llama.cpp's semantics (penalties sampler, DRY as in llama.cpp's llama_sampler_dry with single-token
sequence breakers), checked against the C++ dump of test_mfa. The upstream evaluation server
(meeting-summarizer eval/lt_server.py) was not available to port from: re-check this file against
it once it is (docs: PRIME6_CPP_PORT.md)."""
import json, math, sys

def process(c):
    L = [(-math.inf if x == "-inf" else float(x)) for x in c["logits"]]
    V = len(L)
    for i, b in c["bias"]:
        if 0 <= i < V: L[i] += b
    if c["ban"]:
        for i in c["ban_ids"]:
            if 0 <= i < V: L[i] = -math.inf
    h = c["history"]; n = len(h)
    if c["repeat_penalty"] != 1 and c["repeat_last_n"] > 0:
        for t in set(h[max(0, n - c["repeat_last_n"]):]):
            if 0 <= t < V and L[t] != -math.inf:
                L[t] = L[t] / c["repeat_penalty"] if L[t] > 0 else L[t] * c["repeat_penalty"]
    if c["dry_multiplier"] > 0 and c["dry_last_n"] > 0 and n >= 2:
        lo = max(0, n - c["dry_last_n"]); br = set(c["breakers"])
        if h[-1] not in br:
            maxlen = 0
            while maxlen < n - lo and h[n - 1 - maxlen] not in br: maxlen += 1
            best = {}
            for i in range(n - 2, lo - 1, -1):
                k = 0
                while k < maxlen and i - k >= lo and h[i - k] == h[n - 1 - k]: k += 1
                if k == 0: continue
                nxt = h[i + 1]
                best[nxt] = max(best.get(nxt, 0), k)
            for tok, ln in best.items():
                if ln >= c["dry_allowed_length"] and 0 <= tok < V:
                    L[tok] -= c["dry_multiplier"] * c["dry_base"] ** min(ln - c["dry_allowed_length"], 40)
    return L

def main(path):
    bad = 0
    for c in json.load(open(path)):
        want = process(c)
        got = [(-math.inf if x == "-inf" else float(x)) for x in c["processed"]]
        for i, (a, b) in enumerate(zip(want, got)):
            if (math.isinf(a) or math.isinf(b)) and a != b or not math.isinf(a) and abs(a - b) > 1e-4 * max(1, abs(a)):
                print(f"FAIL {c['name']}[{i}]: python {a} C++ {b}"); bad += 1
        changed = sum(1 for a, b in zip(c["logits"], c["processed"]) if a != b)
        print(f"sampler {c['name']:12s} {changed} logits changed, parity {'ok' if not bad else 'FAIL'}")
    print("sampler parity PASS" if not bad else f"sampler parity FAILED ({bad})")
    return 1 if bad else 0

if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
