# Prime6 migration: v6 one-pass summarizers replace the v4 readers (Android)

Status: plan 2026-12-04; Android steps 1-7 done 2026-12-06 (§7, §8). Owner decision: the next Prime Minutes version ships two v6 models and nothing
else as summarizer: **Prime6-3.5GB** (8 GB phones) and **Prime6-2GB** (smaller phones), chosen by RAM.
The maintainer publishes both on HF with a manifest (sizes, SHA-256, revision) and the custom LiteRT
engine. Until then `LlmRegistry` holds TODO placeholders (`pendingArtifacts = true`) and the v4 readers
stay. Nothing below is deleted yet.

## 0. Outcome (read first — the plan below is the 2026-12-04 record, kept as history)

Done: both v6 models are published and shipped (Prime6-3.5GB @33c54830, Prime6-2GB @c740721f; no
`pendingArtifacts`). The v4 reader was removed (§8, 2026-12-06) — including `tools/reader-parity`
and `ReaderParityTest` — and the Gemma cards are gone as *reader* cards (the two Ask cards returned
as Ask-only specs, §7). Display naming: the Ask model formerly called "E4B mobile-v2" is now
**Prime4** (same internal id `gemma4-e4b-meeting-agent-zh-mobile-v2` and HF slug
`Luigi/gemma-4-E4B-meeting-agent-zh-LiteRT`; only the display name changed). **Prime8** remains a
scaffold (`pendingArtifacts = true`, never offered/downloaded/run; `docs/design/prime8-scaffold.md`).
Shipped gates (code, `LlmRegistry`): Prime6-3.5GB offered and live from `PRIME6_MIN_RAM` = 7 GiB;
Prime6-2GB offered on every phone (`minRam` = 0) and live from `PRIME6_2GB_MIN_RAM` = 5 GiB.
Ask (§7, superseding §4): separate engine on the 4k `ASK_MODELS` (`auxCtx` = 4096), Prime4 when the
phone reaches `E4B_MIN_RAM` (7 GiB) and has it installed else E2B; `askOnV6` off.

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

The live-reading gate is the model's gate (`ReaderWorker.liveReaderCapable`: the generic
4 GiB floor and the model's `liveMinRam`, plus at least 6 cores). If 6 GB phones fail at 32k,
lower Prime6-2GB's `maxCtx` to 16k before raising the gate. (As shipped, §0: the table's ≥ 5 GiB
row is Prime6-2GB's *live* gate — it is offered below 5 GiB too, and summarizes post-hoc there.)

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
- **Ask / RAG.** *(Superseded by §7: Ask keeps the Gemma models in a separate engine; it does not
  run on Prime6 unless `askOnV6` is set.)* Today Ask loads the reader spec with the Gemma card's Ask prompts (`AskEngine.open`). After the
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

## 6. Prime6-3.5GB published (HF @33c54830, engine @280605e5, docs c55b41b4)

- Registry entry and card now hold the published values: the six files with their sizes and SHA-256 hashes from
  manifest.json; summary_prompt.txt and title_prompt.txt byte for byte (the hashes are checked in OnePassCardTest);
  sampler_profile.json (T 0.7, top-k 40, top-p 0.95, min-p 0.05, softcap 30, seed 1, 1024 prompt-tail history,
  repeat 1.05/256, DRY 0.8/1.75/2/512, breakers \n : " *); stops {1, 106}; the ML07G min-length rule (3 rounds, ban
  [106,1], [1408,11722] once all plan items have a section); the meta guard regex; merge6 with "；" titles.
  Prime6-2GB keeps placeholders and is not offered.
- Engine: the maintainer's mfa_engine (split cache, voxsum.split_attn, per-token int8 KV write) is built in-tree;
  we do not use their prebuilt .so. The softcap and sampler chain live in our sampler.cc, mirroring lt_server.
- iOS must follow: drop the {len} length rule and the 決定/待辦 split (the published prompt has neither), use stops
  {1,106} and T 0.7, adopt the split engine, and use the same merge6 ("；" join, length without whitespace or anchors).

### Release gate

ReaderRegressionGate (Check A and Check B, checklist §4) must run **inside the app on a physical phone** before any
release that offers Prime6. Host tests, the emulator and unit tests do not count. Also measure peak RSS against the
maintainer's 3.12 GB (VmHWM, 3,600-token prompt) to confirm the 7 GiB gate.

## 7. Done on Android (2026-12-05, branch prime6-v6-android)

- Registry: only Prime6-3.5GB (totalMem >= 7 GiB) and Prime6-2GB (default on every other phone, no lower gate).
  Gemma ids are `RETIRED_NAMES` (provenance only); a saved Gemma choice maps by RAM; their three folders are in
  `RETIRED_LLM_DIRS`. Prime6-2GB @c740721f: aux, both embedders and the tokenizer are byte-identical to 3.5GB
  (~1.77 GB): `ModelManager.reuseSource` copies them from an installed 3.5GB instead of downloading (one model is
  installed per phone in practice: 2GB download ~3.4 GB, 3.5GB ~4.4 GB). Each model has its own folder, hence its
  own XNNPACK weight cache (`<dirName>/weights.litert-<version>.xnnpack_cache`): never shared.
- Engine: HF Prime6-mfa-engine `0218b137` src/ is byte-identical to the in-tree base `280605e5`; nothing to port.
- Live prefill in `feed_slice_tokens` (512) slices; the tail + turn suffix only at Stop.
- zh-CN: OpenCC s2t on the transcript before the model; the minutes go back to the user's script after merge6.
- Ask (owner decision 2026-12-06, supersedes the line below): Ask keeps the Gemma meeting agent until Prime8 —
  Prime4 (display name; id `gemma4-e4b-meeting-agent-zh-mobile-v2`, HF slug unchanged) on phones from `E4B_MIN_RAM` (7 GiB) that have it installed, else E2B mobile-v1 (`LlmRegistry.askSpec`,
  `ASK_MODELS`: outside `ALL`, never offered as summarizer; cards `gemma4-meeting-agent-zh{,-v2}.json` restored
  byte-identical, mode `reader` read for template/sampler/Ask only). Ask is on by default (key `askOn`); the
  Gemma model is fetched in the background only when Ask is on (`ModelPrefetch.maybeFetchAsk`). Their folders are
  no longer in `RETIRED_LLM_DIRS` (E4B mobile-v1 stays retired). Ask on Prime6 stays behind `askOnV6` (off, no UI).
  Ask is still refused while a recording / transcription / summary runs (`RunRegistry.busy`): never co-resident
  with a Prime6 summary.
- (superseded) Ask: on the summarizer, zero-shot at 4k, off by default (`askOnV6`); `[` added to Ask's DRY breakers; no note
  bonus in retrieval.
- Known issues: #10 (summary quality) improved, not closed; #11 English meetings (the v6 prompt is zh-TW).

## 8. Done on Android (2026-12-06, branch prime6-v6-android)

- §3 steps 4-7: the v4 reader is removed — `MeetingReader`, `ReaderLane`, `ReaderCard`, `ReaderGuard`, the notes
  checkpoint / resume and the guard sidecar, `ReaderParityTest` + goldens + `tools/reader-parity`, the reader-only
  tests, both Gemma cards and `ModelCard.DEFAULT`. `ReaderProtocol` keeps what one-pass uses (`formatTs`,
  `parseTs`, `parseLine`, `cleanText`, `repairTimestamps`, `toLine`, `Line`) and the `Note` type (Ask's
  provenance of old meetings). Cards are one_pass only (schema 1, no `budget` / `reader` / `prose` / languages).
- UI: no Notes tab, no 核對, no action items (card, setting, events). The Agent panel shows the reading state only
  (loading, reading part k, writing part k, summary, done) and the context fill. Old meetings open as before; a
  saved v4 journal is kept unchanged in the file (written back on save) but not shown. Old meetings' saved action
  items still go into shared documents. Ask is unchanged (owner decision pending).
- Title grammar from the card (`title.max_chars` 36, `min_chars` 4, `exclude_chars` `\n#[]「」"`, both cards):
  tokens holding an excluded character are banned while the greedy title is sampled, then the reply is cut to its
  first line and 36 characters (`ModelCard.TitleCard.clean`).
- SWA snapshots: `one_pass.swa_snapshots` = 4 on both cards → `MfaEngine.setSwaSnapshots` (JNI, clamped 0..16,
  overrides `MFA_SWA_SNAPS`), set by `ReaderWorker` at load. Note: the title call starts from a reset cache
  (`resetCache` drops the snapshots), so the snapshots only pay off once the title forks from the minutes' prefix;
  measure on device before relying on it.
- Settings: the Prime6 hint says 2GB runs on every supported phone, 3.5GB from `PRIME6_MIN_RAM_GB` (8 GB phones).
- Device validation still needed (Note10+, A53): ReaderRegressionGate Check A/B, a live recording end to end
  (panel states, title length, no notes UI), an old meeting with notes opening and re-saving, the release
  (minified) build launching and summarizing, peak RSS with snapshots on.

## 9. Decoding parity for Prime6 v2 Option C (2026-12-17, item 217, opt-in)

The 43-meeting LiteRT evaluation of Option C kept `T=0 + restart_guard v1` (q12 0.5379 → 0.5985, stops 37/43 →
42/43, rep4 ≤ 0.08). Both are card settings, off for every shipped card:

- `temperature: 0` (or `temp: 0`) in the card's `sampler`: the engine's v6 chain applies softcap, bias, the
  min-length ban, repeat penalty and DRY, then takes the argmax (`sampler.cc draw_chain`, `temp <= 0`; host test
  `test_greedy_chain`). No floor, no fallback; the min-length rounds use the same sampler, so they are greedy too.
- `restart_guard: "v1"` in the card's `one_pass` or `sampler` section, at its top level or under `min_length`
  (`"none"` / absent = off): `core/reader/RestartGuard.kt`, a port of `restart_guard.py` checked against 431
  reference vectors (`tools/restart-guard/gen_vectors.py`). The first reply stops at its first restart line once
  the plan's topics are written (checked per completed line while streaming) and is not extended; in a min-length
  round the meta guard goes first, then the reply plus the round is cut at its first restart and the rounds end.
- `SamplerProfile.parse` also reads the published `sampler_profile.json` shape (`temperature`, `logit_softcap`,
  `repeat_penalty {value, last_n}`, `dry {…}`, `history.prompt_tail_tokens`, `order`), so a card's `sampler` may be
  that file as published; the Prime6 file at c740721f reads as the Prime6 cards' sampler.
