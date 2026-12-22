import Foundation

/// PM-25: how the summarizer runs on a hot or nearly empty phone.
enum PowerPolicy {
    enum Action: Equatable { case run(threads: Int), pause }
    /// `battery` 0…1, below 0 = unknown.
    static func decide(threads: Int, thermal: ProcessInfo.ThermalState, battery: Float, plugged: Bool) -> Action {
        let known = battery >= 0 && !plugged
        // iOS 17+ reports the level in 5 % steps: the step itself counts (the margin absorbs Float rounding).
        if known && battery <= 0.0501 { return .pause }
        if thermal == .serious || thermal == .critical || (known && battery <= 0.1501) { return .run(threads: min(threads, 2)) }
        return .run(threads: threads)
    }
}
