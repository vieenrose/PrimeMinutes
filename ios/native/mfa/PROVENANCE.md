# Provenance of `mfa/`

The mobile meeting reader's engine (voxsumdroid-integration.md §13, meeting-summarizer).

| File | Source |
|---|---|
| `i8_attn.cc`, `i8_attn.h` | github.com/vieenrose/LiteRT-LM, branch `mobile-fused-attention`, `contrib/mobile_fused_attention/cpp/`, unchanged |
| `mfa_engine.cc`, `mfa_engine.h` | the same directory's `mfa_engine.cc`, refactored into a resident library (option B of §13.3): the `--serve` loop's prefill / step / sample and its prefix reuse became `mfa::Engine`; every fatal path throws instead of `exit()`, because the engine runs in the app's process; synced with fork commit `bd9d499` (embedder-table page release) |
| `mfa_jni.cpp` | written for Prime Minutes: JNI for `MfaEngine` and the SentencePiece `SpTokenizer` |
| `third_party/litert/c/*.h` | github.com/google-ai-edge/LiteRT tag `v2.1.6`, `litert/c/` (Apache-2.0, `third_party/LICENSE-LiteRT`) — the C API of the `libLiteRt.so` in the `com.google.ai.edge.litert:litert:2.1.6` AAR |
| `third_party/litert/build_common/build_config.h` | generated from that tag's `build_config.h.in`, with GPU and NPU disabled |

`libLiteRt.so` itself is not vendored: the Gradle task `extractLiteRt` takes it from the AAR.

## iOS copy (ios/native/mfa)
Same sources as the Android `cpp/mfa/`, except `i8_attn.cc`: its five `#pragma omp parallel for` loops became `par_static` / `par_dynamic` (OpenMP when present, libdispatch on Apple, which has no OpenMP). `mfa_c.{h,cpp}` is the C surface the Swift side calls (twin of `mfa_jni.cpp`).

## v6 (Prime6) port, 2026-12-04
`sampler.{h,cc}` and `i8_attn_core.h` are the Android `cpp/mfa` files unchanged (commit a1b83a9b on prime6-v6-android:
full sampler, per-token int8 KV, SWA reuse guard). `i8_attn.cc` is that commit's file with the five OpenMP loops again as
`par_static` / `par_dynamic`; `mfa_engine.{h,cc}` carry the same changes without Android's `pin_upper_cores`.
`mfa_c.{h,cpp}` add `mfa_generate_ex` / `mfa_set_ban` / `mfa_set_swa_guard` / `mfa_reset` / `mfa_per_token_kv`, the twins
of the JNI's `nativeGenerateEx` / `nativeSetBan` / `nativeSetSwaGuard` / `nativeReset` / `nativePerTokenKv`.

## Prime6 split-cache engine (2026-12-04)

`mfa_engine.{h,cc}`, `split_attn.{h,cc}`, `i8_attn.{h,cc}`, `sampler.{h,cc}` follow Android `app/src/main/cpp/mfa` at
prime6-v6-android 33716bc5 (the maintainer's HF `Luigi/Prime6-mfa-engine` @280605e5 plus the PM additions: reset, SWA
guard, per-call ban, softcap / min-p / chain sampler). iOS changes only: the OpenMP loops of `split_attn.cc` and
`i8_attn.cc` run on `par.h` (libdispatch; `par_dynamic_t` passes the worker index that replaced `omp_get_thread_num()`),
the maintainer's ctypes `extern "C"` block is compiled out on Apple (its `mfa_context` clashes with mfa_c.h), and `pin_upper_cores()` is a no-op (no affinity API, the `__ANDROID__` code removed). `i8_attn_core.h` is gone as on
Android. `mfa_c.{h,cpp}` mirrors the JNI: the sampler's 7 floats + 7 ints (min_p, softcap, chain, history_prompt_tail
added) and `mfa_tok_ids_containing` (nativeIdsContaining, DRY breakers).
