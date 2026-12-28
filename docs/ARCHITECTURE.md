# Architecture — Prime Minutes Python → Android

How each piece of the original FastAPI app maps onto the on-device Android app, and how the
Android-only parts (live meeting reader, session library, queue) fit together.

## The core inversion: HTTP streaming → Kotlin Flow

Prime Minutes's defining pattern is the **NDJSON streaming contract**: long endpoints return a
`StreamingResponse` of typed JSON lines, and `frontend/app.js` renders incrementally.

On-device there is no HTTP. The same typed events become
[`TranscriptEvent`](../app/src/main/java/studio/primeminutes/core/events/TranscriptEvent.kt), emitted
as a `Flow` from a **foreground service** and collected by Compose. Incremental rendering
(append new utterances, never full rebuild) is preserved.

| Python (`src/`) | Android | Notes |
|---|---|---|
| `server/routers/api.py` (HTTP) | `service/TranscriptionService.kt` | foreground service, not a router |
| NDJSON events | `core/events/TranscriptEvent.kt` | sealed Flow events; `AgentEvent`s ride inside for the Agent panel |
| `asr.py::transcribe_file` + `diarization.py` | `core/asr/NemoStreamEngine.kt` + `cpp/nemo/` | ONE streaming pass: X-ASR (CrispASR) + Nemotron-3 diarization (audio.cpp) on one timeline |
| `summarization.py::summarize_transcript` | `core/reader/` (`OnePassLane`, `OnePass`) driven by `service/ReaderWorker.kt` | v6 one-pass summarizer: the transcript is prefilled append-only (live or post-hoc), each part's minutes are written in one reply, then merged and titled |
| `get_llm` (lru_cache) | `core/llm/MfaEngine.kt` + `MfaSession.kt` + `cpp/mfa/` | one model resident per engine instance (the summarizer and Ask each have their own) |
| `utils.py` registry + lazy download | `core/models/ModelManager.kt`, `LlmRegistry.kt` | revision- and SHA-256-pinned |
| `get_speaker_color` | `data/Session.kt::speakerColor` | same palette idea |
| global `state` (app.js) | `data/Session.kt` | reset on new audio source |
| ffmpeg / yt-dlp ingest | `core/audio/AudioDecoder.kt` (MediaCodec), `online/` | ffmpeg removed |

## What changes and why

- **LangChain is dropped.** It was used only for chunking + prompt templates; both are a
  few lines of Kotlin. Inference runs on a fork of the LiteRT-LM CPU engine (`cpp/mfa/`).
- **The summarizer is one-pass, not a reading agent.** The v6 models (`service/ReaderWorker.kt`,
  `core/reader/OnePassLane.kt`) prefill the transcript append-only, write each part's minutes in a
  single reply (with a min-length rule and a meta guard), merge the parts and write one title. The
  v4 note reader (`MeetingReader`/`ReaderLane`, typed notes, action items) was removed in 2026-12;
  meetings saved by it keep their notes in the file but they are not shown any more.
- **Ask is a separate engine, not the summarizer.** Ask runs in its own `MfaEngine` on the 4k Gemma
  `ASK_MODELS` (`auxCtx` = 4096; `LlmRegistry.askSpec`, `askOnV6` off by default), never co-resident
  with a Prime6 summary. See "Ask" below.
- **ffmpeg is dropped.** `ffmpeg-kit` was archived in 2025; MediaCodec covers decode and
  removes a native dependency and a license question.
- **Podcasts are optional.** Network ingestion (`online/`: podcast search, episodes and
  subscriptions) can't be offline anyway. YouTube (NewPipeExtractor) and PeerTube import were
  removed for legal reasons; a link of theirs shared to the app gets an explanation only; the only other network traffic is the model download and a daily
  update check. Releases are GitHub APKs only (`.github/workflows/release.yml`).
- **Models are openly licensed.** ASR: X-ASR zh-en (Apache-2.0); diarization: Nemotron-3
  Diarization (OpenMDW-1.1); summarizer: Prime6 v2, the v6 one-pass model of the
  Prime6-2GB family (Prime6-3.5GB / Prime6-2GB are legacy ids, no longer offered); Ask: Prime4 (the fine-tuned Gemma 4 E4B
  mobile-v2; the display name is **Prime4**, the internal id and Hugging Face slug are unchanged)
  or the E2B mobile-v1 agent. Prime8 is a scaffold entry only (`pendingArtifacts = true` in
  `LlmRegistry`): listed in code, never offered, downloaded or run.

## Three concurrent lanes

The live gate is the maximum of the generic `LIVE_READER_MIN_RAM` (4 GiB of `totalMem`, in
`service/ReaderWorker.kt`) and the selected model's own `liveMinRam`, and the phone also needs
`HwInfo.liveCapable()` (at least 6 cores): Prime6 v2 is offered and reads live from `RC2_MIN_RAM` = 7 GiB
(an "8 GB" phone; `RC2_MIN_RAM_GB` = 8). Below 7 GiB there is no summarizer at all
(`LlmRegistry.summarizerSupported`): the meeting is transcribed and `ReaderWorker` reports
`svc_summary_unsupported`. Where a model's live gate is not met it still summarizes — after transcription, post-hoc (same protocol):

```
mic/decode → [NemoStreamEngine: ASR + diarization] → UtteranceSnapshot (stable prefix)
                                                        ↓ OnePassLane (low-priority thread)
              prefill settled turns append-only → at a part close, feed op.tail + turn suffix,
              write the part's minutes in one reply → merge parts + one title call
```

ASR keeps priority — it is the only lane that loses data when late; the reader queues lines and
catches up. Below the RAM gate the old order stays: ASR + diarization, release, then the reader
post-hoc over the finished transcript (same protocol). The queue drain transcribes every item,
then loads the reader once for all of them.

## Streaming ASR + diarization (`app/src/main/cpp/nemo`)

Vendored from [nemo-x-asr-diarizer.cpp](https://github.com/vieenrose/nemo-x-asr-diarizer.cpp)
(`engine`, `fusion`, `diar_crispasr`), with a push API added (`Engine::begin/push/finish/snapshot`)
so microphone and file audio both stream through the same loop. Every 100 ms piece goes to the
Nemotron-3 diarizer first, then to X-ASR; the fusion layer tags each word with the speaker turn
that covers it. Words appear one recognizer chunk after they are spoken (Settings: 0.16 / 0.48 / 0.96 / 1.92 s,
default 1.92 s; `core/models/AsrRegistry.kt`: one punct int8 checkpoint exported per chunk size, the engine reads the
chunk geometry from the graph and the token offset from the registry); turns commit ~5 s behind, so the
Kotlin side emits replace-all `UtteranceSnapshot`s and the last one (after end of input) is final.

Speakers are always produced: there is no switch to turn diarization off, and re-running it on the
same audio gives the same tags. The *live* speaker delay (5–30 s) changes when the booth freezes a line's speaker,
not the saved transcript; the transcription latency changes the words (live and saved).

By default the engine runs without ggml (`NEMO_NO_GGML` is ON in `app/src/main/cpp/CMakeLists.txt`):
LiteRT graphs plus plain C++ host parts (`nemo/xasr_host.cc`, `diar_host.cc`), and `libaudiocpp.so`
is not built. With it OFF (the legacy ggml path) two ggml copies share the process — audio.cpp's
hidden in `libaudiocpp.so`, CrispASR's static inside `libprimeminutes-nemo.so` (JNI-only exports);
never make them share symbols. Everything native is built for `armv8.2-a+dotprod` (ARMv8.0 devices
are refused at launch, `core/power/CpuSupport.kt`). No i8mm: the reference phones lack it.

`tools/nemo-eval/` drives the same engine on the host for accuracy runs.

## One-pass summarizer (`core/reader/`, `service/ReaderWorker.kt`)

The summarizer is a v6 one-pass model in Google's mobile graph format, and since 0.59.0 there is
only one: **Prime6 v2** (published as RC2 on 20 December 2026, same files; id `prime6-v2-rc2`, `optC_phaseB_opd80`, sampler profile v2.1,
downloaded from `Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT`, commit + SHA-256 pinned in `LlmRegistry.rc2()`; the phone
keeps the stamp and paths of the first release, `69436ad5` and `v2-rc2/`, so nothing is downloaded again), on `RC2_MIN_RAM` = 7 GiB and up, with
no fallback model below. Prime6-3.5GB / Prime6-2GB remain as legacy ids (`replacedBy` Prime6 v2, their
files reclaimable; Prime6 v2 reuses their shared embedders by size + SHA). Prime6 v2 runs at 32k context
(`maxCtx` 32768) with its model card (`model_cards/prime6-v2-rc2.json`: template, sampler,
one-pass prompt, title grammar, Ask section). **Prime8** (`prime8-d4e`, brief mode) is a
scaffold: `pendingArtifacts` keeps it out of Settings, downloads and the pipeline until its
weights are published (see `docs/design/prime8-scaffold.md`).

- **Engine.** `cpp/mfa/` is the forked LiteRT-LM CPU engine (vieenrose/LiteRT-LM, branch
  `mobile-fused-attention`) on the stock `libLiteRt.so`, with the attention fused into one int8
  op and a split int8 KV cache. It keeps no sessions: `MfaSession` (the `ReaderLlm`) keeps the
  token list and reuses the longest prompt prefix already in the cache. The engine also enforces
  the SWA-512 append-only guard (`ONE_PASS_SWA_WINDOW` = 512); the cards' `swa_snapshots` (4) let
  the title call fork from the minutes' cache instead of a full re-prefill.
- **Protocol (`OnePassLane` + `OnePass`).** The prompt is split at `{transcript}` into a head
  (prefilled first) and `op.tail` (the prompt after the transcript slot, fed only at a part's
  close, together with the template's turn suffix). Parts are planned at speaker changes
  (`OnePass.planParts`): whole turns while they fit the token budget, a monologue cut inside at
  the last line that fits. A part's reply is made into minutes by the meta guard, timestamp
  repair, **merge6** and list stripping (`OnePass.cleanPart`): merge6 is the *intra-part* merge —
  while a part has more than `maxTopics` (6) `##` sections, the adjacent pair with the smallest
  combined length (whitespace and `[m:ss]` anchors excluded) becomes one section titled `A；B`.
  The parts are then joined in order by `OnePass.mergeParts` (`"\n\n"`, blank parts dropped) —
  that join is not merge6. The reply's end-of-turn ids are banned until it reaches
  `minReplyChars(partChars)` = min(`minChars`, `minFraction` × part characters) (1500 and 0.07 in
  the shipped Prime6 cards; `ModelCard.OnePassCard.minReplyChars`), with up to `minRounds`
  continuation rounds. One title call follows (card grammar: at most 36 characters).
- **Tests.** The pure protocol is unit-tested on the JVM (`OnePassTest`, `OnePassCardTest`);
  there is no `ReaderParityTest`/`tools/reader-parity` any more — the v4 reader they replayed was
  removed with the v6 migration (see `docs/design/prime6-migration.md` §8).
- **Live or post-hoc.** `ReaderWorker.liveReaderCapable()` gates the live lane (see "Three
  concurrent lanes"); below the gate the same `OnePassLane` runs over the finished transcript.
  Live prefill takes only settled utterances (a watermark at least ~10 s behind the live edge,
  `OnePass.Watermark`), in slices of at least `feedSliceTokens` (512).
- **UI.** `AgentEvent`s (loading, prefilling/reading part k, writing part k, summary, done, and
  the context fill) drive the reading-state panel (`ui/AgentPanel.kt`). There are no typed notes
  any more: a session has a summary and a title. Meetings saved by the v4 reader keep their
  journal in the file (written back on save) but it is not shown.

## Ask (`core/ask/AskEngine.kt`)

Ask (in-meeting and library Q&A over retrieved excerpts) does **not** run on Prime6. It loads a
separate `MfaEngine` with a Gemma model from `LlmRegistry.ASK_MODELS` at that model's 4k context:
`auxCtx` = min(`maxCtx`, `AUX_CTX` = 4096) — so a 32k summarizer never allocates a 32k cache for
Ask, the benchmark or backend probes. Which Ask model: **Prime4** (display name for the fine-tuned
E4B mobile-v2, id `gemma4-e4b-meeting-agent-zh-mobile-v2`, HF `Luigi/gemma-4-E4B-meeting-agent-zh-LiteRT`
— slug and `mobile-v2/…` paths unchanged) on a phone that fits it (`E4B_MIN_RAM` = 7 GiB) **and**
has it installed, else the E2B mobile-v1 agent (`LlmRegistry.askSpec`). The `askOnV6` flag (off by
default, no UI) is the only path that runs Ask on the summarizer at its 4k aux context. Ask is
refused while a recording, transcription or summary runs, so it is never co-resident with Prime6.

## Sessions, library and queue

- **Recordings are saved the moment you stop** (`core/library/SessionLibrary.kt`, `RecordingRecovery`),
  so a crash or a wrong tap loses nothing; an interrupted capture is offered for recovery.
- **Processing queue** (`core/library/ProcessingQueue.kt`): persistent, survives app kills, and
  batches work so each model loads once per batch. "Next talk" saves and starts the next
  recording while the previous one waits in the queue.
- **Session files** (`core/session/PrimeMinutesSession.kt`): a finished session embeds transcript,
  speakers, summary and title into the `.m4a`, which plays anywhere and reopens in Prime Minutes
  (legacy `.ogg` sessions still open, but are no longer written; a v4-era notes journal in an old
  file is preserved on save but not shown). Autosave (`SessionAutosave`) keeps edits.
- **Exports** (`core/export/`): PDF, Markdown, plain text and SRT/VTT/LRC subtitles.
- **Edits** (`data/SpeakerEdits.kt`): reassign a line to another speaker, merge two speakers,
  rename; these are pure relabels, the saved file round-trips them.
- **Chinese script.** All generated and transcribed text is normalized to Traditional or
  Simplified through OpenCC (`core/text/OpenCcConverter.kt`).

## UI (`ui/`)

Compose, Material 3, one palette object (`ui/theme`) with light, dark and e-ink variants. The
screens are `StudioScreen` (library and first run), `CaptureScreen` (the booth), the session screen
in `MainActivity` (Summary · Transcript · Actions tabs and the player), and `SettingsContent`.
