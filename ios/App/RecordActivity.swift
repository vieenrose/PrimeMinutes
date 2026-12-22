import ActivityKit

/// The recording's Live Activity (app and widget extension).
struct RecordActivityAttributes: ActivityAttributes {
    typealias ContentState = LiveState
    /// The recording's queue job: the Stop link's token.
    var job: String
}
