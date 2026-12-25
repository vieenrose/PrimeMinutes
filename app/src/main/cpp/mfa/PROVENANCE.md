# Provenance of `mfa/`

The mobile meeting reader's engine (voxsumdroid-integration.md §13, meeting-summarizer).

| File | Source |
|---|---|
| `i8_attn.cc`, `i8_attn.h` | github.com/vieenrose/LiteRT-LM, branch `mobile-fused-attention`, `contrib/mobile_fused_attention/cpp/`, unchanged |
| `mfa_engine.cc`, `mfa_engine.h` | the same directory's `mfa_engine.cc`, refactored into a resident library (option B of §13.3): the `--serve` loop's prefill / step / sample and its prefix reuse became `mfa::Engine`; every fatal path throws instead of `exit()`, because the engine runs in the app's process; synced with fork commit `bd9d499` (embedder-table page release) |
| `mfa_jni.cpp` | written for Prime Minutes: JNI for `MfaEngine` and the SentencePiece `SpTokenizer` |
| `decode_ctl.cc`, `decode_ctl.h` | written for Prime Minutes: the SamplerProfile v2.1 decoding controls (repeat-penalty exemption, script and divider bans, dynamic `<eos>` mask), a port of the reference server `lt_server_v2_1.py`; the same file builds for Android, iOS and the host tests |
| `third_party/litert/c/*.h` | github.com/google-ai-edge/LiteRT tag `v2.2.0`, `litert/c/` (Apache-2.0, `third_party/LICENSE-LiteRT`), unchanged. The library is newer: the app links and ships the `libLiteRt.so` of the `com.google.ai.edge.litert:litert:2.4.2` AAR (`app/build.gradle.kts`); the headers stayed at `v2.2.0` when it moved |
| `third_party/litert/build_common/build_config.h` | generated from that tag's `build_config.h.in`, with GPU and NPU disabled |

`libLiteRt.so` itself is not vendored: the Gradle task `extractLiteRt` takes it from the AAR.

## Split-cache engine (Prime6, integration note §12–§13)

`split_attn.{cc,h}`, `i8_attn.{cc,h}` and the split-cache loader in `mfa_engine.{cc,h}` come from HF
`Luigi/Prime6-mfa-engine`. In-tree base: `280605e5`. §13 pins `0218b137c90ecd0e8b5aa7674b3286eec3a9da98`:
its `src/` (`mfa_engine.{cc,h}`, `split_attn.{cc,h}`, `i8_attn.{cc,h}`, `mfa_host.cc`, both CMakeLists) is
byte-identical to `280605e5` (that commit only changed the card), so nothing was ported. `split_attn.*` and
`i8_attn.*` are unchanged from it; `mfa_engine.*` carries the Prime Minutes additions (reset, SWA guard, per-call
bans, the extended sampler in `sampler.cc`). The upstream build flag `-march=armv8.2-a+dotprod+fp16` is not used:
the app builds for `armv8.2-a+dotprod` (the sources use no fp16 intrinsics).
