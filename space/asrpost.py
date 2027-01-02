"""What the app does to the engine's segments before the summarizer reads them.

Ports of AsrEngine.cleanTranscript, TokenTimes, LongUtteranceSplitter, the s2t conversion of ReaderWorker and
ReaderProtocol.toLine (Prime Minutes for Android)."""
import math
import unicodedata

import zhcc

from transcript import _ASR_GAPS, _FILLER, _REPEAT_CJK, _TAG, format_ts

_MIN_SEC, _MIN_CHARS, _CHUNK_CHARS, _LOOKAHEAD = 20.0, 100, 90, 12
_SENTENCE_END = set("。？！?!.；;")


def clean_transcript(text):
    text = _REPEAT_CJK.sub(r"\1", text.replace("\ufffd", ""))
    for gap in _ASR_GAPS:
        text = gap.sub("", text)
    return text


def _is_han(c):
    return unicodedata.name(c, "").startswith(("CJK UNIFIED", "CJK COMPATIBILITY IDEOGRAPH"))


def _is_word(c):
    return (c.isalnum() and not _is_han(c)) or c in "'’-"


def tokenize(text):
    out, i = [], 0
    while i < len(text):
        c = text[i]
        if _is_han(c):
            out.append(c)
            i += 1
        elif _is_word(c):
            j = i
            while j < len(text) and _is_word(text[j]):
                j += 1
            out.append(text[i:j])
            i = j
        else:
            if not out:
                out.append("")
            out[-1] += c
            i += 1
    return [t for t in out if t]


def from_codepoints(raw, starts, text):
    if len(raw) != len(starts) or not raw:
        return None
    idx = [i for i, c in enumerate(raw) if not c.isspace()]
    toks = tokenize(text)
    if not toks:
        return None
    out, j, matched, total = [], 0, 0, 0
    for tok in toks:
        first = None
        for c in tok:
            if c.isspace():
                continue
            total += 1
            k = j
            while k < len(idx) and k < j + _LOOKAHEAD and raw[idx[k]] != c:
                k += 1
            if k < len(idx) and k < j + _LOOKAHEAD:
                if first is None:
                    first = starts[idx[k]]
                j, matched = k + 1, matched + 1
        out.append(first)
    known = next((x for x in out if x is not None), None)
    if total == 0 or matched * 2 < total or known is None:
        return None
    res, last = [], None
    for x in out:
        last = last if x is None else x
        res.append(known if last is None else last)
    for i in range(1, len(res)):
        res[i] = max(res[i], res[i - 1])
    return res


def _pieces(text):
    res, buf = [], ""
    for i, c in enumerate(text):
        buf += c
        ends = c in _SENTENCE_END and (c != "." or i + 1 >= len(text) or text[i + 1] == " ")
        if ends and len(buf) >= _CHUNK_CHARS:
            res.append(buf)
            buf = ""
    if buf.strip():
        if res and len(buf) < _CHUNK_CHARS // 3:
            res[-1] += buf
        else:
            res.append(buf)
    return [p for p in res if p.strip()]


def _timed_pieces(u, parts):
    times = u["times"]
    if times is None:
        return None
    toks = tokenize(u["text"])
    if len(times) != len(toks) or "".join(parts) != u["text"]:
        return None
    char_time = [t for tok, t in zip(toks, times) for _ in tok]
    if len(char_time) != len(u["text"]):
        return None
    res, pos = [], 0
    for p in parts:
        off = pos + len(p) - len(p.lstrip())
        text, own = p.strip(), []
        for tok in tokenize(text):
            own.append(char_time[min(off, len(char_time) - 1)])
            off += len(tok)
        if text and own:
            res.append((text, own[0]))
        pos += len(p)
    return res if len(res) >= 2 else None


def _split(u):
    long = u["end"] - u["start"] > _MIN_SEC and len(u["text"]) > _MIN_CHARS
    parts = _pieces(u["text"]) if long else [u["text"]]
    if len(parts) <= 1:
        return [u]
    timed = _timed_pieces(u, parts)
    if timed:
        return [dict(u, text=text, start=start) for text, start in timed]
    total, used, at, out = sum(map(len, parts)), 0, u["start"], []
    for p in parts:
        used += len(p)
        out.append(dict(u, text=p.strip(), start=at))
        at = u["start"] + (u["end"] - u["start"]) * used / total
    return out


def to_transcript(segments):
    """Engine JSON -> the `[M:SS] S1: text` lines the app's summarizer reads."""
    rows = []
    for s in segments:
        raw, start, end = s["text"], s["start"], s["end"]
        text = clean_transcript(raw).strip()
        if not text or not all(math.isfinite(x) and x >= 0 for x in (start, end)):
            continue
        times = from_codepoints(raw, [start + ms / 1000.0 for ms in s.get("ms", [])], text)
        for u in _split({"spk": s["spk"], "start": start, "end": end, "text": text, "times": times}):
            line = " ".join(_FILLER.sub("", _TAG.sub("", zhcc.transcript_traditional(u["text"]))).split())
            if line:
                who = f"S{u['spk'] + 1}: " if u["spk"] >= 0 else ""
                rows.append(f"[{format_ts(u['start'])}] {who}{line}")
    return "\n".join(rows)
