"""Prime6 v2 meeting summarizer demo (Gradio; LiteRT engine on the CPU)."""
import html
import json
import os
import re
import shutil
import tempfile
import time
from pathlib import Path

import spaces  # must be imported before torch touches CUDA
import gradio as gr

import apptext
import torch
from huggingface_hub import snapshot_download

import audio as asr
import engine
import hf_datasets
import pipeline
import podcast
import transcript as tr

HERE = Path(__file__).parent
model_dir = os.environ.get("MODEL_DIR") or snapshot_download(
    pipeline.REPO, revision=pipeline.REVISION, allow_patterns=pipeline.FILES)
torch.set_num_threads(1)  # the engine has its own threads; torch only runs the sampler
ENGINE = pipeline.Engine(model_dir)
started = time.time()
ENGINE.mfa.open(pipeline.CTX)  # open once, not in the first visitor's request
print(f"engine ctx={pipeline.CTX} opened in {time.time() - started:.0f} s", flush=True)
print(f"engine built, {ENGINE.mfa.threads} threads", flush=True)
ASR = asr.Transcriber()
print(f"audio chain built, {asr.THREADS} threads", flush=True)

SUMMARY_TIMEOUT_S = int(os.environ.get("SUMMARY_TIMEOUT_S", "600"))
ASK_TIMEOUT_S = int(os.environ.get("ASK_TIMEOUT_S", "120"))

EXAMPLES = {"產品週會（虛構） / Product meeting (fictional)": "product_zh.txt",
            "社區管委會（虛構） / Residents' committee (fictional)": "community_zh.txt"}


def example_text(name):
    return (HERE / "examples" / EXAMPLES[name]).read_text(encoding="utf-8") if name in EXAMPLES else gr.update()


# ---- rendering (everything from the user or the model is escaped) -----------------------------------------------
_ANCHOR = re.compile(r"\[(\d{1,3}(?::\d{2}){1,2})\]")
_TAG = re.compile(r"\[{1,2}(\d{1,3})\]{1,2}")


def _seconds(stamp):
    total = 0
    for part in stamp.split(":"):
        total = total * 60 + int(part)
    return total


_MULTI = re.compile(r"\[(\d{1,3}(?::\d{2}){1,2}(?:\s*[,，、;；]\s*\d{1,3}(?::\d{2}){1,2})+)\]")
_REPEAT = re.compile(r"(\[\d{1,3}(?::\d{2}){1,2}\])(?:\s*\1)+")
_SPACE_AFTER_ANCHOR = re.compile(r'(<a class="anchor"[^>]*>[^<]*</a>) +(?=[。，；、！？])')
_TAG_RUN = re.compile(r"\[{1,2}\d{1,3}\]{1,2}(?:[ \t]*[,，、;；]?[ \t]*\[{1,2}\d{1,3}\]{1,2})+")
_OPEN_TAG = re.compile(r"\[\[[^\]\n]*$")
_BOGUS_TAG = re.compile(r"\[\[[^\]\n]*\]\]")
_BULLET = re.compile(r"(?m)^[ \t]*[*-][ \t]+")


def _anchors(text):
    # as the app shows them (Markdown.kt): "[1:48, 12:00]" is two marks, the same mark twice in a row is one
    text = _MULTI.sub(lambda m: " ".join(f"[{s}]" for s in re.split(r"\s*[,，、;；]\s*", m[1])), text)
    text = _REPEAT.sub(r"\1", text)
    out = _ANCHOR.sub(lambda m: f'<a class="anchor" data-sec="{_seconds(m[1])}" tabindex="0">{m[1]}</a>', text)
    return _SPACE_AFTER_ANCHOR.sub(r"\1", out)


def _inline(text):
    text = re.sub(r"\*\*\*(.+?)\*\*\*", r"<strong><em>\1</em></strong>", text)
    text = re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", text)
    text = re.sub(r"(?<!\*)\*([^*\n]+?)\*(?!\*)", r"<em>\1</em>", text)
    return re.sub(r"`([^`\n]+?)`", r"<code>\1</code>", text)


def _dedupe_tags(text):
    def repl(m):
        chunk = m[0]
        matches = list(_TAG.finditer(chunk))
        seen, kept = set(), []
        for tm in matches:
            key = int(tm[1])
            if key not in seen:
                seen.add(key)
                kept.append(tm[0])
        if len(kept) == len(matches):
            return chunk
        sep = chunk[matches[0].end():matches[1].start()] if len(matches) >= 2 else " "
        return sep.join(kept)
    return _TAG_RUN.sub(repl, text)


def _paired_bold(text):
    if text.count("**") % 2 == 1:
        idx = text.rfind("**")
        text = text[:idx] + text[idx + 2:]
    return re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", text)


def minutes_html(text, speakers=frozenset()):
    """`speakers`: numbers in the transcript; S1, S2 are shown with the app's neutral wording."""
    text = apptext.neutral_speakers(text, speakers)
    out = []
    for line in text.split("\n"):
        s = html.escape(line.strip())
        if not s:
            continue
        if s.startswith("#") and not s.startswith("##"):
            continue  # the model's plan line: the app does not show it
        elif s.startswith("#"):
            out.append(f"<h3>{s.lstrip('# ')}</h3>")
        else:
            out.append("<p>" + _anchors(_inline(s)) + "</p>")
    return '<div class="minutes">' + "".join(out) + "</div>"


def _speaker_badge(speaker):
    if not speaker:
        return ""
    m = re.fullmatch(r"S(\d+)", speaker)
    cls = f"spk-{(int(m[1]) - 1) % 8}" if m else "spk-none"
    return f'<span class="spk {cls}">{html.escape(speaker)}</span>'


def source_html(lines, streaming=False):
    rows = "".join(
        f'<div class="src" data-sec="{x.sec}" tabindex="0"><span class="ts">{tr.format_ts(x.sec)}</span>'
        f'{_speaker_badge(x.speaker)}<span class="utt">{html.escape(x.text)}</span></div>' for x in lines)
    cls = ' class="streaming"' if streaming else ""
    return f'<div id="source"{cls}>{rows}</div>'


def _audio_spec_html(spec):
    if not spec or not spec.get("tracks"):
        return '<div id="pm-audio-spec" style="display:none"></div>'
    encoded = html.escape(json.dumps(spec, ensure_ascii=False), quote=True)
    return f'<div id="pm-audio-spec" data-spec="{encoded}" style="display:none"></div>'


def _source_from_raw(raw, streaming=False):
    try:
        lines, _ = tr.parse(raw, for_summary=False)
        return source_html(lines, streaming=streaming) if lines else gr.skip()
    except tr.InputError:
        return gr.skip()


def answer_html(answer, sources):
    secs = dict(sources)

    def tag(m):
        sec = secs.get(int(m[1]))
        if sec is None:
            return f"[{m[1]}]"
        return f'<a class="anchor" data-sec="{sec}" tabindex="0">{tr.format_ts(sec)}</a>'

    cleaned = _BULLET.sub("• ", _dedupe_tags(_OPEN_TAG.sub("", answer))).rstrip()
    body = _TAG.sub(tag, html.escape(cleaned))
    body = _paired_bold(_BOGUS_TAG.sub("", body))
    return '<div class="minutes"><p>' + body.replace("\n", "<br>") + "</p></div>"


# ---- handlers (CPU, in the main process: no GPU session, so no ZeroGPU quota) ----------------------------------
def parse_marks(text):
    """"12:30, 1:05:00" -> seconds."""
    out = []
    for item in re.split(r"[\s,，、;；]+", (text or "").strip()):
        if not item:
            continue
        if not re.fullmatch(r"\d{1,3}(?::[0-5]?\d){1,2}", item):
            raise gr.Error(f"重點時間格式應為 分:秒 / Marked moments are M:SS.")
        out.append(_seconds(item))
    return out


def summarize(raw, marks=""):
    try:
        lines, warnings, parts = ENGINE.prepare(raw, parse_marks(marks))
    except tr.InputError as e:
        raise gr.Error(str(e), duration=15)
    stats = {"deadline": time.time() + SUMMARY_TIMEOUT_S}
    note = "".join(f"⚠️ {w}\n\n" for w in warnings)
    source = source_html(lines)
    known = {int(x.speaker[1:]) for x in lines if x.speaker}
    status = lambda s: note + s
    tokens = sum(len(p) for _, p in parts)
    of = lambda n: f"第 {n}/{len(parts)} 段 / part {n}/{len(parts)} · " if len(parts) > 1 else ""
    yield "", "", source, status(f"⏳ {of(1)}讀取逐字稿（{tokens:,} tokens）… / Reading the transcript…")
    last, started = 0.0, time.time()
    for item in ENGINE.summarize(parts, stats):
        if isinstance(item[0], int):
            if time.time() - last > 0.3:
                last = time.time()
                yield "", minutes_html(item[1], known), gr.skip(), status(f"✍️ {of(item[0])}撰寫中… / Writing…")
    raw_minutes, infos = item
    text = apptext.minutes(raw_minutes)
    shown = minutes_html(text, known)
    if not stats.get("timed_out") and raw_minutes:
        yield "", shown, gr.skip(), status("🏷️ 下標題… / Title…")
        title = apptext.neutral_speakers(ENGINE.title(raw_minutes, stats=stats), known)
    else:
        title = ""
    print(f"summary parts={len(parts)} prompt_tokens={tokens} prefill_s={stats.get('prefill_s', 0):.1f} "
          f"total_s={time.time() - started:.1f} out_chars={len(text)} rounds={[i['rounds'] for i in infos]} "
          f"cut={[i['cut'] for i in infos]} timed_out={stats.get('timed_out', False)} "
          f"threads={ENGINE.mfa.threads}", flush=True)
    done = f"✅ 完成 / Done · {time.time() - started:.0f} s · {tokens:,} tokens"
    if len(parts) > 1:
        done += f" · {len(parts)} 段 / parts"
    if stats.get("timed_out"):
        done += " · ⏱️ 已達時間上限，顯示目前產出 / Time limit reached; showing partial result"
    yield (f"## {html.escape(title)}" if title else ""), shown, gr.skip(), status(done)


def summarize_after_asr(raw, marks=""):
    try:
        tr.parse(raw)
    except tr.InputError as e:
        if "至少需要 5 行" in str(e):
            try:
                lines, _ = tr.parse(raw, for_summary=False)
            except tr.InputError:
                lines = []
            n = len(lines)
            src = source_html(lines) if lines else EMPTY_SOURCE
            note = (
                f'<div class="pm-empty pm-empty-compact pm-empty-info">'
                f'<div class="pm-empty-title">已完成轉錄（{n} 行） / Transcribed ({n} lines)</div>'
                f'<div class="pm-empty-sub">音訊較短（產生摘要至少需要 5 行），已略過摘要。'
                f'完整逐字稿請見下方「原文 / Source」或左側「逐字稿」分頁，也可以直接提問。'
                f'<br>Summary requires at least 5 lines. The transcript is shown in Source below and in the Transcript tab; Ask still works.</div>'
                f'</div>'
            )
            msg = (f"✅ 轉錄完成（{n} 行；音訊較短少於 5 行，略過摘要） / "
                   f"Transcribed ({n} lines; summary skipped for <5 lines)")
            yield "", note, src, msg
            return
        raise gr.Error(str(e), duration=15)
    yield from summarize(raw, marks)


def ask(raw, question):
    if not question or not question.strip():
        raise gr.Error("請輸入問題 / Type a question first.")
    try:
        lines, _ = tr.parse(raw, for_summary=False)
        known = {int(x.speaker[1:]) for x in lines if x.speaker}
        yield ('<div class="minutes"><p>⏳ 檢索與回答中… / Searching &amp; answering…</p></div>',
               source_html(lines))
        stats = {"deadline": time.time() + ASK_TIMEOUT_S}
        started = time.time()
        last_yield, final_answer, final_sources = 0.0, None, None
        for answer, sources in ENGINE.ask(lines, question, stats):
            final_answer, final_sources = answer, sources
            now = time.time()
            if now - last_yield >= 0.25:
                last_yield = now
                yield answer_html(apptext.neutral_speakers(answer, known), sources), gr.skip()
        if final_answer is not None:
            rendered = apptext.neutral_speakers(final_answer, known)
            if stats.get("timed_out"):
                rendered += "\n\n（已達時間上限 / Time limit reached）"
            yield answer_html(rendered, final_sources), gr.skip()
        print(f"ask total_s={time.time() - started:.1f} timed_out={stats.get('timed_out', False)}", flush=True)
    except tr.InputError as e:
        raise gr.Error(str(e), duration=15)


def discard(path):
    """Delete a visitor's file (audio upload or recording, .txt, or fetched temp audio) and its temp folder."""
    if not path:
        return
    path = Path(path).resolve()
    examples_dir = (HERE / "examples").resolve()
    if path == examples_dir or examples_dir in path.parents:
        return  # never delete bundled demo files
    cache = Path(os.environ.get("GRADIO_TEMP_DIR") or Path(tempfile.gettempdir()) / "gradio").resolve()
    sys_tmp = Path(tempfile.gettempdir()).resolve()
    path.unlink(missing_ok=True)
    if cache in path.parents and path.parent != cache:
        shutil.rmtree(path.parent, ignore_errors=True)
    elif path.parent.parent == sys_tmp and path.parent.name.startswith(("pm-hf-", "pm-pod-")):
        shutil.rmtree(path.parent, ignore_errors=True)


def transcribe(path):
    if not path:
        raise gr.Error("請先上傳或錄音 / Upload or record audio first.")
    try:
        for item in ASR.run(path):
            if item[0] == "progress":
                done, total = item[1], item[2]
                yield (gr.skip(), gr.skip(), gr.skip(),
                       f"🎙️ 轉錄中 / Transcribing… {tr.format_ts(done)} / {tr.format_ts(total)}")
            elif item[0] == "partial":
                done, total, partial = item[1], item[2], item[3]
                yield (partial, gr.skip(), _source_from_raw(partial, streaming=True),
                       f"🎙️ 即時轉錄中 / Live transcribing… {tr.format_ts(done)} / {tr.format_ts(total)}")
        _, transcript, info, _ = item
    except ValueError as e:
        raise gr.Error(str(e), duration=15)
    finally:
        discard(path)  # also when decoding fails or the visitor leaves
    print(f"asr audio_s={info['audio_s']:.1f} asr_s={info['asr_s']:.1f} total_s={info['total_s']:.1f} "
          f"speakers={info['speakers']} threads={asr.THREADS}", flush=True)
    if not transcript:
        raise gr.Error("沒有辨識到語音 / No speech recognised.", duration=15)
    yield (transcript, None, _source_from_raw(transcript, streaming=False),
           f"✅ 轉錄完成 / Transcribed {tr.format_ts(info['audio_s'])} in {info['total_s']:.0f} s · "
           "音訊已刪除 / audio deleted")


def transcribe_temp(path):
    """Same as transcribe(), for temporary files fetched from HF Datasets or Podcast RSS (no gr.Audio reset)."""
    if not path:
        raise gr.Error("請先選擇要轉錄的音訊 / Select an item first.")
    try:
        for item in ASR.run(path):
            if item[0] == "progress":
                done, total = item[1], item[2]
                yield (gr.skip(), gr.skip(),
                       f"🎙️ 轉錄中 / Transcribing… {tr.format_ts(done)} / {tr.format_ts(total)}")
            elif item[0] == "partial":
                done, total, partial = item[1], item[2], item[3]
                yield (partial, _source_from_raw(partial, streaming=True),
                       f"🎙️ 即時轉錄中 / Live transcribing… {tr.format_ts(done)} / {tr.format_ts(total)}")
        _, transcript, info, _ = item
    except ValueError as e:
        raise gr.Error(str(e), duration=15)
    finally:
        discard(path)
    print(f"asr audio_s={info['audio_s']:.1f} asr_s={info['asr_s']:.1f} total_s={info['total_s']:.1f} "
          f"speakers={info['speakers']} threads={asr.THREADS}", flush=True)
    if not transcript:
        raise gr.Error("沒有辨識到語音 / No speech recognised.", duration=15)
    yield (transcript, _source_from_raw(transcript, streaming=False),
           f"✅ 轉錄完成 / Transcribed {tr.format_ts(info['audio_s'])} in {info['total_s']:.0f} s · "
           "暫存音訊已刪除 / temp audio deleted")


# ---- HF dataset & podcast navigator helpers ---------------------------------------------------------------------
HF_CLIP_OPTIONS = {
    "2 分鐘 / 2 min": 120,
    "5 分鐘 / 5 min": 300,
    "完整（上限 30 分鐘） / Full (≤30m)": 1800,
}
POD_CLIP_OPTIONS = {
    "5 分鐘 / 5 min": 300,
    "10 分鐘 / 10 min": 600,
    "完整（上限 3 小時） / Full (≤3h)": 0,
}


def _hf_desc_html(dataset_id):
    info = hf_datasets.DATASETS.get(dataset_id)
    if not info:
        return ""
    return (f'<div class="pm-meta-card">'
            f'<div class="pm-meta-title">{html.escape(info.label)}</div>'
            f'<div class="pm-meta-body">{html.escape(info.description)}</div>'
            f'<div class="pm-meta-badge">授權 / License: {html.escape(info.license)}</div>'
            f'</div>')


def _hf_item_html(item):
    if not item:
        return ""
    snip = html.escape(item.snippet) if item.snippet else ""
    body = f'<div class="pm-meta-body">{snip}…</div>' if snip else ""
    return (f'<div class="pm-meta-card">'
            f'<div class="pm-meta-title">{html.escape(item.title)}</div>'
            f'<div class="pm-meta-badge">{html.escape(item.meta)}</div>{body}'
            f'</div>')


def hf_load(dataset_id, query, page):
    page = max(0, int(page or 0))
    try:
        items = hf_datasets.list_items(dataset_id, page=page, query=query or "")
    except Exception as e:
        raise gr.Error(f"無法載入資料集清單：{e}", duration=15)
    mapping = {it.label(): it for it in items}
    labels = list(mapping.keys())
    first = labels[0] if labels else None
    msg = (f"第 {page + 1} 頁 · 找到 {len(labels)} 筆 / Page {page + 1} · {len(labels)} items"
           if labels else f"第 {page + 1} 頁無符合項目 / No matching items on page {page + 1}")
    return (gr.update(choices=labels, value=first), mapping, page,
            _hf_item_html(mapping.get(first)), msg)


def hf_change_dataset(dataset_id):
    return _hf_desc_html(dataset_id), gr.update(choices=[], value=None), {}, 0, "", ""


def hf_pick_item(label, mapping):
    return _hf_item_html((mapping or {}).get(label))


def hf_fetch(dataset_id, label, mapping, clip_choice):
    item = (mapping or {}).get(label)
    if not item:
        raise gr.Error("請先載入並選擇一筆錄音 / Load and select a recording first.")
    max_s = HF_CLIP_OPTIONS.get(clip_choice, 120)
    try:
        path, attr = hf_datasets.fetch_audio(dataset_id, item, max_seconds=max_s)
        spec = hf_datasets.playback_spec(dataset_id, item, max_seconds=max_s)
    except Exception as e:
        raise gr.Error(f"下載資料集音訊失敗：{e}", duration=15)
    return path, _audio_spec_html(spec), f"📥 已下載：{attr} · 準備轉錄… / Downloaded, starting transcription…"


def pod_search(query, country):
    try:
        series = podcast.search_series(query, country=country or podcast.DEFAULT_COUNTRY)
    except Exception as e:
        raise gr.Error(f"搜尋 Podcast 失敗：{e}", duration=15)
    mapping = {s.label(): s for s in series}
    labels = list(mapping.keys())
    msg = (f"找到 {len(labels)} 個節目，請選擇節目載入集數 / Found {len(labels)} shows — pick one below"
           if labels else "找不到符合的節目 / No shows found")
    return (gr.update(choices=labels, value=None), mapping,
            gr.update(choices=[], value=None), {}, msg)


def pod_load_episodes(feed_url):
    if not feed_url or not feed_url.strip():
        raise gr.Error("請先選擇節目或輸入 RSS 網址 / Pick a show or paste an RSS URL.")
    try:
        eps = podcast.fetch_episodes(feed_url.strip(), limit=30)
    except Exception as e:
        raise gr.Error(f"無法讀取 RSS 集數：{e}", duration=15)
    mapping = {ep.label(): ep for ep in eps}
    labels = list(mapping.keys())
    first = labels[0] if labels else None
    msg = f"載入 {len(labels)} 集 / Loaded {len(labels)} episodes" if labels else "此 RSS 沒有音訊集數 / No audio episodes found"
    return gr.update(choices=labels, value=first), mapping, msg


def pod_select_series(label, series_map):
    s = (series_map or {}).get(label)
    if not s:
        return "", gr.update(choices=[], value=None), {}, ""
    ep_upd, ep_map, msg = pod_load_episodes(s.feed_url)
    return s.feed_url, ep_upd, ep_map, f"📡 {s.title} · {msg}"


def pod_fetch(ep_label, ep_map, clip_choice):
    ep = (ep_map or {}).get(ep_label)
    if not ep:
        raise gr.Error("請先選擇一集 Podcast / Select an episode first.")
    max_s = POD_CLIP_OPTIONS.get(clip_choice, 300)
    try:
        path = podcast.download_episode(ep.audio_url, max_seconds=max_s or None)
    except Exception as e:
        raise gr.Error(f"下載 Podcast 音訊失敗：{e}", duration=15)
    spec = {"title": ep.title, "tracks": [{"src": ep.audio_url, "dur": 0}], "cap": int(max_s or 0)}
    return path, _audio_spec_html(spec), f"📥 已下載：{ep.title} · 準備轉錄… / Downloaded, starting transcription…"


# ZeroGPU hardware refuses to start without one @spaces.GPU function. Nothing calls it: no event, no endpoint.
@spaces.GPU(duration=1)
def _zerogpu_placeholder():
    return None


# ---- interface (Prime Minutes 2.0 palette & layout) -------------------------------------------------------------
EMPTY_MINUTES = (
    '<div class="pm-empty">'
    '<div class="pm-empty-title">尚無摘要 / No minutes yet</div>'
    '<div class="pm-empty-sub">從左側選擇範例、貼上逐字稿或上傳音訊後點擊「產生摘要」。'
    '<br>Pick an example, paste a transcript, or upload audio on the left to generate minutes.</div>'
    '</div>'
)
EMPTY_SOURCE = (
    '<div class="pm-empty pm-empty-compact">'
    '產生摘要或提問後，原文逐字稿會顯示於此；點擊摘要中的時間膠囊即可定位對應發言。'
    '<br>The timestamped transcript appears here; click any time capsule to jump to the line.'
    '</div>'
)
EMPTY_ANSWER = (
    '<div class="pm-empty pm-empty-compact">'
    '輸入任何關於這場會議的問題，回答會附上可點擊的時間引用。'
    '<br>Ask anything about the meeting to get an answer with clickable time citations.'
    '</div>'
)

CSS = """
/* Prime Minutes 2.0 tokens — LightColors (Theme.kt) */
:root {
  --pm-bg: #F8FAFC;
  --pm-surface: #FFFFFF;
  --pm-inset: #EEF2F6;
  --pm-hairline: #DCE2EA;
  --pm-border: #B8C0CB;
  --pm-ink: #16202E;
  --pm-ink2: #525D6B;
  --pm-ink3: #647080;
  --pm-accent: #2952C8;
  --pm-accent-hover: #1E42AD;
  --pm-on-accent: #FFFFFF;
  --pm-accent-wash: #E8EEFB;
  --pm-active-tint: rgba(41, 82, 200, 0.10);
  --pm-warn-text: #945D0A;
  --pm-warn-bg: #FBF1DF;
  --pm-warn-border: rgba(148, 93, 10, 0.22);
  --pm-success-text: #1E7A46;
  --pm-shadow: 0 1px 2px rgba(22, 32, 46, 0.04), 0 4px 16px rgba(22, 32, 46, 0.03);
  /* Speaker palette — Session.kt SPEAKER_PAIRS (light) */
  --spk-0: #1D56B8; --spk-0-bg: rgba(29, 86, 184, 0.13);
  --spk-1: #A84616; --spk-1-bg: rgba(168, 70, 22, 0.13);
  --spk-2: #1D7342; --spk-2-bg: rgba(29, 115, 66, 0.13);
  --spk-3: #6E42B5; --spk-3-bg: rgba(110, 66, 181, 0.13);
  --spk-4: #8A5708; --spk-4-bg: rgba(138, 87, 8, 0.13);
  --spk-5: #992B75; --spk-5-bg: rgba(153, 43, 117, 0.13);
  --spk-6: #0E6E73; --spk-6-bg: rgba(14, 110, 115, 0.13);
  --spk-7: #3F4BC2; --spk-7-bg: rgba(63, 75, 194, 0.13);
  /* Map Gradio theme variables to Prime Minutes 2.0 */
  --body-background-fill: var(--pm-bg);
  --body-text-color: var(--pm-ink);
  --body-text-color-subdued: var(--pm-ink2);
  --background-fill-primary: var(--pm-surface);
  --background-fill-secondary: var(--pm-inset);
  --block-background-fill: var(--pm-surface);
  --block-border-color: var(--pm-hairline);
  --block-label-text-color: var(--pm-ink2);
  --block-title-text-color: var(--pm-ink);
  --border-color-primary: var(--pm-hairline);
  --border-color-accent: var(--pm-accent);
  --input-background-fill: var(--pm-inset);
  --input-border-color: var(--pm-hairline);
  --input-border-color-focus: var(--pm-accent);
  --color-accent: var(--pm-accent);
  --color-accent-soft: var(--pm-accent-wash);
  --link-text-color: var(--pm-accent);
  --button-primary-background-fill: var(--pm-accent);
  --button-primary-background-fill-hover: var(--pm-accent-hover);
  --button-primary-text-color: var(--pm-on-accent);
  --button-primary-border-color: var(--pm-accent);
  --button-secondary-background-fill: var(--pm-inset);
  --button-secondary-background-fill-hover: var(--pm-accent-wash);
  --button-secondary-text-color: var(--pm-ink);
  --button-secondary-border-color: var(--pm-hairline);
  --radius-sm: 6px;
  --radius-md: 10px;
  --radius-lg: 14px;
  --font: 'Inter', 'Noto Sans TC', -apple-system, BlinkMacSystemFont, 'Segoe UI', sans-serif;
}

/* Prime Minutes 2.0 tokens — DarkColors (Theme.kt) */
.dark, :root.dark {
  --pm-bg: #10151C;
  --pm-surface: #18202B;
  --pm-inset: #212B38;
  --pm-hairline: #2C3848;
  --pm-border: #4A5462;
  --pm-ink: #DCE3EC;
  --pm-ink2: #A3ADBA;
  --pm-ink3: #8692A2;
  --pm-accent: #7DA2FF;
  --pm-accent-hover: #96B5FF;
  --pm-on-accent: #10151C;
  --pm-accent-wash: #1C2A47;
  --pm-active-tint: rgba(125, 162, 255, 0.14);
  --pm-warn-text: #E6B055;
  --pm-warn-bg: #3A2E17;
  --pm-warn-border: rgba(230, 176, 85, 0.28);
  --pm-success-text: #63C78A;
  --pm-shadow: 0 1px 2px rgba(0, 0, 0, 0.25), 0 6px 20px rgba(0, 0, 0, 0.20);
  /* Speaker palette — Session.kt SPEAKER_PAIRS (dark) */
  --spk-0: #6E9CF0; --spk-0-bg: rgba(110, 156, 240, 0.16);
  --spk-1: #F2996B; --spk-1-bg: rgba(242, 153, 107, 0.16);
  --spk-2: #63C78A; --spk-2-bg: rgba(99, 199, 138, 0.16);
  --spk-3: #B896F2; --spk-3-bg: rgba(184, 150, 242, 0.16);
  --spk-4: #E6B055; --spk-4-bg: rgba(230, 176, 85, 0.16);
  --spk-5: #E884C4; --spk-5-bg: rgba(232, 132, 196, 0.16);
  --spk-6: #5AC8C8; --spk-6-bg: rgba(90, 200, 200, 0.16);
  --spk-7: #95A0F5; --spk-7-bg: rgba(149, 160, 245, 0.16);
}

.gradio-container {
  max-width: 1320px !important;
  margin: 0 auto !important;
  padding: 20px 24px 36px !important;
  background: var(--pm-bg) !important;
  color: var(--pm-ink) !important;
  font-family: var(--font) !important;
}

/* Hero header */
.pm-hero {
  padding: 4px 0 18px;
  border-bottom: 1px solid var(--pm-hairline);
  margin-bottom: 18px;
}
.pm-hero-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px 14px;
  margin-bottom: 6px;
}
.pm-brand {
  font-size: 1.55rem;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--pm-ink);
  margin: 0;
  line-height: 1.25;
}
.pm-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 0.76rem;
  font-weight: 600;
  letter-spacing: 0.02em;
  padding: 3px 10px;
  border-radius: 999px;
  background: var(--pm-accent-wash);
  color: var(--pm-accent);
}
.pm-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--pm-accent);
}
.pm-sub {
  color: var(--pm-ink2);
  font-size: 0.94rem;
  line-height: 1.55;
  margin: 0 0 14px;
}
.pm-sub .en {
  color: var(--pm-ink3);
  font-size: 0.88rem;
  margin-left: 6px;
}
.pm-notices {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 10px;
}
.pm-notice {
  font-size: 0.83rem;
  line-height: 1.5;
  padding: 10px 13px;
  border-radius: 10px;
  border: 1px solid var(--pm-hairline);
  background: var(--pm-surface);
  color: var(--pm-ink2);
}
.pm-notice strong { color: var(--pm-ink); font-weight: 600; }
.pm-notice.warn {
  background: var(--pm-warn-bg);
  border-color: var(--pm-warn-border);
  color: var(--pm-warn-text);
}
.pm-notice.warn strong { color: var(--pm-warn-text); }

/* Panels / cards (Radius.Group = 16px, Hairline border) */
.pm-card {
  background: var(--pm-surface) !important;
  border: 1px solid var(--pm-hairline) !important;
  border-radius: 16px !important;
  padding: 18px 20px !important;
  box-shadow: var(--pm-shadow) !important;
}
.pm-section-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  padding-bottom: 10px;
  margin-bottom: 12px;
  border-bottom: 1px solid var(--pm-hairline);
}
.pm-section-title {
  font-size: 0.95rem;
  font-weight: 650;
  color: var(--pm-ink);
  letter-spacing: -0.01em;
}
.pm-section-sub {
  font-size: 0.78rem;
  color: var(--pm-ink3);
}

/* Tabs & inputs inside cards */
.pm-card .tabs, .pm-card .tab-nav {
  border-color: var(--pm-hairline) !important;
}
.pm-card .tab-nav button {
  font-weight: 600 !important;
  font-size: 0.88rem !important;
  color: var(--pm-ink2) !important;
  border-radius: 8px 8px 0 0 !important;
  padding: 8px 14px !important;
}
.pm-card .tab-nav button.selected {
  color: var(--pm-accent) !important;
  border-bottom: 2px solid var(--pm-accent) !important;
}
.pm-card textarea, .pm-card input[type="text"] {
  background: var(--pm-inset) !important;
  border: 1px solid var(--pm-hairline) !important;
  border-radius: 10px !important;
  color: var(--pm-ink) !important;
  font-size: 0.92rem !important;
  line-height: 1.6 !important;
}
.pm-card textarea:focus, .pm-card input[type="text"]:focus {
  border-color: var(--pm-accent) !important;
  box-shadow: 0 0 0 3px var(--pm-active-tint) !important;
}
.pm-card button.primary {
  background: var(--pm-accent) !important;
  color: var(--pm-on-accent) !important;
  border: none !important;
  border-radius: 10px !important;
  font-weight: 600 !important;
  letter-spacing: 0.01em;
  padding: 10px 16px !important;
  transition: background 0.15s ease, transform 0.1s ease;
}
.pm-card button.primary:hover {
  background: var(--pm-accent-hover) !important;
}
.pm-card button.secondary {
  background: var(--pm-inset) !important;
  color: var(--pm-ink) !important;
  border: 1px solid var(--pm-hairline) !important;
  border-radius: 10px !important;
  font-weight: 600 !important;
}
.pm-card button.secondary:hover {
  background: var(--pm-accent-wash) !important;
  border-color: var(--pm-accent) !important;
  color: var(--pm-accent) !important;
}

/* Status line */
.pm-status {
  margin-top: 8px !important;
  min-height: 1.4em;
}
.pm-status p {
  font-size: 0.85rem !important;
  color: var(--pm-ink2) !important;
  margin: 0 !important;
}

/* Title & Minutes reading surface */
.pm-title h2 {
  font-size: 1.32rem !important;
  font-weight: 700 !important;
  letter-spacing: -0.015em;
  color: var(--pm-ink) !important;
  margin: 0 0 10px !important;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--pm-hairline);
}
.minutes {
  color: var(--pm-ink);
  font-size: 0.96rem;
}
.minutes h3 {
  font-size: 1.03rem;
  font-weight: 650;
  color: var(--pm-ink);
  margin: 1.25em 0 0.45em;
  padding-bottom: 0.3em;
  border-bottom: 1px solid var(--pm-hairline);
}
.minutes h3:first-child { margin-top: 0.15em; }
.minutes p {
  line-height: 1.88;
  margin: 0.45em 0;
  color: var(--pm-ink);
}
.minutes code {
  background: var(--pm-inset);
  padding: 0.1em 0.35em;
  border-radius: 4px;
  font-size: 0.88em;
}

/* Clickable time capsules (Markdown.kt CiteText style) */
a.anchor {
  display: inline-block;
  font-size: 0.74em;
  font-weight: 600;
  line-height: 1.55;
  padding: 0.02em 0.52em;
  margin: 0 0.18em;
  border-radius: 999px;
  background: var(--pm-accent-wash);
  color: var(--pm-accent);
  cursor: pointer;
  text-decoration: none;
  font-variant-numeric: tabular-nums;
  vertical-align: 0.04em;
  transition: background 0.15s ease, color 0.15s ease, box-shadow 0.15s ease;
}
a.anchor:hover, a.anchor:focus, a.anchor.hit {
  background: var(--pm-accent);
  color: var(--pm-on-accent);
  outline: none;
  box-shadow: 0 0 0 2px var(--pm-active-tint);
}
a.anchor.playing {
  background: var(--pm-accent);
  color: var(--pm-on-accent);
  box-shadow: 0 0 0 3px var(--pm-active-tint);
}

/* Empty states */
.pm-empty {
  text-align: center;
  padding: 48px 20px;
  color: var(--pm-ink3);
  border: 1px dashed var(--pm-hairline);
  border-radius: 12px;
  background: var(--pm-bg);
}
.pm-empty-compact {
  padding: 24px 16px;
  font-size: 0.86rem;
  line-height: 1.6;
}
.pm-empty-info {
  border-style: solid;
  border-color: var(--pm-accent-wash);
  background: var(--pm-accent-wash);
  color: var(--pm-ink);
}
.pm-empty-info .pm-empty-title { color: var(--pm-accent); }
.pm-empty-info .pm-empty-sub { color: var(--pm-ink2); }
.pm-empty-title {
  font-size: 0.98rem;
  font-weight: 600;
  color: var(--pm-ink2);
  margin-bottom: 6px;
}
.pm-empty-sub {
  font-size: 0.85rem;
  line-height: 1.6;
}

/* Live audio player bar (browser-side playback cursor, zero server retention) */
#pm-player-bar {
  display: none;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  margin-bottom: 10px;
  border-radius: 12px;
  background: var(--pm-inset);
  border: 1px solid var(--pm-hairline);
}
#pm-player-bar.ready { display: flex; }
.pm-pl-top {
  display: flex;
  align-items: center;
  gap: 8px;
}
.pm-pl-btn {
  flex: 0 0 auto;
  width: 32px;
  height: 32px;
  border-radius: 999px;
  border: none;
  background: var(--pm-accent);
  color: var(--pm-on-accent);
  font-size: 0.85rem;
  font-weight: 700;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: background 0.15s ease;
}
.pm-pl-btn:hover { background: var(--pm-accent-hover); }
.pm-pl-time {
  flex: 0 0 auto;
  font-size: 0.78rem;
  font-weight: 600;
  color: var(--pm-ink2);
  font-variant-numeric: tabular-nums;
  min-width: 7.2em;
}
.pm-pl-seek {
  flex: 1 1 auto;
  accent-color: var(--pm-accent);
  cursor: pointer;
  min-width: 80px;
}
.pm-pl-chip {
  flex: 0 0 auto;
  font-size: 0.74rem;
  font-weight: 600;
  padding: 3px 8px;
  border-radius: 999px;
  border: 1px solid var(--pm-hairline);
  background: var(--pm-surface);
  color: var(--pm-ink2);
  cursor: pointer;
}
.pm-pl-chip.on {
  border-color: var(--pm-accent);
  background: var(--pm-accent-wash);
  color: var(--pm-accent);
}
.pm-pl-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 0.75rem;
  color: var(--pm-ink3);
}
.pm-pl-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

/* Source transcript timeline with Session.kt speaker chips */
#source {
  max-height: 58vh;
  overflow-y: auto;
  position: relative;
  font-size: 0.9rem;
  line-height: 1.62;
  padding-right: 4px;
}
#source .src {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 6px 10px;
  margin: 2px 0;
  border-radius: 8px;
  border-left: 3px solid transparent;
  cursor: pointer;
}
#source .src:hover {
  background: var(--pm-inset);
}
#source .ts {
  flex: 0 0 auto;
  font-size: 0.78rem;
  color: var(--pm-ink3);
  font-variant-numeric: tabular-nums;
  min-width: 3.4em;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
#source .src.has-cite .ts::after {
  content: "";
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--pm-accent);
  opacity: 0.85;
}
#source .spk {
  flex: 0 0 auto;
  font-size: 0.74rem;
  font-weight: 650;
  padding: 1px 6px;
  border-radius: 4px;
  line-height: 1.45;
}
#source .spk-0 { color: var(--spk-0); background: var(--spk-0-bg); }
#source .spk-1 { color: var(--spk-1); background: var(--spk-1-bg); }
#source .spk-2 { color: var(--spk-2); background: var(--spk-2-bg); }
#source .spk-3 { color: var(--spk-3); background: var(--spk-3-bg); }
#source .spk-4 { color: var(--spk-4); background: var(--spk-4-bg); }
#source .spk-5 { color: var(--spk-5); background: var(--spk-5-bg); }
#source .spk-6 { color: var(--spk-6); background: var(--spk-6-bg); }
#source .spk-7 { color: var(--spk-7); background: var(--spk-7-bg); }
#source .spk-none { color: var(--pm-ink2); background: var(--pm-inset); }
#source .utt {
  flex: 1 1 auto;
  color: var(--pm-ink);
  word-break: break-word;
}
#source .src.hit {
  background: var(--pm-active-tint);
  border-left-color: var(--pm-accent);
}
#source .src.playing {
  background: rgba(41, 82, 200, 0.16);
  border-left-color: var(--pm-accent);
  box-shadow: inset 0 0 0 1px rgba(41, 82, 200, 0.22);
}
.dark #source .src.playing, :root.dark #source .src.playing {
  background: rgba(125, 162, 255, 0.20);
  box-shadow: inset 0 0 0 1px rgba(125, 162, 255, 0.30);
}
#source .src.playing .ts {
  color: var(--pm-accent);
  font-weight: 700;
}
#source .src.playing .ts::before {
  content: "▶";
  font-size: 0.62rem;
  margin-right: 2px;
}

/* Ask bar & hint */
.pm-ask-row {
  align-items: flex-end !important;
  gap: 10px !important;
}
.pm-hint {
  font-size: 0.8rem;
  color: var(--pm-ink3);
  margin: 2px 0 8px;
}

/* Compact navigator cards & toolbars */
.pm-meta-card {
  background: var(--pm-inset);
  border: 1px solid var(--pm-hairline);
  border-radius: 10px;
  padding: 10px 12px;
  margin: 4px 0;
  font-size: 0.83rem;
  line-height: 1.5;
}
.pm-meta-title {
  font-weight: 650;
  color: var(--pm-ink);
  margin-bottom: 2px;
}
.pm-meta-body {
  color: var(--pm-ink2);
  margin-top: 3px;
}
.pm-meta-badge {
  display: inline-block;
  font-size: 0.74rem;
  font-weight: 600;
  color: var(--pm-accent);
  background: var(--pm-accent-wash);
  padding: 1px 8px;
  border-radius: 999px;
  margin-top: 4px;
}
.pm-inline-row {
  align-items: flex-end !important;
  gap: 8px !important;
}
.pm-nav-status p {
  font-size: 0.82rem !important;
  color: var(--pm-ink2) !important;
  margin: 2px 0 !important;
}

/* Hero notices collapsible wrapper (always expanded on desktop, compact on mobile) */
.pm-notices-wrap summary {
  display: none;
  list-style: none;
  cursor: pointer;
}
.pm-notices-wrap summary::-webkit-details-marker { display: none; }

/* Mobile bottom nav & floating back button (hidden on desktop) */
#pm-mobile-nav, #pm-mob-back { display: none; }

/* Global status strip */
#pm-status-bar {
  margin: 0 0 8px !important;
  min-height: 0 !important;
}
#pm-status-bar:empty, #pm-status-bar .prose:empty { display: none; }
#pm-status-bar p {
  font-size: 0.86rem !important;
  font-weight: 500;
  color: var(--pm-ink2) !important;
  background: var(--pm-surface);
  border: 1px solid var(--pm-hairline);
  border-radius: 10px;
  padding: 8px 12px !important;
  margin: 0 !important;
}

/* About accordion */
.pm-about {
  margin-top: 16px !important;
  border: 1px solid var(--pm-hairline) !important;
  border-radius: 14px !important;
  background: var(--pm-surface) !important;
}

@media (max-width: 860px) {
  .gradio-container {
    padding: 8px 10px calc(84px + env(safe-area-inset-bottom, 0px)) !important;
  }
  html.pm-has-player .gradio-container {
    padding-bottom: calc(164px + env(safe-area-inset-bottom, 0px)) !important;
  }

  /* Use the phone width: Gradio's own 32px side padding and 16px gaps are too loose */
  .gradio-container .main { padding: 4px 0 !important; }
  .gradio-container .main .column { gap: 8px; }

  /* All four input tabs visible (also size Gradio's hidden measuring row) */
  .pm-card .tab-wrapper .tab-container button {
    padding: 9px 3px !important;
    font-size: 0.78rem !important;
  }

  /* Compact mobile hero */
  .pm-hero {
    padding: 2px 0 10px;
    margin-bottom: 10px;
  }
  .pm-hero-top { gap: 6px 10px; margin-bottom: 4px; }
  .pm-brand { font-size: 1.18rem; }
  .pm-pill { font-size: 0.7rem; padding: 2px 8px; }
  .pm-sub {
    font-size: 0.82rem;
    line-height: 1.45;
    margin: 0 0 8px;
  }
  .pm-sub .en { display: none; }
  /* Reading panes: drop the intro text so the content starts near the top */
  html[data-pm-pane]:not([data-pm-pane="pm-pane-input"]) .pm-sub { display: none; }
  .pm-notices-wrap summary {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-size: 0.78rem;
    font-weight: 600;
    color: var(--pm-warn-text);
    background: var(--pm-warn-bg);
    border: 1px solid var(--pm-warn-border);
    border-radius: 10px;
    padding: 7px 11px;
  }
  .pm-notices-wrap summary::after {
    content: "展開 ▾";
    white-space: nowrap;
    font-size: 0.72rem;
    opacity: 0.85;
  }
  .pm-notices-wrap[open] summary::after { content: "收合 ▴"; }
  .pm-notices-wrap[open] .pm-notices { margin-top: 8px; }
  .pm-notices { grid-template-columns: 1fr; gap: 8px; }
  .pm-notice { font-size: 0.79rem; padding: 8px 10px; }

  /* Single active pane at a time on mobile (all panes stay mounted for Gradio state) */
  .pm-pane { display: none !important; }
  html:not([data-pm-pane]) #pm-pane-input,
  html[data-pm-pane="pm-pane-input"] #pm-pane-input,
  html[data-pm-pane="pm-pane-minutes"] #pm-pane-minutes,
  html[data-pm-pane="pm-pane-source"] #pm-pane-source,
  html[data-pm-pane="pm-pane-ask"] #pm-pane-ask {
    display: flex !important;
  }

  .pm-card {
    padding: 12px !important;
    border-radius: 14px !important;
  }
  .pm-section-head {
    flex-direction: column;
    gap: 2px;
    padding-bottom: 8px;
    margin-bottom: 10px;
  }

  /* Prevent iOS Safari zoom on input focus & ensure 44px touch targets */
  .pm-card textarea, .pm-card input[type="text"], .pm-card select {
    font-size: 16px !important;
  }
  .pm-card button.primary, .pm-card button.secondary {
    min-height: 44px !important;
    font-size: 0.94rem !important;
  }
  .pm-card [role="tablist"] button[role="tab"] {
    padding: 9px 10px !important;
    font-size: 0.84rem !important;
    min-height: 40px !important;
  }
  .pm-ask-row {
    flex-direction: column !important;
    align-items: stretch !important;
    gap: 8px !important;
  }

  /* Full-height comfortable transcript & touch-sized citations on mobile */
  #source {
    max-height: calc(100dvh - 310px);
    font-size: 0.94rem;
    line-height: 1.65;
  }
  html.pm-has-player #source {
    max-height: calc(100dvh - 390px);
  }
  #source .src {
    padding: 9px 10px;
    margin: 3px 0;
  }
  a.anchor {
    font-size: 0.8rem;
    padding: 2px 8px;
    margin: 1px 3px;
  }
  .minutes { font-size: 0.98rem; }
  .minutes p { line-height: 1.85; }

  /* Sticky mini audio player docked above mobile bottom nav */
  #pm-player-bar.ready {
    position: fixed;
    left: 8px;
    right: 8px;
    bottom: calc(62px + env(safe-area-inset-bottom, 0px));
    z-index: 900;
    margin: 0;
    padding: 9px 11px;
    background: var(--pm-surface);
    border: 1px solid var(--pm-border);
    box-shadow: 0 -2px 18px rgba(16, 21, 28, 0.16);
    border-radius: 14px;
  }
  .pm-pl-btn { width: 38px; height: 38px; font-size: 0.95rem; }
  .pm-pl-time { font-size: 0.76rem; min-width: 6.4em; }
  .pm-pl-seek { height: 28px; }
  .pm-pl-chip { padding: 5px 9px; font-size: 0.76rem; }
  .pm-pl-meta span:last-child { display: none; }

  /* Floating Back pill when jumping from anchor -> Source */
  #pm-mob-back.show {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    position: fixed;
    right: 12px;
    bottom: calc(68px + env(safe-area-inset-bottom, 0px));
    z-index: 950;
    padding: 8px 14px;
    border-radius: 999px;
    border: 1px solid var(--pm-accent);
    background: var(--pm-accent);
    color: var(--pm-on-accent);
    font-size: 0.84rem;
    font-weight: 650;
    box-shadow: 0 4px 14px rgba(22, 32, 46, 0.22);
    cursor: pointer;
  }
  html.pm-has-player #pm-mob-back.show {
    bottom: calc(146px + env(safe-area-inset-bottom, 0px));
  }

  /* Prime Minutes mobile bottom navigation bar */
  #pm-mobile-nav {
    display: grid;
    grid-template-columns: repeat(4, 1fr);
    position: fixed;
    left: 0;
    right: 0;
    bottom: 0;
    z-index: 1000;
    background: var(--pm-surface);
    border-top: 1px solid var(--pm-hairline);
    padding: 4px 6px calc(6px + env(safe-area-inset-bottom, 0px));
    box-shadow: 0 -2px 12px rgba(16, 21, 28, 0.08);
  }
  .pm-mnav-btn {
    position: relative;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 2px;
    min-height: 48px !important;
    border: none !important;
    border-radius: 10px;
    background: transparent !important;
    color: var(--pm-ink2) !important;
    font-size: 0.72rem !important;
    font-weight: 600;
    cursor: pointer;
    padding: 4px 2px !important;
  }
  .pm-mnav-ico { font-size: 1.08rem; line-height: 1.1; }
  .pm-mnav-btn.active {
    background: var(--pm-accent-wash) !important;
    color: var(--pm-accent) !important;
  }
  .pm-mnav-dot {
    display: none;
    position: absolute;
    top: 6px;
    right: calc(50% - 16px);
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: var(--pm-accent);
  }
  .pm-mnav-btn.has-dot .pm-mnav-dot { display: block; }
}
"""

HEAD = """
<link rel="preconnect" href="https://fonts.googleapis.com">
<link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&family=Noto+Sans+TC:wght@400;500;600;700&display=swap" rel="stylesheet">
<script>
(function () {
  const SPEEDS = [1, 1.25, 1.5, 2];
  const st = {
    tracks: [], offsets: [], total: 0, idx: 0, loadedIdx: -1, cap: 0,
    speedIdx: 0, follow: true,
    scrubbing: false, scrubSec: 0, wasPlayingBeforeScrub: false,
    pendingSeek: null, // {sec, autoplay} — authoritative while async seek/load is in flight
    switchingTrack: false,
    blobUrl: null, lastSpec: '', capturedSrc: '',
    playingSec: null, hitSec: null,
    lastSourceEl: null, lastRowCount: 0, sourceScrollTop: 0, sourceAtBottom: true,
    downRow: null, ignoreNextRowClick: false,
    mobPane: 'pm-pane-input', mobBackPane: null,
    lastMinSig: '', lastAnsSig: '', mobNoticesInited: false
  };

  function isMobile() {
    return window.innerWidth <= 860;
  }

  function setMobilePane(paneId, backFrom) {
    if (!paneId) return;
    st.mobPane = paneId;
    document.documentElement.dataset.pmPane = paneId;
    document.querySelectorAll('#pm-mobile-nav .pm-mnav-btn').forEach(function (b) {
      const on = b.dataset.pane === paneId;
      b.classList.toggle('active', on);
      if (on) b.classList.remove('has-dot');
    });
    const backBtn = document.getElementById('pm-mob-back');
    if (backFrom && backFrom !== paneId) {
      st.mobBackPane = backFrom;
      if (backBtn) {
        backBtn.textContent = backFrom === 'pm-pane-ask' ? '← 返回提問' : '← 返回摘要';
        backBtn.classList.add('show');
      }
    } else {
      st.mobBackPane = null;
      if (backBtn) backBtn.classList.remove('show');
    }
    if (isMobile()) window.scrollTo({top: 0, behavior: 'instant'});
  }

  function markMobileDot(paneId) {
    if (!isMobile() || st.mobPane === paneId) return;
    const btn = document.querySelector('#pm-mobile-nav .pm-mnav-btn[data-pane="' + paneId + '"]');
    if (btn) btn.classList.add('has-dot');
  }

  function syncMobileChrome() {
    if (!document.documentElement.dataset.pmPane) {
      document.documentElement.dataset.pmPane = st.mobPane;
    }
    const bar = document.getElementById('pm-player-bar');
    document.documentElement.classList.toggle('pm-has-player', !!(bar && bar.classList.contains('ready')));
    const det = document.querySelector('.pm-notices-wrap');
    if (det && !st.mobNoticesInited) {
      st.mobNoticesInited = true;
      if (isMobile()) det.removeAttribute('open');
      else det.setAttribute('open', '');
    }
    const minEl = document.querySelector('#pm-pane-minutes .minutes');
    const minSig = minEl ? String(minEl.textContent.length) : '';
    if (minSig && minSig !== st.lastMinSig) {
      if (st.lastMinSig !== '' || minEl) markMobileDot('pm-pane-minutes');
      st.lastMinSig = minSig;
    }
    const ansEl = document.querySelector('#pm-pane-ask .minutes');
    const ansSig = ansEl ? String(ansEl.textContent.length) : '';
    if (ansSig && ansSig !== st.lastAnsSig) {
      if (st.lastAnsSig !== '' || ansEl) markMobileDot('pm-pane-ask');
      st.lastAnsSig = ansSig;
    }
  }

  function fmt(sec) {
    sec = Math.max(0, Math.floor(sec || 0));
    const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = sec % 60;
    const mm = h ? String(m).padStart(2, '0') : String(m);
    const ss = String(s).padStart(2, '0');
    return h ? (h + ':' + mm + ':' + ss) : (mm + ':' + ss);
  }

  function els() {
    return {
      bar: document.getElementById('pm-player-bar'),
      audio: document.getElementById('pm-player'),
      play: document.getElementById('pm-pl-play'),
      time: document.getElementById('pm-pl-time'),
      seek: document.getElementById('pm-pl-seek'),
      speed: document.getElementById('pm-pl-speed'),
      follow: document.getElementById('pm-pl-follow'),
      title: document.getElementById('pm-pl-title')
    };
  }

  function recomputeOffsets() {
    st.offsets = [];
    let acc = 0;
    for (let i = 0; i < st.tracks.length; i++) {
      st.offsets.push(acc);
      acc += Number(st.tracks[i].dur || 0);
    }
    st.total = acc;
  }

  function totalDuration() {
    const {audio} = els();
    if (st.tracks.length === 1 && audio && isFinite(audio.duration) && audio.duration > 0) {
      return st.cap > 0 ? Math.min(audio.duration, st.cap) : audio.duration;
    }
    if (st.total > 0) {
      return st.cap > 0 ? Math.min(st.total, st.cap) : st.total;
    }
    // Fallback to transcript max timestamp before audio metadata finishes loading
    const rows = document.querySelectorAll('#source .src');
    if (rows.length) {
      const last = Number(rows[rows.length - 1].dataset.sec) || 0;
      if (last > 0) return st.cap > 0 ? Math.min(last + 5, st.cap) : last + 5;
    }
    return st.cap > 0 ? st.cap : 0;
  }

  function globalTime() {
    if (st.scrubbing) return st.scrubSec;
    if (st.pendingSeek) return st.pendingSeek.sec;
    if (st.switchingTrack) return st.offsets[st.idx] || 0;
    const {audio} = els();
    if (!audio || !st.tracks.length) return 0;
    return (st.offsets[st.idx] || 0) + (audio.currentTime || 0);
  }

  function loadTracks(tracks, title, cap, isBlob) {
    const {bar, audio, play, seek, title: titleEl} = els();
    if (!bar || !audio || !tracks || !tracks.length) return;
    if (!isBlob && st.blobUrl) { URL.revokeObjectURL(st.blobUrl); st.blobUrl = null; }
    st.tracks = tracks.map(function (t) { return {src: t.src, dur: Number(t.dur || 0)}; });
    st.cap = cap || 0;
    recomputeOffsets();
    st.idx = 0;
    st.loadedIdx = 0;
    st.pendingSeek = null;
    st.switchingTrack = false;
    st.scrubbing = false;
    st.playingSec = null;
    st.hitSec = null;
    st.sourceScrollTop = 0;
    st.sourceAtBottom = true;
    audio.src = st.tracks[0].src;
    audio.load();
    audio.playbackRate = SPEEDS[st.speedIdx];
    bar.classList.add('ready');
    document.documentElement.classList.add('pm-has-player');
    if (titleEl) titleEl.textContent = title || '音訊預覽 / Audio';
    if (play) play.textContent = '▶';
    if (seek) {
      const dur = totalDuration();
      seek.max = Math.max(1, Math.ceil(dur || 1));
      seek.value = 0;
    }
    syncPlayerUi(0);
  }

  function targetForSec(sec) {
    const t = Math.max(0, Number(sec) || 0);
    let idx = 0;
    for (let i = 0; i < st.offsets.length; i++) {
      if (st.offsets[i] <= t) idx = i;
    }
    const localT = Math.max(0, t - (st.offsets[idx] || 0));
    return {t: t, idx: idx, localT: localT};
  }

  function applyPendingSeek() {
    const {audio} = els();
    if (!audio || !st.pendingSeek || !st.tracks.length) return;
    if (audio.readyState < 1) return; // wait for loadedmetadata / canplay
    const ps = st.pendingSeek;
    const tgt = targetForSec(ps.sec);
    if (tgt.idx !== st.loadedIdx) return; // still loading target segment
    const clamped = (isFinite(audio.duration) && audio.duration > 0)
      ? Math.min(tgt.localT, Math.max(0, audio.duration - 0.05))
      : tgt.localT;
    st.switchingTrack = false;
    try {
      audio.currentTime = clamped;
    } catch (_) {
      return; // will retry on canplay
    }
    if (!audio.seeking && Math.abs((audio.currentTime || 0) - clamped) < 0.25) {
      st.pendingSeek = null;
    }
    audio.playbackRate = SPEEDS[st.speedIdx];
    if (ps.autoplay) {
      audio.play().catch(function () {});
    }
    syncPlayerUi(ps.sec);
  }

  function seekTo(sec, autoplay, clearHit, forceScroll) {
    const {audio} = els();
    if (!audio || !st.tracks.length) return;
    const dur = totalDuration();
    const clampedGlobal = (dur > 0) ? Math.min(Math.max(0, Number(sec) || 0), dur) : Math.max(0, Number(sec) || 0);
    const tgt = targetForSec(clampedGlobal);
    const shouldPlay = autoplay === true ? true : (autoplay === false ? false : !audio.paused);
    st.pendingSeek = {sec: clampedGlobal, autoplay: shouldPlay, at: Date.now()};
    st.idx = tgt.idx;
    if (tgt.idx !== st.loadedIdx) {
      st.loadedIdx = tgt.idx;
      st.switchingTrack = true;
      audio.src = st.tracks[tgt.idx].src;
      audio.load();
      audio.playbackRate = SPEEDS[st.speedIdx];
    } else if (audio.readyState >= 1) {
      applyPendingSeek();
    } else {
      audio.load();
    }
    syncPlayerUi(clampedGlobal);
    updateCursor(clampedGlobal, clearHit !== false, !!forceScroll);
  }

  function rowWindow(rows, idx) {
    const start = Number(rows[idx].dataset.sec);
    const end = idx + 1 < rows.length ? Number(rows[idx + 1].dataset.sec) : Infinity;
    return [start, end];
  }

  function highlightAnchorsForRange(start, end, cls, scrollFirst) {
    const anchors = Array.from(document.querySelectorAll('.minutes a.anchor'));
    anchors.forEach(function (a) { a.classList.remove(cls); });
    if (!anchors.length) return;
    let hits = anchors.filter(function (a) {
      const s = Number(a.dataset.sec);
      return s >= start && s < end;
    });
    if (!hits.length && scrollFirst) {
      let best = null, bestDiff = 9;
      anchors.forEach(function (a) {
        const d = Math.abs(Number(a.dataset.sec) - start);
        if (d < bestDiff) { bestDiff = d; best = a; }
      });
      if (best) hits = [best];
    }
    hits.forEach(function (a) { a.classList.add(cls); });
    if (scrollFirst && hits.length) {
      hits[0].scrollIntoView({behavior: 'smooth', block: 'nearest'});
    }
  }

  function syncPlayerUi(overrideSec) {
    const {play, time, seek, audio} = els();
    const cur = typeof overrideSec === 'number' ? overrideSec : globalTime();
    const dur = totalDuration();
    if (time) {
      const nextTime = fmt(cur) + ' / ' + (dur > 0 ? fmt(dur) : '--:--');
      if (time.textContent !== nextTime) time.textContent = nextTime;
    }
    if (seek && dur > 0) {
      const maxVal = Math.max(1, Math.ceil(dur));
      if (Number(seek.max) !== maxVal) seek.max = maxVal;
      if (!st.scrubbing) seek.value = Math.min(maxVal, cur);
    }
    if (play && audio) {
      const nextPlay = audio.paused ? '▶' : '⏸';
      if (play.textContent !== nextPlay) play.textContent = nextPlay;
    }
  }

  function findRowForSec(rows, sec, streaming) {
    if (!rows.length || sec === null || sec === undefined) return -1;
    // While streaming, if the playback cursor is ahead of what has been transcribed so far,
    // do not falsely clamp and highlight the last transcribed utterance.
    if (streaming) {
      const lastSec = Number(rows[rows.length - 1].dataset.sec);
      if (isFinite(lastSec) && sec > lastSec + 12) return -1;
    }
    let idx = -1;
    for (let i = 0; i < rows.length; i++) {
      if (Number(rows[i].dataset.sec) <= sec) idx = i;
      else break;
    }
    return idx < 0 ? 0 : idx;
  }

  function applyRowHighlights(box) {
    if (!box) return;
    const rows = Array.from(box.querySelectorAll('.src'));
    if (!rows.length) return;
    const streaming = box.classList.contains('streaming');
    const pi = (st.playingSec !== null && st.tracks.length) ? findRowForSec(rows, st.playingSec, streaming) : -1;
    const hi = st.hitSec !== null ? findRowForSec(rows, st.hitSec, false) : -1;
    rows.forEach(function (r, i) {
      r.classList.toggle('playing', i === pi);
      r.classList.toggle('hit', i === hi && i !== pi);
    });
  }

  function scrollRowIntoViewIfNeeded(box, row, force) {
    const rowTop = row.offsetTop;
    const rowBottom = rowTop + row.offsetHeight;
    const viewTop = box.scrollTop;
    const viewBottom = viewTop + box.clientHeight;
    const pad = Math.min(40, box.clientHeight / 4);
    if (!force && rowTop >= viewTop + pad && rowBottom <= viewBottom - pad) return;
    const target = Math.max(0, rowTop - box.clientHeight / 3);
    box.scrollTop = target;
    st.sourceScrollTop = target;
    st.sourceAtBottom = (box.scrollHeight - target - box.clientHeight) < 36;
  }

  function updateCursor(sec, clearHit, forceScroll) {
    const box = document.querySelector('#source');
    if (!box) return;
    const rows = Array.from(box.querySelectorAll('.src'));
    if (!rows.length) return;
    const idx = findRowForSec(rows, sec, box.classList.contains('streaming'));
    if (clearHit) {
      st.hitSec = null;
      document.querySelectorAll('a.anchor.hit').forEach(function (a) { a.classList.remove('hit'); });
    }
    if (idx < 0) {
      st.playingSec = sec;
      applyRowHighlights(box);
      return;
    }
    const active = rows[idx];
    const activeSec = Number(active.dataset.sec);
    const prevSec = st.playingSec;
    st.playingSec = activeSec;
    applyRowHighlights(box);
    if (activeSec !== prevSec || forceScroll) {
      if (st.follow || forceScroll) {
        scrollRowIntoViewIfNeeded(box, active, !!forceScroll);
      }
      const win = rowWindow(rows, idx);
      highlightAnchorsForRange(win[0], win[1], 'playing', false);
    }
  }

  function markCitedRows() {
    const box = document.querySelector('#source');
    if (!box) return;
    const rows = Array.from(box.querySelectorAll('.src'));
    if (!rows.length) return;
    const anchorSecs = Array.from(document.querySelectorAll('.minutes a.anchor'))
      .map(function (a) { return Number(a.dataset.sec); })
      .filter(function (n) { return !isNaN(n); });
    rows.forEach(function (r, i) {
      const win = rowWindow(rows, i);
      const cited = anchorSecs.some(function (s) { return s >= win[0] && s < win[1]; });
      r.classList.toggle('has-cite', cited);
      if (cited) r.title = '點擊定位摘要錨點並從此處播放 / Click to jump to summary anchor & play from here';
      else r.removeAttribute('title');
    });
  }

  function jump(a) {
    const fromPane = a.closest('#pm-pane-ask') ? 'pm-pane-ask' : 'pm-pane-minutes';
    if (isMobile()) setMobilePane('pm-pane-source', fromPane);
    const box = document.querySelector('#source');
    if (!box) return;
    const sec = Number(a.dataset.sec);
    document.querySelectorAll('a.anchor.hit').forEach(function (el) { el.classList.remove('hit'); });
    a.classList.add('hit');
    let hit = null;
    box.querySelectorAll('.src').forEach(function (row) {
      row.classList.remove('hit');
      if (Number(row.dataset.sec) <= sec && (!hit || Number(row.dataset.sec) >= Number(hit.dataset.sec))) hit = row;
    });
    if (!hit) hit = box.querySelector('.src');
    if (!hit) return;
    st.hitSec = Number(hit.dataset.sec);
    applyRowHighlights(box);
    scrollRowIntoViewIfNeeded(box, hit, true);
    if (!isMobile() && window.innerWidth < 900) box.scrollIntoView({behavior: 'smooth', block: 'center'});
    if (st.tracks.length) {
      const {audio} = els();
      seekTo(sec, audio ? !audio.paused : false, false, true);
    }
  }

  function jumpFromRowSec(sec) {
    const box = document.querySelector('#source');
    if (!box) return;
    const rows = Array.from(box.querySelectorAll('.src'));
    const idx = findRowForSec(rows, sec);
    if (idx < 0) return;
    const row = rows[idx];
    const win = rowWindow(rows, idx);
    highlightAnchorsForRange(win[0], win[1], 'hit', true);
    if (st.tracks.length) {
      // Seek player cursor to this utterance and play from here
      seekTo(win[0], true, true, true);
    } else {
      st.hitSec = win[0];
      applyRowHighlights(box);
      scrollRowIntoViewIfNeeded(box, row, true);
    }
  }

  function bindPlayerEvents() {
    const {audio} = els();
    if (!audio || audio.dataset.pmBound) return;
    audio.dataset.pmBound = '1';
    audio.addEventListener('loadedmetadata', function () {
      if (st.tracks.length > 1 && st.tracks[st.idx] && isFinite(audio.duration) && audio.duration > 0) {
        st.tracks[st.idx].dur = audio.duration;
        recomputeOffsets();
      }
      applyPendingSeek();
      syncPlayerUi();
    });
    audio.addEventListener('canplay', function () {
      applyPendingSeek();
      syncPlayerUi();
    });
    audio.addEventListener('seeked', function () {
      st.pendingSeek = null;
      st.switchingTrack = false;
      const cur = globalTime();
      syncPlayerUi(cur);
      updateCursor(cur, true, false);
    });
    audio.addEventListener('timeupdate', function () {
      if (st.pendingSeek && !audio.seeking && Date.now() - (st.pendingSeek.at || 0) > 2500) {
        st.pendingSeek = null;
      }
      if (st.scrubbing || st.pendingSeek || st.switchingTrack || audio.seeking) return;
      const cur = globalTime();
      if (st.cap > 0 && cur >= st.cap) { audio.pause(); syncPlayerUi(st.cap); return; }
      syncPlayerUi(cur);
      if (!audio.paused) updateCursor(cur, true, false);
    });
    audio.addEventListener('play', function () {
      if (st.pendingSeek) applyPendingSeek();
      const cur = globalTime();
      syncPlayerUi(cur);
      updateCursor(cur, true, false);
    });
    audio.addEventListener('playing', function () {
      const cur = globalTime();
      syncPlayerUi(cur);
      updateCursor(cur, true, false);
    });
    audio.addEventListener('pause', function () { syncPlayerUi(); });
    audio.addEventListener('ended', function () {
      if (st.idx + 1 < st.tracks.length) {
        const nextIdx = st.idx + 1;
        const nextSec = st.offsets[nextIdx] || 0;
        st.idx = nextIdx;
        st.loadedIdx = nextIdx;
        st.switchingTrack = true;
        st.pendingSeek = {sec: nextSec, autoplay: true, at: Date.now()};
        audio.src = st.tracks[nextIdx].src;
        audio.load();
        audio.playbackRate = SPEEDS[st.speedIdx];
        syncPlayerUi(nextSec);
        updateCursor(nextSec, true, false);
      } else {
        syncPlayerUi();
      }
    });
  }

  setInterval(function () {
    const {audio} = els();
    if (!audio || audio.paused || !st.tracks.length) return;
    if (st.pendingSeek && !audio.seeking && Date.now() - (st.pendingSeek.at || 0) > 2500) {
      st.pendingSeek = null;
    }
    if (st.scrubbing || st.pendingSeek || st.switchingTrack || audio.seeking) return;
    const cur = globalTime();
    if (st.cap > 0 && cur >= st.cap) { audio.pause(); syncPlayerUi(st.cap); return; }
    syncPlayerUi(cur);
    updateCursor(cur, true, false);
  }, 150);

  function checkExternalAudio() {
    const specEl = document.getElementById('pm-audio-spec');
    if (specEl && specEl.dataset.spec && specEl.dataset.spec !== st.lastSpec) {
      st.lastSpec = specEl.dataset.spec;
      try {
        const spec = JSON.parse(specEl.dataset.spec);
        if (spec.tracks && spec.tracks.length) loadTracks(spec.tracks, spec.title, spec.cap, false);
      } catch (_) {}
    }
    const grAudio = document.querySelector('#pm-upload-audio audio');
    if (grAudio && grAudio.src && grAudio.src !== st.capturedSrc && !grAudio.src.startsWith('blob:') && !st.blobUrl) {
      st.capturedSrc = grAudio.src;
      fetch(grAudio.src).then(function (r) { return r.ok ? r.blob() : null; }).then(function (blob) {
        if (!blob) return;
        if (st.blobUrl) URL.revokeObjectURL(st.blobUrl);
        st.blobUrl = URL.createObjectURL(blob);
        loadTracks([{src: st.blobUrl, dur: 0}], '已載入本機音訊（僅存於瀏覽器） / Local browser audio', 0, true);
      }).catch(function () {});
    }
  }

  function finishScrub(val) {
    if (!st.scrubbing) return;
    st.scrubbing = false;
    const sec = typeof val === 'number' && !isNaN(val) ? val : st.scrubSec;
    seekTo(sec, st.wasPlayingBeforeScrub, true, true);
  }

  document.addEventListener('pointerdown', function (e) {
    const t = e.target;
    if (!t) return;
    if (t.id === 'pm-pl-seek') {
      const {audio} = els();
      st.scrubbing = true;
      st.scrubSec = Number(t.value) || 0;
      st.wasPlayingBeforeScrub = !!(audio && !audio.paused);
      return;
    }
    const row = t.closest && t.closest('#source .src');
    if (row) {
      st.downRow = {sec: Number(row.dataset.sec), x: e.clientX, y: e.clientY, at: Date.now()};
    } else {
      st.downRow = null;
    }
  });
  document.addEventListener('pointerup', function (e) {
    if (st.scrubbing) {
      const {seek} = els();
      finishScrub(seek ? Number(seek.value) : st.scrubSec);
      return;
    }
    if (st.downRow) {
      const d = st.downRow;
      st.downRow = null;
      const moved = Math.hypot(e.clientX - d.x, e.clientY - d.y);
      const sel = window.getSelection ? window.getSelection().toString() : '';
      if (moved < 8 && !sel && !isNaN(d.sec)) {
        st.ignoreNextRowClick = true;
        setTimeout(function () { st.ignoreNextRowClick = false; }, 120);
        jumpFromRowSec(d.sec);
      }
    }
  });
  document.addEventListener('pointercancel', function () {
    if (st.scrubbing) finishScrub(st.scrubSec);
    st.downRow = null;
  });
  document.addEventListener('input', function (e) {
    if (e.target && e.target.id === 'pm-pl-seek') {
      const val = Number(e.target.value) || 0;
      if (st.scrubbing) {
        st.scrubSec = val;
        syncPlayerUi(val);
        updateCursor(val, true, true);
      } else {
        // Programmatic input or keyboard arrow keys on range slider
        const {audio} = els();
        seekTo(val, audio ? !audio.paused : false, true, true);
      }
    }
  });
  document.addEventListener('change', function (e) {
    const input = e.target;
    if (!input) return;
    if (input.id === 'pm-pl-seek') {
      const val = Number(input.value) || 0;
      if (st.scrubbing) {
        finishScrub(val);
      } else {
        const {audio} = els();
        seekTo(val, audio ? !audio.paused : false, true, true);
      }
      return;
    }
    if (input.type === 'file' && input.closest('#pm-upload-audio') && input.files && input.files[0]) {
      const f = input.files[0];
      if (st.blobUrl) URL.revokeObjectURL(st.blobUrl);
      st.blobUrl = URL.createObjectURL(f);
      st.capturedSrc = '';
      loadTracks([{src: st.blobUrl, dur: 0}], f.name + '（僅存於瀏覽器）', 0, true);
    }
  });
  document.addEventListener('click', function (e) {
    const mnav = e.target.closest && e.target.closest('#pm-mobile-nav .pm-mnav-btn');
    if (mnav) {
      setMobilePane(mnav.dataset.pane, null);
      return;
    }
    if (e.target.closest && e.target.closest('#pm-mob-back')) {
      if (st.mobBackPane) setMobilePane(st.mobBackPane, null);
      return;
    }
    if (isMobile()) {
      if (e.target.closest && e.target.closest('#pm-btn-summarize')) {
        setTimeout(function () { setMobilePane('pm-pane-minutes', null); }, 120);
      } else if (e.target.closest && e.target.closest('#pm-btn-hear, #pm-btn-hf-go, #pm-btn-pod-go')) {
        setTimeout(function () { setMobilePane('pm-pane-source', null); }, 150);
      }
    }
    const btn = e.target.closest && e.target.closest('#pm-pl-play, #pm-pl-speed, #pm-pl-follow');
    if (btn) {
      const {audio, speed, follow} = els();
      if (btn.id === 'pm-pl-play' && audio && st.tracks.length) {
        if (audio.paused) {
          if (st.pendingSeek) {
            st.pendingSeek.autoplay = true;
            applyPendingSeek();
          }
          audio.play().catch(function () {});
        } else {
          audio.pause();
        }
      } else if (btn.id === 'pm-pl-speed' && audio) {
        st.speedIdx = (st.speedIdx + 1) % SPEEDS.length;
        audio.playbackRate = SPEEDS[st.speedIdx];
        if (speed) speed.textContent = SPEEDS[st.speedIdx] + '×';
      } else if (btn.id === 'pm-pl-follow') {
        st.follow = !st.follow;
        if (follow) follow.classList.toggle('on', st.follow);
      }
      return;
    }
    const a = e.target.closest && e.target.closest('a.anchor');
    if (a) { jump(a); return; }
    const row = e.target.closest && e.target.closest('#source .src');
    if (row && !st.ignoreNextRowClick) {
      jumpFromRowSec(Number(row.dataset.sec));
    }
  });
  document.addEventListener('keydown', function (e) {
    if (e.key !== 'Enter') return;
    if (e.target.matches && e.target.matches('a.anchor')) { jump(e.target); return; }
    if (e.target.matches && e.target.matches('#source .src')) jumpFromRowSec(Number(e.target.dataset.sec));
  });

  document.addEventListener('scroll', function (e) {
    const t = e.target;
    if (t && t.id === 'source') {
      st.sourceScrollTop = t.scrollTop;
      st.sourceAtBottom = (t.scrollHeight - t.scrollTop - t.clientHeight) < 36;
    }
  }, true);

  function syncSourceDom() {
    const box = document.querySelector('#source');
    if (!box) return;
    const isNew = box !== st.lastSourceEl;
    const count = box.querySelectorAll('.src').length;
    if (isNew) {
      // Starting a fresh streaming transcript with fewer rows: clear stale cursor highlight from a prior run
      if (box.classList.contains('streaming') && count < st.lastRowCount) {
        const {audio} = els();
        if (!audio || audio.paused) {
          st.playingSec = null;
          st.hitSec = null;
        }
      }
      st.lastSourceEl = box;
      st.lastRowCount = count;
      if (count > 0) markMobileDot('pm-pane-source');
    }
    // Synchronously restore highlights BEFORE paint so streaming updates never flicker
    applyRowHighlights(box);
    markCitedRows();
    // Refresh seek max once transcript rows exist (fallback before audio metadata arrives)
    if (st.tracks.length) syncPlayerUi();
    if (isNew) {
      const {audio} = els();
      const isPlayingAudio = audio && !audio.paused;
      if (box.classList.contains('streaming') && !isPlayingAudio && st.sourceAtBottom && st.playingSec === null) {
        box.scrollTop = box.scrollHeight;
        st.sourceScrollTop = box.scrollTop;
      } else if (st.sourceScrollTop > 0) {
        box.scrollTop = st.sourceScrollTop;
      }
    }
  }

  const OBS_OPTS = {childList: true, subtree: true, attributes: true, attributeFilter: ['src', 'data-spec']};
  const obs = new MutationObserver(function () {
    obs.disconnect();
    try {
      bindPlayerEvents();
      checkExternalAudio();
      syncSourceDom();
      syncMobileChrome();
    } finally {
      obs.observe(document.documentElement, OBS_OPTS);
    }
  });
  obs.observe(document.documentElement, OBS_OPTS);
  window.addEventListener('DOMContentLoaded', function () { bindPlayerEvents(); syncSourceDom(); syncMobileChrome(); });
  window.addEventListener('resize', function () {
    const det = document.querySelector('.pm-notices-wrap');
    if (det && !isMobile()) det.setAttribute('open', '');
  });
})();
</script>
"""

PLAYER_BAR_HTML = """
<div id="pm-player-bar">
  <audio id="pm-player" preload="metadata"></audio>
  <div class="pm-pl-top">
    <button type="button" id="pm-pl-play" class="pm-pl-btn" title="播放 / 暫停">▶</button>
    <span id="pm-pl-time" class="pm-pl-time">0:00 / --:--</span>
    <input type="range" id="pm-pl-seek" class="pm-pl-seek" min="0" max="100" value="0" step="0.5">
    <button type="button" id="pm-pl-speed" class="pm-pl-chip" title="播放速度 / Speed">1×</button>
    <button type="button" id="pm-pl-follow" class="pm-pl-chip on" title="逐字稿自動跟隨播放游標 / Follow cursor">跟隨</button>
  </div>
  <div class="pm-pl-meta">
    <span id="pm-pl-title" class="pm-pl-title"></span>
    <span>點擊逐字稿或摘要時間膠囊可雙向定位與跳播</span>
  </div>
</div>
"""

MOBILE_NAV_HTML = """
<button type="button" id="pm-mob-back" class="pm-mob-back">← 返回摘要</button>
<nav id="pm-mobile-nav" aria-label="Mobile navigation">
  <button type="button" class="pm-mnav-btn active" data-pane="pm-pane-input"><span class="pm-mnav-ico">📥</span><span>輸入</span><i class="pm-mnav-dot"></i></button>
  <button type="button" class="pm-mnav-btn" data-pane="pm-pane-minutes"><span class="pm-mnav-ico">📝</span><span>摘要</span><i class="pm-mnav-dot"></i></button>
  <button type="button" class="pm-mnav-btn" data-pane="pm-pane-source"><span class="pm-mnav-ico">💬</span><span>原文</span><i class="pm-mnav-dot"></i></button>
  <button type="button" class="pm-mnav-btn" data-pane="pm-pane-ask"><span class="pm-mnav-ico">❓</span><span>提問</span><i class="pm-mnav-dot"></i></button>
</nav>
"""

HERO_HTML = """
<div class="pm-hero">
  <div class="pm-hero-top">
    <h1 class="pm-brand">Prime Minutes · 中文會議摘要</h1>
    <span class="pm-pill"><span class="pm-dot"></span>Prime6 v2 · LiteRT</span>
  </div>
  <p class="pm-sub">
    上傳或錄製會議音訊，或貼上逐字稿，取得依主題整理、附時間錨點的繁體中文（台灣）摘要；點擊時間膠囊即可對照原文。
    <span class="en">Topic-by-topic Traditional Chinese minutes with clickable time anchors and meeting Q&amp;A.</span>
  </p>
  <details class="pm-notices-wrap" open>
    <summary>⚠️ 8% 事實查核提醒 · 🔒 隱私與同意須知</summary>
    <div class="pm-notices">
      <div class="pm-notice warn">
        <strong>⚠️ 請務必對照原文 / Check every fact</strong> — 內部評測中約 <strong>8%</strong> 的陳述與逐字稿矛盾（數字、發言者、是否定案尤其需查核）。
      </div>
      <div class="pm-notice">
        <strong>🔒 隱私 / Privacy</strong> — 請先取得與會者同意，勿提交機密內容。音訊於 Hugging Face 伺服器處理，轉錄完成即刪除（詳見下方說明）。
      </div>
    </div>
  </details>
</div>
"""

ABOUT = """**格式 / Format**：一行一句 `[分:秒] S1: 內容`（或 `[時:分:秒]`；講者可省略）。簡體輸入會轉為台灣繁體。
超過約 29,500 tokens 的長會議會和手機版一樣分段撰寫再合併。
One utterance per line; a long meeting is written in parts and merged, as in the app.

**速度 / speed**：在 CPU 上執行，不消耗 ZeroGPU 額度；長會議需要數分鐘，一次處理一個請求。
*Runs on the CPU and uses no ZeroGPU quota; a long meeting takes several minutes, one request at a time.*

**音訊 / Audio**：與手機版相同的 X-ASR（中英）與 Nemotron-3 語者分離模型與參數，在 CPU 上執行，並套用自動音量增益與長靜音略過；中文與英文，上限 3 小時。
*Same X-ASR zh-en and Nemotron-3 diarization models and settings as the app, on the CPU, with automatic input gain
and long-silence skipping; Chinese and English, at most 3 hours. Decoding uses ffmpeg here and the Android decoder on
the phone, so transcripts can differ slightly.*

**隱私：處理什麼、何時刪除 / Privacy: what is processed and deleted**

- **音訊**（上傳或麥克風錄音）：在本 Space 的伺服器上解碼、轉錄並區分語者（語者只標 S1、S2，不辨識身分）。轉錄結束時刪除上傳檔與解碼暫存檔，失敗或中途離開也一樣。上傳後沒有按下轉錄的檔案，約 70 分鐘內自動清除。
  *Audio (upload or microphone) is decoded, transcribed and split by speaker on this Space's server; speakers are only numbered, never identified. The file and its decoded copy are deleted when transcription ends, also if it fails or you leave. A file uploaded but never transcribed is purged within about 70 minutes.*
- **逐字稿與文字**：上傳的 .txt 讀取後即刪除。逐字稿、重點時間、問題、摘要與回答不寫入檔案或資料庫，但**會暫留在伺服器記憶體**：處理佇列與模型的工作狀態，以及提問功能用的最近段落與向量快取（上限 512 筆，直到被新資料擠出或伺服器重啟）。其他訪客看不到。
  *An uploaded .txt is deleted once read. Transcripts, marked moments, questions, minutes and answers are not written to files or a database, but they **stay in server memory** for a while: the request queue, the model's working state, and a cache of recent passages and their vectors used by Ask (at most 512 entries, until pushed out or the server restarts). Other visitors are not shown them.*
- **記錄檔**：長度、耗時、人數等數字，以及程式錯誤訊息。本程式不用你的資料訓練模型，也不傳給其他服務。
  *Logs hold numbers (length, time, speaker count) and program error messages. This app does not train on your data or send it to another service.*
- Space 由 Hugging Face 代管，另適用其[隱私政策](https://huggingface.co/privacy)。 *Hugging Face hosts the Space; its privacy policy also applies.*

**資料集與 Podcast 瀏覽 / HF Datasets & Podcasts**
- **台灣語音資料集**：即時透過 Hugging Face Datasets Server 瀏覽 `OpenFormosa/parliament`（**CC-BY-NC-4.0**，台灣立法院 IVOD 議事錄音，源自 `disco-eth/WorldSpeech`）、`andybi7676/ntuml2021_long`（台大機器學習課程中英夾雜）與 `jchilling/taiwan-earnings-calls`（法說會，未標示授權，僅供預覽測試）。僅在按下轉錄時下載所選片段到暫存資料夾，轉錄完成立即刪除。
- **Podcast 搜尋**：使用公開的 iTunes Search API（無需金鑰）搜尋節目並解析 RSS 集數，音訊同樣僅下載到暫存資料夾並於轉錄結束後立即刪除；網址經 SSRF 安全檢查（阻擋內部 IP 與重新導向至內部網段）。

**和手機版的差異 / Difference from the app**：同一個模型檔、同一個 LiteRT 引擎（此處為 x86 CPU）與同一組 OpenCC 辭典；
取樣器與後處理以 Python 移植，輸出可能有少量不同。
*Same model files, same LiteRT engine (here on an x86 CPU) and same OpenCC dictionaries; sampler and post-processing
are a Python port, so outputs can differ slightly.*

[模型 / Model](https://huggingface.co/Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT) · OpenMDW-1.1 ·
base: nvidia/NVIDIA-Nemotron-3.5-Bolt-E4B"""

with gr.Blocks(title="Prime6 v2 會議摘要 / Meeting summarizer", delete_cache=(600, 3600), analytics_enabled=False) as demo:
    gr.HTML(HERO_HTML)
    status = gr.Markdown(elem_id="pm-status-bar", elem_classes=["pm-status"])
    with gr.Row(equal_height=False):
        with gr.Column(scale=5, elem_id="pm-pane-input", elem_classes=["pm-card", "pm-pane"]):
            with gr.Tabs():
                with gr.Tab("📝 逐字稿"):
                    example = gr.Dropdown(list(EXAMPLES), value=None, label="虛構範例 / Fictional examples")
                    box = gr.Textbox(label="逐字稿 / Transcript", lines=13, max_lines=20, max_length=tr.MAX_CHARS,
                                     placeholder="[0:00] S1: 好，我們開始今天的會議。\n[0:12] S2: 先報告上週進度。")
                    upload = gr.File(label="或上傳 .txt / Upload .txt", file_types=[".txt"], type="filepath")
                    marks = gr.Textbox(label="重點時間（可留空） / Marked moments (optional)",
                                       placeholder="12:30, 45:10", max_length=200)
                    go = gr.Button("產生摘要 / Summarize", variant="primary", elem_id="pm-btn-summarize")
                with gr.Tab("🎙️ 音訊"):
                    sound = gr.Audio(sources=["upload", "microphone"], type="filepath", elem_id="pm-upload-audio",
                                     label="會議音訊 / Meeting audio（中英，上限 3 小時 / zh-en, max 3h）")
                    gr.HTML('<div class="pm-hint">轉錄結果會自動填入「逐字稿」分頁並同步顯示於下方「原文 / Source」；'
                            '短音訊（少於 5 行）也會完整顯示轉錄文字，僅略過摘要。原始音訊於轉錄結束後立即刪除。'
                            '<br>Transcript appears in Source below and the Transcript tab (even for short clips &lt;5 lines); audio is deleted right after.</div>')
                    hear = gr.Button("轉錄並摘要 / Transcribe and summarize", variant="primary", elem_id="pm-btn-hear")
                with gr.Tab("🗂️ 語音集"):
                    hf_ds = gr.Dropdown(
                        choices=[(v.label, k) for k, v in hf_datasets.DATASETS.items()],
                        value="OpenFormosa/parliament",
                        label="資料集 / Taiwan speech dataset",
                    )
                    hf_desc = gr.HTML(value=_hf_desc_html("OpenFormosa/parliament"))
                    with gr.Row(elem_classes=["pm-inline-row"]):
                        hf_query = gr.Textbox(label="篩選關鍵字 / Filter", placeholder="例：社工 / 2025-10 / 3105", scale=3)
                        hf_load_btn = gr.Button("載入清單 / Load", variant="secondary", scale=1)
                    with gr.Row(elem_classes=["pm-inline-row"]):
                        hf_prev_btn = gr.Button("← 上一頁", variant="secondary", size="sm")
                        hf_next_btn = gr.Button("下一頁 →", variant="secondary", size="sm")
                    hf_item = gr.Dropdown(choices=[], value=None, label="選擇場次或錄音 / Select meeting or recording")
                    hf_item_info = gr.HTML()
                    hf_clip = gr.Radio(choices=list(HF_CLIP_OPTIONS), value="2 分鐘 / 2 min",
                                       label="片段長度 / Clip length")
                    hf_nav_status = gr.Markdown(elem_classes=["pm-nav-status"])
                    hf_go = gr.Button("下載、轉錄並摘要 / Fetch, transcribe & summarize", variant="primary", elem_id="pm-btn-hf-go")
                    hf_map = gr.State({})
                    hf_page = gr.State(0)
                    hf_temp = gr.State(None)
                with gr.Tab("🎧 Podcast"):
                    with gr.Row(elem_classes=["pm-inline-row"]):
                        pod_query = gr.Textbox(label="搜尋節目 / Search shows",
                                               placeholder="例：台灣科技 / 財經 / 新聞", scale=4)
                        pod_store = gr.Dropdown(choices=list(podcast.STORES), value=podcast.DEFAULT_COUNTRY,
                                                label="地區 / Store", scale=1)
                    pod_search_btn = gr.Button("搜尋 Podcast / Search", variant="secondary")
                    pod_series = gr.Dropdown(choices=[], value=None, label="選擇節目 / Select show")
                    with gr.Accordion("或直接輸入 RSS 網址 / Direct RSS feed URL", open=False):
                        with gr.Row(elem_classes=["pm-inline-row"]):
                            pod_rss = gr.Textbox(label="RSS URL", placeholder="https://example.com/feed.xml", scale=4)
                            pod_rss_btn = gr.Button("載入集數 / Load", variant="secondary", scale=1)
                    pod_ep = gr.Dropdown(choices=[], value=None, label="選擇單集 / Select episode")
                    pod_clip = gr.Radio(choices=list(POD_CLIP_OPTIONS), value="5 分鐘 / 5 min",
                                        label="片段長度 / Clip length")
                    pod_nav_status = gr.Markdown(elem_classes=["pm-nav-status"])
                    pod_go = gr.Button("下載、轉錄並摘要 / Fetch, transcribe & summarize", variant="primary", elem_id="pm-btn-pod-go")
                    pod_series_map = gr.State({})
                    pod_ep_map = gr.State({})
                    pod_temp = gr.State(None)
        with gr.Column(scale=7, elem_id="pm-pane-minutes", elem_classes=["pm-card", "pm-pane"]):
            gr.HTML('<div class="pm-section-head"><span class="pm-section-title">會議摘要 / Minutes</span>'
                    '<span class="pm-section-sub">繁體中文（台灣）· 點擊時間膠囊定位原文</span></div>')
            title = gr.Markdown(elem_classes=["pm-title"])
            minutes = gr.HTML(value=EMPTY_MINUTES)
    gr.HTML(value=PLAYER_BAR_HTML)
    player_spec = gr.HTML(value=_audio_spec_html(None), visible=True)
    with gr.Row(equal_height=False):
        with gr.Column(scale=5, elem_id="pm-pane-source", elem_classes=["pm-card", "pm-pane"]):
            gr.HTML('<div class="pm-section-head"><span class="pm-section-title">原文 / Source</span>'
                    '<span class="pm-section-sub">依語者分色 · 點擊發言可雙向定位摘要與音訊</span></div>')
            source = gr.HTML(value=EMPTY_SOURCE)
        with gr.Column(scale=7, elem_id="pm-pane-ask", elem_classes=["pm-card", "pm-pane"]):
            gr.HTML('<div class="pm-section-head"><span class="pm-section-title">提問 / Ask this meeting</span>'
                    '<span class="pm-section-sub">檢索逐字稿並附時間引用 / Grounded Q&amp;A</span></div>')
            with gr.Row(elem_classes=["pm-ask-row"]):
                question = gr.Textbox(label="問題 / Question", placeholder="電池供應有什麼問題？ / What is the battery supply issue?",
                                      max_length=500, scale=5)
                ask_button = gr.Button("回答 / Answer", variant="primary", scale=1)
            answer = gr.HTML(value=EMPTY_ANSWER)
    with gr.Accordion("說明與隱私 / About & Privacy", open=False, elem_classes=["pm-about"]):
        gr.Markdown(ABOUT)
    gr.HTML(value=MOBILE_NAV_HTML)

    def read_upload(path):
        if not path:
            return gr.update(), gr.skip()
        try:
            if os.path.getsize(path) > 4 * tr.MAX_CHARS:
                raise gr.Error("檔案過大 / File too large.")
            return Path(path).read_text(encoding="utf-8-sig", errors="replace"), None
        finally:
            discard(path)

    example.change(example_text, example, box, api_visibility="private")
    upload.upload(read_upload, upload, [box, upload], api_visibility="private")
    go.click(summarize, [box, marks], [title, minutes, source, status], concurrency_limit=1, concurrency_id="gpu",
             api_name="summarize")
    hear.click(transcribe, sound, [box, sound, source, status], concurrency_limit=1, concurrency_id="gpu",
               api_name="transcribe").success(summarize_after_asr, [box, marks], [title, minutes, source, status],
                                              concurrency_limit=1, concurrency_id="gpu", api_visibility="private")
    # HF Taiwan speech dataset navigator (browsing & downloading stay outside the CPU inference lock)
    hf_ds.change(hf_change_dataset, hf_ds, [hf_desc, hf_item, hf_map, hf_page, hf_item_info, hf_nav_status],
                 api_visibility="private")
    hf_load_btn.click(lambda d, q: hf_load(d, q, 0), [hf_ds, hf_query],
                      [hf_item, hf_map, hf_page, hf_item_info, hf_nav_status], api_visibility="private")
    hf_query.submit(lambda d, q: hf_load(d, q, 0), [hf_ds, hf_query],
                    [hf_item, hf_map, hf_page, hf_item_info, hf_nav_status], api_visibility="private")
    hf_prev_btn.click(lambda d, q, p: hf_load(d, q, max(0, (p or 0) - 1)), [hf_ds, hf_query, hf_page],
                      [hf_item, hf_map, hf_page, hf_item_info, hf_nav_status], api_visibility="private")
    hf_next_btn.click(lambda d, q, p: hf_load(d, q, (p or 0) + 1), [hf_ds, hf_query, hf_page],
                      [hf_item, hf_map, hf_page, hf_item_info, hf_nav_status], api_visibility="private")
    hf_item.change(hf_pick_item, [hf_item, hf_map], hf_item_info, api_visibility="private")
    hf_go.click(hf_fetch, [hf_ds, hf_item, hf_map, hf_clip], [hf_temp, player_spec, status], api_visibility="private") \
        .success(transcribe_temp, hf_temp, [box, source, status], concurrency_limit=1, concurrency_id="gpu",
                 api_visibility="private") \
        .success(summarize_after_asr, [box, marks], [title, minutes, source, status],
                 concurrency_limit=1, concurrency_id="gpu", api_visibility="private")
    # Podcast query & RSS episode navigator (browsing & downloading stay outside the CPU inference lock)
    pod_search_btn.click(pod_search, [pod_query, pod_store],
                         [pod_series, pod_series_map, pod_ep, pod_ep_map, pod_nav_status], api_visibility="private")
    pod_query.submit(pod_search, [pod_query, pod_store],
                     [pod_series, pod_series_map, pod_ep, pod_ep_map, pod_nav_status], api_visibility="private")
    pod_series.change(pod_select_series, [pod_series, pod_series_map],
                      [pod_rss, pod_ep, pod_ep_map, pod_nav_status], api_visibility="private")
    pod_rss_btn.click(pod_load_episodes, pod_rss, [pod_ep, pod_ep_map, pod_nav_status], api_visibility="private")
    pod_go.click(pod_fetch, [pod_ep, pod_ep_map, pod_clip], [pod_temp, player_spec, status], api_visibility="private") \
        .success(transcribe_temp, pod_temp, [box, source, status], concurrency_limit=1, concurrency_id="gpu",
                 api_visibility="private") \
        .success(summarize_after_asr, [box, marks], [title, minutes, source, status],
                 concurrency_limit=1, concurrency_id="gpu", api_visibility="private")
    ask_button.click(ask, [box, question], [answer, source], concurrency_limit=1, concurrency_id="gpu", api_name="ask")
    question.submit(ask, [box, question], [answer, source], concurrency_limit=1, concurrency_id="gpu",
                    api_visibility="private")

if __name__ == "__main__":
    demo.queue(max_size=20).launch(css=CSS, head=HEAD, max_file_size="1gb")
