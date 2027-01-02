"""Curated Hugging Face Taiwan (zh-TW) long-form speech dataset navigator.

Browses datasets lazily via the Hugging Face Datasets Server API and HfApi metadata so
nothing bulky is downloaded until a visitor selects a specific recording to transcribe.
All downloaded audio lives in a temporary directory removed right after ASR completes.
"""
from collections import defaultdict
from dataclasses import dataclass
import json
import shutil
import subprocess
import tempfile
import time
import urllib.parse
import urllib.request
from pathlib import Path

from huggingface_hub import HfApi

CACHE_TTL_S = 600
HTTP_TIMEOUT_S = 20
MAX_DOWNLOAD_BYTES = 150 * 1024 * 1024
DATASETS_SERVER = "https://datasets-server.huggingface.co"


@dataclass(frozen=True)
class DatasetInfo:
    id: str
    label: str
    license: str
    description: str
    kind: str  # "parliament" | "rows" | "files"
    split: str = "train"


DATASETS: dict[str, DatasetInfo] = {
    "OpenFormosa/parliament": DatasetInfo(
        id="OpenFormosa/parliament",
        label="OpenFormosa/parliament — 立法院委員會質詢（多語者）",
        license="CC-BY-NC-4.0",
        description="真實台灣立法院 IVOD 委員會質詢錄音，含多人對話、24 kHz 音質與人工逐字稿（來源 disco-eth/WorldSpeech）。",
        kind="parliament",
        split="train",
    ),
    "andybi7676/ntuml2021_long": DatasetInfo(
        id="andybi7676/ntuml2021_long",
        label="andybi7676/ntuml2021_long — 台大機器學習課程（中英夾雜）",
        license="未標示 / unlisted (from ky552/ML2021_ASR_ST)",
        description="台大李宏毅老師 2021 機器學習長篇講授錄音，適合測試台灣華語與英文術語夾雜辨識。",
        kind="rows",
        split="test",
    ),
    "jchilling/taiwan-earnings-calls": DatasetInfo(
        id="jchilling/taiwan-earnings-calls",
        label="jchilling/taiwan-earnings-calls — 台灣企業法說會（預覽）",
        license="未標示授權 / no license listed (preview only)",
        description="台灣上市櫃公司歷年法說會完整錄音（MP3）；請僅供測試預覽。",
        kind="files",
        split="train",
    ),
}


@dataclass(frozen=True)
class DatasetItem:
    item_id: str
    title: str
    meta: str
    snippet: str
    payload: dict

    def label(self) -> str:
        return f"{self.title}  ({self.meta})" if self.meta else self.title


_CACHE: dict[tuple, tuple[float, list[DatasetItem]]] = {}


def _cache_get(key):
    entry = _CACHE.get(key)
    if entry and time.time() - entry[0] < CACHE_TTL_S:
        return entry[1]
    return None


def _cache_set(key, value):
    _CACHE[key] = (time.time(), value)
    return value


def _get_json(url: str) -> dict:
    req = urllib.request.Request(url, headers={"User-Agent": "PrimeMinutes/1.0 (HF Space demo)"})
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT_S) as r:
        return json.loads(r.read().decode("utf-8", errors="replace"))


def _download_file(url: str, dest: Path, max_bytes: int = MAX_DOWNLOAD_BYTES):
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme not in ("http", "https"):
        raise ValueError("不支援的音訊網址 / Unsupported audio URL scheme.")
    req = urllib.request.Request(url, headers={"User-Agent": "PrimeMinutes/1.0 (HF Space demo)"})
    total = 0
    with urllib.request.urlopen(req, timeout=30) as r, open(dest, "wb") as f:
        while True:
            chunk = r.read(131072)
            if not chunk:
                break
            total += len(chunk)
            if total > max_bytes:
                raise ValueError("音檔超過大小上限 / Audio file exceeded size limit.")
            f.write(chunk)


def _fmt_dur(sec: float) -> str:
    s = max(0, int(round(sec)))
    m, s = divmod(s, 60)
    h, m = divmod(m, 60)
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def _list_parliament(info: DatasetInfo, page: int, query: str) -> list[DatasetItem]:
    page_size = 80
    offset = max(0, page) * page_size
    key = (info.id, offset)
    cached = _cache_get(key)
    if cached is None:
        qs = urllib.parse.urlencode({
            "dataset": info.id, "config": "default", "split": info.split,
            "offset": offset, "length": page_size,
        })
        data = _get_json(f"{DATASETS_SERVER}/rows?{qs}")
        groups: dict[str, list[dict]] = defaultdict(list)
        for item in data.get("rows", []):
            row = item.get("row") or {}
            sid = row.get("segment_id") or ""
            prefix = sid.rsplit("_seg", 1)[0] if "_seg" in sid else sid or f"row_{item.get('row_idx')}"
            audio_list = row.get("audio") or []
            audio_src = audio_list[0].get("src") if isinstance(audio_list, list) and audio_list else ""
            if not audio_src:
                continue
            groups[prefix].append({
                "segment_id": sid,
                "start_s": float(row.get("source_start_s") or 0.0),
                "end_s": float(row.get("source_end_s") or 0.0),
                "duration": float(row.get("duration") or 0.0),
                "date": str(row.get("session_date") or ""),
                "text": str(row.get("human_transcript") or row.get("text") or "").replace(" ", ""),
                "src": audio_src,
                "snr": float(row.get("snr") or 0.0),
            })
        items = []
        for prefix, segs in groups.items():
            segs.sort(key=lambda s: s["start_s"])
            total_dur = sum(s["duration"] for s in segs)
            dt = segs[0]["date"]
            avg_snr = sum(s["snr"] for s in segs) / max(1, len(segs))
            snippet = " ".join(s["text"] for s in segs[:2])[:140]
            items.append(DatasetItem(
                item_id=prefix,
                title=f"場次 {prefix}",
                meta=f"{dt} · {len(segs)} 段 · {_fmt_dur(total_dur)} · SNR {avg_snr:.0f} dB",
                snippet=snippet,
                payload={"kind": "parliament", "segments": segs, "date": dt, "total_dur": total_dur},
            ))
        items.sort(key=lambda x: (-x.payload["total_dur"], x.item_id))
        cached = _cache_set(key, items)
    q = (query or "").strip().lower()
    if not q:
        return cached
    return [it for it in cached if q in it.title.lower() or q in it.meta.lower() or q in it.snippet.lower()]


def _list_rows(info: DatasetInfo, page: int, query: str) -> list[DatasetItem]:
    page_size = 20
    offset = max(0, page) * page_size
    key = (info.id, offset)
    cached = _cache_get(key)
    if cached is None:
        qs = urllib.parse.urlencode({
            "dataset": info.id, "config": "default", "split": info.split,
            "offset": offset, "length": page_size,
        })
        data = _get_json(f"{DATASETS_SERVER}/rows?{qs}")
        items = []
        for entry in data.get("rows", []):
            row = entry.get("row") or {}
            audio_list = row.get("audio") or []
            audio_src = audio_list[0].get("src") if isinstance(audio_list, list) and audio_list else ""
            if not audio_src:
                continue
            path_name = str(row.get("path") or f"item-{entry.get('row_idx')}")
            text = str(row.get("transcription") or row.get("text") or "").replace(" ", "")
            items.append(DatasetItem(
                item_id=path_name,
                title=path_name,
                meta=f"row {entry.get('row_idx')}",
                snippet=text[:140],
                payload={"kind": "row", "src": audio_src, "row_idx": entry.get("row_idx")},
            ))
        cached = _cache_set(key, items)
    q = (query or "").strip().lower()
    if not q:
        return cached
    return [it for it in cached if q in it.title.lower() or q in it.snippet.lower()]


def _list_files(info: DatasetInfo, page: int, query: str) -> list[DatasetItem]:
    key = (info.id, "all_mp3")
    cached = _cache_get(key)
    if cached is None:
        api = HfApi()
        dinfo = api.dataset_info(info.id)
        mp3s = sorted(s.rfilename for s in (dinfo.siblings or []) if s.rfilename.lower().endswith(".mp3"))
        items = []
        for rf in mp3s:
            company, _, fname = rf.partition("/")
            title = f"{company} · {fname.removesuffix('.mp3')}" if fname else rf
            items.append(DatasetItem(
                item_id=rf,
                title=title,
                meta="MP3 完整法說會",
                snippet=rf,
                payload={"kind": "file", "rfilename": rf},
            ))
        cached = _cache_set(key, items)
    q = (query or "").strip().lower()
    filtered = cached if not q else [it for it in cached if q in it.title.lower() or q in it.item_id.lower()]
    per_page = 30
    start = max(0, page) * per_page
    return filtered[start:start + per_page]


def list_items(dataset_id: str, page: int = 0, query: str = "") -> list[DatasetItem]:
    info = DATASETS.get(dataset_id)
    if not info:
        raise ValueError(f"未知的資料集：{dataset_id}")
    if info.kind == "parliament":
        return _list_parliament(info, page, query)
    if info.kind == "rows":
        return _list_rows(info, page, query)
    if info.kind == "files":
        return _list_files(info, page, query)
    raise ValueError(f"Unsupported dataset kind: {info.kind}")


def playback_spec(dataset_id: str, item: DatasetItem, max_seconds: int | None = 120) -> dict:
    """Return a browser-playable track list (public HF URLs) for the live audio cursor."""
    info = DATASETS[dataset_id]
    kind = item.payload["kind"]
    cap = int(max_seconds) if max_seconds and max_seconds > 0 else 0
    if kind == "parliament":
        tracks, acc = [], 0.0
        for seg in item.payload["segments"]:
            dur = max(0.0, float(seg.get("duration") or 0.0))
            tracks.append({"src": seg["src"], "dur": dur})
            acc += dur
            if cap and acc >= cap + 5:
                break
        return {"title": f"{info.id} · {item.item_id}", "tracks": tracks, "cap": cap}
    if kind == "row":
        return {"title": f"{info.id} · {item.item_id}", "tracks": [{"src": item.payload["src"], "dur": 0}], "cap": cap}
    if kind == "file":
        quoted = urllib.parse.quote(item.payload["rfilename"], safe="/")
        url = f"https://huggingface.co/datasets/{info.id}/resolve/main/{quoted}"
        return {"title": f"{info.id} · {item.item_id}", "tracks": [{"src": url, "dur": 0}], "cap": cap}
    return {"title": item.title, "tracks": [], "cap": cap}


def _to_mp3(src_path: Path, out_path: Path, max_seconds: int | None):
    cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(src_path)]
    if max_seconds and max_seconds > 0:
        cmd += ["-t", str(int(max_seconds))]
    cmd += ["-vn", "-ac", "1", "-ar", "16000", "-c:a", "libmp3lame", "-b:a", "48k", str(out_path)]
    proc = subprocess.run(cmd, capture_output=True, timeout=180)
    if proc.returncode or not out_path.exists():
        raise ValueError("音訊轉檔失敗 / Could not convert audio.")


def fetch_audio(dataset_id: str, item: DatasetItem, max_seconds: int | None = 120) -> tuple[str, str]:
    """Download selected recording into a temp directory and trim to max_seconds.

    Returns (temp_audio_path, attribution_text). Caller is responsible for discarding temp_audio_path.
    """
    info = DATASETS[dataset_id]
    tmp_dir = Path(tempfile.mkdtemp(prefix="pm-hf-"))
    try:
        kind = item.payload["kind"]
        if kind == "parliament":
            segs = item.payload["segments"]
            parts = []
            acc = 0.0
            for idx, seg in enumerate(segs):
                seg_path = tmp_dir / f"seg_{idx:03d}.wav"
                _download_file(seg["src"], seg_path)
                parts.append(seg_path)
                acc += max(0.0, seg["duration"])
                if max_seconds and acc >= max_seconds + 5:
                    break
            if not parts:
                raise ValueError("此場次無可用音訊 / No audio segments available.")
            list_file = tmp_dir / "concat.txt"
            list_file.write_text(
                "\n".join("file '" + str(p).replace("'", "'\\''") + "'" for p in parts),
                encoding="utf-8",
            )
            out_path = tmp_dir / "clip.mp3"
            cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-f", "concat", "-safe", "0",
                   "-i", str(list_file)]
            if max_seconds and max_seconds > 0:
                cmd += ["-t", str(int(max_seconds))]
            cmd += ["-vn", "-ac", "1", "-ar", "16000", "-c:a", "libmp3lame", "-b:a", "48k", str(out_path)]
            proc = subprocess.run(cmd, capture_output=True, timeout=180)
            for p in parts:
                p.unlink(missing_ok=True)
            if proc.returncode or not out_path.exists():
                raise ValueError("音訊合併失敗 / Could not stitch segments.")
            attr = f"{info.id} · {item.item_id} ({item.payload.get('date', '')}, {info.license})"
            return str(out_path), attr

        if kind == "row":
            raw_path = tmp_dir / "raw.audio"
            _download_file(item.payload["src"], raw_path)
            out_path = tmp_dir / "clip.mp3"
            _to_mp3(raw_path, out_path, max_seconds)
            raw_path.unlink(missing_ok=True)
            attr = f"{info.id} · {item.item_id} ({info.license})"
            return str(out_path), attr

        if kind == "file":
            quoted = urllib.parse.quote(item.payload["rfilename"], safe="/")
            url = f"https://huggingface.co/datasets/{info.id}/resolve/main/{quoted}"
            raw_path = tmp_dir / "raw.mp3"
            _download_file(url, raw_path)
            out_path = tmp_dir / "clip.mp3"
            _to_mp3(raw_path, out_path, max_seconds)
            raw_path.unlink(missing_ok=True)
            attr = f"{info.id} · {item.payload['rfilename']} ({info.license})"
            return str(out_path), attr

        raise ValueError(f"Unsupported item kind: {kind}")
    except Exception:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        raise
