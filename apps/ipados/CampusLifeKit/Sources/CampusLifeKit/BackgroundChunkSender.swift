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

/// Stub ahead of the background chunk sender (#16 PR6).
public final class BackgroundChunkSender: ChunkSender, @unchecked Sendable {
    public static let window = 4

    public init(
        tasks: any ChunkTasks, directory: URL, largeBlobBytes: Int64 = SyncEngine.largeBlobBytes,
        largeOnAnyNetwork: @escaping @Sendable () -> Bool, requestPass: @escaping @Sendable () -> Void
    ) {}

    public func send(_ chunks: [Int64], of blob: SyncStore.Upload, chunkSize: Int64, to hub: HubClient) throws -> ChunksSent {
        .sent
    }

    public func sweep(keeping uploading: [SyncStore.Upload], for hub: HubClient) {}

    public func finished(_ task: ChunkTask, answer: HubResponse?) {}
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
