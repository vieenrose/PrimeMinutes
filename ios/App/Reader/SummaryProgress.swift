import Foundation

/// Canonical user-facing summarization phase shared across Prime6 and Prime8.
enum SummaryPhase: String, Equatable, Sendable, CaseIterable {
    case idle
    case transcribing
    case deferredLowRam
    case loadingModel
    case listeningLive
    case prefilling
    case structuring
    case writingSummary
    case generatingTitle
    case finalizing
    case done
    case failed
    case cancelled
}

struct PhaseTiming: Equatable, Sendable {
    let phase: SummaryPhase
    let startedAt: Date
    var endedAt: Date?

    var durationSec: TimeInterval {
        (endedAt ?? Date()).timeIntervalSince(startedAt)
    }
}

struct SummaryRunMeta: Equatable, Sendable {
    var partsCount: Int
    var elapsedMs: Int
    var modelLabel: String
    var prefillTokens: Int
    var readerDeferred: Bool
    var isPrime8: Bool
    var phaseTimings: [PhaseTiming]

    init(
        partsCount: Int = 1,
        elapsedMs: Int = 0,
        modelLabel: String = "",
        prefillTokens: Int = 0,
        readerDeferred: Bool = false,
        isPrime8: Bool = false,
        phaseTimings: [PhaseTiming] = []
    ) {
        self.partsCount = partsCount
        self.elapsedMs = elapsedMs
        self.modelLabel = modelLabel
        self.prefillTokens = prefillTokens
        self.readerDeferred = readerDeferred
        self.isPrime8 = isPrime8
        self.phaseTimings = phaseTimings
    }
}

/// Monotonic 0.00 -> 0.99 progress allocator across all 4 entry paths.
/// Only the final persistence commit emits 1.00.
@MainActor
final class JobProgressAllocator {
    enum EntryPath: Equatable, Sendable {
        case importNormal
        case importLowRam
        case postStopLive
        case resummarize
    }

    let entryPath: EntryPath
    let isPrime8: Bool
    let totalTranscriptChars: Int
    private(set) var estimatedParts: Int
    let targetReplyChars: Int

    private(set) var maxProgress: Double = 0.0

    init(
        entryPath: EntryPath,
        isPrime8: Bool = false,
        totalTranscriptChars: Int = 0,
        estimatedParts: Int = 1,
        targetReplyChars: Int? = nil
    ) {
        self.entryPath = entryPath
        self.isPrime8 = isPrime8
        self.totalTranscriptChars = max(0, totalTranscriptChars)
        self.estimatedParts = max(1, estimatedParts)
        self.targetReplyChars = max(1, targetReplyChars ?? (isPrime8 ? 450 : 750))
    }

    nonisolated static func estimateParts(totalTokens: Int, partBudget: Int) -> Int {
        guard totalTokens > 0, partBudget > 0 else { return 1 }
        return max(1, (totalTokens + partBudget - 1) / partBudget)
    }

    /// Asymptotic decode easing: f_decode(c) = 1 - exp(-c / (0.65 * L_target))
    static func decodeEase(chars: Int, targetReplyChars: Int) -> Double {
        let c = max(0, chars)
        let target = max(1, targetReplyChars)
        return 1.0 - exp(-Double(c) / (0.65 * Double(target)))
    }

    func updateEstimatedParts(_ parts: Int) {
        estimatedParts = max(1, parts)
    }

    private func clampMonotonic(_ raw: Double) -> Double {
        let clamped = min(0.99, max(0.0, raw))
        maxProgress = max(maxProgress, clamped)
        return maxProgress
    }

    /// ASR phase progress.
    func updateAsr(fraction: Double) -> Double {
        let f = min(1.0, max(0.0, fraction))
        switch entryPath {
        case .importNormal:
            return clampMonotonic(0.65 * f)
        case .importLowRam:
            return clampMonotonic(0.55 * f)
        case .postStopLive:
            return clampMonotonic(0.15 * f)
        case .resummarize:
            return clampMonotonic(0.0)
        }
    }

    /// Model warm-up / load phase progress.
    func updateModelLoad(fraction: Double) -> Double {
        let f = min(1.0, max(0.0, fraction))
        switch entryPath {
        case .importNormal:
            return clampMonotonic(0.65)
        case .importLowRam:
            return clampMonotonic(0.55 + 0.05 * f)
        case .postStopLive:
            return clampMonotonic(0.15)
        case .resummarize:
            return clampMonotonic(0.08 * f)
        }
    }

    /// Prefill catch-up / full prefill progress.
    func updatePrefill(fraction: Double) -> Double {
        let f = min(1.0, max(0.0, fraction))
        switch entryPath {
        case .importNormal:
            return clampMonotonic(0.65 + 0.10 * f)
        case .importLowRam:
            return clampMonotonic(0.60 + 0.15 * f)
        case .postStopLive:
            return clampMonotonic(0.15 + 0.25 * f)
        case .resummarize:
            return clampMonotonic(0.08 + 0.22 * f)
        }
    }

    /// Decode progress for part `partIndex` (1-based) with `decodedChars` characters generated in that part.
    func updateDecode(partIndex: Int, decodedChars: Int) -> Double {
        let k = min(estimatedParts, max(1, partIndex))
        let fPart = Self.decodeEase(chars: decodedChars, targetReplyChars: targetReplyChars)
        let overallDecode = (Double(k - 1) + fPart) / Double(estimatedParts)
        let (start, end) = decodeRange
        return clampMonotonic(start + (end - start) * overallDecode)
    }

    /// Title generation progress.
    func updateTitle(fraction: Double) -> Double {
        let f = min(1.0, max(0.0, fraction))
        let (start, end) = titleRange
        return clampMonotonic(start + (end - start) * f)
    }

    /// Finalizing (OpenCC + DB save) caps at 0.99.
    func markFinalizing() -> Double {
        clampMonotonic(0.99)
    }

    private var decodeRange: (Double, Double) {
        switch (entryPath, isPrime8) {
        case (.importNormal, false), (.importLowRam, false):
            return (0.75, 0.94)
        case (.importNormal, true), (.importLowRam, true):
            return (0.80, 0.99)
        case (.postStopLive, false):
            return (0.40, 0.92)
        case (.postStopLive, true):
            return (0.50, 0.99)
        case (.resummarize, false):
            return (0.30, 0.92)
        case (.resummarize, true):
            return (0.40, 0.99)
        }
    }

    private var titleRange: (Double, Double) {
        switch (entryPath, isPrime8) {
        case (.importNormal, false), (.importLowRam, false):
            return (0.94, 0.99)
        case (.importNormal, true), (.importLowRam, true):
            return (0.75, 0.80)
        case (.postStopLive, false):
            return (0.92, 0.99)
        case (.postStopLive, true):
            return (0.40, 0.50)
        case (.resummarize, false):
            return (0.92, 0.99)
        case (.resummarize, true):
            return (0.30, 0.40)
        }
    }
}
