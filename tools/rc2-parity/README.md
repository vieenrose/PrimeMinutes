# RC2 parity (item 164)

The on-device parity of Prime6 v2 Option C RC2 (SamplerProfile v2.1) with the PC reference (`lt_server_v2_1*.py` + `onepass_v2_1.py`).

## Gate A — logit replay (orchestration parity, every ISA)

The reference's logits differ from any phone's (other kernels, other ISA: |Δ| up to ~6 raw logits, 0 identical top-64 values), so
the decode itself cannot be compared token for token. The replay removes that noise: the reference records its raw logits
(`lt_server_v2_1_rec.py`, `REC_ROOT`, top 4096 per step), and the app's engine serves them instead of running the model
(`app/src/main/cpp/mfa/replay.h`, `MfaEngine.setReplay`; iOS `VOX_RC2_REPLAY`). Everything after the logits — the C++ sampler
and decode controls, the Kotlin / Swift decoder, the restart guard, the continuation rounds, merge6 — then must give the
reference's output exactly.

1. `mkreplayjobs.py` — jobs file of the recorded parts (prompt ids from `req_000.bin`).
2. `rc2replay.sh SERIAL APKDIR OUT` (Android) / `VOX_RC2PARITY=parts VOX_RC2_REPLAY=<dir> VOX_RC2_JOBS=<jobs>` (iOS).
3. `compare_replay.py APP_OUT REPLAY_DIR GEN_DIR` — 0 token (every request's prompt, every fed token) and 0 character
   (raw, plan, merge6 prose, pass-1 raw) differences, or exit 1.

Online (the production lane): `ONLINE=1 rc2replay.sh ...` / `VOX_RC2_ONLINE=1`, outputs `<sid>.replay.online.json` (rename to
`.replay.json` for the comparator). raw / plan / prose must still be 0-diff; pass 1 stops at the guard's first restart, so its
pass-1 raw and token count are shorter where the reference cut post-hoc (unused recorded steps, by design). Continuation rounds
are never guarded online: the reference runs the meta guard before the restart guard (golden vector
`app/src/test/resources/restart_guard/moneyshow_20260616_p0_online.json`).

`shrink_k.py` keeps the top K of a recording (a smaller transfer; an insufficient K shows up as a STEP MISMATCH).

## Gate B — engine parity on one ISA

`logit_rec.h` (app engine, `MfaEngine.setRecord`, `Rc2ParityTest#gateb`, iOS `VOX_RC2PARITY=gateb`) writes the raw logits
of every teacher-forced step (FNV-1a of all V floats + top 64); `gateb_cli.cc` does the same with the REFERENCE engine source
(HF `Luigi/Prime6-mfa-engine` `src/`), linked with the app's own LiteRT: `gateb_build.sh` (Android ABIs, NDK),
`gateb_build_ios.sh` (simulator / device, `omp_stub.h`), `gateb_run.sh` (both on one Android device). `rphdiff.py A B`
compares two recordings, `rph_vs_rec.py X REC_DIR` one against the reference's Gate A recording; `gateb_host.c` drives a
host build through the C API of `libmfa_main.so`.
