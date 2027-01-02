"""The app's LiteRT engine (engine/mfa, CPU only), compiled on the machine that runs it and called through ctypes."""
import ctypes
import os
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).parent / "engine"
BUILD = Path(tempfile.gettempdir()) / "mfa_build"
SOURCES = ("mfa_engine", "sampler", "decode_ctl", "i8_attn", "split_attn")


def litert_dir():
    import ai_edge_litert
    return Path(ai_edge_litert.__file__).parent


def cpus():
    """Cores this process may really use: affinity, further capped by the cgroup CPU quota."""
    n = len(os.sched_getaffinity(0))
    try:
        quota, period = Path("/sys/fs/cgroup/cpu.max").read_text().split()
        if quota != "max":
            n = min(n, max(1, int(int(quota) / int(period))))
    except OSError:
        pass
    return n


def build():
    so = BUILD / "libmfa.so"
    mfa_dir = HERE / "mfa"
    if so.exists():
        so_mtime = so.stat().st_mtime
        sources = [p for p in mfa_dir.iterdir() if p.suffix in (".cc", ".h")]
        if all(p.stat().st_mtime <= so_mtime for p in sources):
            return so
    BUILD.mkdir(parents=True, exist_ok=True)
    base = ["g++", "-std=c++17", "-O3", "-fexceptions", "-fopenmp", "-fPIC", "-march=native",
            f"-I{HERE / 'mfa'}", f"-I{HERE / 'mfa' / 'third_party'}"]
    objects = []
    for name in SOURCES:
        obj = BUILD / f"{name}.o"
        extra = ["-ffp-contract=off"] if name in ("sampler", "decode_ctl") else []  # as the app builds them
        subprocess.run(base + extra + ["-c", str(HERE / "mfa" / f"{name}.cc"), "-o", str(obj)], check=True)
        objects.append(str(obj))
    lib = litert_dir()
    subprocess.run(["g++", "-shared", "-fopenmp", *objects, f"-L{lib}", "-lLiteRt", f"-Wl,-rpath,{lib}", "-lpthread",
                    "-o", str(so)], check=True)
    return so


class Mfa:
    def __init__(self, model_dir, main_graph, embedder, per_layer_embedder, threads=0):
        self.lib = lib = ctypes.CDLL(str(build()))
        lib.mfa_open.restype = ctypes.c_void_p
        lib.mfa_open.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int, ctypes.c_int, ctypes.c_char_p]
        lib.mfa_step.restype = ctypes.POINTER(ctypes.c_float)
        lib.mfa_step.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
        lib.mfa_prefill.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_int), ctypes.c_int]
        lib.mfa_set_swa_snapshots.argtypes = [ctypes.c_void_p, ctypes.c_int]
        lib.mfa_vocab.argtypes = lib.mfa_reset.argtypes = lib.mfa_close.argtypes = [ctypes.c_void_p]
        self.threads = threads or min(cpus(), 16)
        self.handle = None
        self.max_ctx = 32768
        model_dir = Path(model_dir).resolve()
        self.graph = str(model_dir / main_graph)
        # the engine looks its side files up under the names they have inside the .litertlm
        self.work = tempfile.mkdtemp(prefix="mfa_")
        for name, source in (("auxiliary.tflite", "auxiliary.tflite"),
                             ("Section2_TFLiteModel_tf_lite_embedder.tflite", embedder),
                             ("Section3_TFLiteModel_tf_lite_per_layer_embedder.tflite", per_layer_embedder)):
            os.symlink(model_dir / source, os.path.join(self.work, name))

    def open(self, ctx=32768):
        """Open the single 32k engine handle once (about 20 s) and reuse it for summary, title and Ask.
        Split-cache graphs always allocate full 32k KV buffers; `ctx` bounds are enforced by the caller.
        Not thread safe: one request at a time."""
        if self.handle is None:
            handle = self.lib.mfa_open(self.work.encode(), self.graph.encode(), self.max_ctx, self.threads,
                                       os.path.join(self.work, "weights").encode())
            if not handle:
                raise RuntimeError("mfa_open failed")
            self.lib.mfa_set_swa_snapshots(handle, 4)  # prime6-v2-rc2.json: swa_snapshots = 4
            self.handle = handle
        return self.handle

    def reset(self, handle=None):
        """Clear fed history, drop SWA snapshots and zero int8 kv_scale_* buffers."""
        h = self.handle if handle is None else handle
        if h is not None:
            self.lib.mfa_reset(h)

    def prefill(self, handle, ids):
        if self.lib.mfa_prefill(handle, (ctypes.c_int * len(ids))(*ids), len(ids)) < 0:
            raise RuntimeError("mfa_prefill failed")

    def step(self, handle, token, pos):
        """Logits over the full vocabulary, valid until the next call (a ctypes array, no copy)."""
        p = self.lib.mfa_step(handle, token, pos)
        if not p:
            raise RuntimeError("mfa_step failed")
        return (ctypes.c_float * self.lib.mfa_vocab(handle)).from_address(ctypes.addressof(p.contents))
