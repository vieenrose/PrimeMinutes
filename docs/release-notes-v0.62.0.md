# Prime Minutes v0.62.0 (Android)

## New

- Find and replace in a meeting: correct a misheard name or term once across the transcript, title, summary and action items. You see every match first, choose which ones to change, and can undo it all in one step. Open it from the meeting menu or from transcript search (#117).
- Shared summaries now state that AI wrote them and that they may contain errors: in PDF and Word exports (under the summary heading, or under action items when there is no summary; nothing on a transcript-only export), in copied summary text, and on shared or copied paragraph images. Text copied from an Ask answer carries the same notice (#115).

## Changed

- Ask now runs directly on the summary model (Prime6 v2), removing the separate Prime4 (E4B) and E2B models. Retired Gemma 4 model files are automatically removed to free storage; Ask only downloads the ~164 MB semantic search model if not already present (#112).
- The summary model is now named Prime6 v2 (dropping "RC2" from the UI, open-source licenses and NOTICE) and downloads from its own Hugging Face repository (`Luigi/Prime6-v2-meeting-summarizer-zh-LiteRT`, tag `v2.0`). Existing installations keep their already-downloaded Prime6 v2 weights without re-downloading (#124, #125, #128, #130).
- Updated LiteRT from 2.4.2 to 2.5.0 and versioned the XNNPACK weight cache filenames by LiteRT version. Old weight caches are removed on startup and rebuilt once on first load so incompatible caches cannot cause elevated memory usage (#121).
- Updated AndroidX dependencies (`core-ktx` 1.20.0, `activity-compose` 1.13.1) and test `org.json` (#120).

## Fixes

- Capped X-ASR LiteRT threads to non-little CPU cores (e.g. 2 threads on 2+6 big.LITTLE chips such as Exynos 1280, 4 threads on 4-big-core chips), avoiding thread-pool contention in LiteRT 2.4+ that slowed speech recognition on 2+6 SoCs while keeping speaker diarization threads unchanged (#134).

## Not tried

- Fresh download of Prime6 v2 from its new Hugging Face repository on a clean install (upgrading an existing install with Prime6 v2 already on device was tested, confirming no re-download).
- Find and replace, PDF/Word/image export AI notices, and copying an Ask answer by hand in the release APK (covered by unit tests).
- Live microphone recording (tested via audio file import).
- A device with Android 8.

The Prime6 v2 weights and the speech models are unchanged; existing installations will not re-download them (weight caches rebuild once for LiteRT 2.5.0). Install the APK over the existing app; meetings and models are kept.
