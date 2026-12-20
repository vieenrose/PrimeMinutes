# Prime Minutes v0.59.0 (iOS)

## What changed

- **New summary model: Prime6 v2 (RC2).** It replaces both Prime6-3.5GB and Prime6-2GB as the single summarizer. On our 43-meeting test set it writes fewer contradictions than Prime6-2GB (2.05 vs 4.44 per 1,000 characters) and stops cleanly in 42 of 43 meetings. The model is a 3.7 GB one-time download, pinned to a fixed Hugging Face revision and checked by SHA-256. (PR #61)
- **Summaries need an iPhone with 6 GB of memory or more** (iPhone 12 Pro and later Pro models, iPhone 14 and later). iPhones with 4 GB (for example iPhone 13, 12, 11) still record, transcribe and label speakers, but no summary is written: RC2 is too slow there and there is no smaller fallback model in this version. Settings, the first-run notice and the meeting status say so.
- **Upgrading keeps your meetings.** Existing summaries stay as they are. RC2 reuses the files it shares with an installed Prime6 model, so the download can be smaller.
- Ask (meeting Q&A) is unchanged and still runs on Prime4 / E2B.

## Known issues

- #10 (open): summary quality is better but not fully fixed; some sentences may not match what was said exactly — tap the time references to check.
- #11 (open): the model is trained and measured on Traditional Chinese meetings; English summaries are not yet a measured target.

## Install

Install TestFlight, then open the public test link from the README. iOS 17.0 or later.
