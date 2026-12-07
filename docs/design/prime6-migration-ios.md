# Prime6 migration on iOS: removing the Gemma note readers

Status: plan only (2026-12-04, branch `prime6-v6-ios`). Nothing below is deleted yet.

Owner decision: the next Prime Minutes version replaces every earlier summarizer (Gemma-4 E2B / E4B mobile-v1/v2
note readers) with two v6 one-pass models, chosen by RAM:

| Model | Offered on | Live (beside ASR) | Card |
|---|---|---|---|
| Prime6-3.5GB | physical ≥ 7 GiB (8 GB iPhones) | yes | `prime6-3.5gb-v6.json` |
| Prime6-2GB | 3.2e9 ≤ physical < 7 GiB (4 and 6 GB iPhones) | from 5 GiB; 4 GB phones summarize after the transcription | `prime6-2gb-v6.json` |

All gates are estimates (ModelStore.swift comments) and need device validation on a 4 GB, a 6 GB and an 8 GB iPhone.
3 GB phones (below `ReaderGate.readAfterTranscriptionBelow`) get no summarizer: transcript only (open question below).

Blocked on the maintainer: Hugging Face repos, revisions, file layout, sizes and sha256 of both models, the manifest
format, and the custom LiteRT engine (today `ReaderModel.pinned` is false for both, so neither is offered).

## 1. What goes

Code (ios/App):
- `Reader/MeetingReader.swift` (the live note reader), `Reader/ReaderSummarizer.swift` (title / prose / segmented prose
  from notes), `Reader/MeetingNotes.swift`, the note-reader branch of `JobRunner.process` (journal, guard counts, prose).
- `ReaderCard`, `GuardCard`, `ReaderGuard`, `LanguageVariant` and the `reader` / `budget` / `prose` / `languages`
  sections of `ModelCard` (keep `mode`; reject `reader` cards or keep the parser tolerant — see §5).
- `ReaderModel.e2b`, `.e4b`, `.e4bV2`, their GPU graph (`gpu`, `BackendBench` GPU probe), `promptSha*`, `make(...)`,
  `Prefs.e4bAllowed`, the `E2B`/`E4B` picker labels and `reader_model_e2b/e4b/e4b_v1/e4b_ram/hint` strings
  (en / zh-Hant / zh-Hans together).
- Agent panel note views (`AgentPanel.swift`: notes, dropped lines, guard counts) — reduced to the one-pass part
  progress (fed tokens, part k, writing).
- `StubLlm` note replies (keep its one-pass reply for the simulator).

Cards: `model_cards/gemma4-meeting-agent-zh.json`, `gemma4-meeting-agent-zh-v2.json`.

Tests and goldens: `tests/ReaderParityTests.swift` + `golden/reader_parity*.json` (the phone_live.py parity: no
reader left to hold to it), `ProseTests.swift` + `golden/prose_parts.json`, the note/guard parts of
`GuardAndPlanTests.swift`, `ReaderWorkerTests.swift` (rewrite against the one-pass lane), E4B cases of
`ReaderGateTests.swift`. Matching `run.sh` lines.

## 2. What stays or is replaced

- `ReaderWorker` (low-priority thread) stays, `LineReader` = `OnePassLane` only.
- `MfaEngine` / `MfaSession` / `mfa_c` stay (the maintainer's custom LiteRT engine may replace `native/mfa`; the
  `mfa_c.h` surface is what Swift needs).
- `ReaderGate` stays: `offered(min,max)`, `forLoad` (3.5GB → 2GB fallback when free memory is short), live gate.
- `Notes` in saved sessions: read-only display for old meetings (see §4); new meetings have minutes only.
- **Ask** today opens the reader model with the Gemma card's Ask prompts (`ModelCard.ask`, 4096 context). Proposal:
  Ask runs on the installed Prime6 model at `ModelCard.askContextCap` = 4096 with the same Ask section copied into the
  Prime6 cards (already the case). MAINTAINER QUESTION: was Prime6 trained / evaluated for cited Q&A over excerpts
  (`[[n]]` tags)? If not, Ask needs its own prompt or model.
- Title: one call over the minutes (card `title`, placeholder until `distill/v5_title.py`'s prompt is published).

## 3. Settings fallback

- Stored choice `E2B` / `E4B` / anything unknown → the v6 model this phone is offered (`ReaderChoiceGate.resolve`
  changes its base from `E2B` to "the first offered v6 model", or none on 3 GB phones).
- The picker shows only the v6 model(s) the phone is allowed (normally exactly one); with one it can become a plain
  row with size and badge.

## 4. User data migration (first launch of the new version)

- Keep every saved session as is: transcript, title, summary, notes, `readerGuard`, the `.m4a` with its embedded
  data. Old summaries are not regenerated; "re-summarize" runs Prime6 and replaces notes with minutes (Undo kept).
- Delete the old model folders `models/E2B`, `models/E4B`, `models/E4B-v2` (with their XNNPACK weight caches and
  any GPU graph) — through `Storage.reclaimReplaced` with `replacedBy` links (E2B → v6 choice, E4B-v2 → v6 choice),
  so the files go only once the v6 model is installed and has loaded once (a phone offline after the update keeps
  summarizing with Gemma until then). ~2.2-3.3 GB freed.
- Queue / checkpoints: a job checkpointed with a note-reader journal (`ResumePlan.readerOnly`) re-runs the summarizer
  from its saved transcript with Prime6 — no format change needed (the checkpoint holds the transcript).
- Download consent: the v6 model is a new download (size from the manifest); the consent prompt explains the switch.

## 5. Commit order (each builds and passes ios/tests/run.sh)

1. Prime6-3.5GB + Prime6-2GB pinned from the maintainer's manifest (sizes, sha256), engine swap if the custom LiteRT
   engine changes `native/mfa`; device validation of the gates (4 / 6 / 8 GB).
2. Settings: v6-only picker, `ReaderChoiceGate` base = offered v6 model; strings (3 languages).
3. Migration: `replacedBy` from the Gemma ids to the v6 choice, deletion after the first v6 load; tests.
4. Ask on Prime6 at 4096 (after the maintainer's answer), its tests.
5. JobRunner: one-pass only (note branch removed), Agent panel reduced, StubLlm one-pass only.
6. Remove MeetingReader / ReaderSummarizer / ReaderCard & co., the Gemma cards, parity/prose goldens and tests,
   `run.sh` lines; `ModelCard` keeps a tolerant parser (an old `reader` card is rejected with a clear error).
7. Docs/media (README, guide, slides per the media rules) and release notes.

## Open questions for the maintainer / owner

- Manifest format and links for both models; whether Prime6-2GB shares the 3.5GB card (prompt, sampler, context).
- 3 GB iPhones: transcript only, or a smaller context of Prime6-2GB after transcription?
- Ask on Prime6 (above). Title prompt (`v5_title.py`), meta-cut rule, merge6 join, DRY breakers, prompt-in-history.
