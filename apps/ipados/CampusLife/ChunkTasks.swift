import CampusLifeKit
import Foundation
import UIKit

/// The system's chunk tasks on two background URLSessions (#16 PR6 P4, P8): one for any network, and one that waits for
/// a network that is neither expensive nor constrained. The rules are BackgroundChunkSender's; this only carries tasks
/// to the system and their ends back, an answer as it came or nothing when none did.
final class URLSessionChunkTasks: NSObject, ChunkTasks, URLSessionDataDelegate, @unchecked Sendable {
    /// The app's, made once a process: the system hands a session's events to the one made with its identifier.
    static let shared = URLSessionChunkTasks(identifier: "campuslife.chunks") { identifier in
        Task { @MainActor in Wake.shared.finishedEvents(identifier) }
    }

    private(set) var anyNetwork: URLSession!
    private(set) var cheapNetwork: URLSession!
    private let finishedEvents: @Sendable (String) -> Void
    private let lock = NSLock()
    private var ended: (@Sendable (ChunkTask, HubResponse?) -> Void)?
    private var bodies: [String: Data] = [:]

    /// finishedEvents: the system delivered every event of the session named.
    init(identifier: String, finishedEvents: @escaping @Sendable (String) -> Void) {
        self.finishedEvents = finishedEvents
        super.init()
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        anyNetwork = URLSession(configuration: Self.configuration(identifier, cheapOnly: false), delegate: self, delegateQueue: queue)
        cheapNetwork = URLSession(configuration: Self.configuration(identifier + ".cheap", cheapOnly: true), delegate: self, delegateQueue: queue)
    }

    /// Decision 14: a large Blob's chunks go only over a network that is not expensive or constrained.
    static func configuration(_ identifier: String, cheapOnly: Bool) -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.background(withIdentifier: identifier)
        configuration.sessionSendsLaunchEvents = true
        configuration.isDiscretionary = false
        configuration.allowsExpensiveNetworkAccess = !cheapOnly
        configuration.allowsConstrainedNetworkAccess = !cheapOnly
        return configuration
    }

    /// Hands each ended task to ended from now on; returns itself.
    func ending(_ ended: @escaping @Sendable (ChunkTask, HubResponse?) -> Void) -> URLSessionChunkTasks {
        lock.lock()
        self.ended = ended
        lock.unlock()
        return self
    }

    func tasks() -> [ChunkTask] {
        [anyNetwork!, cheapNetwork!].flatMap { session in
            Self.all(of: session).filter { $0.state == .running || $0.state == .suspended }.map { chunkTask($0, in: session) }
        }
    }

    func start(_ request: HubRequest, file: URL, label: String, cheapOnly: Bool) {
        var asked = URLRequest(url: request.url)
        asked.httpMethod = request.method
        for (name, value) in request.headers {
            asked.setValue(value, forHTTPHeaderField: name)
        }
        if let timeout = request.timeout { asked.timeoutInterval = timeout }
        let task = (cheapOnly ? cheapNetwork! : anyNetwork!).uploadTask(with: asked, fromFile: file)
        task.taskDescription = label
        task.resume()
    }

    func cancel(_ task: ChunkTask) {
        let session: URLSession = task.cheapOnly ? cheapNetwork : anyNetwork
        Self.all(of: session).first { $0.taskIdentifier == task.id >> 1 }?.cancel()
    }

    /// Waits for the session's list: a pass runs on a queue of its own, never on the delegate's.
    private static func all(of session: URLSession) -> [URLSessionTask] {
        let listed = Listed()
        let done = DispatchSemaphore(value: 0)
        session.getAllTasks { tasks in
            listed.tasks = tasks
            done.signal()
        }
        done.wait()
        return listed.tasks
    }

    private final class Listed: @unchecked Sendable {
        var tasks: [URLSessionTask] = []
    }

    /// The id keeps which session the task is in, as two sessions number their tasks each from 1.
    private func chunkTask(_ task: URLSessionTask, in session: URLSession) -> ChunkTask {
        let cheapOnly = session === cheapNetwork
        return ChunkTask(
            id: task.taskIdentifier << 1 | (cheapOnly ? 1 : 0), label: task.taskDescription ?? "",
            url: task.originalRequest?.url, authorization: task.originalRequest?.value(forHTTPHeaderField: "Authorization"),
            cheapOnly: cheapOnly
        )
    }

    private func key(_ task: URLSessionTask, _ session: URLSession) -> String {
        "\(session === cheapNetwork ? "cheap" : "any")/\(task.taskIdentifier)"
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        bodies[key(dataTask, session), default: Data()].append(data)
        lock.unlock()
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
        lock.lock()
        let body = bodies.removeValue(forKey: key(task, session)) ?? Data()
        let ended = self.ended
        lock.unlock()
        var answer: HubResponse?
        if error == nil, let response = task.response as? HTTPURLResponse {
            let headers = Dictionary(
                response.allHeaderFields.compactMap { name, value in (name as? String).map { ($0, "\(value)") } },
                uniquingKeysWith: { _, last in last }
            )
            answer = HubResponse(status: response.statusCode, headers: headers, body: body)
        }
        let chunk = chunkTask(task, in: session)
        // The sender lists the tasks, which waits for this queue: it runs elsewhere.
        DispatchQueue.global(qos: .utility).async { ended?(chunk, answer) }
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        if let identifier = session.configuration.identifier {
            finishedEvents(identifier)
        }
    }
}

/// The time the system gives an app in the background to finish what it started.
protocol BackgroundTime: Sendable {
    @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier
    @MainActor func end(_ id: UIBackgroundTaskIdentifier)
}

struct SystemBackgroundTime: BackgroundTime {
    /// What the system's diagnostics call the work the time is for.
    var name = "campuslife.woken-pass"

    @MainActor func begin(expired: @escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier {
        UIApplication.shared.beginBackgroundTask(withName: name) { MainActor.assumeIsolated { expired() } }
    }

    @MainActor func end(_ id: UIBackgroundTaskIdentifier) {
        UIApplication.shared.endBackgroundTask(id)
    }
}

/// The time asked for one piece of work as it starts, ended once: when the work ends, or when the system says the time is
/// up.
@MainActor
final class AskedTime {
    private let time: any BackgroundTime
    private var id = UIBackgroundTaskIdentifier.invalid

    init(_ time: any BackgroundTime) {
        self.time = time
        id = time.begin(expired: { [weak self] in self?.end() })
    }

    func end() {
        guard id != .invalid else { return }
        time.end(id)
        id = .invalid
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

    func use(pass: @escaping Pass) {
        self.pass = pass
    }

    /// application(_:handleEventsForBackgroundURLSession:completionHandler:) handed completion for identifier.
    func hold(_ identifier: String, _ completion: @escaping () -> Void) {
        completions[identifier] = completion
    }

    /// The completion for identifier is held, waiting for the session's events.
    func holds(_ identifier: String) -> Bool {
        completions[identifier] != nil
    }

    func finishedEvents(_ identifier: String) {
        let run = WokenRun()
        let time = time
        run.id = time.begin {
            run.expire()
            if run.close() { time.end(run.id) }
        }
        completions.removeValue(forKey: identifier)?()
        guard let pass else {
            if run.close() { time.end(run.id) }
            return
        }
        pass({ run.expired }) {
            Task { @MainActor in
                if run.close() { time.end(run.id) }
            }
        }
    }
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
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication, handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        Wake.shared.hold(identifier, completionHandler)
    }
}
