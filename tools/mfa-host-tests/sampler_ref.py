#!/usr/bin/env python3
"""Python reference of the engine sampler (app/src/main/cpp/mfa/sampler.cc), ported from the maintainer's
evaluation server meeting-summarizer eval/lt_server.py @ c55b41b4 (`step` softcap, `chain`, `dry`), without
torch; checked against the C++ dump of test_mfa: processed logits exactly, and for the v6 chain every C++
draw must be in the top-k / top-p / min-p candidate set (the RNGs differ: torch vs mt19937)."""
import json, math, sys

def process(c):
    L = [(-math.inf if x == "-inf" else float(x)) for x in c["logits"]]
    V = len(L)
    if c.get("softcap"):   # lt_server.step
        L = [c["softcap"] * math.tanh(x / c["softcap"]) for x in L]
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
    if c["dry_multiplier"] > 0 and c["dry_last_n"] > 0:   # lt_server.dry, verbatim logic
        br = set(c["breakers"]); w = h[-c["dry_last_n"]:]; n_ = len(w); out = {}
        if n_ >= 2:
            lim = n_
            for i in range(n_):
                if w[n_ - 1 - i] in br: lim = i; break
            if lim >= c["dry_allowed_length"]:
                last = w[n_ - 1]
                for j in range(n_ - 1):
                    if w[j] != last: continue
                    k = 1
                    while k < lim and j - k >= 0 and w[j - k] == w[n_ - 1 - k]: k += 1
                    if k >= c["dry_allowed_length"] and k > out.get(w[j + 1], 0): out[w[j + 1]] = k
        for tok, ln in out.items():
            if 0 <= tok < V: L[tok] -= c["dry_multiplier"] * c["dry_base"] ** min(ln - c["dry_allowed_length"], 60)
    return L

def candidates(L, top_k, top_p, min_p):
    """lt_server.chain after DRY: top-k, top-p at T 1, min-p."""
    order = sorted(range(len(L)), key=lambda i: -L[i])[:top_k or len(L)]
    m = L[order[0]]; p = [math.exp(L[i] - m) for i in order]; s = sum(p); p = [x / s for x in p]
    acc = 0; k = 0
    for x in p:
        acc += x
        if acc < top_p: k += 1
        else: break
    order, p = order[:k + 1], p[:k + 1]
    return {i for i, x in zip(order, p) if x >= min_p * p[0]}


def main(path):
    bad = 0
    for c in json.load(open(path)):
        want = process(c)
        got = [(-math.inf if x == "-inf" else float(x)) for x in c["processed"]]
        for i, (a, b) in enumerate(zip(want, got)):
            if (math.isinf(a) or math.isinf(b)) and a != b or not math.isinf(a) and abs(a - b) > 1e-4 * max(1, abs(a)):
                print(f"FAIL {c['name']}[{i}]: python {a} C++ {b}"); bad += 1
        if c.get("chain"):
            cand = candidates(got, c["top_k"], c["top_p"], c["min_p"])
            outside = [d for d in c["draws"] if d not in cand]
            if outside: print(f"FAIL {c['name']}: draws outside the candidate set {sorted(set(outside))}"); bad += 1
            print(f"sampler {c['name']:12s} {len(set(c['draws']))} distinct draws in a candidate set of {len(cand)}")
        changed = sum(1 for a, b in zip(c["logits"], c["processed"]) if a != b)
        print(f"sampler {c['name']:12s} {changed} logits changed, parity {'ok' if not bad else 'FAIL'}")
    print("sampler parity PASS" if not bad else f"sampler parity FAILED ({bad})")
    return 1 if bad else 0

if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
