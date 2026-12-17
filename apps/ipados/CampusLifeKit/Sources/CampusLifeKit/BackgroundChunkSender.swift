import Foundation
import Wire

/// One chunk task the system holds, as read back from it (#16 PR6 P4).
public struct ChunkTask: Sendable, Hashable {
    /// The system's own number for the task.
    public let id: Int
    /// "<sha256>/<index>/<chunkSize>", the chunk the task sends.
    public let label: String
    public let url: URL?
    public let authorization: String?
    /// Sent only over a network that is not expensive (decision 14).
    public let cheapOnly: Bool

    public init(id: Int, label: String, url: URL?, authorization: String?, cheapOnly: Bool) {
        self.id = id
        self.label = label
        self.url = url
        self.authorization = authorization
        self.cheapOnly = cheapOnly
    }
}

/// The system's list of chunk tasks, the one owner of the chunks in flight (#16 PR6 P2): no table keeps them.
public protocol ChunkTasks: Sendable {
    /// The tasks still going.
    func tasks() -> [ChunkTask]
    /// A task that sends file with request, labelled label, held for a network that is not expensive if cheapOnly.
    func start(_ request: HubRequest, file: URL, label: String, cheapOnly: Bool)
    func cancel(_ task: ChunkTask)
}

/// Hands the chunks a pass asks for to the system's tasks and returns at once, so no pass holds the store while they
/// go (#16 PR6 P3, P4). The rule for every task is one: a task that is not the request a pass would make now goes, by
/// Hub URL, token, chunk size and network. At most window chunk files wait in directory at a time; a Blob of one
/// chunk is sent from its own file and takes no place among them. The Hub's received list says what came; an answer
/// is only remembered here, as the delegate hands it over, and judged by HubClient.judge at the Blob's next send.
public final class BackgroundChunkSender: ChunkSender, @unchecked Sendable {
    public static let window = 4

    private let system: any ChunkTasks
    private let directory: URL
    private let largeBlobBytes: Int64
    private let largeOnAnyNetwork: @Sendable () -> Bool
    private let requestPass: @Sendable () -> Void
    private let lock = NSLock()
    private var ended: [String: Ended] = [:]

    private struct Ended {
        let task: ChunkTask
        let answer: HubResponse?
    }

    /// largeOnAnyNetwork: the user lets the chunks of a Blob over largeBlobBytes go over any network (decision 14).
    /// requestPass: a task ended, so a pass should look at what the Hub has.
    public init(
        tasks: any ChunkTasks, directory: URL, largeBlobBytes: Int64 = SyncEngine.largeBlobBytes,
        largeOnAnyNetwork: @escaping @Sendable () -> Bool, requestPass: @escaping @Sendable () -> Void
    ) {
        system = tasks
        self.directory = directory
        self.largeBlobBytes = largeBlobBytes
        self.largeOnAnyNetwork = largeOnAnyNetwork
        self.requestPass = requestPass
    }

    public func send(_ chunks: [Int64], of blob: SyncStore.Upload, chunkSize: Int64, to hub: HubClient) throws -> ChunksSent {
        if let refused = try judged(blob.sha256, by: hub) { return .refused(refused) }
        guard !chunks.isEmpty else { return .sent }
        let cheap = cheapOnly(blob)
        var live = system.tasks()
        var flying = Set<Int64>()
        for task in live {
            guard let label = ChunkLabel(task.label), label.sha256 == blob.sha256 else { continue }
            if label.chunkSize == chunkSize, try current(task, label, cheap: cheap, hub) {
                flying.insert(label.index)
            } else {
                system.cancel(task)
                live.removeAll { $0.id == task.id }
            }
        }
        let wanted = chunks.filter { !flying.contains($0) }
        guard !wanted.isEmpty else { return .inFlight }
        guard FileManager.default.fileExists(atPath: blob.file.path) else { return .copyGone }
        if blob.size <= chunkSize {
            let label = ChunkLabel(sha256: blob.sha256, index: 0, chunkSize: chunkSize)
            system.start(try hub.chunkRequest(sha256: blob.sha256, index: 0), file: blob.file, label: label.text, cheapOnly: cheap)
            return .inFlight
        }
        var free = Self.window - live.filter { FileManager.default.fileExists(atPath: file(of: $0.label).path) }.count
        guard free > 0 else { return .inFlight }
        let copy: FileHandle
        do {
            copy = try FileHandle(forReadingFrom: blob.file)
        } catch {
            return .copyUnreadable
        }
        defer { try? copy.close() }
        for index in wanted where free > 0 {
            let start = index * chunkSize
            let length = min(chunkSize, blob.size - start)
            guard start >= 0, length > 0 else {
                throw HubTrouble.unreadable("chunk \(index) of \(blob.sha256) lies outside its \(blob.size) bytes")
            }
            let bytes: Data
            do {
                try copy.seek(toOffset: UInt64(start))
                bytes = try copy.read(upToCount: Int(length)) ?? Data()
            } catch {
                return .copyUnreadable
            }
            guard bytes.count == length else { return .copyGone }
            let label = ChunkLabel(sha256: blob.sha256, index: index, chunkSize: chunkSize)
            let chunk = file(of: label.text)
            guard stage(bytes, at: chunk) else {
                for task in system.tasks() where ChunkLabel(task.label)?.sha256 == blob.sha256 {
                    system.cancel(task)
                }
                return .inFlight
            }
            system.start(try hub.chunkRequest(sha256: blob.sha256, index: index), file: chunk, label: label.text, cheapOnly: cheap)
            free -= 1
        }
        return .inFlight
    }

    public func sweep(keeping uploading: [SyncStore.Upload], for hub: HubClient) {
        let kept = Dictionary(uploading.map { ($0.sha256, $0) }, uniquingKeysWith: { first, _ in first })
        var labels = Set<String>()
        for task in system.tasks() {
            if let label = ChunkLabel(task.label), let blob = kept[label.sha256],
               (try? current(task, label, cheap: cheapOnly(blob), hub)) == true {
                labels.insert(label.text)
            } else {
                system.cancel(task)
            }
        }
        lock.lock()
        ended = ended.filter { label, _ in ChunkLabel(label).map { kept[$0.sha256] != nil } ?? false }
        lock.unlock()
        let names = Set(labels.map(Self.fileName))
        for name in (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? [] where !names.contains(name) {
            try? FileManager.default.removeItem(at: directory.appending(path: name, directoryHint: .notDirectory))
        }
    }

    /// The delegate's part when task ended, answered or not (#16 PR6 P2): its chunk file goes unless another task sends
    /// the same chunk, the answer is kept for the Blob's next send, and a pass is asked for. The store is not touched.
    public func finished(_ task: ChunkTask, answer: HubResponse?) {
        lock.lock()
        ended[task.label] = Ended(task: task, answer: answer)
        lock.unlock()
        if !system.tasks().contains(where: { $0.id != task.id && $0.label == task.label }) {
            try? FileManager.default.removeItem(at: file(of: task.label))
        }
        requestPass()
    }

    /// The first refusal among the answers kept for sha256, which go; an answer to a request a pass would not make
    /// now is not this Hub's word on this token, and one that did not come from a Hub leaves the chunk to be sent again.
    private func judged(_ sha256: String, by hub: HubClient) throws -> Refusal? {
        lock.lock()
        let mine = ended.filter { label, _ in ChunkLabel(label)?.sha256 == sha256 }
        for label in mine.keys {
            ended[label] = nil
        }
        lock.unlock()
        var refused: Refusal?
        for (label, one) in mine.sorted(by: { $0.key < $1.key }) {
            guard let answer = one.answer, let parsed = ChunkLabel(label) else { continue }
            let asked = try hub.chunkRequest(sha256: sha256, index: parsed.index)
            guard one.task.url == asked.url, one.task.authorization == asked.headers["Authorization"] else { continue }
            do {
                if case .refused(let refusal) = try hub.judge(answer), refused == nil { refused = refusal }
            } catch HubTrouble.notReached {
                continue
            }
        }
        return refused
    }

    /// Writes a chunk file. False when it cannot be written now, as on a full disk: that is a passing state of this Blob,
    /// not of the pass, so the tasks already going stay, the Blob stays uploading for a later pass, and the pass goes on
    /// to the other Blobs, the Mutations and the pull (#172 Fix 1).
    private func stage(_ bytes: Data, at chunk: URL) -> Bool {
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try bytes.write(to: chunk, options: .atomic)
            return true
        } catch {
            return false
        }
    }

    /// Whether task is the request a pass would make now for its chunk.
    private func current(_ task: ChunkTask, _ label: ChunkLabel, cheap: Bool, _ hub: HubClient) throws -> Bool {
        let asked = try hub.chunkRequest(sha256: label.sha256, index: label.index)
        return task.url == asked.url && task.authorization == asked.headers["Authorization"] && task.cheapOnly == cheap
    }

    /// Decision 14: the chunks of a Blob over the large size wait for a network that is not expensive, unless the user
    /// lets them go over any.
    private func cheapOnly(_ blob: SyncStore.Upload) -> Bool {
        blob.size > largeBlobBytes && !largeOnAnyNetwork()
    }

    private func file(of label: String) -> URL {
        directory.appending(path: Self.fileName(label), directoryHint: .notDirectory)
    }

    private static func fileName(_ label: String) -> String {
        label.replacingOccurrences(of: "/", with: "-")
    }
}

/// The task label "<sha256>/<index>/<chunkSize>" (#16 PR6 P7).
struct ChunkLabel: Hashable {
    let sha256: String
    let index: Int64
    let chunkSize: Int64

    init(sha256: String, index: Int64, chunkSize: Int64) {
        self.sha256 = sha256
        self.index = index
        self.chunkSize = chunkSize
    }

    init?(_ text: String) {
        let parts = text.split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 3, let index = Int64(parts[1]), let chunkSize = Int64(parts[2]), index >= 0, chunkSize > 0 else {
            return nil
        }
        sha256 = String(parts[0])
        self.index = index
        self.chunkSize = chunkSize
    }

    var text: String { "\(sha256)/\(index)/\(chunkSize)" }
}
