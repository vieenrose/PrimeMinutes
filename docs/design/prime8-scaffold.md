# Prime8 scaffold (Android)

Status 2026-12-06: scaffolding only. Prime8 day4e is frozen but not on HF; nothing here changes Prime6 or the
shipped models. Source of the contract: maintainer answers 2026-12-06 and meeting-summarizer PR #6
(`eval/rag_prompt_v8.py`, branch `v8/day1-eval-scrubber`).

## What is card-driven

- `ModelCard.mode`: `one_pass` (Prime6) or `brief` (Prime8 SUMMARY_BRIEF_500). A `brief` card needs a `brief`
  section, a `one_pass` card a `one_pass` section.
- `system_header` (optional): put before every task prompt built from the card (brief, title, Ask system
  prompt). `enable_thinking` is read and always false.
- `brief`: `prompt` (`{transcript}` slot), `max_tokens`, `max_chars` (500), `swa_snapshots` (4), optional `sampler` (else the
  card's), optional `guard` (below). Runner: `core/reader/BriefWriter.kt` (post-hoc, whole transcript, one
  turn). Not wired into `ReaderWorker` yet: the pipeline still runs `OnePassLane` for one-pass cards only.
- `title.source`: `outline` (Prime6, minutes outline) or `transcript` (Prime8, whole transcript, same
  `[系統模式...]\n[逐字稿]\n{transcript}` prefix as the brief); `title.stop` (Prime8 `\n`),
  `title.max_chars` (20), `title.max_words` (10), `title.long_prompt` (`> 32k` fallback over stripped
  `BriefWriter.briefOutline`). In `BriefWriter.write`, when `title.source == transcript` and the
  transcript fits `ctx`, `TITLE` runs first and `brief` reuses the hot KV prefix via `llm.reset()`
  (zero double prefill); when it exceeds `ctx`, `brief` runs first and `title` falls back to
  `long_prompt`. Shared by `OnePassLane` and `BriefWriter.titleCall`; Prime6's title call is unchanged.
- `brief.guard` (maintainer BriefGuardConfig): `ramp_start` 446, `ramp_end` 488, `eos_boost_start` 1.5,
  `eos_boost_end` 24 (only right after a sentence end), `hard_cap_chars` 500, `max_timestamps` 6,
  `sentence_ends`. Implemented app-side (`core/reader/BriefGuard.kt`, a `GenerationGuard`): Kotlin computes
  the boost per token and the engine adds it to the stop ids' logits (`MfaEngine.setEosBoost`, native
  `Sampler::process(..., boost)`, reset to 0 by every generate). Used ONLY by the brief call
  (`ReaderLlm.generateGuarded`); title and Ask never pass a guard.
- `ask` optional fields (absent = today's Ask, byte-identical prompts): `max_excerpts` (K),
  `excerpt_tokens`, `question_before` / `question_after` (`{question}`; the query sandwich),
  `order` (`rank` | `inverted_u`), `citation` (tag template, default `[[{k}]]`) and `citation_pattern`
  (regex, group 1 = k), `abstentions`, `sampler`.
- Registry: `LlmRegistry.PRIME8_ID` (`prime8-d4e`), card `model_cards/prime8-d4e.json`,
  `pendingArtifacts = true`: never offered, picked, downloaded nor run (`readerChoice`/`runnable` fall back to
  Prime6).

## What remains for publication

1. HF repo + revision; real SHA-256 of every file (only the main graph's prefix `35a131e2` is known;
   2,661,121,280 B; `.ids` K=31735, 126,944 B). Confirm the shared files (auxiliary, embedders, tokenizer)
   are Prime6's — the entry assumes so, unverified.
2. Signatures check at publication (split graph C 32768, SWA 512, prefill_128/512/1024 + decode); template
   and stop ids (assumed Prime6's).
3. Sampler decision: C++ GenerateConfig (greedy + DRY 0.8/1.75/2, in the card now) vs lt_server_v8 (top_k
   40, top_p 0.95, min_p 0.05, temp 0.8).
4. Citation format: `[[k]]` (day4e eval, in the card now) vs `[M編號 | YYYY-MM-DD | mm:ss]`
   (`rag_prompt_v8.py`): a card change (`citation`, `citation_pattern`); the tag expansion
   (`AskEngine.expandTags`) already takes the card's pattern. Ask's 14k-token budget exceeds `auxCtx` (4096):
   decide Ask's context for Prime8 before setting `excerpt_tokens`.
5. Guard curve: linear 1.5 -> 24 over [446, 488] is this port's reading; check against `mfa_guards.h`.
6. Wire `mode: brief` into `ReaderWorker` (post-hoc and live) and the session UI (a brief, not `##` minutes);
   RAM gates (placeholder: Prime6-3.5GB's 7 GiB); the >32k path (rolling ledger) is not implemented.
7. Device validation (Note10+, A53) before flipping `pendingArtifacts`.
