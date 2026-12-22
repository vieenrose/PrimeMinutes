import UIKit

/// The phone's heat and battery, for `PowerPolicy`.
@MainActor enum Power {
    static func action(threads: Int) -> PowerPolicy.Action {
        let d = UIDevice.current
        d.isBatteryMonitoringEnabled = true
        return PowerPolicy.decide(threads: threads, thermal: ProcessInfo.processInfo.thermalState,
                                  battery: d.batteryLevel, plugged: d.batteryState == .charging || d.batteryState == .full)
    }
    static var mustPause: Bool { action(threads: 2) == .pause }
}
