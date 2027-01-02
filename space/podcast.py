"""Podcast search, RSS episode listing, and safe temporary audio download.

Stdlib-only port of Prime Minutes Android's `online/Podcast.kt`:
- iTunes Search API (no key) for podcast series
- xml.etree.ElementTree for RSS episodes (title, pubDate, itunes:duration, audio enclosure)
- SSRF-safe HTTP(S) fetching with redirect re-validation, timeouts, and size limits
"""
from dataclasses import dataclass
import ipaddress
import json
import re
import shutil
import socket
import subprocess
import tempfile
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

USER_AGENT = "PrimeMinutes/1.0 (HF Space demo)"
HTTP_TIMEOUT_S = 15
MAX_RSS_BYTES = 10 * 1024 * 1024       # 10 MB cap on RSS XML
MAX_AUDIO_BYTES = 200 * 1024 * 1024    # 200 MB cap on a single podcast download
DEFAULT_COUNTRY = "tw"
STORES = ("tw", "hk", "sg", "us", "jp", "gb")


@dataclass(frozen=True)
class PodcastSeries:
    title: str
    artist: str
    feed_url: str
    episode_count: int
    artwork_url: str = ""

    def label(self) -> str:
        cnt = f" ({self.episode_count} 集)" if self.episode_count else ""
        return f"{self.title} · {self.artist}{cnt}"


@dataclass(frozen=True)
class Episode:
    title: str
    audio_url: str
    published: str
    duration_text: str
    duration_raw: str = ""

    def label(self) -> str:
        parts = [self.title]
        if self.published:
            short = re.sub(r"^[A-Za-z]{3},\s*", "", self.published)
            short = re.sub(r"\s+\d{2}:\d{2}:\d{2}.*$", "", short).strip()
            if short:
                parts.append(short)
        if self.duration_text:
            parts.append(self.duration_text)
        return " · ".join(parts)


def format_duration(raw: str) -> str:
    t = (raw or "").strip()
    if not t:
        return ""
    if t.isdigit():
        secs = int(t)
        h, m, s = secs // 3600, (secs % 3600) // 60, secs % 60
        return f"{h}:{m:02d}:{s:02d}" if h > 0 else f"{m}:{s:02d}"
    return t


def validate_public_url(url: str) -> str:
    """Allow only http/https URLs whose resolved IPs are all globally routable (SSRF guard)."""
    u = (url or "").strip()
    parsed = urllib.parse.urlparse(u)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError("不支援的網址格式（僅限 http/https） / Only http:// or https:// URLs are allowed.")
    host = parsed.hostname
    if host.lower() in ("localhost", "ip6-localhost"):
        raise ValueError("禁止存取內部網路位址 / Private or loopback hosts are blocked.")
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    try:
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except socket.gaierror as e:
        raise ValueError(f"無法解析網域：{host} / Could not resolve host: {host}") from e
    if not infos:
        raise ValueError(f"無法解析網域：{host} / Could not resolve host: {host}")
    for info in infos:
        ip = ipaddress.ip_address(info[4][0])
        if (ip.is_private or ip.is_loopback or ip.is_link_local or ip.is_multicast
                or ip.is_reserved or ip.is_unspecified):
            raise ValueError("禁止存取內部網路位址 / Private or loopback hosts are blocked.")
    return u


class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        resolved = urllib.parse.urljoin(req.full_url, newurl)
        validate_public_url(resolved)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def _open(url: str, timeout: int = HTTP_TIMEOUT_S):
    validate_public_url(url)
    opener = urllib.request.build_opener(_SafeRedirectHandler())
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    return opener.open(req, timeout=timeout)


def _read_limited(resp, limit: int) -> bytes:
    chunks, total = [], 0
    while True:
        chunk = resp.read(65536)
        if not chunk:
            break
        total += len(chunk)
        if total > limit:
            raise ValueError(f"回應內容超過上限（{limit // (1024 * 1024)} MB） / Response exceeded size limit.")
        chunks.append(chunk)
    return b"".join(chunks)


def search_series(query: str, country: str = DEFAULT_COUNTRY, limit: int = 25) -> list[PodcastSeries]:
    q = (query or "").strip()
    if not q:
        raise ValueError("請輸入搜尋關鍵字 / Enter a search term first.")
    store = country.lower() if country and country.lower() in STORES else DEFAULT_COUNTRY
    params = urllib.parse.urlencode({
        "term": q, "media": "podcast", "entity": "podcast",
        "limit": max(1, min(limit, 50)), "country": store,
    })
    url = f"https://itunes.apple.com/search?{params}"
    with _open(url) as resp:
        data = json.loads(_read_limited(resp, MAX_RSS_BYTES).decode("utf-8", errors="replace"))
    out = []
    for o in data.get("results", []):
        feed = (o.get("feedUrl") or "").strip()
        if not feed or not feed.startswith(("http://", "https://")):
            continue
        out.append(PodcastSeries(
            title=(o.get("collectionName") or "Untitled").strip(),
            artist=(o.get("artistName") or "Unknown").strip(),
            feed_url=feed,
            episode_count=int(o.get("trackCount") or 0),
            artwork_url=(o.get("artworkUrl600") or o.get("artworkUrl100") or "").strip(),
        ))
    return out


def _local_tag(tag: str) -> str:
    return tag.rsplit("}", 1)[-1].lower() if tag else ""


def parse_rss(xml_bytes: bytes, limit: int = 30) -> list[Episode]:
    root = ET.fromstring(xml_bytes)
    episodes = []
    for elem in root.iter():
        if _local_tag(elem.tag) != "item":
            continue
        title = pub = dur = audio = ""
        for child in elem:
            name = _local_tag(child.tag)
            if name == "title" and not title:
                title = (child.text or "").strip()
            elif name == "pubdate" and not pub:
                pub = (child.text or "").strip()
            elif name == "duration" and not dur:
                dur = (child.text or "").strip()
            elif name == "enclosure" and not audio:
                etype = (child.attrib.get("type") or "").lower()
                eurl = (child.attrib.get("url") or "").strip()
                if etype.startswith("audio/") and eurl.startswith(("http://", "https://")):
                    audio = eurl
        if audio:
            episodes.append(Episode(
                title=title or "Untitled Episode",
                audio_url=audio,
                published=pub,
                duration_text=format_duration(dur),
                duration_raw=dur,
            ))
            if len(episodes) >= limit:
                break
    return episodes


def fetch_episodes(feed_url: str, limit: int = 30) -> list[Episode]:
    with _open(feed_url) as resp:
        raw = _read_limited(resp, MAX_RSS_BYTES)
    try:
        return parse_rss(raw, limit=limit)
    except ET.ParseError as e:
        raise ValueError("RSS 格式無法解析 / Could not parse this RSS feed.") from e


def download_episode(audio_url: str, max_seconds: int | None = None,
                     max_bytes: int = MAX_AUDIO_BYTES) -> str:
    """Download an episode audio enclosure to a temp file; optionally trim to max_seconds via ffmpeg."""
    validate_public_url(audio_url)
    parsed = urllib.parse.urlparse(audio_url)
    ext = Path(parsed.path).suffix.lower()
    if ext not in (".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".flac"):
        ext = ".mp3"
    tmp_dir = Path(tempfile.mkdtemp(prefix="pm-pod-"))
    raw_path = tmp_dir / f"episode{ext}"
    total = 0
    try:
        with _open(audio_url, timeout=30) as resp, open(raw_path, "wb") as f:
            while True:
                chunk = resp.read(131072)
                if not chunk:
                    break
                total += len(chunk)
                if total > max_bytes:
                    raise ValueError(
                        f"音檔超過下載上限（{max_bytes // (1024 * 1024)} MB） / Audio exceeded download limit."
                    )
                f.write(chunk)
        if not max_seconds or max_seconds <= 0:
            return str(raw_path)
        trimmed = tmp_dir / "trimmed.mp3"
        proc = subprocess.run(
            ["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", str(raw_path),
             "-t", str(int(max_seconds)), "-vn", "-ac", "1", "-ar", "16000",
             "-c:a", "libmp3lame", "-b:a", "48k", str(trimmed)],
            capture_output=True, timeout=180,
        )
        raw_path.unlink(missing_ok=True)
        if proc.returncode or not trimmed.exists():
            raise ValueError("無法裁剪 Podcast 音檔 / Could not trim podcast audio.")
        return str(trimmed)
    except Exception:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        raise
