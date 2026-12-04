// The voxsum.i8_attention computation on raw buffers (i8_attn.cc), without LiteRT: the custom op's
// Run() calls it, the host tests (tools/mfa-host-tests) call it directly. Not reentrant (shared
// scratch); Run() serializes calls.
#ifndef I8_ATTN_CORE_H
#define I8_ATTN_CORE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// q (KV,R,d) f32; K (KV,C,d) int8; V (KV,d,C) int8; mask (T,C) bool; param [start,end,end,..];
// mf [beta, k_scale, k_zero, v_scale, v_zero]; mi [KV, R, d, T]; out (KV,R,d) f32.
// ksc / vsc (KV,C) f32: per-token scales (both non-null = per-token mode, mf's scales unused).
// Returns 0.
int i8_attn_compute(const float* q, const int8_t* K, const int8_t* V, const uint8_t* mask,
                    const int32_t* param, const float* mf, const int32_t* mi,
                    const float* ksc, const float* vsc, float* out, int C, int threads);

#ifdef __cplusplus
}
#endif
#endif
