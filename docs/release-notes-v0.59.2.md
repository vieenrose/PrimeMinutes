# Prime Minutes v0.59.2 (iOS)

## What changed

- **Stops summary restart loops.** Long or short meetings whose summary reached the end of the recording and looped back to `[0:00]` now stop cleanly at the last valid sentence. Time coverage unlocks end-of-summary stopping earlier so the model is not forced to keep writing past the end of a shorter meeting, and continuation rounds cap section count to the transcript length.
- **No duplicate sections or sentences.** Sentences repeated across sections (or rewritten with synonyms at the same timestamp) are deduplicated using deterministic integer Han-bigram matching; headings left empty are removed.
- **No raw speaker IDs in summaries.** Unnamed speakers now read naturally as 與會者 / 一位與會者 / 與會人員 (or keep their stated role, such as 介面設計師強調) instead of `S1` or `S2`, while speakers you rename in People keep their custom names. Product names and version labels like `Galaxy S24`, `AWS S3`, and `S1階段` are preserved.
- **Taiwan wording and quotes.** High-precision mainland word forms remaining after OpenCC (such as 用戶, 消息, 集成, 響應, 遠程, 語音識別, 示例, 丟失) are normalized to Taiwan usage in Traditional Chinese summaries, and Chinese curly quotes `“…”` become `「…」`. Guards keep 好消息, 壞消息, 集大成, 積體電路, and 表決通過 unchanged.
- **Shorter, cleaner titles without garbled characters.** Foreign scripts (Hangul, Kana except ・, Cyrillic, Arabic, Thai, Devanagari) are masked out during title generation so words like 優化 are no longer truncated. Titles target 12–22 characters with a gentle end ramp and connector penalty from 18 characters, a hard stop at 28, and clean syntactic trimming to at most 26 characters without dangling particles.
- **Bit-exact cross-platform sampling.** Compiled the sampler and decoding controls with `-ffp-contract=off` and deterministic token-ID tie-breaking so Android and iOS produce identical tokens.

## Known issues

- #10 (open): some sentences may still paraphrase or miss nuance — tap the time references to check.
- #11 (open): Prime6 v2 RC2 outputs Traditional Chinese by default regardless of audio language or English UI. Prime6 v2 RC3 (training in parallel) will improve native English/zh-CN to zh-Hant-TW phrasing and concise titles.

## Install

Install TestFlight, then open the public test link from the README. iOS 17.0 or later.
