import Foundation

/// 跳過靜音: the silent stretches between utterances the player jumps over.
enum SkipSilence {
    /// Only gaps longer than this, keeping a little after the last word and before the next one.
    static let gap = 1.2, pad = 0.3
    static func gaps(_ spans: [(Double, Double)]) -> [ClosedRange<Double>] {
        var out: [ClosedRange<Double>] = [], end: Double?
        for (a, b) in spans.sorted(by: { $0.0 < $1.0 }) {
            if let e = end, a - e > gap { out.append((e + pad)...(a - pad)) }
            end = max(end ?? b, b)
        }
        return out
    }
    /// Where to go from `t`; nil = not inside a silence.
    static func jump(at t: Double, in gaps: [ClosedRange<Double>]) -> Double? {
        gaps.first { t >= $0.lowerBound && t < $0.upperBound - 0.05 }?.upperBound
    }
}

/// #A07: a turn cut mid-sentence shows a soft "…". Display only; stored and exported text never changes.
enum SoftConnector {
    static let maxGap = 0.25
    private static let closers = Set("。！？.!?…」』）)\"”")
    static func continues(_ text: String, end: Double, nextStart: Double) -> Bool {
        let g = nextStart - end
        guard g < maxGap, g > -1, let c = text.last(where: { !$0.isWhitespace }) else { return false }
        return !closers.contains(c)
    }
}

/// 標記重點: moments marked while recording (seconds into the audio).
enum Bookmarks {
    /// Two taps closer than this are one mark.
    static let same = 2.0
    static func adding(_ t: Double, to marks: [Double]) -> [Double]? {
        guard !marks.contains(where: { abs($0 - t) < same }) else { return nil }
        return (marks + [t]).sorted()
    }
    /// The line holding a mark: the latest one starting at or before it (the first when the mark precedes them all).
    static func line(_ t: Double, starts: [Double]) -> Int? {
        var best: Int?
        for (i, s) in starts.enumerated() where s <= t && (best.map { s >= starts[$0] } ?? true) { best = i }
        return best ?? starts.indices.min { starts[$0] < starts[$1] }
    }
    /// What the summarizer reads after a part's transcript; nil (no mark in the part) leaves the prompt as it was.
    static func promptNote(times: [Double], lineStarts: [Int], format: (Int) -> String, max: Int = 12) -> String? {
        let starts = lineStarts.map(Double.init)
        var seen = Set<Int>(), stamps: [String] = []
        for t in times.sorted() {
            guard let i = line(t, starts: starts), seen.insert(lineStarts[i]).inserted else { continue }
            stamps.append("[" + format(lineStarts[i]) + "]")
        }
        guard !stamps.isEmpty else { return nil }
        return "\n\n使用者標記的重點時刻（摘要時請務必涵蓋）：" + stamps.prefix(max).joined(separator: "、")
    }
}

/// The running recording's marks: written by the button, read by the reader's thread.
final class BookmarkSet: @unchecked Sendable {
    private let lock = NSLock()
    private var marks: [Double]
    init(_ marks: [Double] = []) { self.marks = marks }
    var times: [Double] { lock.withLock { marks } }
    /// False when the moment is already marked.
    func add(_ t: Double) -> Bool {
        lock.withLock { guard let m = Bookmarks.adding(t, to: marks) else { return false }; marks = m; return true }
    }
}
