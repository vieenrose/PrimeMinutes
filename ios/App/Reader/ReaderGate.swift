import Foundation

/// Which phones may offer a reader model, and whether it may load now (pure; the thresholds live in the
/// model's registry entry, `ReaderModel.minPhysicalBytes` / `minAvailableBytes`).
enum ReaderGate {
    /// Below this much RAM the reader cannot sit beside ASR + diarizer, so it reads after the transcription (3 GB
    /// phones). The 4 GB iPhones carry all three at once: measured on an iPhone 13, ~405 MB footprint flat with
    /// ~1.9 GB still available.
    static let readAfterTranscriptionBelow: UInt64 = 3_200_000_000
    static func readsAfterTranscription(physical: UInt64) -> Bool { physical < readAfterTranscriptionBelow }
    /// The same for a model with its own live gate (`ReaderModel.liveMinPhysicalBytes`, Prime6: the 32k one-pass
    /// summarizer next to ASR + diarizer); 0 = the general gate.
    static func readsAfterTranscription(physical: UInt64, liveMinPhysical: UInt64) -> Bool {
        physical < max(readAfterTranscriptionBelow, liveMinPhysical)
    }

    /// The phone's RAM class allows the model to be offered (iOS reports a little less than the marketed size).
    static func offered(physical: UInt64, minPhysical: UInt64) -> Bool { physical >= minPhysical }
    /// The same with an upper bound (`maxPhysical` 0 = none): the smaller v6 model only where the larger one is not offered.
    static func offered(physical: UInt64, minPhysical: UInt64, maxPhysical: UInt64) -> Bool {
        physical >= minPhysical && (maxPhysical == 0 || physical < maxPhysical)
    }

    /// The model to load for this run: `chosen` when the memory the app may still use (`os_proc_available_memory`)
    /// is enough for it, else `fallback` when it is installed; with no fallback installed the chosen model still
    /// loads (its measured peak is well under the threshold, which is only a margin).
    static func forLoad(chosen: String, available: UInt64, minAvailable: UInt64, fallback: String?, fallbackReady: Bool) -> String {
        guard minAvailable > 0, available < minAvailable, let fallback, fallback != chosen, fallbackReady else { return chosen }
        return fallback
    }
}

/// The stored Settings choice against what this phone offers (pure): a choice no longer offered (retired Gemma
/// models, an unpinned model, an unknown id) migrates to the first offered model (or `base`, Prime6 v2 RC2).
enum ReaderChoiceGate {
    static let base = "prime6-v2-rc2"
    static func resolve(_ stored: String, offered: [String]) -> String { offered.contains(stored) ? stored : (offered.first ?? base) }
}
