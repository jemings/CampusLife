import CampusLifeKit
import Foundation
import UIKit

/// The system's chunk tasks on two background URLSessions (#16 PR6 P4, P8): one for any network, and one that waits for
/// a network that is neither expensive nor constrained. The rules are BackgroundChunkSender's; this only carries tasks
/// to the system and their ends back, an answer as it came or nothing when none did.
final class URLSessionChunkTasks: NSObject, ChunkTasks, URLSessionDataDelegate, @unchecked Sendable {
    static let shared = URLSessionChunkTasks(identifier: "campuslife.chunks") { _ in }

    private(set) var anyNetwork: URLSession!
    private(set) var cheapNetwork: URLSession!

    init(identifier: String, finishedEvents: @escaping @Sendable (String) -> Void) {
        super.init()
        anyNetwork = URLSession(configuration: .background(withIdentifier: identifier), delegate: self, delegateQueue: nil)
        cheapNetwork = URLSession(configuration: .background(withIdentifier: identifier + ".cheap"), delegate: self, delegateQueue: nil)
    }

    func ending(_ ended: @escaping @Sendable (ChunkTask, HubResponse?) -> Void) -> URLSessionChunkTasks { self }

    func tasks() -> [ChunkTask] { [] }

    func start(_ request: HubRequest, file: URL, label: String, cheapOnly: Bool) {}

    func cancel(_ task: ChunkTask) {}

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {}
}

/// The time the system gives an app in the background to finish what it started.
protocol BackgroundTime: Sendable {
    @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier
    @MainActor func end(_ id: UIBackgroundTaskIdentifier)
}

struct SystemBackgroundTime: BackgroundTime {
    @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier {
        UIApplication.shared.beginBackgroundTask(withName: "campuslife.woken-pass") { MainActor.assumeIsolated { expired() } }
    }

    @MainActor func end(_ id: UIBackgroundTaskIdentifier) {
        UIApplication.shared.endBackgroundTask(id)
    }
}

/// What the app does when the system wakes it for ended chunk tasks (#16 PR6 P6): it keeps the system's completion,
/// and once every event came it asks for time, gives the completion back and runs the same pass as in the front,
/// which stops at the next page of its pull once the time runs out.
@MainActor
final class Wake {
    static let shared = Wake()

    typealias Pass = (_ stopping: @escaping @Sendable () -> Bool, _ done: @escaping @Sendable () -> Void) -> Void

    private let time: any BackgroundTime
    private var completions: [String: () -> Void] = [:]
    private var pass: Pass?

    init(time: any BackgroundTime = SystemBackgroundTime()) {
        self.time = time
    }

    func use(pass: @escaping Pass) {}

    func hold(_ identifier: String, _ completion: @escaping () -> Void) {}

    func finishedEvents(_ identifier: String) {}
}

/// One woken pass's time: expired once the system takes it back, closed once it was ended, which happens once.
private final class WokenRun: @unchecked Sendable {
    private let lock = NSLock()
    private var gone = false
    private var closed = false
    var id = UIBackgroundTaskIdentifier.invalid

    var expired: Bool {
        lock.lock()
        defer { lock.unlock() }
        return gone
    }

    func expire() {
        lock.lock()
        gone = true
        lock.unlock()
    }

    /// True the first time only.
    func close() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if closed { return false }
        closed = true
        return true
    }
}

/// The app delegate SwiftUI hands the system's calls to (#16 PR6 P6).
final class AppDelegate: NSObject, UIApplicationDelegate {}
