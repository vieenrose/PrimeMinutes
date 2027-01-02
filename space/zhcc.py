"""Prime Minutes OpenCC converter port (core/text/OpenCcConverter.kt).

Uses the app's bundled dictionaries under space/opencc/ (Apache-2.0 upstream OpenCC dictionaries plus Prime Minutes'
STGuard, STForce, TSForce, TWForce and TWLexicon lists) with span gating so already-Traditional text is not rewritten
by phrase tables and mainland slips in Traditional form are normalized to Taiwan vocabulary.
"""
from pathlib import Path
import re

_DIR = Path(__file__).parent / "opencc"
_S2T_DROP = ("了解", "了解到", "不了解", "据了解")
_S2T_GUARD = {
    "了如何": "了如何",
    "了然后": "了然後",
    "了然後": "了然後",
}
_VERB_TRAD = str.maketrans("说证声阐标写讲点聪", "說證聲闡標寫講點聰")
for _v in (
    "說明", "證明", "表明", "聲明", "查明", "闡明", "標明", "註明", "注明",
    "指明", "寫明", "講明", "點明", "聰明", "精明",
    "说明", "证明", "声明", "阐明", "标明", "写明", "讲明", "点明", "聪明",
):
    _S2T_GUARD[_v + "了"] = _v.translate(_VERB_TRAD) + "了"

_DELIMS = set("，。！？、；：,.!?;:「」『』（）()《》〈〉“”‘’\"'…—·[]【】\u3000")
_SPLIT_RE = re.compile(r"([\s\u3000，。！？、；：,.!?;:「」『』（）()《》〈〉“”‘’\"'…—·\[\]【】]+)")
_KANA_OR_HANGUL = re.compile("[\u3040-\u30ff\uac00-\ud7a3\u1100-\u11ff]")


def _load_into(name, into):
    with open(_DIR / name, encoding="utf-8") as f:
        for line in f:
            if not line.strip() or line.startswith("#"):
                continue
            tab = line.find("\t")
            if tab <= 0:
                continue
            src = line[:tab]
            first = line[tab + 1:].split(" ", 1)[0].strip()
            if first:
                into[src] = first


def _load_reverse_into(name, into, keep_identity=False):
    with open(_DIR / name, encoding="utf-8") as f:
        for line in f:
            if not line.strip() or line.startswith("#"):
                continue
            tab = line.find("\t")
            if tab <= 0:
                continue
            src = line[:tab]
            for val in line[tab + 1:].strip("\r\n").split(" "):
                if val and (val != src or keep_identity):
                    into.setdefault(val, src)


def _word_list(name):
    with open(_DIR / name, encoding="utf-8") as f:
        return tuple(line.strip() for line in f if line.strip() and not line.startswith("#"))


def _script_only(name):
    out = set()
    with open(_DIR / name, encoding="utf-8") as f:
        for line in f:
            if not line.strip() or line.startswith("#"):
                continue
            tab = line.find("\t")
            if tab <= 0:
                continue
            key = line[:tab]
            if len(key) != 1:
                continue
            first = line[tab + 1:].split(" ", 1)[0].strip()
            if first != key:
                out.add(key)
    return frozenset(out)


def _compile_stage(mapping):
    max_by_first = {}
    for k in mapping:
        c = k[0]
        ln = len(k)
        if ln > max_by_first.get(c, 0):
            max_by_first[c] = ln
    return mapping, max_by_first


def _apply_stage(text, stage):
    mapping, max_by_first = stage
    if not mapping or not text:
        return text
    out = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        max_len = max_by_first.get(ch, 0)
        if max_len:
            limit = max_len if max_len < n - i else n - i
            matched = False
            for length in range(limit, 0, -1):
                rep = mapping.get(text[i:i + length])
                if rep is not None:
                    out.append(rep)
                    i += length
                    matched = True
                    break
            if matched:
                continue
        out.append(ch)
        i += 1
    return "".join(out)


class _Converter:
    def __init__(self, stages, gate, force, local_force=()):
        self.stages = tuple(_compile_stage(s) for s in stages)
        self.gate = gate
        self.force = force
        self.local_force = local_force

    def convert(self, text):
        if not text or _KANA_OR_HANGUL.search(text):
            return text
        if not self.gate:
            return self._convert_span(text)
        parts = _SPLIT_RE.split(text)
        for i in range(0, len(parts), 2):
            span = parts[i]
            if not span:
                continue
            gated = any(c in self.gate for c in span) or any(w in span for w in self.force)
            if gated:
                parts[i] = self._convert_span(span)
            elif self.local_force and any(w in span for w in self.local_force):
                parts[i] = _apply_stage(span, self.stages[-1])
        return "".join(parts)

    def _convert_span(self, span):
        out = span
        for stage in self.stages:
            out = _apply_stage(out, stage)
        return out


_s2t = None
_simp_only = None
_trad_only = None
_st_force = None
_ts_force = None
_tw_force = None
_transcript_trad = None
_generated_trad = None
_generated_simp = None
_ts_table = None


def _get_s2t():
    global _s2t
    if _s2t is None:
        m = {}
        _load_into("STPhrases.txt", m)
        _load_into("STCharacters.txt", m)
        for k in _S2T_DROP:
            m.pop(k, None)
        m.update(_S2T_GUARD)
        _load_into("STGuard.txt", m)
        _s2t = m
    return _s2t


def _get_simp_only():
    global _simp_only
    if _simp_only is None:
        _simp_only = _script_only("STCharacters.txt")
    return _simp_only


def _get_trad_only():
    global _trad_only
    if _trad_only is None:
        _trad_only = _script_only("TSCharacters.txt")
    return _trad_only


def _get_st_force():
    global _st_force
    if _st_force is None:
        _st_force = _word_list("STForce.txt")
    return _st_force


def _get_ts_force():
    global _ts_force
    if _ts_force is None:
        _ts_force = _word_list("TSForce.txt")
    return _ts_force


def _get_tw_force():
    global _tw_force
    if _tw_force is None:
        _tw_force = _word_list("TWForce.txt")
    return _tw_force


def transcript_traditional(text):
    """Conservative S->T for ASR transcripts: s2t + STGuard + character-level TWVariants only."""
    global _transcript_trad
    if _transcript_trad is None:
        tw_chars = {}
        _load_into("TWVariants.txt", tw_chars)
        _transcript_trad = _Converter((_get_s2t(), tw_chars), _get_simp_only(), _get_st_force())
    return _transcript_trad.convert(text)


def generated_traditional(text):
    """Localizing S->T for generated text and pasted transcripts: s2t + STGuard + TWVariants + TWLexicon + TWForce."""
    global _generated_trad
    if _generated_trad is None:
        tw = {}
        _load_into("TWVariants.txt", tw)
        _load_into("TWVariantsPhrases.txt", tw)
        _load_into("TWLexicon.txt", tw)
        _generated_trad = _Converter((_get_s2t(), tw), _get_simp_only(), _get_st_force(), _get_tw_force())
    return _generated_trad.convert(text)


def generated_simplified(text):
    """T->S for Simplified output: reversed TWLexicon/TWVariants + t2s."""
    global _generated_simp
    if _generated_simp is None:
        tw_rev = {}
        _load_reverse_into("TWLexicon.txt", tw_rev, keep_identity=True)
        _load_reverse_into("TWVariantsPhrases.txt", tw_rev)
        _load_reverse_into("TWVariants.txt", tw_rev)
        t2s = {}
        _load_into("TSPhrases.txt", t2s)
        _load_into("TSCharacters.txt", t2s)
        _generated_simp = _Converter((tw_rev, t2s), _get_trad_only(), _get_ts_force())
    return _generated_simp.convert(text)


def fold(text):
    """Search normalization (Keywords.fold + OpenCcConverter.simplifiedChars): lowercase + BMP single-char TSCharacters."""
    global _ts_table
    if _ts_table is None:
        mapping = {}
        with open(_DIR / "TSCharacters.txt", encoding="utf-8") as f:
            for line in f:
                if line.startswith("#") or len(line) < 3 or line[1] != "\t":
                    continue
                val = line[2:].split(" ", 1)[0].strip()
                if len(val) == 1:
                    mapping[ord(line[0])] = val
        _ts_table = mapping
    return text.lower().translate(_ts_table)
