#!/usr/bin/env python3
"""[lt_server_v2_1.py = SamplerProfile v2.1 (item 164): repeat_penalty exemption reduced to numeric/anchor tokens ONLY and NEVER applied to DRY; DRY stock (allowed 2, mult 0.8) at T=0;
early anti-loop <eos> release (rep_stall / anchor_stall).  Derived from lt_server_v2.py -- clean fork of /home/luigi/meeting-summarizer/eval/lt_server.py (sha256 771cf291606e3247, same request handling,
sampling chain, grammar and engine calls) + SamplerProfile v2 (Carbon RC1 consultation §1(a)(c), item 164).  Without --sampler-v2 (or with
a request field "sampler_v2": false) the behaviour is the stock one.]
OpenAI-compatible server on the real LiteRT graph (stock split-cache export) through mfa::Engine's C API. One request at a time.

SamplerProfile v2 (all precomputed once at startup, O(1) per step):
  penalty_exempt_mask  256k booleans: tokens made only of digits (ASCII/fullwidth) + numeric separators/units (% ％ . , : / 億 萬 千 百 元 年 月 日 號 倍 成 點),
                       structural anchors / CJK punctuation (# [ ] ( ) （ ） ： 、 ； 。 ， newline, <eos>) and the recurring titles / polarity words
                       (委員 部長 主委 主席 局長 署長 老師 總 不 未 無 非 勿 建議 決定 待辦 計畫) -> exempt from repeat_penalty and never a DRY target.
  DRY at T=0           dry_allowed_length 3, dry_multiplier 0.5 (when the request has dry_multiplier > 0), sequence breakers += newline and '##' pieces.
  script_ban_mask      -inf on Hangul (AC00-D7A3 1100-11FF 3130-318F A960-A97F D7B0-D7FF), Cyrillic, Arabic, Thai, Devanagari; Kana (3040-30FF) too
                       only when the prompt holds < 3 Kana characters.
  RD_RESTART_BAN       the divider token ids (--divider-ids csv) are -inf during the whole generation, PLUS an O(1) line-start guard on the last
                       generated characters: if the current line is a run of 1-2 of '-', '*' or '_' (or empty) the tokens that would complete a run of 3
                       (a markdown divider) are masked for this step; a bullet '\\n- ' (dash then space / CJK) is never blocked.
  dynamic <eos> mask   request field min_prose_chars (alias min_target_chars): <eos>/<turn|> masked while the generated BODY chars (first '# 計畫：' plan line,
                       [m:ss] anchors and whitespace excluded) < min_prose_chars, released at pos >= CTX-64, len(out) >= max_tokens-32 or when the last 64
                       chars already occurred twice before (loop).
  /v2/info (GET) mask sizes; /v2/debug_mask (POST {"tail": str}) = the ids/texts the line-start guard would mask for that tail (no model step).

usage: MFA_PREFILL=128 python lt_server_v2.py --work WORK_DIR --graph G.tflite --lib libmfa.so --tok TOKENIZER_DIR --port 8846 --threads 1 --sampler-v2 --divider-ids divider_ids.csv
"""
import argparse, ctypes, hashlib, json, os, re, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import numpy as np, torch
import xgrammar as xg
from transformers import AutoTokenizer

ap = argparse.ArgumentParser()
ap.add_argument("--work", required=True); ap.add_argument("--lib", required=True); ap.add_argument("--tok", required=True)
ap.add_argument("--port", type=int, default=8801); ap.add_argument("--threads", type=int, default=8)
ap.add_argument("--cache", default="", help="XNNPACK weight cache file")
ap.add_argument("--graph", default="", help="main graph (default WORK/model_quantized.tflite)")
ap.add_argument("--softcap", type=float, default=30.0, help="final logit softcap (0 = off)")
ap.add_argument("--sampler-v2", action="store_true", help="enable SamplerProfile v2 by default (per-request override: sampler_v2 true/false)")
ap.add_argument("--divider-ids", default="", help="csv of divider token ids banned during the whole generation (v2)")
ap.add_argument("--no-load-engine", action="store_true", help="tests only: do not open the graph (mask building + /v2/debug_mask only)")
a = ap.parse_args()
torch.set_num_threads(1)
tok = AutoTokenizer.from_pretrained(a.tok)
STOP = sorted({tok.eos_token_id, tok.convert_tokens_to_ids("<turn|>")})

if not a.no_load_engine:
    L = ctypes.CDLL(a.lib)
    L.mfa_open.restype = ctypes.c_void_p
    L.mfa_open.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int, ctypes.c_int, ctypes.c_char_p]
    for f in ("mfa_vocab", "mfa_context"): getattr(L, f).argtypes = [ctypes.c_void_p]
    L.mfa_prefill.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_int), ctypes.c_int]
    L.mfa_step.restype = ctypes.POINTER(ctypes.c_float); L.mfa_step.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
    E = L.mfa_open(a.work.encode(), (a.graph or os.path.join(a.work, "model_quantized.tflite")).encode(), 0, a.threads, a.cache.encode())
    assert E, "engine failed to open"
    V = L.mfa_vocab(E); CTX = L.mfa_context(E)
else:
    V = 262144; CTX = 32768



# ---- Gate A logit recorder (item 164): raw (pre-softcap) logits, top-K per step, one file per request. REC_ROOT/current = part name.
import struct as _st
REC_ROOT = os.environ.get("REC_ROOT"); REC_K = int(os.environ.get("REC_K", "4096")); _REC = {"f": None, "seq": 0, "dir": None}
def rec_begin(ids, b):
    if not REC_ROOT: return
    part = open(f"{REC_ROOT}/current").read().strip(); d = f"{REC_ROOT}/{part}"; os.makedirs(d, exist_ok=True)
    if _REC["dir"] != d: _REC["dir"] = d; _REC["seq"] = 0
    _REC["f"] = open(f"{d}/req_{_REC['seq']:03d}.bin", "wb")
    _REC["f"].write(b"RPL1" + _st.pack("<iii", len(ids), V, REC_K) + _st.pack(f"<{len(ids)}i", *ids))
    _REC["b"] = {k: v for k, v in b.items() if k not in ("messages", "prompt")}; _REC["ids"] = len(ids)
def rec_step(t, pos, x):
    f = _REC["f"]
    if not f: return
    v, ix = torch.topk(x, REC_K)
    f.write(_st.pack("<ii", t, pos)); f.write(ix.numpy().astype("<i4").tobytes()); f.write(v.numpy().astype("<f4").tobytes())
def rec_end(out, fin, text):
    f = _REC["f"]
    if not f: return
    f.close(); _REC["f"] = None
    json.dump({"n_prompt": _REC["ids"], "params": _REC["b"], "out": out, "finish": fin, "text": text}, open(f"{_REC['dir']}/req_{_REC['seq']:03d}.json", "w"), ensure_ascii=False)
    _REC["seq"] += 1

def step(t, pos):
    p = L.mfa_step(E, t, pos)
    if not p: raise RuntimeError("mfa_step failed")
    x = torch.from_numpy(np.ctypeslib.as_array(p, (V,)).copy())
    rec_step(t, pos, x)
    return a.softcap * torch.tanh(x / a.softcap) if a.softcap else x


NTOK = len(tok)
pieces = tok.convert_ids_to_tokens(list(range(NTOK)))
BRK = [any(c in (p or "") for c in '\n:"*') for p in pieces] + [False] * max(0, V - len(pieces))
TI = xg.TokenizerInfo.from_huggingface(tok, vocab_size=V, stop_token_ids=STOP); COMP = xg.GrammarCompiler(TI, max_threads=4); GC = {}
LOCK = threading.Lock()

# ------------------------------------------------------------------ SamplerProfile v2 tables (built once)
t_b = time.time()
TXT = tok.batch_decode([[i] for i in range(NTOK)], skip_special_tokens=False)         # text of each token ('▁' already a space)
TXT = [t if t is not None else "" for t in TXT] + [""] * max(0, V - NTOK)
NUM_CHARS = set("0123456789０１２３４５６７８９%％.,:/億萬千百元年月日號倍成點")
STRUCT_CHARS = set("#[]()（）：、；。，\n")
WORDS = {"委員", "部長", "主委", "主席", "局長", "署長", "老師", "總", "不", "未", "無", "非", "勿", "建議", "決定", "待辦", "計畫"}
ALL_EXEMPT_CHARS = NUM_CHARS | STRUCT_CHARS


# v2.1: ONLY numeric / [m:ss]-anchor tokens (+ <eos>) are exempt from repeat_penalty; prose words (WORDS) and prose punctuation are NOT exempt; DRY is never exempted.
NUM_ANCHOR_CHARS = set("[]0123456789０１２３４５６７８９%％.,:/億萬千百元年月日號倍成點")


def _exempt(i):
    if i in STOP: return True
    q = TXT[i].lstrip(" ")
    if not q: return False
    return all(c in NUM_ANCHOR_CHARS for c in q)


EXEMPT_T = torch.tensor([_exempt(i) for i in range(V)], dtype=torch.bool)   # used for repeat_penalty ONLY
SCRIPT_RANGES = [(0xAC00, 0xD7A3), (0x1100, 0x11FF), (0x3130, 0x318F), (0xA960, 0xA97F), (0xD7B0, 0xD7FF),   # Hangul
                 (0x0400, 0x04FF), (0x0600, 0x06FF), (0x0E00, 0x0E7F), (0x0900, 0x097F)]                      # Cyrillic, Arabic, Thai, Devanagari
KANA = (0x3040, 0x30FF)
_inr = lambda s, rg: any(lo <= ord(c) <= hi for c in s for lo, hi in rg)
HAN_RG = SCRIPT_RANGES[:5]
SCRIPT_IX = torch.tensor([i for i in range(NTOK) if _inr(TXT[i], SCRIPT_RANGES) or _inr(pieces[i] or "", SCRIPT_RANGES)], dtype=torch.long)
KANA_IX = torch.tensor([i for i in range(NTOK) if _inr(TXT[i], [KANA]) or _inr(pieces[i] or "", [KANA])], dtype=torch.long)
HANGUL_N = sum(1 for i in range(NTOK) if _inr(TXT[i], HAN_RG) or _inr(pieces[i] or "", HAN_RG))
DIV_IX = torch.tensor([int(x) for x in open(a.divider_ids).read().replace("\n", ",").split(",") if x.strip()], dtype=torch.long) if a.divider_ids else torch.zeros(0, dtype=torch.long)
BRK2 = [b or ("##" in (pieces[i] if i < NTOK else "")) for i, b in enumerate(BRK)]          # + '##' pieces ('\n' pieces are already breakers)
# leading run length of '-', '*', '_' of each token text (the markdown divider alphabet), grouped by run length 1, 2, >=3 per char
RUNC = "-*_"; LEAD = {c: {1: [], 2: [], 3: []} for c in RUNC}
for i in range(NTOK):
    s = TXT[i]
    for c in RUNC:
        if s.startswith(c):
            k = len(s) - len(s.lstrip(c)); LEAD[c][min(k, 3)].append(i)
LEAD_GE = {c: {m: torch.tensor(sorted(sum((LEAD[c][k] for k in range(m, 4)), [])), dtype=torch.long) for m in (1, 2, 3)} for c in RUNC}
print(f"v2 tables: {time.time() - t_b:.0f}s exempt={int(EXEMPT_T.sum())} script_ban={len(SCRIPT_IX)} (hangul={HANGUL_N}) kana={len(KANA_IX)} divider_ids={len(DIV_IX)} "
      f"lead_runs={ {c: [len(LEAD[c][k]) for k in (1, 2, 3)] for c in RUNC} } brk2_added={sum(BRK2) - sum(BRK)}", flush=True)


def line_guard_ids(tail):
    """Token ids (tensor) that would complete a '-'/'*'/'_' run of >= 3 at the start of the current line, given the generated tail text."""
    last = tail.split("\n")[-1] if tail else ""
    out = []
    for c in RUNC:
        if last == "": r = 0
        elif set(last) == {c}: r = len(last)
        else: continue
        if r >= 3: continue
        out.append(LEAD_GE[c][3 - r])
    return torch.cat(out) if out else torch.zeros(0, dtype=torch.long)


# ------------------------------------------------------------------ grammar helpers (unchanged)
ESC = {"n": 10, "t": 9, "r": 13}


def neg_class(body):
    cps = []; i = 0
    while i < len(body):
        if body[i] == "\\":
            c = body[i + 1]
            if c in "xuU": n = {"x": 2, "u": 4, "U": 8}[c]; cps.append(int(body[i + 2:i + 2 + n], 16)); i += 2 + n
            else: cps.append(ESC.get(c, ord(c))); i += 2
        else: cps.append(ord(body[i])); i += 1
    assert "-" not in body.replace("\\-", ""), f"range inside a negated class is not handled: {body}"
    f = lambda v: f"\\x{v:02X}" if v < 256 else (f"\\u{v:04X}" if v < 65536 else f"\\U{v:08X}")
    out = []; lo = 0
    for v in sorted(set(cps)) + [0x110000]:
        if v > lo: out.append(f(lo) if v - 1 == lo else f"{f(lo)}-{f(v - 1)}")
        lo = v + 1
    return "[" + "".join(out) + "]"


def to_xg(g): return re.sub(r"\[\^((?:\\.|[^\]\\])*)\]", lambda k: neg_class(k.group(1)), g)


def compiled(g):
    h = hashlib.sha1(g.encode()).hexdigest()
    if h not in GC:
        if len(GC) > 64: GC.clear()
        GC[h] = COMP.compile_grammar(xg.Grammar.from_ebnf(to_xg(g), root_rule_name="root"))
    return GC[h]


def dry(hist, last_n, allowed, brk, exempt=None):
    w = hist[-last_n:] if last_n > 0 else hist; n_ = len(w); out = {}
    if n_ < 2: return out
    lim = n_
    for i in range(n_):
        if brk[w[n_ - 1 - i]]: lim = i; break
    if lim < allowed: return out
    last = w[n_ - 1]
    for j in range(n_ - 1):
        if w[j] != last: continue
        n = 1
        while n < lim and j - n >= 0 and w[j - n] == w[n_ - 1 - n]: n += 1
        if n >= allowed and n > out.get(w[j + 1], 0) and not (exempt is not None and bool(exempt[w[j + 1]])): out[w[j + 1]] = n
    return out


class Ctl:
    """per-request v2 state: tail text, body-char counter, loop check."""
    def __init__(self, b, ids, text, v2, mt):
        self.v2 = v2
        self.minp = int(b.get("min_prose_chars") or b.get("min_target_chars") or 0) if v2 else 0
        self.kana_ban = v2 and len(re.findall("[\u3040-\u30ff]", text)) < 3
        self.tail = ""; self.gen = ""; self.body = 0; self.in_plan = None; self.in_anchor = False; self.mt = mt
        self.eos_masked_steps = 0; self.line_guard_hits = 0; self.released = None
        self.rep_stall_checks = 0; self.rep_stall_max = 0.0; self.anchor_stall_max = 0

    def push(self, t):
        s = TXT[t]
        self.tail = (self.tail + s)[-24:]; self.gen += s
        for ch in s:
            if self.in_plan is None:                      # undecided until 3 non-space chars of the generation are known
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
        """v2.1 early release: (a) 4-gram repetition ratio of the last 320 non-whitespace chars >= 0.25 ; (b) one [m:ss] anchor >= 5 times in the last 400 chars."""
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
        if pos >= CTX - 64: self.released = "ctx"; return False
        if nout >= self.mt - 32: self.released = "max_tokens"; return False
        if nout % 16 == 0 and self.loop(): self.released = "loop"; return False
        if nout % 16 == 0 and self.body >= 750:
            r = self.stall()
            if r: self.released = r; return False
        return True


def chain(lg, hist, b, gen, c=None):
    lg = lg.clone(); v2 = c is not None and c.v2
    lb = b.get("logit_bias") or []   # llama.cpp shape [[tok, false|bias]]
    for t, v in (lb.items() if isinstance(lb, dict) else lb):
        lg[int(t)] = float("-inf") if v is False else lg[int(t)] + float(v)
    if v2:
        lg[SCRIPT_IX] = float("-inf")
        if c.kana_ban: lg[KANA_IX] = float("-inf")
        if len(DIV_IX): lg[DIV_IX] = float("-inf")
        g = line_guard_ids(c.tail)
        if len(g): lg[g] = float("-inf"); c.line_guard_hits += 1
        if c.eos_masked(c.pos, c.nout):
            lg[torch.tensor(STOP)] = float("-inf"); c.eos_masked_steps += 1
    rp, rn = float(b.get("repeat_penalty", 1.0)), int(b.get("repeat_last_n", 64))
    if rp != 1.0 and rn and hist:
        ids = sorted(set(hist[-rn:]))
        if v2: ids = [i for i in ids if not bool(EXEMPT_T[i])]
        if ids: ix = torch.tensor(ids); v = lg[ix]; lg[ix] = torch.where(v > 0, v / rp, v * rp)
    dm = float(b.get("dry_multiplier", 0.0))
    if dm > 0:
        base, al = float(b.get("dry_base", 1.75)), int(b.get("dry_allowed_length", 2))
        # v2.1: stock DRY (allowed_length / multiplier from the request, i.e. 2 / 0.8), nothing exempt; only the breakers BRK2 are v2
        for t, n in dry(hist, int(b.get("dry_penalty_last_n", -1)), al, BRK2 if v2 else BRK, None).items(): lg[t] -= dm * base ** min(n - al, 60)
    v, ix = lg.topk(int(b.get("top_k", 40)) or lg.numel())
    p = torch.softmax(v, 0); k = int((p.cumsum(0) < float(b.get("top_p", 0.95))).sum()) + 1; v, ix = v[:k], ix[:k]
    p = torch.softmax(v, 0); keep = p >= float(b.get("min_p", 0.05)) * p[0]; v, ix = v[keep], ix[keep]
    t = float(b.get("temperature", 0.8))
    if t <= 0 or len(ix) == 1: return int(ix[0])
    return int(ix[torch.multinomial(torch.softmax(v / t, 0), 1, generator=gen)])


def template(b):
    return tok.apply_chat_template(b["messages"], tokenize=False, add_generation_prompt=True,
                                   enable_thinking=bool((b.get("chat_template_kwargs") or {}).get("enable_thinking", False)))


def generate(b):
    t0 = time.time()
    text = b["prompt"] if "prompt" in b else template(b)   # "prompt" = raw /completion request (llama.cpp shape)
    ids = tok(text, add_special_tokens=False)["input_ids"]
    seed = int(b.get("seed", -1)); gen = torch.Generator().manual_seed(seed if seed >= 0 else int(time.time() * 1e3) % 2 ** 31)
    mt = int(b.get("n_predict") or b.get("max_tokens") or 4096); gm = xg.GrammarMatcher(compiled(b["grammar"])) if b.get("grammar") else None
    bm = xg.allocate_token_bitmask(1, V) if gm else None
    mt = min(mt, CTX - len(ids))
    if mt <= 0: raise ValueError(f"prompt of {len(ids)} tokens, context {CTX}")
    v2 = bool(b["sampler_v2"]) if "sampler_v2" in b else a.sampler_v2
    ctl = Ctl(b, ids, text, v2, mt)
    arr = (ctypes.c_int * len(ids))(*ids)
    reused = L.mfa_prefill(E, arr, len(ids))
    if reused < 0: raise RuntimeError("mfa_prefill failed")
    rec_begin(ids, b)
    pos = len(ids) - 1; lg = step(ids[-1], pos); pos += 1
    t1 = time.time(); hist = list(ids[-1024:]); out = []; fin = "length"; rej = 0
    while len(out) < mt:
        ctl.pos, ctl.nout = pos, len(out)
        t = chain(lg, hist, b, gen, ctl)
        if gm:
            gm.fill_next_token_bitmask(bm); ok = lg.clone(); xg.apply_token_bitmask_inplace(ok[None], bm)
            if not torch.isfinite(ok[t]): t = chain(ok, hist, b, gen, ctl); rej += 1
        if t in STOP: fin = "stop"; break
        out.append(t); hist.append(t); ctl.push(t)
        if gm: assert gm.accept_token(t), f"grammar rejected an allowed token {t}"
        if pos >= CTX: fin = "length"; break
        lg = step(t, pos); pos += 1
    t2 = time.time(); rec_end(out, fin, tok.decode(out, skip_special_tokens=True))
    return {"choices": [{"index": 0, "message": {"role": "assistant", "content": tok.decode(out, skip_special_tokens=True)}, "finish_reason": fin}],
            "usage": {"prompt_tokens": len(ids), "completion_tokens": len(out), "total_tokens": len(ids) + len(out)},
            "timings": {"prompt_n": len(ids) - reused, "cache_n": reused, "prompt_ms": 1e3 * (t1 - t0), "predicted_n": len(out),
                        "predicted_ms": 1e3 * (t2 - t1), "grammar_redraws": rej},
            "v2": {"on": v2, "min_prose_chars": ctl.minp, "body_chars": ctl.body, "eos_masked_steps": ctl.eos_masked_steps, "eos_released": ctl.released,
                   "line_guard_hits": ctl.line_guard_hits, "kana_ban": ctl.kana_ban,
                   "rep_stall_checks": ctl.rep_stall_checks, "rep_stall_max": round(ctl.rep_stall_max, 3), "anchor_stall_max": ctl.anchor_stall_max, "sampler": "v2.1"}}


class H(BaseHTTPRequestHandler):
    def log_message(self, *x): pass

    def send(self, code, obj):
        d = json.dumps(obj, ensure_ascii=False).encode(); self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(d))); self.end_headers(); self.wfile.write(d)

    def do_GET(self):
        if self.path.rstrip("/").endswith("/v2/info"):
            return self.send(200, {"sampler_v2_default": a.sampler_v2, "exempt": int(EXEMPT_T.sum()), "script_ban": len(SCRIPT_IX), "hangul_tokens": HANGUL_N, "kana": len(KANA_IX),
                                   "divider_ids": len(DIV_IX), "vocab": V, "ctx": CTX})
        self.send(200, {"object": "list", "data": [{"id": "litert", "object": "model"}]})

    def do_POST(self):
        b = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        try:
            if self.path.rstrip("/").endswith("/apply-template"):
                return self.send(200, {"prompt": template(b)})
            if self.path.rstrip("/").endswith("/v2/debug_mask"):
                g = line_guard_ids(b.get("tail", ""))
                return self.send(200, {"n": len(g), "sample": [TXT[int(i)] for i in g[:40]], "has_dash3": bool(any(TXT[int(i)].startswith("---") for i in g)),
                                       "dash1_blocked": any(TXT[int(i)] == "-" for i in g), "dash2_blocked": any(TXT[int(i)] == "--" for i in g), "space_blocked": any(TXT[int(i)].startswith(" ") for i in g),
                                       "exempt": {k: bool(EXEMPT_T[int(tok.convert_tokens_to_ids(k))]) for k in b.get("exempt_probe", [])},
                                       "banned_script": {k: int(tok.convert_tokens_to_ids(k)) in set(SCRIPT_IX.tolist()) for k in b.get("script_probe", [])}})
            with LOCK: r = generate(b)
            u = r["usage"]; tm = r["timings"]
            print(f"prompt {u['prompt_tokens']} tok (reused {tm['cache_n']}) {tm['prompt_ms'] / 1e3:.0f}s | reply {u['completion_tokens']} tok "
                  f"{tm['predicted_ms'] / 1e3:.0f}s {r['choices'][0]['finish_reason']} redraws {tm['grammar_redraws']} v2={r['v2']}", flush=True)
            if self.path.rstrip("/").endswith("/completion"):
                r = {"content": r["choices"][0]["message"]["content"], "tokens_predicted": u["completion_tokens"],
                     "stop_type": "eos" if r["choices"][0]["finish_reason"] == "stop" else "limit", "timings": tm, "v2": r["v2"]}
            self.send(200, r)
        except Exception as e:
            print("ERROR", repr(e)[:300], flush=True); self.send(500, {"error": repr(e)[:500]})


print(f"litert ready on :{a.port} | {a.work} | {a.graph or 'model_quantized.tflite'} | vocab {V} ctx {CTX} threads {a.threads} | sampler_v2={a.sampler_v2}", flush=True)
ThreadingHTTPServer(("127.0.0.1", a.port), H).serve_forever()
