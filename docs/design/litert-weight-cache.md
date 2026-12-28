# LiteRT weight caches

Every LiteRT graph is loaded with an XNNPACK weight cache: the packed weights live in a file that is mapped, so Android
can drop those pages, instead of in private memory. The phone builds it at the first load.

| Graph | Cache | Size |
|---|---|---|
| Summarizer (Prime6 v2) | `models/<dir>/weights.litert-<version>.xnnpack_cache` | 1.63 GB |
| X-ASR | `<graph>.tflite.litert-<version>.wcache` | 149 MB |
| Sortformer | `<graph>.tflite.litert-<version>.wcache` | 100 MB |

`<version>` is `litertVersion` in `app/build.gradle.kts`, the only place where it is written. The search embedder has no cache.

## Why the version is in the name

Measured on a Note10+, a cache opened by a LiteRT version that did not write it (2.4.2 and 2.5.0, both directions) is
accepted without an error. LiteRT then logs "Cache file is stale", packs every weight again in private memory and never
replaces the file. With Prime6 v2 this happened at **every** launch: 4,850 MB peak instead of 2,800 MB, 16 s to load instead of 0.9 s.

## Rules

- **Another version's cache is never opened**: it has another name. This holds for an upgrade and for a rollback.
- **It is deleted at start-up** (`WeightCaches.sweepStale`, from `ModelManager`'s constructor), before the new one needs the
  room. Only exact cache names under `models/` match; models, meetings and audio cannot.
- **Built under `<cache>.tmp`, renamed once complete** (`cpp/weight_cache.h`). LiteRT 2.5.0 can adopt the partial file of a
  killed process and keep it; here the next build deletes it and starts again.
- **Room is checked before the build.** If the disk fills up during it, LiteRT calls `abort()`. Without room, the summarizer
  reports the missing storage (the transcript is kept) and the speech engine runs without a cache.

## Changing the LiteRT version

Change `litertVersion`. To roll back, change that line back and keep the rest: an app from before these names (0.61.0 and
older) also rebuilds correctly, but does not know the versioned file and leaves its 1.6 GB on the phone.
