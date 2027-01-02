"""Audio -> transcript with the app's own chain: X-ASR zh-en + Nemotron-3 diarization on LiteRT (CPU).

Model files are downloaded at start-up from their published repositories at the app's pinned revisions; nothing is
stored in this repository. Visitor audio is decoded into a temporary directory that is removed before returning."""
import hashlib
import json
import os
import select
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

from huggingface_hub import hf_hub_download

import asrpost

HERE = Path(__file__).parent
SRC = HERE / "audio_native"
REPO = "Luigi/primeminutes-nemo-litert"  # core/asr/AsrRegistry.kt, core/models/ModelManager.kt
_ASR = "7ac87f4bb4239e92cb8d37f64db6c544e8640a06"
FILES = {  # name: (revision, sha256)
    "xasr_punct_host.bin": (_ASR, "2fdfc8893a3e4f4308fd2dda5221d9b185e4bd6b3652c72659afa99d4bc69a92"),
    "xasr_punct_1920ms_q8.tflite": (_ASR, "cb739c2113e3347aba1761b6c190c9ae6a9e374e77c0519da61c81568db87e55"),
    "diar_host.bin": ("37d2f9c8056f3427af324d0c1fc7910c70b65375",
                      "5286c71593db47460a51d319605432d3103eaf1c4e99fbdebf53d5bf60e62c36"),
    "sortformer_int8_f380.tflite": ("693b752bd7a9e5128e174df09830aab5fceb8c22",
                                    "9aa577325f7258345e7f7ff407ebdb105d365f8e0383aa2da2d833a5d255a52f"),
}
# diarizer pre-encode matrix: one tensor of NVIDIA's own checkpoint, byte for byte the app's asset
NVIDIA = ("https://huggingface.co/nvidia/Nemotron-3-Diarization/resolve/52a432672732425e4c19765b9fec9b5810e6f4ba/"
          "model.safetensors")
TENSOR = "model.audio_tower.embedder.projection.weight"
PRE_SHA = "add02ccfa230d319e82b55a49e6e2b0ae3d01fb326621b10e04e5aa5dd03d651"
MAX_SECONDS = 3 * 3600
THREADS = int(os.environ.get("ASR_THREADS", "8"))
ASR_TIMEOUT_S = int(os.environ.get("ASR_TIMEOUT_S", "900"))


def _range(a, b):
    request = urllib.request.Request(NVIDIA, headers={"Range": f"bytes={a}-{b - 1}"})
    with urllib.request.urlopen(request, timeout=120) as r:
        if r.status != 206:
            raise RuntimeError("range request refused")
        return r.read()


def _pre_encode(path):
    if path.exists():
        with open(path, "rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() == PRE_SHA:
                return
    size = int.from_bytes(_range(0, 8), "little")
    a, b = json.loads(_range(8, 8 + size))[TENSOR]["data_offsets"]
    matrix = _range(8 + size + a, 8 + size + b)
    if hashlib.sha256(matrix).hexdigest() != PRE_SHA:
        raise RuntimeError("checksum mismatch: pre-encode matrix")
    path.write_bytes(matrix)


class Transcriber:
    def __init__(self, work=None):
        self.work = Path(work or tempfile.mkdtemp(prefix="asr-"))
        self.work.mkdir(parents=True, exist_ok=True)
        self.files = {}
        for name, (revision, sha) in FILES.items():
            path = Path(hf_hub_download(REPO, name, revision=revision))
            with open(path, "rb") as f:
                if hashlib.file_digest(f, "sha256").hexdigest() != sha:
                    raise RuntimeError(f"checksum mismatch: {name}")
            self.files[name] = path
        self.pre = self.work / "pre_encode_512x1024.f32"
        _pre_encode(self.pre)
        self.binary = self._build()

    def _build(self):
        import ai_edge_litert

        so = Path(ai_edge_litert.__file__).parent / "libLiteRt.so"
        out = self.work / "driver"
        nemo = SRC / "nemo"
        sources = [nemo / n for n in ("engine.cpp", "fusion.cpp", "litert_graph.cc", "diar_litert.cc",
                                      "diar_pre_encode.cc", "xasr_litert.cc", "xasr_host.cc", "kaldi_fbank.cpp",
                                      "diar_host.cc")] + [SRC / "driver.cpp"]
        # build_host_noggml.sh of the app
        subprocess.run(["g++", "-O3", "-march=native", "-std=c++17", "-w", "-DNEMO_HAVE_TOKEN_TIMES",
                        "-DNEMO_WITH_LITERT", "-DNEMO_LITERT_ENV_API", "-DNEMO_NO_GGML", f"-I{nemo}",
                        f"-I{nemo / 'hostxasr'}", f"-I{SRC}", f"-I{HERE / 'engine' / 'mfa' / 'third_party'}",
                        *map(str, sources), str(so), f"-Wl,-rpath,{so.parent}", "-lpthread", "-ldl", "-lm",
                        "-o", str(out)], check=True)
        return out

    def run(self, source):
        """Generator: ("progress", seconds done, seconds total) then ("done", transcript, info). The temporary
        directory with the decoded audio is removed when it ends; the caller removes `source`."""
        started = time.time()
        deadline = started + ASR_TIMEOUT_S
        with tempfile.TemporaryDirectory(prefix="job-", dir=self.work) as tmp:
            wav, out, err_log = Path(tmp) / "a.wav", Path(tmp) / "a.json", Path(tmp) / "err.log"
            decoded = subprocess.run(
                ["ffmpeg", "-nostdin", "-loglevel", "error", "-protocol_whitelist", "file,pipe", "-i", str(source),
                 "-map_metadata", "-1", "-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le",
                 "-t", str(MAX_SECONDS + 1), str(wav)],
                capture_output=True, timeout=900)
            if decoded.returncode or not wav.exists():
                raise ValueError("無法讀取音訊檔 / Could not decode this audio file.")
            total = (wav.stat().st_size - 44) / 32000
            if total > MAX_SECONDS:
                raise ValueError("音訊上限 3 小時 / At most 3 hours of audio.")
            if total < 0.3:
                raise ValueError("音訊太短（需至少 0.3 秒） / The audio is too short (< 0.3 s).")
            yield "progress", 0.0, total
            cmd = [str(self.binary), str(self.files["xasr_punct_host.bin"]), str(self.files["diar_host.bin"]),
                   str(wav), str(out), str(THREADS), str(self.files["xasr_punct_1920ms_q8.tflite"]),
                   str(self.files["sortformer_int8_f380.tflite"]), str(self.pre)]
            wall = speakers = 0
            frozen = []
            last_partial_t = 0.0
            last_partial_txt = ""
            with open(err_log, "wb") as err, \
                    subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=err, text=True) as p:
                done = False
                try:
                    while True:
                        remaining = deadline - time.time()
                        if remaining <= 0:
                            p.kill()
                            p.wait()
                            print(f"asr driver timed out after {ASR_TIMEOUT_S} s", file=sys.stderr, flush=True)
                            raise ValueError("轉錄逾時 / Transcription timed out.")
                        ready, _, _ = select.select([p.stdout], [], [], min(remaining, 1.0))
                        if not ready:
                            continue
                        row = p.stdout.readline()
                        if not row:
                            break
                        if row.startswith("live "):
                            msg = json.loads(row[5:])
                            frozen.extend(msg.get("add") or ())
                            fed_s = float(msg.get("fed", 0.0))
                            partial = asrpost.to_transcript(frozen + (msg.get("tail") or []))
                            now = time.time()
                            if partial and (partial != last_partial_txt) and (now - last_partial_t >= 0.3):
                                last_partial_t = now
                                last_partial_txt = partial
                                yield "partial", fed_s, total, partial
                            elif now - last_partial_t >= 1.5:
                                last_partial_t = now
                                yield "progress", fed_s, total
                            continue
                        parts = row.split()
                        if parts[:1] == ["fed"]:
                            yield "progress", float(parts[1]), total
                        elif parts[:1] == ["stats"]:
                            wall, speakers = float(parts[2]), int(parts[3])
                    done = True
                finally:
                    if not done:
                        p.kill()  # visitor left or an error: do not keep transcribing
            if p.returncode:
                tail = ""
                if err_log.exists():
                    tail = err_log.read_text(encoding="utf-8", errors="replace")[-1500:].strip()
                print(f"asr driver failed rc={p.returncode}: {tail}", file=sys.stderr, flush=True)
                raise ValueError("轉錄失敗 / Transcription failed.")
            segments = json.loads(out.read_text(encoding="utf-8", errors="replace"))
        info = {"audio_s": total, "asr_s": wall, "total_s": time.time() - started, "speakers": speakers}
        yield "done", asrpost.to_transcript(segments), info, segments
