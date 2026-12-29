# Prime Minutes v0.62.1 (Android)

## Fixes

- Subscribed podcast shows with no downloaded episodes yet now appear directly as channel cards on Studio (with cached artwork, `0 episodes`, and `Browse episodes ›`). Tapping a card opens the channel page, unsubscribing removes it cleanly, and subscribed channels stay visible even when the library has no recordings yet (#137).
- The `Podcasts` source filter on Studio is now enabled whenever you have at least one active podcast subscription, and subscribed shows can be opened directly from Studio via the `Shows (N)` header button or the `⋮` overflow menu (#137).
- Subscribing to a show in the Podcast sheet now keeps you on the sheet with haptic feedback, an inline confirmation banner explaining that episodes are not auto-downloaded, and a clickable `Subscribed · View ›` button to jump to the channel page (#137).
- The Podcast search sheet now shows a neutral search hint before you type a query instead of prematurely showing "No podcast series found", along with helper text clarifying that subscribing does not auto-download episodes (#137).

## Not tried

- Downloading and transcribing a podcast episode or running AI summarization end-to-end in this patch build (the speech, diarization, and summarization pipelines are unchanged from v0.62.0).
- Live microphone recording and audio file import (unchanged from v0.62.0).
- In-place upgrade over an existing production install (verified on the isolated `.androidtest` R8 release smoke build).
- A device with Android 8.

No model weights or runtime dependencies changed; existing installations will not re-download models or rebuild caches. Install the APK over the existing app; meetings, subscriptions, and models are kept.
