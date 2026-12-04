// voxsum.split_attn: fused attention of the split-cache LiteRT export (Bolt / Gemma-4 stock graph)
// over an int8 KV cache with one scale per (head, token).
//
// Replaces, per attention ($T/fa/rewrite_split_attn.py):
//   S = CONCAT(BMM(q, Kcache), s_new) + mask ; P = SOFTMAX(S)
//   ctx = BMM(P[:, :C], Vcache) + BMM(P[:, C:], v_new)
// s_new = BMM(q, k_new) stays in the graph (T new tokens). The cache part runs here on the visible
// columns only: decode keeps rows x (C+T) scores (few rows); prefill works on blocks of RC rows per
// thread, so nothing of size rows x (C+T) (545 MB for a 512-token global chunk at 32k) exists.
//
// Inputs : 0 q      (1,KV,R,d)  f32   row r belongs to token r % T (R = G*T)
//          1 Kc     (1,KV,C,d)  int8  symmetric, scale Ks per (head, slot)
//          2 Ks     (1,KV,C)    f32
//          3 Vc     (1,KV,d,C)  int8  transposed: column j of row x is Vc[x*C + j]
//          4 Vs     (1,KV,C)    f32
//          5 s_new  (1,KV,R,T)  f32   q . k_new^T
//          6 v_new  vlayout 0: (1,KV,d,T) ; vlayout 1: (1,KV,T,d)   f32
//          7 mask   (1,1,T,C+T) f32   additive: 0 visible, large negative masked (visible iff > -50)
//          8 meta   int32 [KV, R, d, T, C, vlayout, layer]
// Output : 0 ctx    (1,KV,R,d)  f32
//
// The local cache is a ring (slot = pos % C): its visible slots need not be contiguous, so every
// column is tested against the mask. Sums and the PV accumulation are in double (lesson of
// i8_attn.cc: float accumulation over thousands of columns flips near-tied argmaxes downstream).
#include "split_attn.h"

#include <math.h>
#include <stdio.h>
#include <string.h>

#include <algorithm>
#include <mutex>
#include <vector>

#ifdef _OPENMP
#include <omp.h>
#endif
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

#include "litert/c/litert_tensor_buffer.h"

namespace {

#ifndef _OPENMP
inline int omp_get_max_threads() { return 1; }
inline int omp_get_thread_num() { return 0; }
#endif

constexpr int KC = 64;
constexpr float VIS = -50.f;

inline float ld1(const float* p) { return *p; }
inline float ld1(const int8_t* p) { return (float)*p; }
#if defined(__aarch64__)
inline float32x4_t ld4(const float* p) { return vld1q_f32(p); }
inline float32x4_t ld4(const int8_t* p) {
  int32_t w; memcpy(&w, p, 4);
  const int16x4_t h = vget_low_s16(vmovl_s8(vreinterpret_s8_s32(vdup_n_s32(w))));
  return vcvtq_f32_s32(vmovl_s16(h));
}
#endif
// out[u][v] = sum_x A[u][x] * B[v][x], u < mu <= 4, v < nv <= 4; float chunks of KC summed in double.
template <class BT>
inline void dot_tile(const float* A, size_t lda, int mu, const BT* B, size_t ldb, int nv, int k,
                     double out[4][4]) {
  for (int u = 0; u < 4; ++u) for (int v = 0; v < 4; ++v) out[u][v] = 0.0;
#if defined(__aarch64__)
  if (mu == 4 && nv == 4 && (k & 3) == 0) {
    for (int x0 = 0; x0 < k; x0 += KC) {
      const int x1 = std::min(k, x0 + KC);
      float32x4_t c[4][4];
      for (int u = 0; u < 4; ++u) for (int v = 0; v < 4; ++v) c[u][v] = vdupq_n_f32(0.f);
      for (int x = x0; x < x1; x += 4) {
        float32x4_t a[4], b[4];
        for (int u = 0; u < 4; ++u) a[u] = vld1q_f32(A + u * lda + x);
        for (int v = 0; v < 4; ++v) b[v] = ld4(B + v * ldb + x);
        for (int u = 0; u < 4; ++u)
          for (int v = 0; v < 4; ++v) c[u][v] = vfmaq_f32(c[u][v], a[u], b[v]);
      }
      for (int u = 0; u < 4; ++u) for (int v = 0; v < 4; ++v) out[u][v] += vaddvq_f32(c[u][v]);
    }
    return;
  }
#endif
  for (int u = 0; u < mu; ++u)
    for (int v = 0; v < nv; ++v) {
      const float* a = A + u * lda;
      const BT* b = B + v * ldb;
      for (int x0 = 0; x0 < k; x0 += KC) {
        const int x1 = std::min(k, x0 + KC);
        float part = 0.f;
#pragma omp simd reduction(+ : part)
        for (int x = x0; x < x1; ++x) part += a[x] * ld1(b + x);
        out[u][v] += part;
      }
    }
}

struct Op {
  int threads = 0;
};

struct Scratch {
  std::vector<float> St, Kf, Vf;
  std::vector<double> acc, sum;
};

LiteRtStatus Init(void*, const void*, size_t) { return kLiteRtStatusOk; }

LiteRtStatus OutLayouts(void*, size_t num_inputs, const LiteRtLayout* in, size_t num_outputs,
                        LiteRtLayout* out) {
  if (num_inputs < 1 || num_outputs != 1) return kLiteRtStatusErrorInvalidArgument;
  out[0] = in[0];                       // ctx has the shape of q
  return kLiteRtStatusOk;
}

LiteRtStatus Destroy(void*) { return kLiteRtStatusOk; }

struct Args {
  const float* q; const int8_t* Kc; const float* Ks; const int8_t* Vc; const float* Vs;
  const float* sn; const float* vn; const float* mask; float* out;
  int KV, R, d, T, C, vl;
  size_t W;                              // mask row width C + T
  const int* lo; const int* hi;          // visible cache columns of each mask row (superset)
  int nth;
};

inline float vnew(const Args& g, int h, int t, int x) {
  return g.vl == 0 ? g.vn[((size_t)h * g.d + x) * g.T + t] : g.vn[((size_t)h * g.T + t) * g.d + x];
}

// Few rows (decode): scores of all rows kept, int8 cache read directly (no conversion pass).
void run_small(const Args& g) {
  const int KV = g.KV, R = g.R, d = g.d, T = g.T, C = g.C, rows = KV * R;
  const size_t W = g.W;
  const int RB = 4, JB = 256, XB = 32;
  const int nrb = (R + RB - 1) / RB;
  std::vector<int> blo(KV * nrb), bhi(KV * nrb);
  for (int h = 0; h < KV; ++h)
    for (int rb = 0; rb < nrb; ++rb) {
      int a = C, b = 0;
      for (int r = rb * RB; r < std::min(R, rb * RB + RB); ++r)
        if (g.lo[r % T] < g.hi[r % T]) { a = std::min(a, g.lo[r % T]); b = std::max(b, g.hi[r % T]); }
      if (a >= b) a = b = 0;
      blo[h * nrb + rb] = a; bhi[h * nrb + rb] = b;
    }
  static std::vector<float> sbuf;
  sbuf.resize((size_t)rows * W);
  float* const S = sbuf.data();
  std::vector<double> sums(rows, 0.0);
  const int njb = (C + JB - 1) / JB;
  // phase 1: cache scores, tasks = (head, block of RB rows, block of JB columns)
#pragma omp parallel for schedule(dynamic) num_threads(g.nth)
  for (int task = 0; task < KV * nrb * njb; ++task) {
    const int hb = task / njb, jb = task % njb, h = hb / nrb, rb = hb % nrb;
    const int j0 = std::max(blo[hb], jb * JB), j1 = std::min(bhi[hb], jb * JB + JB);
    if (j0 >= j1) continue;
    const int r0 = rb * RB, nr = std::min(R, r0 + RB) - r0;
    const float* qb = g.q + ((size_t)h * R + r0) * d;
    const float* ks = g.Ks + (size_t)h * C;
    for (int j = j0; j < j1; j += 4) {
      const int nj = std::min(4, j1 - j);
      double tile[4][4];
      dot_tile(qb, d, nr, g.Kc + ((size_t)h * C + j) * d, d, nj, d, tile);
      for (int u = 0; u < nr; ++u) {
        float* Sr = S + ((size_t)h * R + r0 + u) * W + j;
        for (int v = 0; v < nj; ++v) Sr[v] = (float)(tile[u][v] * ks[j + v]);
      }
    }
  }
  // phase 2: softmax per row over visible cache + new columns; P of the cache folds Vs in
#pragma omp parallel for schedule(static) num_threads(g.nth)
  for (int i = 0; i < rows; ++i) {
    const int h = i / R, r = i % R, t = r % T, rb = r / RB;
    const int a = blo[h * nrb + rb], b = bhi[h * nrb + rb], lo = g.lo[t], hi = g.hi[t];
    float* Sr = S + (size_t)i * W;
    const float* m = g.mask + (size_t)t * W;
    const float* sn = g.sn + (size_t)i * T;
    const float* vs = g.Vs + (size_t)h * C;
    float mx = -INFINITY;
    for (int j = lo; j < hi; ++j) if (m[j] > VIS) mx = std::max(mx, Sr[j] + m[j]);
    for (int u = 0; u < T; ++u) if (m[C + u] > VIS) mx = std::max(mx, sn[u] + m[C + u]);
    double sum = 0.0;
    for (int j = a & ~3; j < a; ++j) Sr[j] = 0.f;                       // 4-aligned margins
    for (int j = b; j < std::min(C, (b + 3) & ~3); ++j) Sr[j] = 0.f;
    for (int j = a; j < b; ++j) {
      const float pj = (j >= lo && j < hi && m[j] > VIS) ? expf(Sr[j] + m[j] - mx) : 0.f;
      sum += pj;
      Sr[j] = pj * vs[j];
    }
    for (int u = 0; u < T; ++u) {
      const float pn = m[C + u] > VIS ? expf(sn[u] + m[C + u] - mx) : 0.f;
      sum += pn;
      Sr[C + u] = pn;
    }
    sums[i] = sum;
  }
  // phase 3: P.Vc^T (int8 direct) + P_new.v_new, tasks = (head, block of RB rows, block of XB dims)
  const int nxb = (d + XB - 1) / XB;
#pragma omp parallel for schedule(dynamic) num_threads(g.nth)
  for (int task = 0; task < KV * nrb * nxb; ++task) {
    const int hb = task / nxb, xb = task % nxb, h = hb / nrb, rb = hb % nrb;
    const int a = blo[hb], b = bhi[hb];
    const int r0 = rb * RB, nr = std::min(R, r0 + RB) - r0;
    const int k0 = a & ~3, k1 = std::min(C, (b + 3) & ~3);
    const int xe = std::min(d, xb * XB + XB);
    for (int x = xb * XB; x < xe; x += 4) {
      const int nx = std::min(4, xe - x);
      double tile[4][4] = {};
      if (k1 > k0)
        dot_tile(S + ((size_t)h * R + r0) * W + k0, W, nr, g.Vc + ((size_t)h * d + x) * C + k0, C, nx,
                 k1 - k0, tile);
      for (int u = 0; u < nr; ++u) {
        const int i = h * R + r0 + u;
        const float* pn = S + (size_t)i * W + C;
        for (int v = 0; v < nx; ++v) {
          double acc = tile[u][v];
          for (int t = 0; t < T; ++t) acc += (double)pn[t] * vnew(g, h, t, x + v);
          g.out[(size_t)i * d + x + v] = sums[i] > 0.0 ? (float)(acc / sums[i]) : 0.f;
        }
      }
    }
  }
}

// Many rows (prefill): tasks = (head, block of RC rows); each thread converts the visible K / V
// columns of its block to float in blocks of JB (scales folded in) and keeps only RC x (C+T) scores.
void run_big(const Args& g) {
  const int KV = g.KV, R = g.R, d = g.d, T = g.T, C = g.C;
  const int RC = 32, JB = 256;
  const int nrc = (R + RC - 1) / RC;
  static std::vector<Scratch> scr;
  if ((int)scr.size() < g.nth) scr.resize(g.nth);
#pragma omp parallel for schedule(dynamic) num_threads(g.nth)
  for (int task = 0; task < KV * nrc; ++task) {
    const int h = task / nrc, r0 = (task % nrc) * RC, nr = std::min(R, r0 + RC) - r0;
    Scratch& sc = scr[omp_get_thread_num()];
    int a = C, b = 0;
    for (int u = 0; u < nr; ++u) {
      const int t = (r0 + u) % T;
      if (g.lo[t] < g.hi[t]) { a = std::min(a, g.lo[t]); b = std::max(b, g.hi[t]); }
    }
    if (a >= b) a = b = 0;
    const int a4 = a & ~3, b4 = std::min(C, (b + 3) & ~3), span = b4 - a4;
    const size_t Wb = (size_t)span + T;
    if (sc.St.size() < nr * Wb) sc.St.resize(nr * Wb);
    if (sc.Kf.size() < (size_t)JB * d) sc.Kf.resize((size_t)JB * d);
    if (sc.Vf.size() < (size_t)JB * d) sc.Vf.resize((size_t)JB * d);
    if (sc.acc.size() < (size_t)RC * d) sc.acc.resize((size_t)RC * d);
    if (sc.sum.size() < (size_t)RC) sc.sum.resize(RC);
    float* St = sc.St.data();
    float* Kf = sc.Kf.data();
    float* Vf = sc.Vf.data();
    double* acc = sc.acc.data();
    double* sum = sc.sum.data();
    const float* ks = g.Ks + (size_t)h * C;
    const float* vs = g.Vs + (size_t)h * C;
    const float* qh = g.q + ((size_t)h * R + r0) * d;
    // scores over the cache
    for (int j0 = a4; j0 < b4; j0 += JB) {
      const int jw = std::min(JB, b4 - j0);                 // multiple of 4
      for (int jj = 0; jj < jw; ++jj) {
        const int8_t* kr = g.Kc + ((size_t)h * C + j0 + jj) * d;
        const float s = ks[j0 + jj];
        float* kf = Kf + (size_t)jj * d;
        for (int x = 0; x < d; ++x) kf[x] = (float)kr[x] * s;
      }
      for (int u0 = 0; u0 < nr; u0 += 4) {
        const int mu = std::min(4, nr - u0);
        for (int jj = 0; jj < jw; jj += 4) {
          double tile[4][4];
          dot_tile(qh + (size_t)u0 * d, d, mu, Kf + (size_t)jj * d, d, 4, d, tile);
          for (int u = 0; u < mu; ++u)
            for (int v = 0; v < 4; ++v) St[(u0 + u) * Wb + (j0 - a4) + jj + v] = (float)tile[u][v];
        }
      }
    }
    // new columns, softmax
    for (int u = 0; u < nr; ++u) {
      const int t = (r0 + u) % T, lo = g.lo[t], hi = g.hi[t];
      float* Sr = St + u * Wb;
      memcpy(Sr + span, g.sn + ((size_t)h * R + r0 + u) * T, sizeof(float) * T);
      const float* m = g.mask + (size_t)t * g.W;
      float mx = -INFINITY;
      for (int j = lo; j < hi; ++j) if (m[j] > VIS) mx = std::max(mx, Sr[j - a4] + m[j]);
      for (int w = 0; w < T; ++w) if (m[C + w] > VIS) mx = std::max(mx, Sr[span + w] + m[C + w]);
      double s = 0.0;
      for (int j = a4; j < b4; ++j) {
        const float pj = (j >= lo && j < hi && m[j] > VIS) ? expf(Sr[j - a4] + m[j] - mx) : 0.f;
        Sr[j - a4] = pj;
        s += pj;
      }
      for (int w = 0; w < T; ++w) {
        const float pn = m[C + w] > VIS ? expf(Sr[span + w] + m[C + w] - mx) : 0.f;
        Sr[span + w] = pn;
        s += pn;
      }
      sum[u] = s;
    }
    // P.V over the cache (Vs folded into Vf), then the new tokens
    std::fill(acc, acc + (size_t)nr * d, 0.0);
    for (int j0 = a4; j0 < b4; j0 += JB) {
      const int jw = std::min(JB, b4 - j0);
      for (int x = 0; x < d; ++x) {
        const int8_t* vr = g.Vc + ((size_t)h * d + x) * C + j0;
        const float* vsr = vs + j0;
        float* vf = Vf + (size_t)x * jw;
        for (int jj = 0; jj < jw; ++jj) vf[jj] = (float)vr[jj] * vsr[jj];
      }
      for (int u0 = 0; u0 < nr; u0 += 4) {
        const int mu = std::min(4, nr - u0);
        for (int x0 = 0; x0 < d; x0 += 4) {
          double tile[4][4];
          dot_tile(St + u0 * Wb + (j0 - a4), Wb, mu, Vf + (size_t)x0 * jw, jw, 4, jw, tile);
          for (int u = 0; u < mu; ++u)
            for (int v = 0; v < 4; ++v) acc[(size_t)(u0 + u) * d + x0 + v] += tile[u][v];
        }
      }
    }
    if (g.vl == 0) {
      for (int u0 = 0; u0 < nr; u0 += 4) {
        const int mu = std::min(4, nr - u0);
        for (int x0 = 0; x0 < d; x0 += 4) {
          double tile[4][4];
          dot_tile(St + u0 * Wb + span, Wb, mu, g.vn + ((size_t)h * d + x0) * T, T, 4, T, tile);
          for (int u = 0; u < mu; ++u)
            for (int v = 0; v < 4; ++v) acc[(size_t)(u0 + u) * d + x0 + v] += tile[u][v];
        }
      }
    } else {
      for (int u = 0; u < nr; ++u)
        for (int w = 0; w < T; ++w) {
          const double pn = St[u * Wb + span + w];
          if (pn == 0.0) continue;
          const float* vr = g.vn + ((size_t)h * T + w) * d;
          for (int x = 0; x < d; ++x) acc[(size_t)u * d + x] += pn * vr[x];
        }
    }
    for (int u = 0; u < nr; ++u) {
      float* o = g.out + ((size_t)h * R + r0 + u) * d;
      for (int x = 0; x < d; ++x) o[x] = sum[u] > 0.0 ? (float)(acc[(size_t)u * d + x] / sum[u]) : 0.f;
    }
  }
}

LiteRtStatus Run(void* user_data, size_t num_inputs, const LiteRtTensorBuffer* inputs,
                 size_t num_outputs, LiteRtTensorBuffer* outputs) {
  if (num_inputs != 9 || num_outputs != 1) {
    fprintf(stderr, "split_attn: %zu inputs, %zu outputs\n", num_inputs, num_outputs);
    return kLiteRtStatusErrorInvalidArgument;
  }
  const Op* op = static_cast<const Op*>(user_data);
  // static scratch below: one call at a time (two engines in one process would race on it)
  static std::mutex run_mu;
  std::lock_guard<std::mutex> lock(run_mu);
  size_t nb[9], ob;
  void* p[9];
  void* po;
  int locked = 0;
  for (; locked < 9; ++locked)
    if (LiteRtGetTensorBufferSize(inputs[locked], &nb[locked]) != kLiteRtStatusOk ||
        LiteRtLockTensorBuffer(inputs[locked], &p[locked], kLiteRtTensorBufferLockModeRead) != kLiteRtStatusOk)
      break;
  bool ok = locked == 9;
  if (!ok) fprintf(stderr, "split_attn: cannot lock input %d\n", locked);
  bool out_locked = false;
  if (ok) {
    out_locked = LiteRtGetTensorBufferSize(outputs[0], &ob) == kLiteRtStatusOk &&
                 LiteRtLockTensorBuffer(outputs[0], &po, kLiteRtTensorBufferLockModeWrite) == kLiteRtStatusOk;
    if (!out_locked) { ok = false; fprintf(stderr, "split_attn: cannot lock output\n"); }
  }
  LiteRtStatus st = ok ? kLiteRtStatusOk : kLiteRtStatusErrorRuntimeFailure;
  if (ok && nb[8] < 7 * sizeof(int32_t)) { st = kLiteRtStatusErrorInvalidArgument; ok = false; }
  if (ok) {
    const int32_t* mi = (const int32_t*)p[8];
    const int KV = mi[0], R = mi[1], d = mi[2], T = mi[3], C = mi[4], vl = mi[5];
    const size_t W = (size_t)C + T, f = sizeof(float);
    if (KV <= 0 || R <= 0 || d <= 0 || T <= 0 || C <= 0 || (d & 3) || (C & 3) || (vl != 0 && vl != 1) ||
        nb[0] < (size_t)KV * R * d * f || nb[1] < (size_t)KV * C * d || nb[2] < (size_t)KV * C * f ||
        nb[3] < (size_t)KV * d * C || nb[4] < (size_t)KV * C * f || nb[5] < (size_t)KV * R * T * f ||
        nb[6] < (size_t)KV * d * T * f || nb[7] < (size_t)T * W * f || ob < (size_t)KV * R * d * f) {
      st = kLiteRtStatusErrorInvalidArgument;
      fprintf(stderr, "split_attn: sizes q %zu Kc %zu Ks %zu Vc %zu Vs %zu sn %zu vn %zu mask %zu out %zu;"
              " KV %d R %d d %d T %d C %d vl %d layer %d\n", nb[0], nb[1], nb[2], nb[3], nb[4], nb[5], nb[6],
              nb[7], ob, KV, R, d, T, C, vl, mi[6]);
    } else {
      const float* mask = (const float*)p[7];
      std::vector<int> lo(T), hi(T);
      for (int t = 0; t < T; ++t) {
        const float* m = mask + (size_t)t * W;
        int a = 0, b = C;
        while (a < b && !(m[a] > VIS)) ++a;
        while (b > a && !(m[b - 1] > VIS)) --b;
        lo[t] = a; hi[t] = b;
      }
      const int rows = KV * R;
      const int all = op->threads > 0 ? op->threads : omp_get_max_threads();
      Args g{(const float*)p[0], (const int8_t*)p[1], (const float*)p[2], (const int8_t*)p[3],
             (const float*)p[4], (const float*)p[5], (const float*)p[6], mask, (float*)po,
             KV, R, d, T, C, vl, W, lo.data(), hi.data(), rows <= 32 ? std::min(2, all) : all};
      if (rows <= 32) run_small(g);
      else run_big(g);
    }
  }
  for (int i = 0; i < locked; ++i) LiteRtUnlockTensorBuffer(inputs[i]);
  if (out_locked) LiteRtUnlockTensorBuffer(outputs[0]);
  return st;
}

Op g_op;

inline int8_t q8(float x, float inv) {
  const float y = nearbyintf(x * inv);
  return (int8_t)std::max(-127.f, std::min(127.f, y));
}

}  // namespace

extern "C" void split_attn_kernel(int threads, LiteRtCustomOpKernel* kernel, void** user_data) {
  g_op.threads = threads;
  kernel->Init = Init;
  kernel->GetOutputLayouts = OutLayouts;
  kernel->Run = Run;
  kernel->Destroy = Destroy;
  *user_data = &g_op;
}

extern "C" void split_kv_write_k(const float* slice, int KV, int TS, int d, int n, int start,
                                 int8_t* cache, float* scale, int C) {
  for (int h = 0; h < KV; ++h)
    for (int t = 0; t < n; ++t) {
      const float* x = slice + ((size_t)h * TS + t) * d;
      const int slot = (start + t) % C;
      float mx = 0.f;
      for (int i = 0; i < d; ++i) mx = std::max(mx, fabsf(x[i]));
      const float s = mx / 127.f, inv = mx > 0.f ? 127.f / mx : 0.f;
      int8_t* c = cache + ((size_t)h * C + slot) * d;
      for (int i = 0; i < d; ++i) c[i] = q8(x[i], inv);
      scale[(size_t)h * C + slot] = s;
    }
}

extern "C" void split_kv_write_v(const float* slice, int KV, int TS, int d, int n, int start,
                                 int8_t* cache, float* scale, int C) {
  for (int h = 0; h < KV; ++h)
    for (int t = 0; t < n; ++t) {
      const int slot = (start + t) % C;
      float mx = 0.f;
      for (int i = 0; i < d; ++i) mx = std::max(mx, fabsf(slice[((size_t)h * d + i) * TS + t]));
      const float s = mx / 127.f, inv = mx > 0.f ? 127.f / mx : 0.f;
      for (int i = 0; i < d; ++i)
        cache[((size_t)h * d + i) * C + slot] = q8(slice[((size_t)h * d + i) * TS + t], inv);
      scale[(size_t)h * C + slot] = s;
    }
}
