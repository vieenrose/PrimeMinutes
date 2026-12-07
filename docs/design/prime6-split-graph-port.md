# Prime6 split-graph port: plan

Status: plan only (2026-12-05). No engine code changed. Branches: Android `prime6-v6-android`, iOS `prime6-v6-ios`.

Goal: the app engine (`app/src/main/cpp/mfa`, `ios/native/mfa`) loads the Prime6 **split-cache** graphs
(Prime6-3.5GB, Prime6-2GB) "like the mfa5 engine", while the Gemma mobile-v1/v2 **fused** graphs
(`prefill_decode_fused.tflite` + `voxsum.i8_attention`) keep working until their cards are removed.

Owner requirements: custom op `voxsum.split_attn`, Hadamard rotation ops, group-wise lm_head, per-token int8 KV,
SWA-512 snapshots.

## 1. Sources

| Source | Pin | Notes |
|---|---|---|
| github.com/vieenrose/mfa5-spark | `44842397` (single commit "Optimize split_attn and i8_attn for ARM64 NEON (armv8.2-a+dotprod+fp16)") | reference engine; same tree as the HF engine plus NEON tiles |
| HF `Luigi/Prime6-mfa-engine` | `280605e5` (card); integration doc §13 now pins `0218b137` | `src/` + `dist/android-arm64-v8a/{libmfa.so,libLiteRt.so,libomp.so,mfa_host}` |
| HF `Luigi/Prime6-3.5GB-meeting-summarizer-zh-LiteRT` | `33c54830` | `manifest.json` (13 files, all SHA-256 pinned) |
| meeting-summarizer `docs/voxsumdroid-integration.md` | main | §11 (per-token KV), §12 (graph contract Q1–Q10), **§13 exists** (v6 package index: 3.5GB, 2GB @`c740721f`, engine @`0218b137`) |

## 2. What already exists in-tree (commit 33716bc5 Android, e21f6d43 iOS)

The in-tree engine is the maintainer's split-cache engine @280605e5 plus PM additions (reset, SWA guard,
ban, full sampler). It **already loads split graphs**; the Kotlin side already passes `spec.mainFile`
(`prime6_3p5gb_main.tflite`) and `LlmRegistry` already has the Prime6 cards.

| Requirement | State | Where |
|---|---|---|
| `voxsum.split_attn` custom op | **Done** (scalar/auto-vectorised, OpenMP; iOS on `par.h`/libdispatch) | `split_attn.{cc,h}`, registered in `mfa_engine.cc` when `fused == 2` |
| Per-token int8 KV | **Done**: engine quantises each `kv_slice_{k,v}_L` row per (head, token), `s = max|x|/127`, writes `kv_cache_*` + `kv_scale_*` in place; `reset()` zeroes scales | `split_kv_write_{k,v}`, `Impl::kvw`; host test in `tools/mfa-host-tests/test_mfa.cc` |
| SWA-512 ring | **Done**: `C_swa` detected at load from the smallest cache length / `mask_local`; slot `p mod C_swa` | `init_swa_snaps`, `prefill_split` |
| SWA snapshots | **Present but OFF**: only enabled by env `MFA_SWA_SNAPS` (default 0, clamp 0..16); never set by the app, so a backward edit past the ring rewinds to 0 (`Stats.rewound`) | `save/restore/find_best_swa_snap` |
| Reduced-vocab lm_head (`.ids` scatter) | **Done**: `MAIN.ids` (int32 V, then K ids) scattered to full vocab, rest −inf | `mfa_engine.cc` ~l.777 |
| Logit softcap 30·tanh(x/30) | **Done** in sampler | `sampler.cc` |
| Fused-graph path (mobile-v1/v2) | **Kept**: `fused == 1` registers `voxsum.i8_attention`; mode chosen at load by presence of `kv_scale_k_0` in `decode` inputs | `mfa_engine.cc` l.746 |
| Hadamard rotation ops | **Absent.** No Hadamard/rotation code anywhere: in-tree, mfa5-spark, HF engine `src/`, integration doc. Either folded into the weights at export (then nothing to do) or the graph carries an op the engine does not register (load would fail) | — |
| Group-wise lm_head | **Absent as such.** Only the reduced-vocab `.ids` lm_head exists. If "group-wise" means blockwise-quantised weights, that is an XNNPACK/LiteRT builtin concern, not engine code; if it means a grouped/two-level output head (cluster then token), nothing implements it | — |
| mfa5-spark NEON kernels | **Missing**: in-tree `split_attn.cc`/`i8_attn.cc` predate commit `44842397` (`ld16`, `dot_tile_neon` tiles, `MFA_FORCE_SCALAR`) | — |

Conclusion: the loader expects **split** graph files for Prime6 and **fused** files for Gemma cards, dispatched
automatically by graph inputs. The real gaps are: Hadamard and group-wise lm_head (undefined in every source we
have), SWA snapshots switched off, and the NEON kernel update.

## 3. File / graph contract the engine must load (Prime6, §12 Q1–Q4)

Model dir (flat), names from `manifest.json` @33c54830:

- `prime6_3p5gb_main.tflite` (main), `prime6_3p5gb_main.tflite.ids` (126 944 B: int32 header then 31 735 kept ids, per §12 Q1;
  the engine reads `main + ".ids"`, so the name must stay `<main>.ids`)
- `embedder_quantized.tflite`, `per_layer_embedder_quantized.tflite` (signatures `decode_*`, `prefill_*_{128,512,1024}`)
- `auxiliary.tflite` (found by "aux" in the name: `prefill_rope_N`/`decode_rope` on `input_pos`, `prefill_mask_N`/`decode_mask`; `cache_update` unused)
- `tokenizer.spiece` (Gemma-4, BOS 2, stops 1 and 106), `chat_template.jinja`, `prompts/*.txt`, `sampler_profile.json`
- Not shipped: XNNPACK weight cache (built per device on first load, ~2.64 GB on disk).

Main graph signatures: `prefill_128`, `prefill_512`, `prefill_1024`, `decode`. Inputs bound **by name**
(104): embeddings, per-layer embeddings, 4 RoPE tensors, `mask_global`, `mask_local`, then for each of 24
cache-owning layers `kv_cache_k_L`, `kv_cache_v_L`, `kv_scale_k_L`, `kv_scale_v_L`.

KV layout: K `(1,KV,C,d)` int8, V `(1,KV,d,C)` int8 transposed, scales `(1,KV,C)` f32; KV=2, d=256; global
C = 32768 (patched from magic 32003), SWA layers C_swa = 512 ring. Outputs: prefill 48 `kv_slice_{k,v}_L` f32;
decode the same + `logits` (K = 31 735 wide). The graph never writes the cache; the engine does. Prefill feeds
all prompt tokens but the last; the last is the first decode step. Eval setting: prefill chunk 512.

Fused contract (unchanged, mobile-v1/v2): `prefill_decode_fused.tflite` with `voxsum.i8_attention`, per-tensor
int8 KV in `meta_f`, no `.ids`, no `kv_scale_*`.

## 4. Coexistence of fused and split paths

- Engine: keep auto-detection (`kv_scale_k_0` in `decode` inputs => split, else fused). It is robust and
  needs no new JNI argument.
- Card: add an explicit `LlmSpec.layout` (`FUSED_MOBILE` / `SPLIT_CACHE`) for the Kotlin side only (RAM gates,
  ctx, prefill chunk, SWA snapshot count, which prompt pipeline). At load, assert the engine's `perTokenKv`
  equals `layout == SPLIT_CACHE`; on mismatch fail the load with a clear error instead of running a wrong
  protocol.
- Optional manifest check: if the model dir has `manifest.json`, verify its file list against the card (already
  SHA-pinned by `ModelManager`); no new dispatch from the manifest itself, the card stays the source of truth.
- Removal: once Gemma reader cards are gone, `i8_attn.*`, `fused == 1` and `set_swa_guard` can go. Ask keeps
  the Gemma E2B/E4B card (§12 Q10), so the fused path stays as long as Ask uses Gemma.

## 5. Changes per platform

Common C++ (both trees, kept in sync with PROVENANCE notes):
1. Pull mfa5-spark `44842397` NEON tiles into `split_attn.cc` / `i8_attn.cc`; keep `MFA_FORCE_SCALAR` for host
   parity tests. The kernels must build at the app's `armv8.2-a+dotprod` (no fp16 intrinsics are used in the
   sources, but the maintainer compiles with `+fp16`; verify the autovectoriser output does not need it).
2. SWA snapshots: replace the `MFA_SWA_SNAPS` getenv with an engine setter (`set_swa_snaps(int cap)`), default
   from the card. ~2 layers' worth of 512-slot int8 K/V + scales per snapshot (size printed at load).
3. Hadamard / group-wise lm_head: only once the maintainer defines them (section 7). If they are runtime ops,
   add them as custom op kernels registered next to `voxsum.split_attn` with their own versions.

Android:
- `MfaEngine.kt`: `nativeSetSwaSnaps(h, cap)`; keep `load(..., main)`; drop the default `main =
  prefill_decode_fused.tflite` once Gemma reader cards are removed.
- `mfa_jni.cpp`: one new JNI entry; no signature change to `nativeLoad`.
- `CMakeLists.txt`: no new sources unless new custom ops land; keep app-side `libLiteRt.so` from the AAR
  (2.2.0). The engine card ships its own `libLiteRt.so` (5.39 MB) — confirm the AAR build is ABI- and
  behaviour-compatible (section 7).
- `LlmRegistry`: `layout`, `swaSnaps`, `prefillChunk` fields; Prime6-2GB file list still a TODO (§13 pins the
  repo at `c740721f`).

iOS:
- `ios/native/mfa`: same C++ edits; NEON paths compile for arm64 Apple; OpenMP loops already mapped to `par.h`
  — new kernels must use `par.h`, not `#pragma omp`.
- `mfa_c.{h,cpp}`: `mfa_set_swa_snaps`; Swift wrapper and card mirror the Android fields.
- `build_mfa_lib.sh`: add any new `.cc`; nothing else.

## 6. Test plan

Host C++ (`tools/mfa-host-tests`, `ios/tests`):
- Existing: KV write (per-token scale, ring slot) and prime6 sampler vs `sampler_ref.py`.
- New: NEON vs scalar `split_attn` on random K/V/scales (max abs diff), with `MFA_FORCE_SCALAR` as reference.
- New: SWA snapshot save/restore round-trip on a synthetic ring (rewind to a snapshot equals a fresh prefill).
- New: `.ids` scatter (bad length / out-of-range id must throw).
- Integration (host, optional, big files): `mfa_host` against the maintainer's greedy reference tokens for the
  3.5GB graph — token-identical first N tokens.

JVM (`./gradlew testDebugUnitTest`):
- `LlmRegistry` cards: layout field set for every reader card; Prime6 file names include `<main>.ids`.
- Load-time layout assertion (fake engine returning `perTokenKv`).

On device (later, physical phones only, `scripts/test-on-device.sh`): `ReaderRegressionGate` on the Note10+
reference — Prime6 output vs maintainer goldens, RAM (VmHWM ~3.3 GB at 32k), prefill/decode tok/s; a Gemma
mobile-v2 card in the same build to prove the fused path still works; a minified release launch before release.

## 7. Open questions for the maintainer

1. **Hadamard rotation ops**: are rotations folded into the D2_S12 weights at export, or does the graph contain
   runtime ops (which name/version, what layout, which layers)? Nothing in mfa5-spark, the HF engine or §11–§13
   mentions them.
2. **Group-wise lm_head**: is this the reduced-vocab `.ids` head we already have, blockwise-quantised lm_head
   weights handled by XNNPACK, or a new grouped head needing engine code?
3. **Engine pin**: §13 pins the engine at `0218b137`, we adopted `280605e5`; what changed between them, and is
   mfa5-spark `44842397` the same as either?
4. **LiteRT runtime**: must the app use the engine card's `libLiteRt.so` (which version?) or is the AAR 2.2.0 one fine?
5. **SWA snapshots**: recommended cap for the one-pass flow (continue rounds after min-length rewind the tail);
   is snapshotting every 512 tokens the intended spacing?
6. **`-march`**: kernels built with `+fp16` by you; any fp16 dependence, given our floor is `armv8.2-a+dotprod`?
7. **Prime6-2GB**: final file names and manifest (our card guesses `prime6_2gb_main.tflite`).
