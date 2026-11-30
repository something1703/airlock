import Foundation
import Network
import os

/// Whether the device has a network path right now (Proof and private tools never start a cloud call offline).
///
/// Guarantees: reads the system's path status only — it never makes a request of its own.
final class Connectivity: Sendable {
    static let shared = Connectivity()

    private let monitor = NWPathMonitor()
    private let online = OSAllocatedUnfairLock(initialState: true)

    private init() {
        monitor.pathUpdateHandler = { [online] path in online.withLock { $0 = path.status != .unsatisfied } }
        monitor.start(queue: DispatchQueue(label: "app.airlock.connectivity"))
    }

    var isOnline: Bool { online.withLock { $0 } }
}
