"""Input contract of the model (INPUT_FORMAT.md): `[M:SS] S1: text` lines, Traditional Chinese (Taiwan)."""
import re
from dataclasses import dataclass

import zhcc

_LINE = re.compile(r"^\s*\[\s*(\d{1,3}(?::\d{2}){1,2})\s*\]\s*(?:([^:：\s\[\]]{1,20})\s*[:：]\s*)?(.*)$")
_TAG = re.compile(r"\[[A-Za-z][A-Za-z _-]*\]")
_FILLER = re.compile(r"(?:(?<=^)|(?<=[，。！？、\s]))[嗯啊呃]+[，。、]?")
_CANON_SPEAKER = re.compile(r"^S\d+$")
# AsrEngine.cleanTranscript in the app (reused by asrpost.py)
_REPEAT_CJK = re.compile("([\u4e00-\u9fa5])\\1{2,}")
_ASR_GAPS = (re.compile("(?<=[\u4e00-\u9fa5])\\s+(?=[\u4e00-\u9fa5])"), re.compile(r"\s+(?=[，。、？！；：,.?!;:%])"),
             re.compile("(?<=[，。、？！；：])\\s+(?=[\u4e00-\u9fa5])"))

MAX_CHARS = 120_000


def to_taiwan(text):
    """Prime Minutes span-gated OpenCC s2twp (TWLexicon + STGuard + TWForce)."""
    return zhcc.generated_traditional(text)


@dataclass(frozen=True)
class Line:
    sec: int
    speaker: str | None
    text: str

    def render(self):
        return f"[{format_ts(self.sec)}] " + (f"{self.speaker}: " if self.speaker else "") + self.text


def format_ts(sec):
    h, rest = divmod(int(sec), 3600)
    m, s = divmod(rest, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


class InputError(ValueError):
    def __init__(self, zh, en):
        super().__init__(f"{zh}\n{en}")


def parse(raw, *, for_summary=True):
    """Return (lines, warnings). When all speaker tags already match `S<n>`, keep them verbatim; otherwise renumber
    S1, S2… by first appearance. `for_summary=False` (Ask) keeps raw transcript wording without filler/tag/OpenCC edits."""
    if not raw or not raw.strip():
        raise InputError("請貼上逐字稿。", "Paste a transcript first.")
    if len(raw) > MAX_CHARS:
        raise InputError(f"逐字稿過長（上限 {MAX_CHARS:,} 字元）。", f"Transcript too long (max {MAX_CHARS:,} characters).")
    if for_summary:
        raw = to_taiwan(raw)
    raw_lines, bad, backwards, prev_sec = [], [], 0, None
    for number, row in enumerate(raw.splitlines(), 1):
        if not row.strip():
            continue
        m = _LINE.match(row)
        if not m:
            bad.append(number)
            continue
        ts, who, text = m.groups()
        parts = [int(p) for p in ts.split(":")]
        if any(p > 59 for p in parts[1:]):
            bad.append(number)
            continue
        sec = 0
        for p in parts:
            sec = sec * 60 + p
        if for_summary:
            text = _TAG.sub("", text)
            text = " ".join(_FILLER.sub("", text).split())
        else:
            text = " ".join(text.split())
        if not text:
            continue
        speaker = who if who and who != "?" else None
        backwards += prev_sec is not None and sec < prev_sec
        prev_sec = sec
        raw_lines.append((sec, speaker, text))
    if bad:
        shown = ", ".join(map(str, bad[:8])) + ("…" if len(bad) > 8 else "")
        raise InputError(f"第 {shown} 行不是 `[分:秒] S1: 內容` 格式。", f"Line(s) {shown} are not `[M:SS] S1: text`.")
    if for_summary and len(raw_lines) < 5:
        raise InputError("至少需要 5 行逐字稿。", "At least 5 transcript lines are needed.")
    if not raw_lines:
        raise InputError("沒有可用的逐字稿內容。", "No transcript lines found.")
    keep_labels = all(_CANON_SPEAKER.fullmatch(w) for _, w, _ in raw_lines if w is not None)
    if keep_labels:
        lines = [Line(sec, who, text) for sec, who, text in raw_lines]
    else:
        speakers = {}
        lines = [Line(sec, speakers.setdefault(who, f"S{len(speakers) + 1}") if who else None, text)
                 for sec, who, text in raw_lines]
    warnings = []
    if backwards:
        warnings.append(f"時間戳有 {backwards} 處倒退 / {backwards} timestamp(s) go backwards.")
    chars = sum(len(x.text) for x in lines)
    if chars < 1500:
        warnings.append("逐字稿很短；模型是為完整會議訓練的，摘要可能重複或注水 / "
                        "Very short transcript: the model is built for whole meetings and may repeat or pad.")
    if len(re.findall("[\u3400-\u9fff]", "".join(x.text for x in lines))) < chars * 0.3:
        warnings.append("內容多為非中文；本模型僅針對中文 / Mostly non-Chinese text: the model only targets Chinese.")
    return lines, warnings


def render(lines):
    return "\n".join(x.render() for x in lines)
