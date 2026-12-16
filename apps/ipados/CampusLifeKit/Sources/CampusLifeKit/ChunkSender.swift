import Foundation
import Wire

/// What sending the chunks of one Blob came to.
public enum ChunksSent: Sendable, Hashable {
    /// Every chunk asked for went to the Hub.
    case sent
    /// The chunks are handed to the system's tasks, which send them without this pass: the Blob stays uploading, and a
    /// later pass finalizes it once the Hub's received list is whole (#16 PR6 P3).
    case inFlight
    /// The copy is gone, or ends before a chunk.
    case copyGone
    /// The copy is there but a read of it failed.
    case copyUnreadable
    /// The Hub refused a chunk.
    case refused(Refusal)
}

/// Sends the chunks of a Blob the Hub lacks (decision 7). Whether the Blob is whole is for the Hub's received list
/// and its finalize to say, never for the sender.
public protocol ChunkSender: Sendable {
    /// Sends chunks of blob; chunk i is bytes [i * chunkSize, min((i + 1) * chunkSize, size)) of its copy. Throws
    /// HubTrouble when an answer does not come.
    func send(_ chunks: [Int64], of blob: SyncStore.Upload, chunkSize: Int64, to hub: HubClient) throws -> ChunksSent

    /// As each pass starts, with the Blobs the Hub holds a session of, and with none once an outcome only the user can
    /// mend ends one: whatever this sender left going that a pass would not ask for now goes (#16 PR6 P3).
    func sweep(keeping uploading: [SyncStore.Upload], for hub: HubClient)
}

/// Sends one chunk after another and waits for each answer, as a pass in the foreground does.
public struct ForegroundChunkSender: ChunkSender {
    public init() {}

    public func send(_ chunks: [Int64], of blob: SyncStore.Upload, chunkSize: Int64, to hub: HubClient) throws -> ChunksSent {
        guard !chunks.isEmpty else { return .sent }
        guard FileManager.default.fileExists(atPath: blob.file.path) else { return .copyGone }
        let copy: FileHandle
        do {
            copy = try FileHandle(forReadingFrom: blob.file)
        } catch {
            return .copyUnreadable
        }
        defer { try? copy.close() }
        for index in chunks {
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
            if case .refused(let refusal) = try hub.putChunk(sha256: blob.sha256, index: index, bytes: bytes) {
                return .refused(refusal)
            }
        }
        return .sent
    }

    /// Each send ends before it returns, so nothing is left going.
    public func sweep(keeping uploading: [SyncStore.Upload], for hub: HubClient) {}
}
