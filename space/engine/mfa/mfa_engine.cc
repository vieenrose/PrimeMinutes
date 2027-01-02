// mfa_engine.cc - see mfa_engine.h. Base: the maintainer's Prime6 engine (HF Luigi/Prime6-mfa-engine
// @ 280605e5, src/mfa_engine.cc, split-cache layout + SWA ring + .ids scatter), plus Prime Minutes' full
// sampler (sampler.h), reset(), per_token_kv() and the SWA guard for mask-layout graphs (marked "PM:").
// The model protocol is unchanged from the upstream driver:
//   - the cache length is the magic number 32003 in the graph, replaced at load by `ctx`;
//   - token -> embedder -> embeddings, token -> per-layer embedder -> PLE;
//   - prefill_128: positions start.., causal bool mask, param_tensor = [start, start+n, start+n];
//   - the int8 KV caches are inputs AND outputs of both signatures, one buffer each, in place;
//   - the last prompt token is fed by the first decode step.
#include "mfa_engine.h"

#include <fcntl.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <sched.h>
#include <sys/system_properties.h>
#endif

#include <dirent.h>

#include <algorithm>
#include <map>
#include <random>
#include <stdexcept>
#include <thread>

#include "../weight_cache.h"
#include "i8_attn.h"
#include "logit_rec.h"
#include "replay.h"
#include "split_attn.h"
#include "litert/c/litert_common.h"
#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_custom_op_kernel.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_environment_options.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_opaque_options.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"
#include "litert/c/litert_tensor_buffer_requirements.h"

namespace mfa {
namespace {

[[noreturn]] void fail(const std::string& what) { throw std::runtime_error(what); }
#define ENSURE(x)                                                                              \
    do {                                                                                       \
        LiteRtStatus s_ = (x);                                                                 \
        if (s_ != kLiteRtStatusOk) fail(std::string(#x) + " -> " + std::to_string((int)s_)); \
    } while (0)

// Pins the calling thread to the upper-tier cores (max frequency above the lowest tier). The
// XNNPACK pool and the OpenMP team are created from this thread and inherit the mask; left to the
// scheduler, a 4-thread decode lands partly on the little cores (Note10+: 3.2 vs 12.5 tok/s).
// MFA_NO_PIN=1 disables it. Android only (no affinity API on iOS).
void pin_upper_cores() {
#ifdef __ANDROID__
    { char v[8] = {0}; __system_property_get("debug.primeminutes.nopin", v); if (getenv("MFA_NO_PIN") || v[0] == '1') return; }
    long f[64]; int n = 0; long lo = 0;
    for (; n < 64; ++n) {
        char path[96]; snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", n);
        FILE* fp = fopen(path, "r"); if (!fp) break;
        if (fscanf(fp, "%ld", &f[n]) != 1) f[n] = 0;
        fclose(fp);
        if (n == 0 || f[n] < lo) lo = f[n];
    }
    cpu_set_t cs; CPU_ZERO(&cs); int k = 0;
    for (int c = 0; c < n; ++c) if (f[c] > lo) { CPU_SET(c, &cs); ++k; }
    if (k > 0) sched_setaffinity(0, sizeof cs, &cs);
#endif
}

double now_s() { timeval tv; gettimeofday(&tv, nullptr); return tv.tv_sec + tv.tv_usec * 1e-6; }

LiteRtOpaqueOptions cpu_options(int threads, const std::string& cache) {
    char toml[1024]; int off = 0;
    if (threads > 0) off += snprintf(toml + off, sizeof toml - off, "num_threads = %d\n", threads);
    if (!cache.empty()) off += snprintf(toml + off, sizeof toml - off, "weight_cache_file_path = \"%s\"\n", cache.c_str());
    if (off <= 0) return nullptr;
    char* payload = strdup(toml);
    LiteRtOpaqueOptions oo = nullptr;
    if (LiteRtCreateOpaqueOptions("xnnpack", payload, [](void* p) { free(p); }, &oo) != kLiteRtStatusOk) {
        free(payload);
        return nullptr;
    }
    return oo;
}

// Private writable mapping: the runtime rewrites the magic cache length inside a few constant
// buffers at load (a read-only mapping crashes it). Untouched pages stay file-backed.
struct Mapping {
    void* p = MAP_FAILED; size_t n = 0;
    explicit Mapping(const std::string& path) {
        int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) fail("cannot open " + path);
        struct stat st; fstat(fd, &st); n = st.st_size;
        p = mmap(nullptr, n, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        close(fd);
        if (p == MAP_FAILED) fail("mmap " + path);
    }
    ~Mapping() { if (p != MAP_FAILED) munmap(p, n); }
};

// backend: 0 CPU (XNNPACK, the default and the only one the weight cache serves), 1 GPU, 2 NPU.
// NPU keeps the CPU as the fallback for ops it cannot take. GPU runs the GPU variant of the reader
// (no fused int8 attention op) wholly on ML Drift, with LiteRT-LM's options: the KV caches and the
// param tensor are external tensors kept in GPU storage buffers, fp32 activations (fp16 drifts to
// English on short prompts), and the constant tensors shared between prefill and decode (7.7 ->
// 1.7 GB peak on a Note10+).
const char* kGpuOptions =
    "precision = 2\n"
    "enable_infinite_float_capping = true\n"
    "external_tensors_mode = false\n"
    "external_tensor_patterns = [\"kv_cache_\", \"param_tensor\"]\n"
    "buffer_storage_tensor_patterns = [\"kv_cache_c_\", \"kv_cache_\", \"param_tensor\"]\n"
    "hint_fully_delegated_to_single_delegate = true\n"
    "enable_constant_tensors_sharing = true\n"
    "madvise_original_shared_tensors = true\n";

// fused: 0 no custom op, 1 voxsum.i8_attention, 2 voxsum.split_attn (int8 KV split-cache graph).
LiteRtOptions make_options(int threads, const std::string& cache, int fused, int attn_threads, int backend = 0) {
    LiteRtOptions opts;
    ENSURE(LiteRtCreateOptions(&opts));
    int hw = kLiteRtHwAcceleratorCpu;
    if (backend == 1) hw = kLiteRtHwAcceleratorGpu;
    if (backend == 2) hw |= kLiteRtHwAcceleratorNpu;
    ENSURE(LiteRtSetOptionsHardwareAccelerators(opts, static_cast<LiteRtHwAccelerators>(hw)));
    if (backend == 1) {
        LiteRtOpaqueOptions go = nullptr;
        ENSURE(LiteRtCreateOpaqueOptions("gpu_options", strdup(kGpuOptions), [](void* p) { free(p); }, &go));
        ENSURE(LiteRtAddOpaqueOptions(opts, go));
    }
    if (LiteRtOpaqueOptions oo = cpu_options(threads, cache)) ENSURE(LiteRtAddOpaqueOptions(opts, oo));
    if (fused == 1) {
        LiteRtCustomOpKernel k; void* ud = nullptr;
        i8_attn_kernel(attn_threads > 0 ? attn_threads : threads, &k, &ud);
        ENSURE(LiteRtAddCustomOpKernelOption(opts, "voxsum.i8_attention", 1, &k, ud));
    } else if (fused == 2) {
        LiteRtCustomOpKernel k; void* ud = nullptr;
        split_attn_kernel(attn_threads > 0 ? attn_threads : threads, &k, &ud);
        ENSURE(LiteRtAddCustomOpKernelOption(opts, "voxsum.split_attn", 1, &k, ud));
    }
    return opts;
}

struct Sig {
    LiteRtParamIndex index = 0;
    std::vector<std::string> in_names, out_names;
    std::vector<LiteRtTensorBuffer> in, out;
    int in_idx(const std::string& n) const {
        for (size_t i = 0; i < in_names.size(); ++i) if (in_names[i] == n) return (int)i;
        return -1;
    }
    int out_idx(const std::string& n) const {
        for (size_t i = 0; i < out_names.size(); ++i) if (out_names[i] == n) return (int)i;
        return -1;
    }
};

struct Model {
    LiteRtEnvironment env;
    std::unique_ptr<Mapping> map;
    LiteRtModel model = nullptr;
    LiteRtOptions opts = nullptr;
    LiteRtCompiledModel cm = nullptr;
    std::map<std::string, Sig> sigs;
    std::map<std::string, LiteRtTensorBuffer>* shared;   // the KV caches, by name
    std::vector<LiteRtTensorBuffer> owned;
    bool gpu;

    Model(LiteRtEnvironment e, const std::string& path, int threads, const std::string& cache,
          int fused, std::map<std::string, LiteRtTensorBuffer>* kv, const std::vector<std::string>& only,
          int backend = 0)
        : env(e), map(new Mapping(path)), shared(kv), gpu(backend == 1) {
        ENSURE(LiteRtCreateModelFromBuffer(env, map->p, map->n, &model));
        opts = make_options(threads, cache, fused, 0, backend);
        ENSURE(LiteRtCreateCompiledModel(env, model, opts, &cm));
        LiteRtParamIndex n = 0;
        ENSURE(LiteRtGetNumModelSignatures(model, &n));
        for (LiteRtParamIndex si = 0; si < n; ++si) {
            LiteRtSignature sig; ENSURE(LiteRtGetModelSignature(model, si, &sig));
            const char* key = nullptr; ENSURE(LiteRtGetSignatureKey(sig, &key));
            if (!only.empty() && std::find(only.begin(), only.end(), std::string(key)) == only.end()) continue;
            Sig s; s.index = si;
            LiteRtParamIndex nin = 0, nout = 0;
            ENSURE(LiteRtGetNumSignatureInputs(sig, &nin));
            ENSURE(LiteRtGetNumSignatureOutputs(sig, &nout));
            for (LiteRtParamIndex i = 0; i < nin; ++i) {
                const char* nm = nullptr; ENSURE(LiteRtGetSignatureInputName(sig, i, &nm));
                s.in_names.push_back(nm);
                s.in.push_back(buffer(sig, si, i, true, nm));
            }
            for (LiteRtParamIndex i = 0; i < nout; ++i) {
                const char* nm = nullptr; ENSURE(LiteRtGetSignatureOutputName(sig, i, &nm));
                s.out_names.push_back(nm);
                s.out.push_back(buffer(sig, si, i, false, nm));
            }
            sigs[key] = s;
        }
    }
    ~Model() {
        for (auto b : owned) LiteRtDestroyTensorBuffer(b);
        if (cm) LiteRtDestroyCompiledModel(cm);
        if (opts) LiteRtDestroyOptions(opts);
        if (model) LiteRtDestroyModel(model);
    }

    LiteRtTensorBuffer buffer(LiteRtSignature sig, LiteRtParamIndex si, LiteRtParamIndex ti, bool in, const char* name) {
        // kv_scale_*: per-(head, token) scales of the int8 split-cache graph, shared like the caches.
        const bool is_kv = shared && (!strncmp(name, "kv_cache_", 9) || !strncmp(name, "kv_scale_", 9));
        // GPU: one cache per layer, made from the output requirements (only they offer a GPU
        // buffer type) and left unbound as an input; a host-memory cache round trip corrupts it.
        if (is_kv && gpu && in) return nullptr;
        if (is_kv) {
            auto it = shared->find(name);
            if (it != shared->end()) return it->second;
        }
        LiteRtTensor t;
        ENSURE(in ? LiteRtGetSignatureInputTensorByIndex(sig, ti, &t) : LiteRtGetSignatureOutputTensorByIndex(sig, ti, &t));
        LiteRtRankedTensorType tt; ENSURE(LiteRtGetRankedTensorType(t, &tt));
        LiteRtTensorBufferRequirements req;
        ENSURE(in ? LiteRtGetCompiledModelInputBufferRequirements(cm, si, ti, &req)
                  : LiteRtGetCompiledModelOutputBufferRequirements(cm, si, ti, &req));
        size_t bytes = 0; ENSURE(LiteRtGetTensorBufferRequirementsBufferSize(req, &bytes));
        LiteRtTensorBufferType bt = kLiteRtTensorBufferTypeHostMemory;
        int nt = 0;
        if (gpu && LiteRtGetNumTensorBufferRequirementsSupportedBufferTypes(req, &nt) == kLiteRtStatusOk && nt > 0)
            ENSURE(LiteRtGetTensorBufferRequirementsSupportedTensorBufferType(req, 0, &bt));
        LiteRtTensorBuffer b;
        ENSURE(LiteRtCreateManagedTensorBuffer(env, bt, &tt, bytes, &b));
        void* p; ENSURE(LiteRtLockTensorBuffer(b, &p, kLiteRtTensorBufferLockModeWrite));
        memset(p, 0, bytes); LiteRtUnlockTensorBuffer(b);
        owned.push_back(b);
        if (is_kv) (*shared)[name] = b;
        return b;
    }
    // a consumer input now reads another signature's output: free the buffer allocated for it
    void release(LiteRtTensorBuffer b) {
        auto it = std::find(owned.begin(), owned.end(), b);
        if (it != owned.end()) { LiteRtDestroyTensorBuffer(b); owned.erase(it); }
    }
    Sig& sig(const std::string& k) {
        auto it = sigs.find(k); if (it == sigs.end()) fail("no signature " + k); return it->second;
    }
    void run(Sig& s) { ENSURE(LiteRtRunCompiledModel(cm, s.index, s.in.size(), s.in.data(), s.out.size(), s.out.data())); }
    // Dimensions of a named input or output of a signature.
    std::vector<int> dims(const Sig& s, const std::string& name, bool in) {
        LiteRtSignature sig; ENSURE(LiteRtGetModelSignature(model, s.index, &sig));
        LiteRtTensor t;
        ENSURE(in ? LiteRtGetSignatureInputTensor(sig, name.c_str(), &t)
                  : LiteRtGetSignatureOutputTensor(sig, name.c_str(), &t));
        LiteRtRankedTensorType tt; ENSURE(LiteRtGetRankedTensorType(t, &tt));
        return std::vector<int>(tt.layout.dimensions, tt.layout.dimensions + tt.layout.rank);
    }
};

// First run: building the XNNPACK weight cache maps each finished step back while the original
// weights stay resident (cold E4B peaked at 4.5 GB on a Reno7). A compile-only pass builds it while
// a thread drops the cache file's pages from this process; the engine then loads warm.
void drop_mapped_pages(const std::string& path) {
    char want[4096];
    if (!realpath(path.c_str(), want)) return;
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) return;
    char line[4608];
    while (fgets(line, sizeof line, f)) {
        unsigned long a, b; char perms[8]; int off = 0;
        if (sscanf(line, "%lx-%lx %7s %*s %*s %*s %n", &a, &b, perms, &off) < 3 || !off) continue;
        char* name = line + off; name[strcspn(name, "\n")] = 0;
        if (perms[3] == 's' && !strcmp(name, want)) madvise((void*)a, b - a, MADV_DONTNEED);
    }
    fclose(f);
}

// The embedder and per-layer-embedder tables are lookup tables: a token reads a few rows, but the
// pages read stay resident (0.84 GB of PLE table for E4B; more of it resident as the vocabulary seen
// grows). Their private read-only mappings are clean, so dropping them loses nothing: a later lookup
// reads the page back from the page cache. Upstream fork commit bd9d499 (E4B peak 2.97 -> 2.65 GB on
// a Reno7, same output and speed). Older Prime Minutes fix: the same idea, once, for shared mappings above.
struct Range { void* a; size_t n; };
std::vector<Range> clean_ranges(const std::string& path) {
    std::vector<Range> out;
    char want[4096];
    if (!realpath(path.c_str(), want)) return out;
    FILE* f = fopen("/proc/self/smaps", "r");
    if (!f) return out;
    char line[4608];
    Range cur{nullptr, 0}; bool match = false;
    while (fgets(line, sizeof line, f)) {
        unsigned long a, b; char perms[8]; int off = 0;
        if (sscanf(line, "%lx-%lx %7s %*s %*s %*s %n", &a, &b, perms, &off) >= 3 && off) {
            char* name = line + off; name[strcspn(name, "\n")] = 0;
            match = perms[0] == 'r' && perms[3] == 'p' && !strcmp(name, want);
            cur = {(void*)a, (size_t)(b - a)};
        } else if (match && !strncmp(line, "Private_Dirty:", 14) && atol(line + 14) == 0) {
            out.push_back(cur);
        }
    }
    fclose(f);
    return out;
}

void build_weight_cache(LiteRtEnvironment env, const std::string& path, int threads, const std::string& cache,
                        int fused = 1) {
    std::lock_guard<std::mutex> one(weight_cache::build_lock());
    if (weight_cache::ready(cache)) return;   // built meanwhile by another load (Ask, the benchmark)
    weight_cache::Build b(cache);
    if (!b.has_room(path)) fail("no room for the weight cache " + cache);
    std::atomic<bool> done{false};
    std::thread reclaim([&] { while (!done) { drop_mapped_pages(b.tmp()); usleep(200 * 1000); } });
    try {
        Mapping map(path);
        LiteRtModel model; ENSURE(LiteRtCreateModelFromBuffer(env, map.p, map.n, &model));
        LiteRtOptions opts = make_options(threads, b.tmp(), fused, 0);
        LiteRtCompiledModel cm; ENSURE(LiteRtCreateCompiledModel(env, model, opts, &cm));
        LiteRtDestroyCompiledModel(cm);
        LiteRtDestroyOptions(opts);
        LiteRtDestroyModel(model);
    } catch (...) {
        done = true; reclaim.join();
        throw;
    }
    done = true; reclaim.join();
    if (!b.commit()) fail("cannot store the weight cache " + cache);
}

void* lockw(LiteRtTensorBuffer b) { void* p; ENSURE(LiteRtLockTensorBuffer(b, &p, kLiteRtTensorBufferLockModeWrite)); return p; }
const void* lockr(LiteRtTensorBuffer b) { void* p; ENSURE(LiteRtLockTensorBuffer(b, &p, kLiteRtTensorBufferLockModeRead)); return p; }
void unlock(LiteRtTensorBuffer b) { LiteRtUnlockTensorBuffer(b); }
size_t bytes_of(LiteRtTensorBuffer b) { size_t n = 0; LiteRtGetTensorBufferSize(b, &n); return n; }

constexpr int T = 128;                        // prefill_128 block

// Signature keys of a .tflite, without compiling it.
std::vector<std::string> sig_keys(LiteRtEnvironment env, const std::string& path) {
    std::vector<std::string> out;
    Mapping map(path);
    LiteRtModel model; ENSURE(LiteRtCreateModelFromBuffer(env, map.p, map.n, &model));
    LiteRtParamIndex n = 0; ENSURE(LiteRtGetNumModelSignatures(model, &n));
    for (LiteRtParamIndex i = 0; i < n; ++i) {
        LiteRtSignature sig; ENSURE(LiteRtGetModelSignature(model, i, &sig));
        const char* key = nullptr; ENSURE(LiteRtGetSignatureKey(sig, &key)); out.push_back(key);
    }
    LiteRtDestroyModel(model);
    return out;
}

// Input names of one signature of a .tflite, without compiling it.
std::vector<std::string> sig_inputs(LiteRtEnvironment env, const std::string& path, const std::string& want) {
    std::vector<std::string> out;
    Mapping map(path);
    LiteRtModel model; ENSURE(LiteRtCreateModelFromBuffer(env, map.p, map.n, &model));
    LiteRtParamIndex n = 0; ENSURE(LiteRtGetNumModelSignatures(model, &n));
    for (LiteRtParamIndex i = 0; i < n; ++i) {
        LiteRtSignature sig; ENSURE(LiteRtGetModelSignature(model, i, &sig));
        const char* key = nullptr; ENSURE(LiteRtGetSignatureKey(sig, &key));
        if (want != key) continue;
        LiteRtParamIndex nin = 0; ENSURE(LiteRtGetNumSignatureInputs(sig, &nin));
        for (LiteRtParamIndex j = 0; j < nin; ++j) {
            const char* nm = nullptr; ENSURE(LiteRtGetSignatureInputName(sig, j, &nm)); out.push_back(nm);
        }
    }
    LiteRtDestroyModel(model);
    return out;
}

bool exists(const std::string& p) { struct stat st; return stat(p.c_str(), &st) == 0 && st.st_size > 0; }

// First file of `names` present in dir (the Prime Minutes section names, then the export names).
std::string pick(const std::string& dir, std::initializer_list<const char*> names) {
    for (const char* n : names) if (exists(dir + "/" + n)) return dir + "/" + n;
    return dir + "/" + *names.begin();
}

// The auxiliary model of a split-cache export (RoPE tables, masks, cache update): a .tflite whose
// name contains "aux" (auxiliary.tflite, or a Section<N>_..._aux... section). Empty if none.
std::string find_aux(const std::string& dir) {
    std::string out;
    if (DIR* d = opendir(dir.c_str())) {
        while (dirent* e = readdir(d)) {
            std::string n = e->d_name;
            if (n.find("aux") != std::string::npos && n.size() > 7 && n.substr(n.size() - 7) == ".tflite") { out = dir + "/" + n; break; }
        }
        closedir(d);
    }
    return out;
}

// Consumer input `in` of signature c reads producer output `out` of signature p (zero copy).
void wire_out(Model& cm, Sig& c, const std::string& in, Sig& p, const std::string& out) {
    const int i = c.in_idx(in), j = p.out_idx(out);
    if (i < 0 || j < 0) fail("bind: no " + in + " / " + out);
    if (bytes_of(p.out[j]) < bytes_of(c.in[i])) fail("bind: producer smaller than consumer " + in);
    cm.release(c.in[i]); c.in[i] = p.out[j];
}
// Two inputs (of one model or two) share one buffer: the second reads what is written to the first.
void wire_in(Model& m2, Sig& s2, const std::string& n2, Sig& s1, const std::string& n1) {
    const int i = s2.in_idx(n2), j = s1.in_idx(n1);
    if (i < 0 || j < 0) fail("share: no " + n2 + " / " + n1);
    if (bytes_of(s1.in[j]) < bytes_of(s2.in[i])) fail("share: buffer too small " + n2);
    m2.release(s2.in[i]); s2.in[i] = s1.in[j];
}

}  // namespace

struct Engine::Impl {
    LiteRtEnvironment env = nullptr;
    std::vector<char> magic;
    std::map<std::string, LiteRtTensorBuffer> kv;
    std::unique_ptr<Model> emb, ple, lm;
    Sig *es = nullptr, *ps = nullptr, *pf = nullptr, *dc = nullptr;
    int iE, iP, iPos, iM, iPar, dE, dP, dPos, dM, dPar, dL;
    size_t hid = 0, ple_n = 0, C = 0, vocab = 0;
    std::vector<float> e, pl, logits;
    std::vector<int> fed;   // tokens whose keys and values are in the cache, by position
    std::unique_ptr<Replay> rp;   // PM: MFA_REPLAY_DIR (replay.h): recorded logits instead of the model
    std::unique_ptr<LogitRecorder> rec;   // PM: Gate B (logit_rec.h): the raw logits of every step, written to a file
    int swa_guard = 0;   // PM: SWA ring of a mask-layout graph (the split graph's C_swa is found at load)
    std::vector<Range> tables;   // the embedder tables' clean pages, dropped every 8 lookups
    int n_embed = 0;

    // Split-cache stock graph (litert-torch export_hf --split_cache): the main model reads the caches
    // and returns this block's K/V slices; the auxiliary model makes the RoPE tables and the masks and
    // writes the slices into the caches (the sliding-window ring included). Batched embedders.
    // Per block: embedder, per-layer embedder, rope, mask, main, cache update.
    bool split = false;
    bool split8 = false;                          // int8 KV split graph (voxsum.split_attn): the engine
                                                  // writes the slices, no aux cache update
    int TS = 0;                                   // prefill block of the split graph
    std::unique_ptr<Model> aux;
    // One int8 cache write: kv_slice output -> kv_cache + kv_scale (K: cache (1,KV,C,d), slice (1,KV,TS,d);
    // V: cache (1,KV,d,C), slice (1,KV,d,TS)).
    struct KvW { int out; bool k; LiteRtTensorBuffer cache, scale; int KV, d, TS, C; };
    struct Step { Sig *emb, *ple, *rope, *mask, *main, *upd; int tok, pos, ts, valid, logits = -1;
                  std::vector<KvW> kvw; };
    Step sp{}, sd{};                              // prefill_TS, decode
    int C_swa = 0;                                // sliding-window cache size (0 if none / non-split)
    int swa_snaps_cap = 0;                        // MFA_SWA_SNAPS (default 0, clamped 0..16)
    struct SwaBuf { LiteRtTensorBuffer buf; size_t bytes; };
    std::vector<SwaBuf> swa_bufs;                 // SWA kv_cache_{k,v}_* and kv_scale_{k,v}_*
    struct SwaSnap { int pos = 0; std::vector<uint8_t> blob; };
    std::vector<SwaSnap> swa_snaps;               // ordered by pos ascending
    size_t swa_blob_bytes = 0;
    // Reduced output vocabulary (rewrite_lmhead.py): the decode graph returns K logits for the token ids in
    // kidx (file MAIN.ids: int32 full vocab V, then the K ids); step_split scatters them into a full-size
    // buffer whose other entries stay at -inf, so callers keep seeing V logits.
    std::vector<int32_t> kidx;

    // n real tokens at positions start.. (the cache write skips the padding).
    void split_run(Step& s, int n, int start) {
        emb->run(*s.emb); ple->run(*s.ple); aux->run(*s.rope); aux->run(*s.mask);
        lm->run(*s.main);
        if (s.upd) { aux->run(*s.upd); return; }
        for (auto& w : s.kvw) {
            const float* sl = (const float*)lockr(s.main->out[w.out]);
            int8_t* c = (int8_t*)lockw(w.cache);
            float* sc = (float*)lockw(w.scale);
            (w.k ? split_kv_write_k : split_kv_write_v)(sl, w.KV, w.TS, w.d, n, start, c, sc, w.C);
            unlock(w.scale); unlock(w.cache); unlock(s.main->out[w.out]);
        }
    }
    // Fill tokens / positions / valid flags of a block of n real tokens padded to width w.
    void split_inputs(Step& s, const int* toks, int n, int w, int start) {
        int32_t* tk = (int32_t*)lockw(s.emb->in[s.tok]);
        for (int t = 0; t < w; ++t) tk[t] = t < n ? toks[t] : 0;
        unlock(s.emb->in[s.tok]);
        int32_t* pos = (int32_t*)lockw(s.rope->in[s.pos]);
        for (int t = 0; t < w; ++t) pos[t] = std::min<int>(start + t, (int)C - 1);
        unlock(s.rope->in[s.pos]);
        *(int32_t*)lockw(s.mask->in[s.ts]) = start; unlock(s.mask->in[s.ts]);
        uint8_t* v = (uint8_t*)lockw(s.mask->in[s.valid]);
        for (int t = 0; t < w; ++t) v[t] = t < n;
        unlock(s.mask->in[s.valid]);
    }
    void init_swa_snaps(int full_C) {
        const char* ev = getenv("MFA_SWA_SNAPS");   // fallback; Engine::set_swa_snapshots (the model card) overrides
        swa_snaps_cap = ev ? clamp_swa_snaps(atoi(ev)) : 0;
        for (const auto& w : sp.kvw) {
            if (w.C > 0 && w.C < full_C && (C_swa == 0 || w.C < C_swa)) C_swa = w.C;
        }
        if (C_swa == 0 && sd.mask) {
            const int ml = sd.mask->out_idx("mask_local");
            if (ml >= 0) {
                const int c_loc = (int)(bytes_of(sd.mask->out[ml]) / 4) - 1;
                if (c_loc > 0 && c_loc < full_C) C_swa = c_loc;
            }
        }
        if (C_swa <= 0) return;
        for (const auto& w : sp.kvw) {
            if (w.C != C_swa) continue;
            swa_bufs.push_back({w.cache, bytes_of(w.cache)});
            swa_bufs.push_back({w.scale, bytes_of(w.scale)});
        }
        for (const auto& b : swa_bufs) swa_blob_bytes += b.bytes;
        if (!swa_bufs.empty() && swa_snaps_cap > 0)
            fprintf(stderr, "split: SWA-%d snapshots enabled (cap=%d, %.2f MB/snap, %zu buffers)\n",
                    C_swa, swa_snaps_cap, swa_blob_bytes / (1024.0 * 1024.0), swa_bufs.size());
    }
    // PM: the snapshot cap at run time (0..16; 0 drops every snapshot).
    void set_swa_snaps_cap(int n) {
        swa_snaps_cap = clamp_swa_snaps(n);
        while ((int)swa_snaps.size() > swa_snaps_cap) swa_snaps.erase(swa_snaps.begin());
    }
    void invalidate_swa_snaps_after(int max_pos) {
        if (max_pos < 0) { swa_snaps.clear(); return; }
        swa_snaps.erase(std::remove_if(swa_snaps.begin(), swa_snaps.end(),
                                       [max_pos](const SwaSnap& s) { return s.pos > max_pos; }),
                        swa_snaps.end());
    }
    void save_swa_snap(int pos) {
        if (swa_snaps_cap <= 0 || C_swa <= 0 || swa_bufs.empty() || swa_blob_bytes == 0) return;
        SwaSnap* dst = nullptr;
        for (auto& s : swa_snaps) if (s.pos == pos) { dst = &s; break; }
        if (!dst) {
            if ((int)swa_snaps.size() >= swa_snaps_cap) swa_snaps.erase(swa_snaps.begin());
            swa_snaps.push_back({pos, std::vector<uint8_t>(swa_blob_bytes)});
            dst = &swa_snaps.back();
        } else {
            dst->blob.resize(swa_blob_bytes);
        }
        size_t off = 0;
        for (const auto& b : swa_bufs) {
            const void* src = lockr(b.buf);
            memcpy(dst->blob.data() + off, src, b.bytes);
            unlock(b.buf);
            off += b.bytes;
        }
        std::sort(swa_snaps.begin(), swa_snaps.end(),
                  [](const SwaSnap& a, const SwaSnap& b) { return a.pos < b.pos; });
    }
    int find_best_swa_snap(int max_pos) const {
        int best = -1;
        for (const auto& s : swa_snaps) if (s.pos <= max_pos && s.pos > best) best = s.pos;
        return best;
    }
    bool restore_swa_snap(int pos) {
        const SwaSnap* src = nullptr;
        for (const auto& s : swa_snaps) if (s.pos == pos) { src = &s; break; }
        if (!src || src->blob.size() != swa_blob_bytes) return false;
        size_t off = 0;
        for (const auto& b : swa_bufs) {
            void* dst = lockw(b.buf);
            memcpy(dst, src->blob.data() + off, b.bytes);
            unlock(b.buf);
            off += b.bytes;
        }
        return true;
    }

    int rewinds = 0;   // PM: times the SWA guard sent a request back to a snapshot or to 0
    int resolve_prefix_reuse(const int* ids, int n) {
        if (getenv("MFA_NO_REUSE")) {
            fed.clear();
            invalidate_swa_snaps_after(-1);
            return 0;
        }
        int reuse = 0;
        while (reuse < (int)fed.size() && reuse < n - 1 && fed[reuse] == ids[reuse]) ++reuse;
        // In split mode, SWA layers are C_swa-slot ring buffers. If fed exceeded C_swa and the new
        // prefix diverges before fed.size() - 1, SWA slots [reuse - C_swa + 1 .. reuse - 1] were
        // overwritten by later tokens; restore an aligned SWA snapshot <= reuse if available, else
        // reset to 0.
        const int ring = split && C_swa > 0 ? C_swa : swa_guard;   // PM: also a declared ring (set_swa_guard)
        if (ring > 0 && (int)fed.size() > ring && reuse < (int)fed.size() - 1) {
            ++rewinds;
            const int snap_pos = find_best_swa_snap(reuse);
            if (snap_pos > 0 && restore_swa_snap(snap_pos)) {
                reuse = snap_pos;
                fed.resize(reuse);
                invalidate_swa_snaps_after(reuse);
                return reuse;
            }
            fed.clear();
            invalidate_swa_snaps_after(-1);
            return 0;
        }
        if (reuse < (int)fed.size()) {
            fed.resize(reuse);
            invalidate_swa_snaps_after(reuse);
        }
        return reuse;
    }

    bool prefill_split(const std::vector<int>& ids, int from, int to, const std::atomic<bool>* stop) {
        for (int start = from; start < to; start += TS) {
            if (stop && stop->load()) return false;
            const int n = std::min(TS, to - start);
            for (auto& r : tables) madvise(r.a, r.n, MADV_DONTNEED);
            split_inputs(sp, ids.data() + start, n, TS, start);
            split_run(sp, n, start);
            const int next_pos = start + n;
            fed.assign(ids.begin(), ids.begin() + next_pos);
            if (C_swa > 0 && swa_snaps_cap > 0 && next_pos > 0 && next_pos % C_swa == 0)
                save_swa_snap(next_pos);
        }
        fed.assign(ids.begin(), ids.begin() + to);
        return true;
    }
    const float* step_split(int tok, int pos) {
        if ((++n_embed & 7) == 0) for (auto& r : tables) madvise(r.a, r.n, MADV_DONTNEED);
        split_inputs(sd, &tok, 1, 1, pos);
        split_run(sd, 1, pos);
        fed.resize(pos); fed.push_back(tok);
        const float* L = (const float*)lockr(sd.main->out[sd.logits]);
        if (!kidx.empty()) {
            const size_t K = kidx.size();
            for (size_t k = 0; k < K; ++k) logits[kidx[k]] = L[k];
            unlock(sd.main->out[sd.logits]);
            return logits.data();
        }
        unlock(sd.main->out[sd.logits]);   // host memory: valid until the next run
        return L;
    }
    // Wire one step: shared token / position / valid buffers, producer outputs bound to consumers.
    void split_wire(Step& s) {
        s.tok = s.emb->in_idx("token_ids");
        if (s.tok < 0) fail("split: embedder has no token_ids");
        wire_in(*ple, *s.ple, "token_ids", *s.emb, "token_ids");
        wire_in(*aux, *s.mask, "input_tokens", *s.emb, "token_ids");
        s.pos = s.rope->in_idx("input_pos");
        if (s.upd) wire_in(*aux, *s.upd, "input_pos", *s.rope, "input_pos");
        s.ts = s.mask->in_idx("time_step"); s.valid = s.mask->in_idx("valid_mask");
        if (s.pos < 0 || s.ts < 0 || s.valid < 0) fail("split: rope/mask inputs not found");
        if (s.upd) wire_in(*aux, *s.upd, "valid_mask", *s.mask, "valid_mask");
        wire_out(*lm, *s.main, "embeddings", *s.emb, "embeddings");
        wire_out(*lm, *s.main, "per_layer_embeddings", *s.ple, "embeddings");
        for (auto& o : s.rope->out_names) wire_out(*lm, *s.main, o, *s.rope, o);
        for (auto& o : s.mask->out_names) wire_out(*lm, *s.main, o, *s.mask, o);
        for (auto& o : s.main->out_names) {
            if (o.compare(0, 9, "kv_slice_")) continue;
            if (s.upd) { wire_out(*aux, *s.upd, o, *s.main, o); continue; }
            // int8 graph: kv_slice_{k,v}_L -> kv_cache_{k,v}_L + kv_scale_{k,v}_L, written by the engine.
            const std::string L = o.substr(9);
            KvW w{};
            w.out = s.main->out_idx(o); w.k = L[0] == 'k';
            auto c = kv.find("kv_cache_" + L), sc = kv.find("kv_scale_" + L);
            if (c == kv.end() || sc == kv.end()) fail("split8: no cache or scale for " + o);
            w.cache = c->second; w.scale = sc->second;
            const std::vector<int> cdim = lm->dims(*s.main, "kv_cache_" + L, true), odim = lm->dims(*s.main, o, false);
            if (cdim.size() != 4 || odim.size() != 4) fail("split8: rank of " + o);
            w.KV = cdim[1];
            if (w.k) { w.C = cdim[2]; w.d = cdim[3]; w.TS = odim[2]; if (odim[3] != w.d) fail("split8: d of " + o); }
            else     { w.d = cdim[2]; w.C = cdim[3]; w.TS = odim[3]; if (odim[2] != w.d) fail("split8: d of " + o); }
            if (odim[1] != w.KV || bytes_of(w.cache) < (size_t)w.KV * w.C * w.d ||
                bytes_of(w.scale) < (size_t)w.KV * w.C * 4 || bytes_of(s.main->out[w.out]) < (size_t)w.KV * w.TS * w.d * 4)
                fail("split8: sizes of " + o);
            s.kvw.push_back(w);
        }
        if (s.upd) for (size_t i = 0; i < s.upd->out_names.size(); ++i) {   // in place: the caches are the outputs
            auto it = kv.find(s.upd->out_names[i]);
            if (it == kv.end()) fail("split: cache update output " + s.upd->out_names[i] + " is not a cache");
            s.upd->out[i] = it->second;
        }
    }

    ~Impl() {
        aux.reset(); lm.reset(); ple.reset(); emb.reset();
        if (env) LiteRtDestroyEnvironment(env);
    }

    void embed(int tok) {
        if ((++n_embed & 7) == 0) for (auto& r : tables) madvise(r.a, r.n, MADV_DONTNEED);
        *(int32_t*)lockw(es->in[0]) = tok; unlock(es->in[0]); emb->run(*es);
        memcpy(e.data(), lockr(es->out[0]), hid * 4); unlock(es->out[0]);
        *(int32_t*)lockw(ps->in[0]) = tok; unlock(ps->in[0]); ple->run(*ps);
        memcpy(pl.data(), lockr(ps->out[0]), ple_n * 4); unlock(ps->out[0]);
    }

    // Stops between chunks when *stop is set (a long prefill on E4B takes seconds); `fed` always
    // matches what the cache holds, so the next request reuses the chunks already done.
    bool prefill(const std::vector<int>& ids, int from, int to, const std::atomic<bool>* stop = nullptr) {
        if (rp) { fed.assign(ids.begin(), ids.begin() + to); return true; }   // PM: replay, no model
        if (split) return prefill_split(ids, from, to, stop);
        for (int start = from; start < to; start += T) {
            if (stop && stop->load()) return false;
            const int n = std::min(T, to - start);
            float* E = (float*)lockw(pf->in[iE]); float* P = (float*)lockw(pf->in[iP]);
            memset(E, 0, bytes_of(pf->in[iE])); memset(P, 0, bytes_of(pf->in[iP]));
            for (int t = 0; t < n; ++t) {
                embed(ids[start + t]);
                memcpy(E + (size_t)t * hid, e.data(), hid * 4); memcpy(P + (size_t)t * ple_n, pl.data(), ple_n * 4);
            }
            unlock(pf->in[iE]); unlock(pf->in[iP]);
            int32_t* pos = (int32_t*)lockw(pf->in[iPos]); memset(pos, 0, T * 4);
            for (int t = 0; t < n; ++t) pos[t] = start + t;
            unlock(pf->in[iPos]);
            uint8_t* M = (uint8_t*)lockw(pf->in[iM]); memset(M, 0, (size_t)T * C);
            for (int t = 0; t < n; ++t) memset(M + (size_t)t * C, 1, std::min<size_t>(start + t + 1, C));
            unlock(pf->in[iM]);
            int32_t* par = (int32_t*)lockw(pf->in[iPar]); memset(par, 0, bytes_of(pf->in[iPar]));
            par[0] = start; par[1] = start + n; par[2] = start + n; unlock(pf->in[iPar]);
            lm->run(*pf);
            fed.assign(ids.begin(), ids.begin() + start + n);
        }
        fed.assign(ids.begin(), ids.begin() + to);
        return true;
    }

    const float* step(int tok, int pos) {
        if (rp) { fed.resize(pos); fed.push_back(tok); return rp->next(tok, pos); }   // PM: replay, no model
        if (split) return step_split(tok, pos);
        embed(tok);
        memcpy(lockw(dc->in[dE]), e.data(), hid * 4); unlock(dc->in[dE]);
        memcpy(lockw(dc->in[dP]), pl.data(), ple_n * 4); unlock(dc->in[dP]);
        *(int32_t*)lockw(dc->in[dPos]) = pos; unlock(dc->in[dPos]);
        uint8_t* M = (uint8_t*)lockw(dc->in[dM]); memset(M, 0, C); memset(M, 1, pos + 1); unlock(dc->in[dM]);
        int32_t* par = (int32_t*)lockw(dc->in[dPar]); memset(par, 0, bytes_of(dc->in[dPar]));
        par[0] = pos; par[1] = pos + 1; par[2] = pos + 1; unlock(dc->in[dPar]);
        lm->run(*dc);
        fed.resize(pos); fed.push_back(tok);
        const float* L = (const float*)lockr(dc->out[dL]);
        if (logits.empty()) { unlock(dc->out[dL]); return L; }   // host memory: valid until the next run
        memcpy(logits.data(), L, vocab * 4);   // GPU buffer: the mapping ends at unlock
        unlock(dc->out[dL]);
        return logits.data();
    }
};

Engine::Engine(const std::string& dir, const std::string& main, int ctx, int threads, const std::string& cache,
               int backend)
    : impl_(new Impl) {
    // OpenMP threads of the attention op must not spin between ops: XNNPACK runs its own pool
    // on the same cores (Reno7: prefill 80 -> 130 tok/s). Set before the OpenMP runtime starts.
    setenv("KMP_BLOCKTIME", "0", 0);
    setenv("OMP_WAIT_POLICY", "PASSIVE", 0);
    pin_upper_cores();
    Impl& m = *impl_;
    if (const char* rd = getenv("MFA_REPLAY_DIR")) if (*rd) m.rp.reset(new Replay(rd));
    m.magic.resize(sizeof(LiteRtMagicNumberConfigs) + sizeof(LiteRtMagicNumberConfig));
    auto* cfg = reinterpret_cast<LiteRtMagicNumberConfigs*>(m.magic.data());
    cfg->num_configs = 1;
    cfg->configs[0].magic_number = 32003;
    cfg->configs[0].target_number = ctx;
    cfg->configs[0].signature_prefix = "";   // all signatures (nullptr crashes the 2.x runtime)
    LiteRtEnvOption eo; eo.tag = kLiteRtEnvOptionTagMagicNumberConfigs;
    eo.value.type = kLiteRtAnyTypeVoidPtr; eo.value.ptr_value = cfg;
    ENSURE(LiteRtCreateEnvironment(1, &eo, &m.env));

    const std::string emb_path = pick(dir, {"Section2_TFLiteModel_tf_lite_embedder.tflite", "embedder_quantized.tflite"});
    const std::string ple_path = pick(dir, {"Section3_TFLiteModel_tf_lite_per_layer_embedder.tflite",
                                            "per_layer_embedder_quantized.tflite"});
    const std::string aux_path = find_aux(dir);
    if (!aux_path.empty()) {
        // Stock split-cache graph. The block width: the largest prefill_<N> <= MFA_PREFILL (512).
        if (backend != 0) fail("split-cache graph: CPU backend only");
        m.split = true;
        const char* ev = getenv("MFA_PREFILL");
        const int want = ev ? atoi(ev) : 512;
        for (auto& k : sig_keys(m.env, main))
            if (!k.compare(0, 8, "prefill_")) {
                const int t = atoi(k.c_str() + 8);
                if (t <= want && t > m.TS) m.TS = t;
            }
        if (m.TS <= 0) fail("split-cache graph: no prefill_<N> <= " + std::to_string(want));
        const std::string N = std::to_string(m.TS);
        // int8 KV graph (rewrite_split_attn.py): decode reads kv_scale_* inputs; custom op voxsum.split_attn.
        const std::vector<std::string> din = sig_inputs(m.env, main, "decode");
        m.split8 = std::find(din.begin(), din.end(), std::string("kv_scale_k_0")) != din.end();
        const int kern = m.split8 ? 2 : 0;
        if (!cache.empty() && !exists(cache)) build_weight_cache(m.env, main, threads, cache, kern);
        m.emb.reset(new Model(m.env, emb_path, threads, "", false, nullptr, {"prefill_embedder_" + N, "decode_embedder"}));
        m.ple.reset(new Model(m.env, ple_path, threads, "", false, nullptr,
                              {"prefill_per_layer_embedder_" + N, "decode_per_layer_embedder"}));
        m.lm.reset(new Model(m.env, main, threads, cache, kern, &m.kv, {"prefill_" + N, "decode"}));
        std::vector<std::string> aux_sigs = {"prefill_rope_" + N, "prefill_mask_" + N, "decode_rope", "decode_mask"};
        if (!m.split8) { aux_sigs.push_back("prefill_cache_update_" + N); aux_sigs.push_back("decode_cache_update"); }
        m.aux.reset(new Model(m.env, aux_path, threads, "", false, m.split8 ? nullptr : &m.kv, aux_sigs));
        m.sp = {&m.emb->sig("prefill_embedder_" + N), &m.ple->sig("prefill_per_layer_embedder_" + N),
                &m.aux->sig("prefill_rope_" + N), &m.aux->sig("prefill_mask_" + N), &m.lm->sig("prefill_" + N),
                m.split8 ? nullptr : &m.aux->sig("prefill_cache_update_" + N)};
        m.sd = {&m.emb->sig("decode_embedder"), &m.ple->sig("decode_per_layer_embedder"), &m.aux->sig("decode_rope"),
                &m.aux->sig("decode_mask"), &m.lm->sig("decode"),
                m.split8 ? nullptr : &m.aux->sig("decode_cache_update")};
        m.split_wire(m.sp); m.split_wire(m.sd);
        if (m.split8)
            fprintf(stderr, "split8: int8 KV, fused attention; %zu prefill / %zu decode cache writes\n",
                    m.sp.kvw.size(), m.sd.kvw.size());
        const int g = m.sd.mask->out_idx("mask_global");
        if (g < 0) fail("split: decode_mask has no mask_global");
        m.C = bytes_of(m.sd.mask->out[g]) / 4 - 1;   // [1, 1, 1, cache + 1]
        m.init_swa_snaps((int)m.C);
        if (ctx > 0 && ctx < (int)m.C) m.C = ctx;      // a shorter usable context; the graph is fixed
        m.sd.logits = m.sd.main->out_idx("logits");
        if (m.sd.logits < 0) fail("split: decode has no logits");
        m.vocab = bytes_of(m.sd.main->out[m.sd.logits]) / 4;
        {
            FILE* f = fopen((main + ".ids").c_str(), "rb");
            if (f) {
                int32_t V = 0;
                if (fread(&V, 4, 1, f) != 1 || V <= 0) fail("split: bad " + main + ".ids");
                m.kidx.resize(m.vocab);
                if (fread(m.kidx.data(), 4, m.vocab, f) != m.vocab || fgetc(f) != EOF)
                    fail("split: " + main + ".ids does not list exactly " + std::to_string(m.vocab) + " ids");
                fclose(f);
                for (int32_t i : m.kidx) if (i < 0 || i >= V) fail("split: id out of range in .ids");
                m.logits.assign(V, -INFINITY);
                fprintf(stderr, "split: reduced vocabulary %zu of %d\n", m.vocab, V);
                m.vocab = V;
            }
        }
        if (!getenv("MFA_KEEP_TABLES")) {
            m.tables = clean_ranges(emb_path);
            for (auto& r : clean_ranges(ple_path)) m.tables.push_back(r);
        }
        return;
    }
    m.emb.reset(new Model(m.env, emb_path, threads, "", false, nullptr, {}));
    m.ple.reset(new Model(m.env, ple_path, threads, "", false, nullptr, {}));
    struct stat cst;
    if (backend == 0 && !cache.empty() && (stat(cache.c_str(), &cst) != 0 || cst.st_size == 0))
        build_weight_cache(m.env, main, threads, cache);
    m.lm.reset(new Model(m.env, main, threads, backend == 0 ? cache : std::string(), true, &m.kv,
                         {"prefill_128", "decode"}, backend));

    if (!getenv("MFA_KEEP_TABLES")) {
        m.tables = clean_ranges(emb_path);
        for (auto& r : clean_ranges(ple_path)) m.tables.push_back(r);
    }
    m.es = &m.emb->sig("embedder"); m.ps = &m.ple->sig("per_layer_embedder");
    m.hid = bytes_of(m.es->out[0]) / 4; m.ple_n = bytes_of(m.ps->out[0]) / 4;
    m.pf = &m.lm->sig("prefill_128"); m.dc = &m.lm->sig("decode");
    for (Sig* s : {m.pf, m.dc})   // in place: the outputs of the caches are the inputs
        for (size_t i = 0; i < s->out_names.size(); ++i) {
            auto it = m.kv.find(s->out_names[i]);
            if (it != m.kv.end()) s->out[i] = it->second;
        }
    m.iE = m.pf->in_idx("embeddings"); m.iP = m.pf->in_idx("per_layer_embeddings");
    m.iPos = m.pf->in_idx("input_pos"); m.iM = m.pf->in_idx("mask"); m.iPar = m.pf->in_idx("param_tensor");
    if (m.iE < 0 || m.iP < 0 || m.iPos < 0 || m.iM < 0 || m.iPar < 0) fail("prefill signature inputs not found");
    m.C = bytes_of(m.pf->in[m.iM]) / T;
    m.dE = m.dc->in_idx("embeddings"); m.dP = m.dc->in_idx("per_layer_embeddings");
    m.dPos = m.dc->in_idx("input_pos"); m.dM = m.dc->in_idx("mask"); m.dPar = m.dc->in_idx("param_tensor");
    m.dL = m.dc->out_idx("logits");
    if (m.dE < 0 || m.dP < 0 || m.dPos < 0 || m.dM < 0 || m.dPar < 0 || m.dL < 0) fail("decode signature names not found");
    m.vocab = bytes_of(m.dc->out[m.dL]) / 4;
    m.e.resize(m.hid); m.pl.resize(m.ple_n);
    if (backend == 1) m.logits.resize(m.vocab);
}

Engine::~Engine() = default;

int Engine::context() const { return (int)impl_->C; }

int Engine::agree(const std::vector<int>& ids, const std::vector<int>& forced) {
    Impl& m = *impl_;
    const int n = (int)ids.size();
    if (n < 1 || n + forced.size() >= m.C) fail("agree: prompt too long");
    m.fed.clear();
    m.invalidate_swa_snaps_after(-1);
    m.prefill(ids, 0, n - 1);
    int tok = ids.back(), pos = n - 1, hit = 0;
    for (int f : forced) {
        const float* L = m.step(tok, pos++);
        if ((int)(std::max_element(L, L + m.vocab) - L) == f) ++hit;
        tok = f;
    }
    return hit;
}

std::vector<int> Engine::generate(const std::vector<int>& ids, int max_new, float temp, int top_k, float top_p,
                                  unsigned seed, const std::function<bool(int)>& on_token, Stats* stats) {
    SamplerParams p;
    p.temp = temp; p.top_k = top_k; p.top_p = top_p; p.seed = seed;
    return generate(ids, max_new, p, on_token, stats);
}

// PM: SWA ring snapshots kept for prefix forks (the title call after the minutes), 0..16.
void Engine::set_swa_snapshots(int n) { impl_->set_swa_snaps_cap(n); }

// PM: the engine's generate with the full sampler (sampler.h); the draw is the original one unless the
// params ask for the v6 chain.
std::vector<int> Engine::generate(const std::vector<int>& ids, int max_new, const SamplerParams& params,
                                  const std::function<bool(int)>& on_token, Stats* stats) {
    pin_upper_cores();
    Impl& m = *impl_;
    cancel_ = false;
    ban_ = !params.ban_ids.empty();
    boost_ = 0.f;
    m.swa_guard = swa_guard_;
    const int n = (int)ids.size();
    if (n < 1 || n >= (int)m.C) fail("prompt of " + std::to_string(n) + " tokens, cache " + std::to_string(m.C));
    const int rw0 = m.rewinds;
    if (m.rp && max_new > 0) m.rp->begin(ids);   // PM: replay: the next recorded request
    if (m.rec && max_new > 0) m.rec->begin(ids, (int)m.vocab);   // PM: Gate B record
    const int reuse = m.resolve_prefix_reuse(ids.data(), n);
    // A prefill-only request (max_new = 0) caches the whole prompt; otherwise the last token is
    // fed by the first decode step.
    const int upto = max_new > 0 ? n - 1 : n;
    const double t0 = now_s();
    bool prefilled = true;
    if (reuse < upto) prefilled = m.prefill(ids, reuse, upto, &cancel_);
    else m.fed.resize(upto);
    const double prefill_s = now_s() - t0, t1 = now_s();
    std::vector<int> out;
    const char* reason = "length";
    CtlStats ctl_keep; const CtlStats* ctl_out = nullptr;
    if (!prefilled) reason = "cancel";
    if (max_new > 0 && prefilled) {
        SamplerParams p = params;
        if (p.boost_ids.empty()) p.boost_ids = stops_;
        if (p.eos_mask_ids.empty()) p.eos_mask_ids = stops_;
        if (!p.tables) p.tables = tables_;
        // History: the prompt's tail (history_prompt_tail tokens; the caller's seed wins) + the reply.
        if (p.history_seed.empty() && p.history_prompt_tail > 0)
            p.history_seed.assign(ids.end() - std::min<int>(n, p.history_prompt_tail), ids.end());
        Sampler sampler(p);
        const std::vector<int> forced = std::move(forced_);
        forced_.clear(); forced_miss_.clear(); forced_trace_.clear();
        int tok = ids.back(), pos = n - 1;
        for (int g = 0; g < max_new; ++g, ++pos) {
            if (pos >= (int)m.C) { reason = "ctx"; break; }
            if (cancel_) { reason = "cancel"; break; }
            sampler.set_step(pos + 1, g, max_new, (int)m.C);   // v2.1: the reference server's pos = fed position + 1
            const float* raw_l = m.step(tok, pos);
            if (m.rec) m.rec->step(tok, pos, raw_l, (int)m.vocab);   // PM: Gate B record
            tok = sampler.sample(raw_l, m.vocab, ban_, boost_.load());
            if (!forced.empty() && g <= (int)forced.size()) {   // PM diagnostic: teacher forcing (+ one free step: where would the stop token stand after the reference's last token)
                const int fg = g < (int)forced.size() ? forced[g] : (std::find(stops_.begin(), stops_.end(), 106) != stops_.end() ? 106 : stops_[0]);
                {   // trace: raw (softcapped) top-1 / forced value and the processed ones
                    const float sc = p.softcap > 0.f ? p.softcap : 1.f;
                    auto cap = [&](float v) { return p.softcap > 0.f ? sc * std::tanh(v / sc) : v; };
                    int rid = 0; for (int i = 1; i < (int)m.vocab; ++i) if (raw_l[i] > raw_l[rid]) rid = i;
                    forced_trace_.push_back({rid, cap(raw_l[rid]), cap(raw_l[fg]), sampler.proc_best(), sampler.proc_at(sampler.proc_best()), sampler.proc_at(fg)});
                }
                if (g < (int)forced.size()) {
                    if (tok != forced[g]) forced_miss_.push_back({g, tok, forced[g], sampler.gap_to(forced[g])});
                    tok = forced[g];
                }
            }
            out.push_back(tok);
            if (std::find(stops_.begin(), stops_.end(), tok) != stops_.end()) { reason = "stop"; break; }
            sampler.accept(tok);
            if (on_token && !on_token(tok)) { reason = "cancel"; break; }
        }
        if (const CtlStats* cs = sampler.ctl_stats()) { ctl_keep = *cs; ctl_out = &ctl_keep; }
    }
    if (stats) {
        stats->prefilled = std::max(0, upto - reuse); stats->reused = reuse; stats->generated = (int)out.size();
        stats->prefill_s = prefill_s; stats->decode_s = now_s() - t1; stats->reason = reason;
        stats->rewound = m.rewinds != rw0;
        if (ctl_out) stats->ctl = *ctl_out;
    }
    return out;
}

void Engine::set_replay(const std::string& dir) {
    Impl& m = *impl_;
    if (m.rp) { m.rp->finish(); m.rp.reset(); }
    m.fed.clear();
    if (!dir.empty()) m.rp.reset(new Replay(dir));
}

void Engine::set_record(const std::string& dir) {
    Impl& m = *impl_;
    m.rec.reset(dir.empty() ? nullptr : new LogitRecorder(dir));
}

std::string Engine::replay_report() const { return impl_->rp ? impl_->rp->report() : std::string(); }

std::vector<long long> Engine::table_stats() const {
    std::vector<long long> o;
    if (!tables_) return o;
    const TokenTables& t = *tables_;
    long long ex = 0; for (uint8_t b : t.repeat_exempt) ex += b;
    o = {ex, (long long)t.script_ids.size(), (long long)t.kana_ids.size(), (long long)t.divider_ids.size()};
    for (int c = 0; c < 3; ++c) for (int m = 1; m <= 3; ++m) o.push_back((long long)t.lead_ge[c][m].size());
    unsigned long long hsh = 1469598103934665603ULL;   // FNV-1a over every token text, 0xFF between
    for (const std::string& s : t.text) { for (unsigned char ch : s) { hsh ^= ch; hsh *= 1099511628211ULL; } hsh ^= 0xFF; hsh *= 1099511628211ULL; }
    o.push_back((long long)(hsh & 0x7fffffffffffffffULL));
    return o;
}

// PM: forget the cache; the per-token scales are zeroed (a fresh part starts from a clean state).
void Engine::reset() {
    Impl& m = *impl_;
    m.fed.clear();
    m.invalidate_swa_snaps_after(-1);
    for (auto& kv : m.kv) {
        if (strncmp(kv.first.c_str(), "kv_scale_", 9)) continue;
        void* p = lockw(kv.second); memset(p, 0, bytes_of(kv.second)); unlock(kv.second);
    }
}

bool Engine::per_token_kv() const { return impl_->split8; }

int Engine::vocab() const { return (int)impl_->vocab; }

int Engine::prefill_prefix(const std::vector<int>& ids) {
    Impl& m = *impl_;
    const int n = (int)ids.size();
    if (n < 2 || n >= (int)m.C) fail("prompt of " + std::to_string(n) + " tokens, cache " + std::to_string(m.C));
    const int reuse = m.resolve_prefix_reuse(ids.data(), n);
    if (reuse < n - 1) m.prefill(ids, reuse, n - 1);
    else m.fed.resize(n - 1);
    return reuse;
}

const float* Engine::step(int tok, int pos) {
    Impl& m = *impl_;
    if (pos >= (int)m.C) fail("step past the cache");
    return m.step(tok, pos);
}

}  // namespace mfa

extern "C" {
void* mfa_open(const char* dir, const char* main, int ctx, int threads, const char* cache) {
    try { return new mfa::Engine(dir, main, ctx, threads, cache ? cache : "", 0); }
    catch (std::exception& e) { fprintf(stderr, "mfa_open: %s\n", e.what()); return nullptr; }
}
int mfa_vocab(void* h) { return ((mfa::Engine*)h)->vocab(); }
int mfa_context(void* h) { return ((mfa::Engine*)h)->context(); }
int mfa_prefill(void* h, const int* ids, int n) {
    try { return ((mfa::Engine*)h)->prefill_prefix(std::vector<int>(ids, ids + n)); }
    catch (std::exception& e) { fprintf(stderr, "mfa_prefill: %s\n", e.what()); return -1; }
}
const float* mfa_step(void* h, int tok, int pos) {
    try { return ((mfa::Engine*)h)->step(tok, pos); }
    catch (std::exception& e) { fprintf(stderr, "mfa_step: %s\n", e.what()); return nullptr; }
}
void mfa_reset(void* h) {
    try { ((mfa::Engine*)h)->reset(); }
    catch (std::exception& e) { fprintf(stderr, "mfa_reset: %s\n", e.what()); }
}
void mfa_set_swa_snapshots(void* h, int n) {
    ((mfa::Engine*)h)->set_swa_snapshots(n);
}
void mfa_close(void* h) { delete (mfa::Engine*)h; }
}
