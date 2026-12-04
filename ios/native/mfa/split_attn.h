// voxsum.split_attn custom op + int8 KV writer (see split_attn.cc).
#ifndef SPLIT_ATTN_H
#define SPLIT_ATTN_H

#include <stdint.h>

#include "litert/c/litert_custom_op_kernel.h"

#ifdef __cplusplus
extern "C" {
#endif

// Fill the kernel and user_data to register with LiteRtAddCustomOpKernelOption
// ("voxsum.split_attn", version 1). threads <= 0: OpenMP default.
void split_attn_kernel(int threads, LiteRtCustomOpKernel* kernel, void** user_data);

// Write tokens t < n of a K slice (1,KV,TS,d) f32 into the int8 cache (1,KV,C,d) + scales (1,KV,C),
// slot (start + t) % C, symmetric int8 with one scale per (head, token): s = max|x| / 127.
void split_kv_write_k(const float* slice, int KV, int TS, int d, int n, int start, int8_t* cache,
                      float* scale, int C);
// Same for a V slice (1,KV,d,TS) into the transposed cache (1,KV,d,C).
void split_kv_write_v(const float* slice, int KV, int TS, int d, int n, int start, int8_t* cache,
                      float* scale, int C);

#ifdef __cplusplus
}
#endif
#endif
