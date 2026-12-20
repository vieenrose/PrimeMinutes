#!/usr/bin/env python3
"""Reference cases for decode_ctl.cc (SamplerProfile v2.1 controls). The logic below is `lt_server_v2_1.py` verbatim
(`Ctl`, `_exempt`, `line_guard_ids`, the script / Kana ranges, the lead-run tables) over a small synthetic vocabulary;
it writes cases.txt, which test_decode_ctl.cc replays step by step.

usage: decode_ctl_ref.py OUT_cases.txt
"""
import random, re, sys

STOP = [1, 106]
random.seed(20261219)
base = ["<pad>", "<eos>", "<bos>"] + [f"<unused{i}>" for i in range(3, 106)] + ["<turn|>"]
words = ["的", "會", "議", "決定", "預算", "委員", "報告", "數據", "公司", "計畫", "：", "，", "。", "、", "；", "年", "月", "日", "元", "億", "％", "%", "點",
         "1", "2", "3", "12", "30", "０", "９", "[", "]", ":", "[0", ":0", "0]", " ", "  ", " [", "] ", "# ", "#", "##", " ##", "# 計畫", "#計畫",
         "\n", "\n\n", " \n", "-", "--", "---", "----", "- ", " -", "—", "*", "**", "***", " *", "_", "__", "___", "_ ", ".", ",", "/", "a", "ab", " the",
         "한", "국", "Привет", "مرحبا", "ไทย", "हिंदी", "か", "ア", "カナ", "字", "x-", "-x", "*-", "-_", "_*", "\ufffd", "<eos>", "[1:23]", "[0:05]",
         "\t", "\u3000", "１２", "5", "9", ". ", " 1", " 2"]
base += words
V = len(base) + 40            # logits length beyond the table: empty texts
TXT = base + [""] * (V - len(base))
stop_texts = {1: "<eos>", 106: "<turn|>"}
TXT[1] = "<eos>"; TXT[106] = "<turn|>"

NUM_ANCHOR_CHARS = set("[]0123456789０１２３４５６７８９%％.,:/億萬千百元年月日號倍成點")


def _exempt(i):
    if i in STOP: return True
    q = TXT[i].lstrip(" ")
    if not q: return False
    return all(c in NUM_ANCHOR_CHARS for c in q)


SCRIPT_RANGES = [(0xAC00, 0xD7AF), (0x1100, 0x11FF), (0x3130, 0x318F), (0xA960, 0xA97F), (0xD7B0, 0xD7FF), (0xFFA0, 0xFFDC), (0x0400, 0x052F), (0x0600, 0x06FF), (0x0E00, 0x0E7F), (0x0900, 0x097F)]
KANA_RANGES = [(0x3040, 0x30FA), (0x30FC, 0x30FF), (0x31F0, 0x31FF), (0xFF66, 0xFF9F)]
_inr = lambda s, rg: any(lo <= ord(c) <= hi for c in s for lo, hi in rg)
SCRIPT_IX = [i for i in range(V) if _inr(TXT[i], SCRIPT_RANGES)]
KANA_IX = [i for i in range(V) if _inr(TXT[i], KANA_RANGES)]
DIV_IX = [i for i in range(V) if TXT[i] in ("---", "----", "***", "___")]
RUNC = "-*_"; LEAD = {c: {1: [], 2: [], 3: []} for c in RUNC}
for i in range(V):
    s = TXT[i]
    for c in RUNC:
        if s.startswith(c):
            k = len(s) - len(s.lstrip(c)); LEAD[c][min(k, 3)].append(i)
LEAD_GE = {c: {m: sorted(sum((LEAD[c][k] for k in range(m, 4)), [])) for m in (1, 2, 3)} for c in RUNC}


def line_guard_ids(tail):
    last = tail.split("\n")[-1] if tail else ""
    out = []
    for c in RUNC:
        if last == "": r = 0
        elif set(last) == {c}: r = len(last)
        else: continue
        if r >= 3: continue
        out.append(LEAD_GE[c][3 - r])
    return sorted(sum(out, []))


class Ctl:
    def __init__(self, minp, mt, ctx):
        self.minp = minp; self.mt = mt; self.ctx = ctx
        self.tail = ""; self.gen = ""; self.body = 0; self.in_plan = None; self.in_anchor = False
        self.released = None
        self.rep_stall_checks = 0; self.rep_stall_max = 0.0; self.anchor_stall_max = 0

    def push(self, t):
        s = TXT[t]
        self.tail = (self.tail + s)[-24:]; self.gen += s
        for ch in s:
            if self.in_plan is None:
                g = self.gen.lstrip()
                if len(g) < 3: continue
                self.in_plan = g.startswith("# 計畫") or g.startswith("#計畫")
            if self.in_plan:
                if ch == "\n": self.in_plan = False
                continue
            if ch == "[": self.in_anchor = True
            if self.in_anchor:
                if ch == "]": self.in_anchor = False
                continue
            if not ch.isspace(): self.body += 1

    def loop(self):
        g = self.gen
        return len(g) > 200 and g.count(g[-64:]) >= 3

    def stall(self):
        g = re.sub(r"\s+", "", self.gen[-420:])[-320:]
        if len(g) >= 200:
            g4 = [g[i:i + 4] for i in range(len(g) - 3)]
            r = 1 - len(set(g4)) / len(g4); self.rep_stall_checks += 1; self.rep_stall_max = max(self.rep_stall_max, r)
            if r >= 0.25: return "rep_stall"
        an = re.findall(r"\[\d+(?::\d+)+\]", self.gen[-400:])
        if an:
            m = max(an.count(x) for x in set(an)); self.anchor_stall_max = max(self.anchor_stall_max, m)
            if m >= 5: return "anchor_stall"
        return None

    def eos_masked(self, pos, nout):
        if not self.minp or self.body >= self.minp: return False
        if pos >= self.ctx - 64: self.released = "ctx"; return False
        if nout >= self.mt - 32: self.released = "max_tokens"; return False
        if nout % 16 == 0 and self.loop(): self.released = "loop"; return False
        if nout % 16 == 0 and self.body >= 750:
            r = self.stall()
            if r: self.released = r; return False
        return True


def stream(kind, n):
    ids = {t: i for i, t in enumerate(TXT) if t}
    pick = lambda ws: [ids[w] for w in ws]
    out = []
    if kind == "plan":     # plan line then sections with anchors, dividers
        out += pick(["# 計畫", "：", "預算", "（", ] if "（" in ids else ["# 計畫", "：", "預算"])
        out += pick(["\n\n", "##", " ", "報告", "\n", "---", "\n", "--", "-", "-", "\n", "- ", "委員", "[1:23]", "。", "\n", "***", "_", "__", "_", "\n"])
        r = random.Random(1)
        while len(out) < n: out.append(r.choice(pick(["的", "會", "議", "決定", "預算", "[0:05]", "。", "\n", " ", "-", "--", "*", "**", "1", "2", "％", "年"])))
    elif kind == "random":
        r = random.Random(2)
        pool = [i for i in range(len(base)) if i not in STOP and i > 105]
        out = [r.choice(pool) for _ in range(n)]
    elif kind == "loopcjk":
        r = random.Random(3); phrase = pick(["委員", "報告", "預算", "決定", "公司", "。"])
        out = [r.choice(pick(["的", "會", "議", "字"])) for _ in range(400)]
        while len(out) < n: out += phrase
    elif kind == "anchor":
        r = random.Random(4)
        out = [r.choice(pick(["的", "會", "議", "字", "委員", "報告", "預算", "決定", "公司", "數據"])) for _ in range(900)]
        while len(out) < n:
            out += pick(["委員", "[1:23]", "。"]) + [r.choice(pick(["的", "會", "議", "字", "委員", "數據", "公司"]))]
    elif kind == "long":   # long non-repeating text: the body passes minp (no mask after)
        r = random.Random(5); cjk = [i for i, t in enumerate(TXT) if t and t in ("的", "會", "議", "決定", "預算", "委員", "報告", "數據", "公司", "字", "年", "月", "日", "元", "億")]
        out = [r.choice(cjk) for _ in range(n)]
    return out[:n]


def case(f, name, kind, n, minp, mt, ctx, feats, startpos):
    f.write(f"C {name} {feats} {minp} {mt} {ctx} {startpos} {n}\n")
    c = Ctl(minp, mt, ctx)
    for g, t in enumerate(stream(kind, n)):
        pos = startpos + g          # the reference's pos: len(prompt) + nout
        masked = c.eos_masked(pos, g)
        lg = line_guard_ids(c.tail) if feats & 8 else []
        f.write(f"S {t} {pos} {g} {1 if masked else 0} {len(lg)} {sum(lg) % 1000003} {c.body}\n")
        c.push(t)
    f.write(f"E {c.body} {c.rep_stall_checks} {c.rep_stall_max:.6f} {c.anchor_stall_max}\n")


with open(sys.argv[1], "w", encoding="utf-8") as f:
    f.write(f"V {V}\n")
    for t in TXT: f.write("T " + t.encode("utf-8").hex() + "\n")
    f.write("P " + " ".join(map(str, STOP)) + "\n")
    f.write("D " + " ".join(map(str, DIV_IX)) + "\n")
    f.write("X " + " ".join(str(int(_exempt(i))) for i in range(V)) + "\n")
    f.write("R " + " ".join(map(str, SCRIPT_IX)) + "\n")
    f.write("K " + " ".join(map(str, KANA_IX)) + "\n")
    case(f, "plan", "plan", 400, 200, 3000, 32768, 15, 5000)
    case(f, "random", "random", 800, 300, 3000, 32768, 15, 2000)
    case(f, "loopcjk", "loopcjk", 1200, 4000, 3000, 32768, 15, 9000)
    case(f, "anchor", "anchor", 1200, 4000, 3000, 32768, 15, 9000)
    case(f, "long", "long", 1500, 1000, 3000, 32768, 15, 9000)
    case(f, "ctxrel", "long", 200, 4000, 3000, 32768, 15, 32768 - 64 - 5)
    case(f, "maxtok", "long", 200, 4000, 100, 32768, 15, 9000)
    case(f, "noctl", "random", 200, 0, 3000, 32768, 0, 100)
