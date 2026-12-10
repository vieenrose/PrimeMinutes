# What Yuanbao AI does better than Prime Minutes for meeting participants

Status: research note for #21, 2026-12-09. Sources checked 2026-12-09.
Scope: **practical participant utility** — surviving the meeting while it happens, and
turning talk into finished work afterwards — not summarization benchmarks. Yuanbao claims
are verified against Tencent's own pages (cited as `[Y#]`); Prime claims are verified
against this repo at `361dc4d8` (Android, cited as `[P#]`). Vendor marketing numbers are
labelled as vendor claims, not re-measured here.

> **Correction to the issue's premises.** The issue compares Yuanbao against **Prime4**
> (the v4 windowed note reader). Prime4 was retired and the v4 reader removed in
> 2026-12 [P1][P2]; the shipped summarizer is now **Prime6** (32k one-pass, 2 GB / 3.5 GB
> cards) [P2][P3]; a `prime8-d4e` brief-mode scaffold exists but is **not shipped**
> (`pendingArtifacts = true`, excluded from `OFFERED`, `BriefWriter` not wired into
> `ReaderWorker` [P2][P12]). Several issue claims are therefore historical. Where a gap survives in a new form, this note says so explicitly.

```mermaid
flowchart LR
    subgraph YB["Yuanbao AI (Tencent Meeting)"]
        Y1["Live digests: overview + 小结, danmaku, Turbo 立即总结"] --> Y2["Live co-pilot + proxy: 问元宝 / AI小助手Pro alerts, web, files; AI托管"] --> Y3["Post: templates, 图文总结, 去元宝 generation"]
    end
    subgraph P6["Prime Minutes today (Prime6)"]
        P1["Live transcript (~2 s) + silent prefill; no digest until Stop¹"] --> P2["Ask locked while pipeline runs; no alerts"] --> P3["One-pass minutes from full transcript; PDF/Word export; extractive Ask (4k Gemma)"]
    end
    Y1 -.->|"gap 1: catch-up"| P1
    Y2 -.->|"gap 2: alerts / live Q&A"| P2
    Y3 -.->|"gap 3: lenses, image cards"| P3
```

¹ Except meetings long enough to fill one part (see §2.1).

## 0. What changed since the issue was written against Prime4

| Issue premise (Prime4, historical) | Prime6 today | Verdict |
|---|---|---|
| 40-char `NOTE [m:ss] (TYPE)` DSL, 5-tag ontology forced on every recording | One-pass prose minutes: 3–6 `##` topics, coherent paragraphs, a `[m:ss]` anchor per sentence [P3] | **Closed** — no tag ontology remains |
| Final prose written only from `compactNotes` (≤3,900 chars, 4k restarts); context lost at windowing | Each part is read from the **full rendered transcript** in one user turn (32k ctx); each part is capped to ≤6 topics by merge6 (`OnePass.cleanPart`), and parts are then concatenated verbatim with a blank line (`OnePass.mergeParts`, no cross-part de-duplication) [P3][P4]. Loss is now only at part boundaries, not a 3.9k note bottleneck | **Closed within a part** |
| 32.8 % of summaries over the 2,000-char target | Card sets `min_chars 1500`, `max_tokens 3000`, ≤6 topics [P3]; no equivalent spill figure has been published for Prime6 in this repo | Not carried over; needs a Prime6 measurement, not comparable as-is |
| ~8–9 min to first reading turn (1,500–2,000-token windows) + ~67 s median decode lag (Reno7, E4B v2) [P2] | Different mechanism entirely: append-only prefill behind a 10 s watermark on a low-priority thread; **no generation happens live** until a part fills or recording stops [P4][P5] | **Replaced by a different gap** — see §2.1 |
| Live notes strip connective tissue; speaker abstention ("發言者") | Live *transcript* is shown verbatim with speaker colours; the **prompt** still forbids naming a speaker the transcript doesn't name [P3], and summary display resolves `S#` → the user's name at display time, so a later rename reaches the summary [P8] | Partly mitigated (§2.3) |
| Ask locked during recording ("請等目前的錄音…") | Still true, by design: Ask is refused while recording/transcription/reading runs — "the pipeline always wins" [P7]. Ask still runs a **4k Gemma v4 model**, not Prime6: `ASK_MODELS` = Prime4 (E4B mobile-v2) on ≥7 GiB phones that have it installed, else E2B mobile-v1; `askOnV6` is off by default with no UI, and even when on, `auxCtx` caps Ask at 4,096 tokens [P2][P7]. Retrieval is wider than at issue time: fused keyword+semantic excerpts across this meeting → its collection/source → the whole library [P7] | Lock **still open**; retrieval scope much wider, answer model unchanged (4k) |
| Exports need manual speaker cleanup before sharing | Rename / merge / boundary editor exist [P9]; display-time name resolution means renames propagate to the summary without re-running the model [P8] | Partly mitigated (§3.4) |

One stale-doc finding: `docs/ARCHITECTURE.md` §"Meeting reader" still describes the
retired Prime4 protocol (1,500-token windows, `compactNotes`, `ReaderParityTest` — none
of which exist in `core/reader/` today). Worth a separate docs fix; this note cites code
and cards, not that section.

## 1. The Yuanbao suite, as verified

All features below are Tencent Meeting's cloud RTC product (account + meeting session +
cloud transcription). Conditions matter: several headline features are quota-, tier- or
consent-gated, which the issue understates.

**Live notes — 元宝笔记 (formerly 元宝纪要).** Two panes: a refreshable **会议概览**
(overview: conclusions + todos, copy/refresh/expand) and narrative **会议小结** digests [Y1]. Notes also scroll in the **弹幕区 (danmaku)** overlay; tapping a danmaku opens the
panel at the latest note, and it can be hidden in Settings [Y1]. Two modes consume
separate monthly minute quotas: **Turbo (极速模式)** updates more promptly, supports
**立即总结** and overview refresh in-meeting, and generates the post-meeting illustrated
summary immediately; **Standard** has longer update intervals, supports **neither**
in-meeting 立即总结 **nor** manual overview refresh, and queues the illustrated summary
[Y1]. Tier gates [Y13]: the Free tier is Standard-only (100 min/month of 元宝笔记, no
Turbo); Pro/Business get unlimited Standard plus 300/400 Turbo min/month; Enterprise/Edu-Plus
caps are not published. 图文总结 is metered separately as 智能纪要 (Free: 2/month across
all templates; Pro: 2 图文总结/month; Business: 5) [Y13]. Hosts/co-hosts can switch
元宝笔记 off for a meeting (主持人工具) and enterprise admins can disable it org-wide [Y1]. Tapping a member's name (in the roster or the
notes) shows that member's views across the call [Y1] (that is the live 元宝笔记 pane;
the transcript-page 总结Ta的观点 button below is a different, post-meeting feature [Y4]). Notes can be paused/resumed [Y1].
The "~2-minute refresh" figure is a vendor claim from the August 2025 launch post [Y3],
corroborated by third-party hands-on reviews, but the current help page states no
interval — treat 2 min as reported cadence, not an SLA. "Atmosphere" (还原真实氛围:
tone/attitude sensing) is a headline vendor claim [Y2][Y3]; no independent measurement
exists in the sources consulted.

**Live Q&A — 问元宝 / AI小助手Pro.** 问元宝 answers in-meeting (once live transcription
or 元宝纪要 is on) and post-meeting from the transcript [Y4]. Two features belong to the
**post-meeting recording page only (会外)**, not the live call: tappable timestamps that
seek and autoplay the recording, and one-tap 总结Ta的观点 from a transcript speaker name
[Y4]. Note 问元宝 is still in gradual rollout (逐步灰度) [Y4].
AI小助手Pro adds: **智能提醒** (alerts when "me", a watched speaker, or a set topic is
mentioned — including a suggested reply, e.g. "how can I answer this?"), **live web
retrieval**, and **file/image upload** (docs, slides, screenshots) answered against the
meeting [Y5][Y12]. Pro is a paid tier (unlimited questions on professional/commercial/
enterprise plans; free tier limited) [Y5]. Asking about the *current meeting* needs the
host to have live transcription on; general/web questions do not — Tencent says Pro answers
those "like a search engine" even when the host has not enabled in-meeting transcription [Y5]. The underlying model is described by Tencent as 混元千亿参数级
("hundred-billion-parameter class") [Y5] — a class claim, not a published parameter count.

**AI 托管 (proxy attendance).** The Yuanbao bot joins the RTC meeting *in your place* —
before you arrive, across double-booked meetings, or when you step out mid-call — and
delivers notes afterwards [Y6][Y7]. Hard limits the issue omits: encrypted, locked, registration-only, invite-only /
org-members-only, webinar, overseas, special-invite and waiting-room meetings cannot be
proxied, nor cancelled ones, nor meetings that disallow 元宝纪要; the proxy is cancelled when
your main account joins; enterprise admins manage the permission in the admin console
(host-side control is via disallowing 元宝纪要 or removing the bot); a visible "AI托管"
badge marks the bot [Y6]. It requires the Tencent Yuanbao client and account [Y6]. Also
metered under the 元宝笔记 minute quota [Y13].

**Post-meeting.** 图文总结 (illustrated/chart summary) from the notes [Y1][Y11];
one-click **去元宝保存并提问** into the full Yuanbao workspace (web search, drafting,
cross-meeting questions) [Y1]; long-press a single note on mobile to share it as an
image card [Y1]; notes from v3.44+ are viewable multi-device [Y1]; smart-recording pages
add inline "+随时添加想法" personal notes [Y11]. Two different template systems exist
and should not be conflated:

- **Live lenses** on the notes themselves: **学霸笔记** (lecture/study: bolded key
  points, difficulties marked, explain-on-demand via 去元宝) [Y8] and **面试助手**
  (interview: auto-detects interviewer vs candidate, follow-up question suggestions,
  post-hoc candidate assessment) [Y9]. Tencent also describes a *candidate-side live coach*
  (encouragement, rambling nudges, decoding the interviewer's intent) [Y9] — that presupposes
  live generation, not a post-meeting summary lens.
- **Post-meeting templates** in 智能录制 (five at last count): 学习笔记, 汇报总结,
  项目启动纪要, 客户拜访纪要 (**MEDDICC**), 客户分析 (**BANT**) [Y10].

**Bilingual meetings.** Tencent Meeting also meters a live **AI 同传** (simultaneous
interpretation: 40 / 100 / 100 min per month on Free / Pro / Business) [Y13]. Prime
has no equivalent, and Prime6's prompt is zh-TW only (English meetings: known issue #11
[P2][P12]).

## 2. Real-time utility: where the gap actually is now

### 2.1 "I zoned out for 90 s — catch me up now" · **still open, different shape**

Yuanbao: a fresh 小结 every ~2 min (vendor-reported [Y3]), peripheral danmaku, and on
Turbo an explicit 立即总结 button [Y1].

Prime6 today: the live transcript itself appears ~1.92 s after speech (setting,
0.16–1.92 s) [P9] — the raw material for catch-up is already on screen, and scrolling
back doesn't get yanked [P9]. But there is **no digest**: the reader only prefills
(settled lines behind a 10 s watermark, polled every 400 ms [P4][P5]) and shows status
in the Agent panel. Generation happens when a part fills or at Stop [P4].

Part size is derivable from the cards: ctx 32,768 − reply budget 3,000 − slack 256 −
prompt/tail overhead, with `part_tokens: 0` ("all the context leaves") [P3][P4]. That
is ≈29k transcript tokens before part 1 closes — hours of ordinary speech, not minutes.
So for a typical meeting the first minutes appear **after Stop** (streamed block-by-block
during generation since #18 [P5]), which is a *longer* wall-clock wait than Prime4's
~8–9 min first turn — bought back with full-context fidelity. On phones under the live
gate (totalMem < 5 GiB for Prime6-2GB; < 7 GiB where the 3.5GB model is selected [P2])
reading is deferred until after transcription [P1][P5].

### 2.2 Macro state for a latecomer · open

Yuanbao keeps a pinned, refreshable 会议概览 above the micro-digests [Y1]. Prime6 has
no live macro state: the Agent panel shows *process* (loading / pre-filling N tokens /
listening live [P5]), not *content*. A latecomer can scroll the live transcript, but
nothing answers "what has this meeting decided so far?" until Stop.

### 2.3 Who said it · structurally open, mitigated after the fact

Yuanbao gets verified roster names free from RTC identity, and tap-a-name → their views
[Y1]. Prime Minutes records a single microphone: live labels are `S1/S2…`, provisional
near the edge (revised for ~5–10 s; the reader's watermark stays 10 s behind for this
reason [P4]), and names exist only once the user assigns them (rename/merge, People +
voice-matching suggestions after the meeting) [P9]. Mitigations that already exist:
colour-coded live labels, and display-time `S#`→name resolution so post-hoc renames
fix the summary everywhere it's shown/exported [P8]. What does not exist: tap-a-speaker
→ "their stance so far" during the meeting, and any live name at all. The tap-a-speaker
view itself is buildable offline (filter transcript + settled summary by speaker id);
verified identity is not — see §6.

### 2.4 Active co-piloting · still open (three distinct sub-gaps)

1. **Mention rescue.** AI小助手Pro alerts on me / watched speaker / keyword and can
   draft a reply [Y5]. Prime6 has no watcher at all; the phone can be in a pocket
   while the transcript scrolls unseen. → Opportunity 2 (§5).
2. **Live knowledge lookup.** 问元宝/AI小助手Pro answer from the live transcript plus
   web/file context mid-debate [Y4][Y5]. Ask is refused while the pipeline
   runs [P7], and is offline by design. The refusal is a *resource* decision, not only a
   policy one: Ask today loads its **own** 4k Gemma `MfaEngine` (`ASK_MODELS`,
   `auxCtx = 4096`) [P2][P7] — a second LLM that cannot sit in RAM beside live ASR +
   diarization (~1.25 GB PSS) and the resident Prime6 reader (~3.1–3.3 GB) without risking
   the low-memory killer [P2][P12]. Even if Ask were later unified onto the resident Prime6
   engine, live Q&A would then contend with prefill for it (see Opportunity 1 risks).
   Offline lookup against what was already said — in this room or in past sessions — is
   open and valid; only web/file lookup is cloud-only (§4).
3. **Stepping away.** Prime Minutes keeps recording if the phone stays in the room —
   the foreground service is not tied to the screen [P9] — but an incoming call or
   another app taking the mic interrupts capture (the UI warns), and one phone cannot
   be in two double-booked rooms. AI托管 solves both by joining as a bot [Y6]; that
   is a platform capability, not a model gap (§6).

## 3. Post-meeting utility

### 3.1 Domain fit · still open

Yuanbao ships live lenses (学霸笔记 [Y8], 面试助手 [Y9]) and post-meeting templates
(BANT, MEDDICC, 汇报总结, 项目启动… [Y10]). Prime6 has exactly one prompt: a
meeting-shaped brief (3–6 topics, decision discipline, cite-every-sentence) [P3].
Lectures, trainings, interviews and sales calls are compressed into that mold — e.g. a
lecture's "difficulties" and an interview's Q&A structure have nowhere to go.
→ Opportunity 3 (§5).

### 3.2 Synthesis fidelity and shape · closed vs Prime4, still behind on visuals

The Prime4 lossy-note bottleneck is gone (§0). Remaining deltas: (a) multi-part
meetings are not de-duplicated: merge6 only caps each part at ≤6 topics, and parts are
joined verbatim with a blank line (`OnePass.mergeParts`) [P4]; (b) Yuanbao produces
图文总结 chart/diagram summaries [Y11] — Prime6 exports prose minutes to PDF and Word
(plus `.pmin` session files and whole-summary clipboard copy) [P10], no charts; (c) Prime6's counter-advantage is provenance: every
sentence carries a tappable `[m:ss]` anchor that seeks the audio [P3][P9], comparable
to Yuanbao's timestamp溯源 [Y4].

### 3.3 Turning talk into artifacts · partly open

Yuanbao's one-click handoff to a 100B-class workspace (draft email, slide outline,
cross-reference a PRD, synthesize across ten meetings) [Y1][Y5] has no offline
equivalent, and Prime's Ask is deliberately *not* that: its card prompt forbids adding
anything outside the retrieved excerpts, caps answers at 320 tokens over ≤8 excerpts /
800 tokens [P2][P7]. That is a faithfulness choice, not an oversight — a drafting mode
would trade exactly the property the Ask eval (`tools/quality-eval/score_ask.py`) measures.
What Prime already has that the issue's Prime4 framing missed: **cross-meeting Ask**
(this meeting → collection/source → whole library, with meeting routing [P7]) and
**single-session exports** (.pmin with audio embedded, PDF/Word ± audio [P10]; library
multi-select offers only select-all / add-to-collection / delete [P9], no group export).
Missing: generative drafting, per-item image cards, any multi-device continuation.

### 3.4 Janitorial tax · partly mitigated

Yuanbao needs zero speaker cleanup (roster names [Y1]) and syncs to desktop [Y1].
Prime's cleanup tools exist (rename/merge speakers, reassign a line's speaker, in-place line
editing, boundary nudging and line splitting [P9]; there is no merge-lines action) and renames propagate to the summary at display time [P8], but the work is
still the user's, and sharing is a file handoff from one phone (share sheet:
.pmin / PDF / audio [P10]), not sync. Long-press-one-block image sharing [Y1] has no
equivalent — summary blocks support tap-to-seek citations and whole-summary copy
only (`SummaryProse` renders plain paragraphs, no per-block menu [P10]). → Opportunity 4 (§5).
Inline "+add my idea" notes [Y11] have no equivalent: sessions do persist in-place edits to
the summary and to transcript lines (`user_edited`, undoable) [P10], but there is no separate
personal-notes layer beside the record.

## 4. Updated scorecard

| Participant job | Yuanbao (verified, with conditions) | Prime6 today | Status |
|---|---|---|---|
| "Zoned out 2 min — catch me up" | ~2-min 小结 (vendor [Y3]) + danmaku + Turbo-only 立即总结 [Y1] (not on Free) | Live transcript ~2 s [P9]; **no digest until Stop** on typical meetings (§2.1) | **Open** |
| "Where are we overall?" (latecomer) | Standing 会议概览, refreshable [Y1] | Process status only, no content state (§2.2) | **Open** |
| "Who pushed back?" | Verified names; tap name → their views [Y1] | `S#` labels live; names post-hoc, propagated at display [P8][P9]; no per-speaker view live | **Partly** |
| "Cover me mid-call" | 智能提醒 + reply suggestion [Y5]; AI托管 proxy [Y6] | Nothing; Ask refused live [P7]; physical mic only | **Open** (alerts); **cloud-only** (proxy) |
| "Look up this term / file" mid-call | 问元宝 web + uploads [Y4][Y5] | Web/files: offline. What was already said: Ask locked while pipeline runs [P7]; the capture screen has no find-in-transcript bar (the session screen has one [P9]) | **Cloud-only** (web/external files); **Open** (live in-transcript search / local Q&A) |
| "Summarize a lecture / interview / sales call" | 学霸笔记 / 面试助手 lenses [Y8][Y9]; BANT/MEDDICC templates [Y10] | Single meeting prompt [P3] | **Open** |
| "Turn this into email / slides" | 去元宝 100B-class workspace [Y1][Y5] | Extractive cross-meeting Ask (4k Gemma) [P7]; PDF/Word export [P10] | **Partly** (drafting = cloud-scale) |
| "Send one clean nugget to chat" | Long-press → image card [Y1] | Whole-session/PDF share only [P10] | **Open, cheap** |
| Fidelity of the record itself | Cloud notes over cloud transcript | Full-transcript one-pass per part, cited per sentence [P3][P4] | **Closed vs Prime4** |

Prime-side advantages Yuanbao does not offer, for the record: fully offline (no account,
no cloud transcript, no per-minute quota — Turbo/Standard minutes are metered by tier
[Y1][Y13]), works for in-person single-mic rooms, podcasts and imported files where no RTC
session exists, and a self-contained .pmin session with audio embedded [P10].

## 5. Offline-adoptable opportunities, checked against this codebase

### 5.1 Opportunity 1 — on-demand "catch me up so far" (立即总结 equivalent)

**Why it's harder here than it sounds.** The live KV prefix is not a fixed buffer we
can cheaply fork: `MfaSession` keeps a token list and resends it on every
`generate()`; the engine reuses the longest common prefix and, for the SWA layers,
restores an aligned ring snapshot (taken every `C_swa` tokens, cap from the card —
Prime6 cards set `swa_snapshots: 4`) or falls back to prefill-from-0 [P6]. `ReaderLlm`
has `append / generateContinue / resetCache` — **no truncate/rewind** [P6]. A transient
digest therefore needs:

1. A `truncateTo(n)` on `ReaderLlm`/`MfaSession` (drop the seq tail) that preserves
   **512-token SWA snapshot alignment**. `save_swa_snap` fires only inside `prefill_split`,
   when `next_pos % C_swa == 0` (`C_swa` = 512 here; decode steps save no snapshots) [P6],
   and `OnePassLane.take()` feeds fixed `feedSliceTokens = 512` slices from position 0 [P4].
   If catch-up flushes a partial slice (`feedSlice()`, <512 tokens) and truncates to an
   unaligned `n`, every later 512-token slice is phase-shifted off `% 512 == 0` and stops
   saving snapshots for the rest of the part, so a second catch-up would re-prefill from
   far back. Truncating to the last 512-aligned boundary (pushing the `n % 512` remainder
   back into `slice`) while keeping the transient prefill under 3 × 512 tokens keeps
   the target snapshot inside the 4-slot FIFO (`swa_snapshots: 4`), with ≤`C_swa` tokens
   re-prefilled. Restore + decode time still has to be measured on the reference phones.
2. **Prompt-head conflict.** On Prime6 cards `one_pass.prompt` ends with
   `逐字稿：\n{transcript}`, so `op.tail` is `""` (asserted in `OnePassCardTest`) and
   the full-minutes instructions (3–6 `##` topics, `全文約 1500 至 1900 字`, `# 計畫：…`)
   sit in `op.head`, already prefilled at positions `0..headLen` [P3][P4]. A transient digest
   suffix after `{transcript}` must therefore override the fine-tuned head off-distribution
   (test whether Prime6 obeys a short "so-far" ask without looping, emitting `# 計畫：`
   or padding to 1,500 chars); changing the head instead means re-prefilling from 0. The
   transient call must also bypass `generatePart`'s `minReplyChars` EOS-ban rounds and
   the `parts` accumulation.
3. Lane scheduling: the one-pass lane is a single low-priority thread
   (`THREAD_PRIORITY_BACKGROUND`; ASR is the only lane that loses data when late
   [P1][P4]). A catch-up decode steals CPU from prefill and can fall behind; gate it
   on prefill caught up to the latest 512-token slice (no pending turn), cap reply tokens
   tightly, and surface the thermal/battery state the capture screen already shows [P9].

**Cheaper first step, no engine work:** set `part_tokens` in the Prime6 cards to a
few thousand tokens so part 1's real minutes close and stream mid-meeting through the
existing PartCompleted path [P4][P5]. Costs: more generations; context resets at each part
boundary; **unmerged multi-part concatenation** (merge6 runs per part, `OnePass.mergeParts`
joins parts with a blank line, so 3–6 `##` topics stack per part [P4]); and the reply floor
`minReplyChars = min(1500, 0.07 × partChars)` scales down on short parts (~315–560 chars
for a 3k–5k-token part [P3]), although the head still literally asks for 1,500–1,900
characters — Prime6's prompt has no `{len}` slot, so `live_assumed_s` is a no-op there
[P3]. This is a card-only experiment — measure first-digest latency and multi-part
quality on the on-device `ReaderRegressionGate` [P12] and the upstream
`meeting-summarizer` one-pass eval before building transient-digest machinery.

**Verdict:** feasible offline; sequence as card experiment → truncate-API spike with
SWA-restore timing. Note the lane is a line-for-line iOS port [P4]; any protocol
change lands on both platforms.

### 5.2 Opportunity 2 — offline keyword/name alerts with haptics · cheapest win

No model involved. Hook the live `UtteranceSnapshot` stream in the capture service
(not the reader's 10 s watermark [P4]): match user keywords (and own-name strings —
text matching works regardless of diarization) against **stable** utterances only,
dedupe across replace-all snapshots by utterance index + text, debounce per keyword.
Speaker-id watches are weaker live (labels provisional ~5–10 s and usually unnamed
[P4][P9]) — offer text keywords in v1. Feedback: the existing haptic vocabulary
(`ui/Haptics.kt` confirm/reject/toggle [P11]) plus a non-modal chip in the capture
screen (keyword, speaker colour, `m:ss`; tap seeks the transcript). Match script-folded (zh-TW vs zh-CN
keywords and X-ASR text can differ): reuse `OpenCcConverter` / `PeopleStore.fold` as
Ask's name routing does [P7]. Pocket case: `POST_NOTIFICATIONS` is already requested at
launch [P12], so no new permission flow — but it needs a dedicated high-importance
notification channel / `Vibrator` call, since Compose haptics (`ui/Haptics.kt`) only fire
while the UI is foregrounded [P11]. False positives from ASR revisions are
bounded by matching only the stable prefix.

**Verdict:** small, model-free, no quality risk to summaries. Recommended first.

### 5.3 Opportunity 3 — lightweight domain lenses (Meeting / Lecture / Interview)

A lens *is* a prompt, and in this codebase prompts are pinned per card together with
sampler, guards and merge rules as one evaluated unit [P1][P3]. Two shapes:
(a) full card variants per lens (cleanest, eval cost ×lenses, but cards are in-app
JSON over the same weights — no extra download); (b) a lens suffix injected into the
one-pass head, stored per session (prefill prefix is built per task, so this is
mechanically easy [P4]) — but then topic counts, merge6, `strip_lists: true`
(which removes bulleted study notes), `ban_section_ids_after_plan` and the `# 計畫：`
plan parsing, and the zh-TW-only prompt all still assume meeting minutes unless the lens
ships its own card config [P3][P12]. Either way there are no lecture/
interview fixtures in the repo today, and Prime6 was fine-tuned on the meeting
prompt — off-prompt lenses (explain-the-concept, score-the-candidate) must be
expected to degrade until measured. Manual lens pick at record start; do not copy
Yuanbao's vendor-claimed auto-detection [Y9] without evidence.

**Verdict:** feasible as card variants; eval-gated spike requiring new fixtures,
scored with the on-device `ReaderRegressionGate` [P12] and the upstream
`meeting-summarizer` one-pass contradiction/faithfulness harness (in-repo
`tools/validate_llm.py` / `tools/faithfulness.py` are legacy scratchpad scripts: a hard-coded
local `127.0.0.1:8088` server, no card or `OnePassLane` integration, no `[m:ss]` scoring).
Do not ship unmeasured.

### 5.4 Opportunity 4 — 1-tap visual insight card

Pure export/UI work, no model: render one summary topic/block (title, date, cited
paragraph, app credit) to a PNG via the existing share pipeline
(`ShareSheet`/`ShareKit`; filename sanitization lives in `PrimeMinutesSession.suggestFileName`
[P10]). `SummaryProse` has no per-block menu today, so this needs a new per-`##`-topic
long-press / action trigger beside whole-summary copy and tap-to-seek, resolving
`LocalSpeakerRefs` before the bitmap render. Mind zh font rendering and the
e-ink theme. Live-meeting cards (Yuanbao shares single live 小结 [Y1]) presuppose
Opportunity 1; post-meeting cards do not.

**Verdict:** lowest risk after §5.2; do post-meeting first.

## 6. Structural / cloud-only — do not chase offline

- **AI托管:** requires joining Tencent Meeting's RTC as a participant bot under a
  cloud account, subject to host/admin policy [Y6]. A single-mic phone app cannot
  attend a meeting it is not physically present at.
- **Live web search / file understanding in-meeting** [Y4][Y5]: contradicts the
  offline premise (no account, no upload, works in an RF-quiet room).
- **Multi-device sync / desktop continuation** [Y1]: file handoff (.pmin) is the
  offline shape [P10]; sync implies an account and a server.
- **Verified roster names** [Y1]: RTC identity vs single-mic diarization (§2.3).
  Offline mitigations (voice matching, People) exist [P9]; parity is not available.
- **100B-class generative workspace** [Y5]: an offline drafting mode over excerpts is
  conceivable, but at 2–4B scale with a faithfulness-first prompt it is a different
  product decision (and a faithfulness regression risk), not a port.

## 7. Recommendation

1. **Keyword/name alerts spike** (§5.2) — model-free, first.
2. **Card experiment:** `part_tokens` for Prime6 cards; measure first-digest latency
   vs multi-part (unmerged) quality (§5.1). Card-only, reversible.
3. **Catch-up spike:** 512-aligned `ReaderLlm.truncateTo` + SWA-restore cost measurement on the
   reference phones; only if (2) shows mid-meeting digests are wanted but too coarse.
4. **Image-card sharing** (§5.4) — independent UI work, anytime.
5. **Lens eval spike** (§5.3) — needs lecture/interview fixtures first; largest
   unknown, do not promise dates.

Each spike needs its own issue; this note makes no code changes.

## Sources

**Yuanbao / Tencent Meeting (primary, accessed 2026-12-09)**

- [Y1] 元宝笔记 help — modes/quotas, danmaku, overview & digests, member-tap views,
  long-press image share, 去元宝, host/admin controls, v3.44 multi-end: https://meeting.tencent.com/support/topic/2221/
- [Y2] 元宝笔记 product page — atmosphere, speaker highlight, roles: https://meeting.tencent.com/ai/summary/
- [Y3] “真人感”AI纪要 launch post, 2025-08-25 — ~2-min refresh claim: https://meeting.tencent.com/news/aijy20250820.html
- [Y4] 问元宝 help — in-meeting vs post-meeting (会外) Q&A, timestamp溯源 and 总结Ta的观点 (post-meeting only):
  https://cloud.tencent.com/document/product/1095/130641
- [Y5] AI小助手Pro launch post, 2025-01-17 — 智能提醒, reply suggestion, web/file upload,
  host-transcription condition, 混元千亿参数级, paid tiers: https://meeting.tencent.com/news/aixzsp250221.html
- [Y6] AI托管 help — bot-join proxy, meeting-type exclusions, admin policy:
  https://cloud.tencent.com/document/product/1095/133028
- [Y7] AI托管 launch post, 2025-09-11: https://meeting.tencent.com/news/aitg20250904.html
- [Y8] 学霸笔记 launch post, 2025-11-05: https://meeting.tencent.com/news/xbtx20251015.html
- [Y9] 面试助手 launch post, 2025-11-18: https://meeting.tencent.com/news/mszs20251112.html
- [Y10] 智能录制模板 launch post, 2026-04-03 — BANT/MEDDICC et al., five templates:
  https://meeting.tencent.com/news/lzjymb20260401.html
- [Y11] Tencent Meeting AI tab — 图文总结, "+随时添加想法", 直接问元宝:
  https://meeting.tencent.com/ai-tab/ai-assistant/
- [Y12] AI小助手Pro product page: https://meeting.tencent.com/ai/
- [Y13] AI 功能权益与额度消耗规则 — Turbo/Standard quotas, 智能纪要 and AI 同传 meters by
  tier: https://meeting.tencent.com/support/topic/2242/

**Prime Minutes (this repo, Android @ `361dc4d8`; iOS `origin/ios` @ `deb4e8a6` checked only for lane/share parity)**

- [P1] `CLAUDE.md` — Prime6 one-pass architecture, v4 reader removed 2026-12, lanes/gates.
- [P2] `app/src/main/java/studio/primeminutes/core/models/LlmRegistry.kt` — card registry,
  `liveMinRam` gates (5 GiB / 7 GiB), retired Prime4 names, historical 67 s note,
  `ASK_MODELS` / `askSpec` / `AUX_CTX = 4096`, `prime8-d4e` `pendingArtifacts`; plus
  `core/config/TranscriptionConfig.kt` (`askOnV6 = false`).
- [P3] `app/src/main/resources/model_cards/prime6-2gb-v6.json`, `prime6-3.5gb-v6.json` —
  one-pass prompt (`part_tokens: 0`, `max_tokens: 3000`, `slack_tokens: 256`,
  `min_chars: 1500`, `max_topics: 6`; `op.tail` is empty). Their `ask` block is an unused copy
  of the mobile-v2 one while Ask runs on Gemma; the active Ask cards are
  `gemma4-meeting-agent-zh.json` / `gemma4-meeting-agent-zh-v2.json` (320 answer tokens).
- [P4] `core/reader/OnePassLane.kt` + `core/reader/OnePass.kt` + `core/models/ModelCard.kt`
  (`OnePassCard`: `head`/`tail`, `minReplyChars`, `feedSliceTokens = 512`) — append-only
  prefill behind the 10 s watermark, part close at `partLimit`/finish, per-part merge6
  (`cleanPart`), `mergeParts`, title, lane thread.
- [P5] `service/ReaderWorker.kt` — live feed (400 ms), deferred low-RAM path, partial-block
  streaming during generation; `ui/AgentPanel.kt` — live process status.
- [P6] `core/llm/MfaSession.kt`, `core/reader/ReaderLlm.kt`, `app/src/main/cpp/mfa/mfa_engine.cc`
  (`resolve_prefix_reuse`, SWA snapshots) — prefix-reuse engine, no truncate API.
- [P7] `core/ask/AskEngine.kt` + `ask_busy` string — Ask refused while the pipeline runs;
  its own `MfaEngine` at `spec.auxCtx`; 8 excerpts / 800 tokens; meeting→collection→library
  levels; `PeopleStore.fold` name routing.
- [P8] `core/reader/SpeakerRefs.kt` — display-time `S#`→user-name resolution.
- [P9] `docs/USER_GUIDE.md` §§3, 5, 7, 7a, 7b, 9 — multi-select actions, live transcript/ASR
  latency settings, speaker delay, mic-interruption warning, rename/merge/edit/boundary-editor
  rows, in-session search; `ui/CaptureScreen.kt` (no search bar).
- [P10] `ui/ShareSheet.kt`, `core/share/ShareKit.kt` — share currencies (.pmin / PDF ± audio /
  Word / audio only); `core/session/PrimeMinutesSession.kt` (`suggestFileName`);
  `core/session/SessionShare.kt` (`user_edited`); `SessionRedesign.kt` (`SummaryProse`).
  (`docs/ARCHITECTURE.md` still lists Markdown/text/SRT exports — stale, like its reader
  section.)
- [P11] `ui/Haptics.kt` — the app's haptic vocabulary.
- [P12] `docs/design/prime6-migration.md` §7, `docs/design/prime8-scaffold.md`,
  `docs/model-acceptance-checklist.md` §4 (`ReaderRegressionGate`), `MainActivity.kt`
  (`POST_NOTIFICATIONS`), `tools/quality-eval/score_ask.py` (in-repo Ask eval).

**Caveats.** No hands-on Yuanbao measurement was made for this note; cadence/atmosphere
claims are Tencent's, with conditions as documented above. Prime6 live-digest timing in
§2.1 is derived from card arithmetic, not a device measurement — the §5.1 experiment is
how it becomes one. iOS shares the lane protocol line-for-line [P4] but was not audited
in this Android worktree.
