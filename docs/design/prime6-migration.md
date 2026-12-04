# Prime6 migration: v6 one-pass summarizers replace the v4 readers (Android)

Status: plan, 2026-12-04. Owner decision: the next Prime Minutes version ships two v6 models and nothing
else as summarizer: **Prime6-3.5GB** (8 GB phones) and **Prime6-2GB** (smaller phones), chosen by RAM.
The maintainer publishes both on HF with a manifest (sizes, SHA-256, revision) and the custom LiteRT
engine. Until then `LlmRegistry` holds TODO placeholders (`pendingArtifacts = true`) and the v4 readers
stay. Nothing below is deleted yet.

## 1. Already in place (branch prime6-v6-android)

- Engine: per-token int8 KV, full sampler (repeat, DRY, bias, min-length EOS ban), SWA-512 append-only guard
  (`cpp/mfa`, host tests in `tools/mfa-host-tests`).
- `ModelCard` `mode: one_pass`; cards `prime6-3.5gb-v6.json` and `prime6-2gb-v6.json` (same prompt and sampler,
  shared with iOS verbatim).
- `LlmRegistry`: `PRIME6_ID` (gate `PRIME6_MIN_RAM` 7 GiB), `PRIME6_2GB_ID` (gate `PRIME6_2GB_MIN_RAM` 5 GiB),
  `v6For(totalMem)`, `auxCtx` (Ask / bench / probes at 4096). All gates need device validation.
- `OnePassLane` + `ReaderWorker.readOnePass` (minutes + title only).

## 2. Gates (estimates, to validate on the A53 / Note10+ and a 6 GB phone)

| Model | totalMem gate | Phones | Estimate (reader / with live ASR) |
|---|---|---|---|
| Prime6-3.5GB | ≥ 7 GiB | 8 GB | ~4.5 GB / ~5.8 GB |
| Prime6-2GB | ≥ 5 GiB | 6 GB | ~3.1 GB / ~4.4 GB |
| none | < 5 GiB | 4 GB | no on-device summary (open question below) |

The live-reading gate is the model's gate (`ReaderWorker.liveReaderCapable`). If 6 GB phones fail at 32k,
lower Prime6-2GB's `maxCtx` to 16k before raising the gate.

## 3. What goes in the migration version

Commit order (each one builds and passes `testDebugUnitTest`):

1. **Registry flip.** Fill both v6 entries from the manifest (`pendingArtifacts = false`). `DEFAULT_ID` becomes
   `v6For(totalMem)` (needs a context, so `LlmRegistry.defaultFor(totalMem)`); E2B / E4B v1 / E4B v2 get
   `replacedBy` = the v6 model for the phone's RAM (or are dropped from `ALL` once nothing reads their ids).
   Settings lists only `V6_IDS` the phone fits (one chip on most phones; the picker may become a read-only row).
2. **Settings migration.** A saved `llmModelId` of a v4 model maps to `v6For(totalMem)` (`LlmRegistry.current`);
   on a phone below every gate the summary is off with a clear message (no silent E2B fallback).
3. **Model files.** After the v6 model is installed and its weight cache is built, delete the v4 folders
   (`gemma4-meeting-agent-e2b-mobile-v1`, `gemma4-meeting-agent-e4b-mobile`, `gemma4-meeting-agent-e4b-mobile-v2`)
   through the existing `reclaimReplacedLlm` path (it already waits for the successor). ~1.3–3.3 GB freed.
4. **Remove the reader lane.** `core/reader/ReaderLane.kt`, `MeetingReader.kt`, `ReaderGuard.kt`, `ReaderCard.kt`
   (note protocol), checkpoint / resume (`ReaderCheckpoint`, `SessionLibrary.saveNotes/loadNotes` writers),
   `ReaderWorker.readOnce`'s reader branch and `finishLane`, prose segmentation (`ReaderLane.proseParts`).
   `ReaderProtocol` keeps what one-pass uses (`formatTs`, `parseTs`, `parseLine`, `cleanText`, `repairTimestamps`,
   `Line`); the rest goes.
5. **Tests and goldens.** Remove `ReaderParityTest` and its goldens (`tools/reader-parity`, the 8k/4k
   `phone_live.py` goldens), `ReaderResumeTest`, `NoteCapTest`, `LongLineTest`, `ReaderGuardTest`,
   `SegmentedProseTest` (+ `prose_parts.json`, shared with iOS: coordinate), `MeetingLanguageTest` only if
   language detection goes too (one-pass still may need it for an English prompt: keep). Card tests for the v4
   cards go with the cards.
6. **Cards and prompts.** Delete `gemma4-meeting-agent-zh.json`, `gemma4-meeting-agent-zh-v2.json`; the
   `system_prompt.txt` downloads go with the v4 specs. `ModelCard.parse`'s fallback to the default card's
   reader sections (one_pass) is replaced by a schema-2 card without them; `mode` stays.
7. **UI.** The Agent panel (`ui/AgentPanel.kt`) shows notes, windows and the reading bar: reduce it to the
   one-pass states (prefilled tokens, part k, writing) or hide it. The notes / actions tabs of a session
   (`SessionRedesign.agentNoteGroups`, action items) show only for sessions saved with notes; new sessions have
   minutes only. Strings of removed UI go from all three `values*` files (ResourceLanguageTest).
8. **Docs/media.** README, guide, slides (zh-TW) and their screenshots: "AI notes" becomes "one-pass minutes".

## 4. What stays

- **Saved sessions.** Notes, actions and summaries already embedded in `.m4a` files / sidecars stay readable;
  only writing them stops. Keep the readers of the notes sidecar and `ExportNotes` (old meetings export as before).
- **Provenance.** Old meetings keep their model id (`LlmRegistry.byId` must still resolve v4 ids to a name:
  keep a tiny "retired" table of id → display name when the specs go).
- **Ask / RAG.** Today Ask loads the reader spec with the Gemma card's Ask prompts (`AskEngine.open`). After the
  removal it runs on the phone's v6 model at `auxCtx` = 4096 with the v6 card's `ask` section (today a copy of
  the mobile-v2 prompts). **Maintainer question:** is Prime6 trained / acceptable for citation-tagged Q&A with
  those prompts, or does it ship its own Ask prompt (or a separate small Ask model)? Ask retrieval
  (EmbeddingGemma) is unaffected. Ask's "notes" provenance becomes empty for new meetings.
- **Engine.** `cpp/mfa` keeps both KV modes until no per-tensor graph ships; then the 7-input path can go.

## 5. Open questions for the maintainer

1. Manifest: repo, revision, file layout and names, sizes, SHA-256 for both models; graph signatures and
   scale-tensor names; SWA window (guard set to 512 as a placeholder); whether Prime6-2GB shares the prompt,
   sampler and 32k context.
2. merge6 contract (Android and iOS differ today, see the TODO in `OnePass.merge`), title prompt
   (`v5_title.py`), meta-cut rule, DRY breakers, whether penalties see the prompt (`lt_server.py`).
3. Phones under 5 GiB: no summary, or a server/opt-in path?
4. Ask on Prime6 (above).
