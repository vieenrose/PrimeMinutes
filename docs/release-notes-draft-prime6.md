# Release notes draft: v0.58.0 — Prime6 summarizers (Android)

## What changed

- New on-device summarizer: **Prime6**. Phones with 8 GB of RAM get Prime6-3.5GB, every other phone Prime6-2GB.
  The whole meeting is summarized in one pass, by topic, with a time anchor on every sentence: summaries cover
  more of the meeting and read better.
- The meeting is read while you record; after Stop only the end of the meeting and the writing remain.
- The earlier AI notes models no longer write summaries; the new model downloads once (about 3.4 GB, or
  4.4 GB on 8 GB phones). The older Gemma E4B mobile-v1 files are deleted after the update.
- Simplified Chinese meetings are summarized through Traditional Chinese and shown back in Simplified.
- AI notes are gone: the typed notes (decisions, actions, figures), the Notes tab, the Check buttons and the
  action items. A meeting now has a summary and a title; meetings saved with notes still open (their notes are
  kept in the file but not shown).
- Titles are short again (at most 36 characters).
- Ask keeps its Gemma model (Prime4 on 8 GB phones that have it, else E2B) until the next model
  generation; it is downloaded in the background only while Ask is on.

## Known issues

- #10 (open): summary quality is better but the issue is not fully resolved.
- #11 (open): English meetings get a summary of lower quality; the model and its prompt are tuned for
  Chinese meetings.

## Install

Download the APK below and open it on your phone (Android 8.0 or later, ARMv8.2 CPU).
