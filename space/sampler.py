"""SamplerProfile v2.1 at temperature 0 (port of cpp/mfa/decode_ctl.cc and the reference chain()).

At T=0 the choice is the arg max after bias and penalties, so top-k / top-p / min-p cannot change it.
Everything works on the reduced output vocabulary (rows of the lm_head).
"""
import re

import torch

SCRIPTS = re.compile("[\uac00-\ud7af\u1100-\u11ff\u3130-\u318f\ua960-\ua97f\ud7b0-\ud7ff\uffa0-\uffdc"
                     "\u0400-\u052f\u0600-\u06ff\u0e00-\u0e7f\u0900-\u097f]")
PROMPT_KANA = re.compile("[\u3040-\u30ff]")  # the app's count over the whole prompt
KANA = re.compile("[\u3040-\u30fa\u30fc-\u30ff\u31f0-\u31ff\uff66-\uff9f]")
EXEMPT = set("[]0123456789０１２３４５６７８９%％.,:/億萬千百元年月日號倍成點")
BREAKERS = ("\n", ":", '"', "*", "##")  # sampler_profile.json: dry.sequence_breakers_contain
STOP = (1, 106)
ANCHOR = re.compile(r"\[\d+(?::\d+)+\]")


class Tables:
    """Token texts and fixed masks, built once at start-up."""

    def __init__(self, tokenizer, ids, divider_ids):
        self.tok = tokenizer
        self.ids = ids.tolist()
        self.text = [tokenizer.decode([i], skip_special_tokens=False) if i < len(tokenizer) else "" for i in self.ids]
        self.row = {t: r for r, t in enumerate(self.ids)}
        self._extra_text = {}
        rows = range(len(self.ids))
        self.stop = [self.row[t] for t in STOP if t in self.row]
        self.script = [r for r in rows if SCRIPTS.search(self.text[r])]
        self.kana = [r for r in rows if KANA.search(self.text[r])]
        self.divider = [self.row[t] for t in divider_ids if t in self.row]
        self.lead = {c: {m: [r for r in rows if self.text[r].startswith(c * m)] for m in (1, 2, 3)} for c in "-*_"}
        self.breaker = [any(c in t for c in BREAKERS) for t in self.text]
        exempt = [t.lstrip(" ") != "" and set(t.lstrip(" ")) <= EXEMPT for t in self.text]
        for r in self.stop:
            exempt[r] = True
        self.exempt = torch.tensor(exempt)

    def token_text(self, tid):
        r = self.row.get(tid)
        if r is not None:
            return self.text[r]
        t = self._extra_text.get(tid)
        if t is None:
            t = self.tok.decode([tid], skip_special_tokens=False) if 0 <= tid < len(self.tok) else ""
            self._extra_text[tid] = t
        return t

    def is_breaker(self, tid, extra=""):
        if tid < 0:
            return False
        r = self.row.get(tid)
        if r is not None and self.breaker[r]:
            return True
        if extra:
            return any(c in self.token_text(tid) for c in extra)
        if r is not None:
            return False
        return any(c in self.token_text(tid) for c in BREAKERS)


class Sampler:
    def __init__(self, tables, prompt_ids, max_new, ctx, min_prose=0, banned=(), t_start=0, t_end=0, breakers_extra=""):
        self.t = tables
        self.history = list(prompt_ids[-1024:])
        self.pos = len(prompt_ids)
        self.max_new, self.ctx, self.minp = max_new, ctx, min_prose
        self.banned = [tables.row[i] for i in banned if i in tables.row]
        self.t_start, self.t_end = t_start, t_end
        whole = tables.tok.decode(prompt_ids, skip_special_tokens=False)
        self.kana_banned = len(PROMPT_KANA.findall(whole)) < 3
        self.extra = breakers_extra
        self.out, self.text = [], ""
        self.body, self.in_plan, self.in_anchor, self.anchor, self.line = 0, None, False, "", ""
        self.sec_max, self.covered = -1, False

    # -- the dynamic <eos> mask ------------------------------------------------------------------------------------
    def _stalled(self):
        g = re.sub(r"\s+", "", self.text[-420:])[-320:]
        if len(g) >= 200:
            grams = len(g) - 3
            if 1 - len({g[i:i + 4] for i in range(grams)}) / grams >= 0.25:
                return True
        hits = ANCHOR.findall(self.text[-400:])
        return any(hits.count(h) >= 5 for h in set(hits))

    def _eos_masked(self):
        n = len(self.out)
        if not self.minp or self.body >= self.minp or self.covered:
            return False
        if self.pos >= self.ctx - 64 or n >= self.max_new - 32:
            return False
        if n % 16 == 0 and len(self.text) > 200 and self.text.count(self.text[-64:]) >= 3:
            return False
        return not (n % 16 == 0 and self.body >= 750 and self._stalled())

    def _dry(self):
        hist = self.history[-512:]
        n = len(hist)
        if n < 2:
            return {}
        limit = n
        for i in range(n):
            if self.t.is_breaker(hist[n - 1 - i], self.extra):
                limit = i
                break
        out, last = {}, hist[-1]
        if limit < 2:
            return out
        for j in range(n - 1):
            if hist[j] != last:
                continue
            next_row = self.t.row.get(hist[j + 1])
            if next_row is None:
                continue
            length = 1
            while length < limit and j - length >= 0 and hist[j - length] == hist[n - 1 - length]:
                length += 1
            if length >= 2 and length > out.get(next_row, 0):
                out[next_row] = length
        return out

    def _line_guard(self):
        last = self.text[-24:].rsplit("\n", 1)[-1]
        rows = []
        for c in "-*_":
            if (last == "" or set(last) == {c}) and len(last) < 3:
                rows += self.t.lead[c][3 - len(last)]
        return rows

    def pick(self, logits, allowed=None):
        """logits: raw lm_head output over the reduced vocabulary. Returns the token row."""
        x = 30.0 * torch.tanh(logits.float() / 30.0)
        ban = self.t.script + self.t.divider + self.banned + self._line_guard()
        if self.kana_banned:
            ban = ban + self.t.kana
        if self._eos_masked():
            ban = ban + self.t.stop
        if ban:
            x[ban] = float("-inf")
        if allowed is not None:
            x[~allowed] = float("-inf")
        seen = [r for tid in set(self.history[-256:]) if (r := self.t.row.get(tid)) is not None and not self.t.exempt[r]]
        if seen:
            v = x[seen]
            x[seen] = torch.where(v > 0, v / 1.05, v * 1.05)
        dry = self._dry()
        if dry:
            rows = list(dry)
            x[rows] -= torch.tensor([0.8 * 1.75 ** min(dry[r] - 2, 60) for r in rows], device=x.device)
        return int(x.argmax())

    def push(self, row):
        s = self.t.text[row]
        self.out.append(row)
        self.history.append(self.t.ids[row])
        self.pos += 1
        self.text += s
        for ch in s:
            if self.in_plan is None:  # undecided until 3 characters are known
                head = self.text.lstrip()
                if len(head) < 3:
                    continue
                self.in_plan = head.startswith(("# 計畫", "#計畫"))
            if self.in_plan:
                if ch == "\n":
                    self.in_plan, self.line = False, ""
                continue
            if ch == "\n":
                self.line = ""
            elif len(self.line) < 4:
                self.line += ch
                if self.line == "## ":
                    self.sec_max, self.covered = -1, False
            if ch == "[":
                self.in_anchor, self.anchor = True, ""
            if self.in_anchor:
                if ch == "]":
                    self.in_anchor = False
                    self._anchor_done()
                elif ch != "[" and len(self.anchor) < 12:
                    self.anchor += ch
                continue
            if not ch.isspace():
                self.body += 1

    def _anchor_done(self):
        m = re.fullmatch(r"(\d{1,3})(?::(\d\d))(?::(\d\d))?", self.anchor)
        if not m or self.t_end <= self.t_start:
            return
        sec = 0
        for g in m.groups():
            if g is not None:
                sec = sec * 60 + int(g)
        self.sec_max = max(self.sec_max, sec)
        if (self.sec_max - self.t_start) * 100 >= (self.t_end - self.t_start) * 88 or self.sec_max + 30 >= self.t_end:
            self.covered = True
