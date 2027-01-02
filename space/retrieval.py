"""Ask retrieval of the Android app, one meeting: EmbeddingGemma 2 (270M, LiteRT) + BM25, fused, then selected.

Port of core/embed/{Embedder, SessionIndex, Keywords}, core/ask/{AskEngine.retrieveIn, AskRanking, ChineseAmounts} and
cpp/mfa/embedder.cc. Differences: a chunk's end time is the next line's start (a transcript has no end times), and
there are no user-named speakers or notes.
"""
import hashlib
import json
import math
import re
import unicodedata
from functools import lru_cache
from pathlib import Path

import numpy as np
import sentencepiece
from ai_edge_litert.interpreter import Interpreter
from huggingface_hub import snapshot_download

import zhcc

REPO = "Luigi/primeminutes-embed-litert"
REVISION = "c961c0490871bd7dc4ac16c2e13fad1e79e963c8"
SHA256 = {"embedder.tflite": "25596c901d4cc9bb1156bdbff71829506b9137c48292993036464dab889ac3a3",
          "encoder.tflite": "912763557c5b892d6db76a95382ac9141fc55b1ee4e0ee786d454b70c12d8ccb",
          "tokenizer.spiece": "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03"}
BUCKETS, HIDDEN, DIM, MAX_TOKENS = (128, 256, 512), 512, 256, 512
CHUNK_TOKENS, CHUNK_SECONDS = 200, 40
MIN_COS, RRF_K, DEPTH, SNIPPET = 0.45, 60.0, 16, 1200
MAX_EXCERPTS, SEEDS, BUDGET, HEADER_TOKENS = 8, 8, 800, 24
ANCHOR_MIN, ANCHOR_SEEDS, TOP_HITS, RADIUS, EN_SHARE = 3, 2, 12, 2, 0.85
W = json.loads((Path(__file__).parent / "ask_words.json").read_text(encoding="utf-8"))


class Embedder:
    def __init__(self, threads):
        path = Path(snapshot_download(REPO, revision=REVISION, allow_patterns=list(SHA256)))
        for name, want in SHA256.items():
            with open(path / name, "rb") as f:
                if hashlib.file_digest(f, "sha256").hexdigest() != want:
                    raise RuntimeError(f"{name}: wrong SHA-256")
        self.sp = sentencepiece.SentencePieceProcessor(model_file=str(path / "tokenizer.spiece"))
        self.emb = Interpreter(model_path=str(path / "embedder.tflite"), num_threads=1)
        self.enc = Interpreter(model_path=str(path / "encoder.tflite"), num_threads=threads)
        self.row = self.emb.get_signature_runner("embedder_1x1")
        self.row_in = next(iter(self.emb.get_signature_list()["embedder_1x1"]["inputs"]))

    def count(self, text):
        return len(self.sp.encode(text))

    @lru_cache(maxsize=512)
    def __call__(self, text):
        ids = [self.sp.bos_id()] + self.sp.encode(text)
        ids = ids[:MAX_TOKENS - 1] + [self.sp.eos_id()]
        n = next((b for b in BUCKETS if len(ids) <= b), BUCKETS[-1])
        x, mask = np.zeros((1, n, HIDDEN), np.float32), np.zeros((1, n), np.float32)
        mask[0, :len(ids)] = 1
        for i, token in enumerate(ids):
            x[0, i] = next(iter(self.row(**{self.row_in: np.full((1, 1), token, np.int32)}).values())).reshape(-1)[:HIDDEN]
        run = self.enc.get_signature_runner(f"encoder_1x{n}")
        y = next(iter(run(embeddings=x, input_mask=mask).values())).reshape(-1)[:DIM]
        norm = float(np.linalg.norm(y))
        return y / norm if norm else y


# -- units -------------------------------------------------------------------------------------------------------------
def chunks(lines, count):
    """SessionIndex.units: windows of lines (<= 200 embedder tokens or 40 s), overlapping by one: (first, last)."""
    end = [lines[i + 1].sec if i + 1 < len(lines) else x.sec for i, x in enumerate(lines)]
    out, i = [], 0
    while i < len(lines):
        j, n = i, 0
        while j < len(lines):
            t = count(lines[j].text)
            if n > 0 and (n + t > CHUNK_TOKENS or end[j] - lines[i].sec > CHUNK_SECONDS):
                break
            n, j = n + t, j + 1
        out.append((i, j - 1))
        i = j - 1 if j - 1 > i else j
    return out


# -- keywords ----------------------------------------------------------------------------------------------------------
def _cjk(c):
    return any(a <= c <= b for a, b in (("\u4e00", "\u9fff"), ("\u3400", "\u4dbf"), ("\uf900", "\ufaff"),
                                        ("\u3040", "\u30ff"), ("\uac00", "\ud7af"), ("\u1100", "\u11ff"),
                                        ("\u3130", "\u318f")))


def terms(text):
    out, i = [], 0
    while i < len(text):
        c = text[i]
        if _cjk(c):
            j = i
            while j < len(text) and _cjk(text[j]):
                j += 1
            out += [c] if j - i == 1 else [text[k:k + 2] for k in range(i, j - 1)]
        elif c.isalnum():
            j = i
            while j < len(text) and text[j].isalnum() and not _cjk(text[j]):
                j += 1
            out.append(text[i:j])
        else:
            j = i + 1
        i = j
    return out


def bm25(query, docs):
    q = list(dict.fromkeys(terms(query)))
    docs = [terms(d) for d in docs]
    if not q or not docs:
        return [0.0] * len(docs)
    avg = max(sum(map(len, docs)) / len(docs), 1.0)
    df = {t: sum(t in d for d in docs) for t in q}
    out = []
    for d in docs:
        s = 0.0
        for t in q:
            f = d.count(t)
            if f:
                s += math.log(1 + (len(docs) - df[t] + 0.5) / (df[t] + 0.5)) * f * 2.2 / (f + 1.2 * (0.25 + 0.75 * len(d) / avg))
        out.append(s)
    return out


fold = zhcc.fold


# -- AskRanking ----------------------------------------------------------------------------------------------------------
def _han(c):
    return "\u4e00" <= c <= "\u9fff" or "\u3400" <= c <= "\u4dbf" or "\uf900" <= c <= "\ufaff"


def _latin_words(text):
    return "".join(c if unicodedata.category(c)[0] in "LN" and not _han(c) else " " for c in text).split()


def _cut(question):
    q = question.lower()
    for w in W["asking"]:
        q = q.replace(w, "|")
    return "".join("|" if c in W["cut"] else c for c in q)


def _latin_anchors(q):
    return list(dict.fromkeys(w for w in _latin_words(q) if len(w) >= 4 and w not in W["latin_stop"]))


def _holds(text, anchor):
    return anchor in text if any(map(_han, anchor)) else anchor in _latin_words(text.lower())


def _mentioned(question, texts):
    q = _cut(question)
    if any(_holds(t, w) for w in _latin_anchors(q) for t in texts):
        return True
    runs = "".join(c if _han(c) else " " for c in q).split()
    return any(r[i:i + ANCHOR_MIN] in t for r in runs for i in range(len(r) - ANCHOR_MIN + 1) for t in texts)


def _anchor(question, texts):
    q, limit = _cut(question), max(3, len(texts) // 4)
    found, covered = {}, 0
    for i in range(len(q)):
        j, best, count = i, None, 0
        while j < len(q) and _han(q[j]):
            s = q[i:j + 1]
            n = sum(s in t for t in texts)
            if not n:
                break
            if len(s) >= ANCHOR_MIN:
                best, count = s, n
            j += 1
        if best and i + len(best) > covered:
            covered = i + len(best)
            if count <= limit:
                found[best] = count
    for w in _latin_anchors(q):
        n = sum(_holds(t, w) for t in texts)
        if 1 <= n <= limit:
            found[w] = n
    return min(found, key=lambda k: (found[k], -len(k)), default=None)


def english_question(question):
    han = sum(map(_han, question))
    if han >= 2 and (any(w in question for w in W["cjk_asking"]) or han >= len(_latin_words(question))):
        return False
    return _ascii_share(question) >= 0.6 or (han > 0 and len(_latin_words(question)) > han)


def _ascii_share(text):
    letters = [c for c in text if c.isalpha()]
    return sum(ord(c) < 128 for c in letters) / len(letters) if letters else 0.0


def _english_terms(text):
    w = [x[:4] for x in "".join(c if c.isalnum() else " " for c in text.lower()).split() if len(x) > 1 and x not in W["stop"]]
    return " ".join(w + [f"{a}x{b}" for a, b in zip(w, w[1:])])


def _english_spans(question, texts):
    scores = bm25(_english_terms(question), [_english_terms(t) for t in texts])
    hits = sorted((i for i, s in enumerate(scores) if s > 0), key=lambda i: -scores[i])[:TOP_HITS]
    out = []
    for i in hits:
        a, b = max(0, i - RADIUS), min(len(texts) - 1, i + RADIUS)
        near = [s for s in out if s[0] <= b + 1 and s[1] >= a - 1]
        if near:
            place = min(map(out.index, near))
            a, b = min([a] + [s[0] for s in near]), max([b] + [s[1] for s in near])
            out = [s for s in out if s not in near]
            out.insert(min(place, len(out)), (a, b))
        else:
            out.append((a, b))
    return out


# -- retrieval ---------------------------------------------------------------------------------------------------------
def speaker_text(lines, a, b, speaker_line, lang="zh-Hant"):
    """The excerpt as the model reads it: one line per speaker turn, localized unnamed speaker label."""
    out = []
    for x in lines[a:b + 1]:
        if out and out[-1][0] == x.speaker:
            out[-1][1].append(x.text)
        else:
            out.append((x.speaker, [x.text]))
    prefix = "Speaker" if lang == "en" else "語者"
    label = lambda s: f"{prefix} {s[1:]}" if s and s[1:].isdigit() else s
    return "\n".join(speaker_line.replace("{speaker}", label(s)).replace("{text}", " ".join(t)) if s else " ".join(t)
                     for s, t in out)


def retrieve(embed, lines, question, count, speaker_line, lang="zh-Hant"):
    """[(start second, prompt text)] in ranking order. `count` is the reader model's token count."""
    units = chunks(lines, embed.count)
    if not units:
        return []
    plain = lambda a, b: " ".join(x.text for x in lines[a:b + 1])
    snippets = [plain(a, b)[:SNIPPET] for a, b in units]
    qv = embed("task: search result | query: " + question)
    cos = []
    for a, b in units:
        doc = "\n".join(x.text for x in lines[a:b + 1])
        q8 = np.clip(np.floor(embed("title: none | text: " + doc) * 127 + 0.5), -127, 127)
        cos.append(float(q8 @ qv) / 127)
    dense = sorted((i for i in range(len(units)) if cos[i] >= MIN_COS), key=lambda i: -cos[i])[:DEPTH]
    folded = [fold(s) for s in snippets]
    scores = bm25(fold(question), folded)
    keyword = sorted((i for i in range(len(units)) if scores[i] > 0), key=lambda i: -scores[i])[:DEPTH]
    english = english_question(question)
    if english and dense and sum(any(map(_han, snippets[i])) for i in dense) * 2 >= len(dense):
        lexical = []  # an English question over Chinese passages: the dense list alone
    else:
        lexical = keyword
    fused = {}
    for ranked in (dense, lexical):
        for rank, i in enumerate(ranked):
            fused[i] = fused.get(i, 0.0) + 1 / (RRF_K + rank + 1)
    ranked = [units[i] for i in sorted(fused, key=lambda i: -fused[i])]

    q = fold(question)
    texts = {u: fold(plain(*u)[:SNIPPET]) for u in ranked}
    name = _anchor(q, list(texts.values())) if _mentioned(q, list(texts.values())) else None
    if name:
        order = [units[i] for i in keyword]
        lead = sorted((u for u in ranked if _holds(texts[u], name)),
                      key=lambda u: order.index(u) if u in order else len(order))[:ANCHOR_SEEDS]
        ranked = lead + [u for u in ranked if u not in lead]

    prompt = lambda u: speaker_text(lines, *u, speaker_line, lang)
    price = lambda u: count(prompt(u)) + HEADER_TOKENS
    if english and _ascii_share(" ".join(x.text for x in lines)) >= 0.5:
        hits = _english_spans(question, [x.text for x in lines])
        used, n = 0, 0
        while n < len(hits):
            used += price(hits[n])
            if used > BUDGET * EN_SHARE and n > 0:
                break
            n += 1
        ranked = hits[:n] + ranked + hits[n:]

    out, cost = [], {}  # AskEngine.select
    for c in ranked:
        if len(out) >= min(SEEDS, MAX_EXCERPTS):
            break
        if any(plain(*x) == plain(*c) for x in out):
            continue
        near = [x for x in out if x[0] <= c[1] + 1 and x[1] >= c[0] - 1]
        if near:
            if len(near) == 1 and near[0][0] <= c[0] and near[0][1] >= c[1]:
                continue
            new = (min([c[0]] + [x[0] for x in near]), max([c[1]] + [x[1] for x in near]))
            n, freed = price(new), sum(cost[x] for x in near)
            if sum(cost.values()) - freed + n <= BUDGET:
                at = min(map(out.index, near))
                for x in near:
                    out.remove(x)
                    del cost[x]
                out.insert(min(at, len(out)), new)
                cost[new] = n
            continue
        n = price(c)
        if sum(cost.values()) + n <= BUDGET:
            out.append(c)
            cost[c] = n
    return [(lines[a].sec, prompt((a, b))) for a, b in out]


# -- ChineseAmounts.toDigits (excerpts of a non-Chinese question) ------------------------------------------------------
_RUN = re.compile("[0-9]+(?:\\.[0-9]+)?[千萬万億亿]+|[一二兩两三四五六七八九十][零〇一二兩两三四五六七八九十百千萬万億亿]*")
_DIGIT = dict(zip("零〇一二兩两三四五六七八九", (0, 0, 1, 2, 2, 2, 3, 4, 5, 6, 7, 8, 9)))
_UNIT = {"十": 10, "百": 100, "千": 1000, "萬": 10_000, "万": 10_000, "億": 10**8, "亿": 10**8}


def _value(s):
    if s[0].isdigit():
        head = re.match(r"[0-9.]+", s).group()
        mult = 1
        for c in s[len(head):]:
            mult *= _UNIT[c]
        return round(float(head) * mult)
    total, section, number, last = 0, 0, -1, 0
    for c in s:
        if c in _DIGIT:
            d = _DIGIT[c]
            if number > 0 and d:
                return None
            if d:
                number = d
            continue
        u = _UNIT[c]
        if u >= 10_000:
            g = (total if u > 10_000 else 0) + section + max(number, 0)
            if not g:
                return None
            total, section = (0 if u > 10_000 else total) + g * u, 0
        elif number > 0:
            section += number * u
        elif u == 10:
            section += u
        else:
            return None
        number, last = -1, u
    if number > 0:
        section += number * max(last // 10, 1) if len(s) >= 2 and s[-2] in _UNIT else number
    return total + section


def to_digits(text):
    def value(m):
        v = _value(m[0])
        return m[0] if v is None or v < 1000 else f"{v:,}"
    return _RUN.sub(value, text)
