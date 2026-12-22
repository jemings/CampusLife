import Foundation
import Wire

public final class LocalCleanup: @unchecked Sendable {
    public struct Plan: Sendable, Hashable {
        public let copies: Set<String>
        public let bytes: Int64
        public let notBackedUp: Int
        public let previousHubOnly: Int

        public init(copies: Set<String>, bytes: Int64, notBackedUp: Int, previousHubOnly: Int) {
            self.copies = copies
            self.bytes = bytes
            self.notBackedUp = notBackedUp
            self.previousHubOnly = previousHubOnly
        }
    }

    public struct Dropped: Sendable, Hashable {
        public let deleted: Set<String>
        public let left: [BlobFileFailure]

        public init(deleted: Set<String>, left: [BlobFileFailure]) {
            self.deleted = deleted
            self.left = left
        }
    }

    public init(
        db: StoreDatabase, files: BlobFiles, gate: any StoreGate, now: @escaping () -> Instant, retentionDays: @escaping () -> Int
    ) {}

    @discardableResult
    public func auto() throws -> Dropped { Dropped(deleted: [], left: []) }

    public func plan() throws -> Plan { Plan(copies: [], bytes: 0, notBackedUp: 0, previousHubOnly: 0) }

    @discardableResult
    public func free(_ plan: Plan) throws -> Dropped { Dropped(deleted: [], left: []) }

    @discardableResult
    public func sweepUnnamed() throws -> Dropped { Dropped(deleted: [], left: []) }
}

extension StoreDatabase {
    func keptAttachments() throws -> [String] { [] }

    func namedBlobs() throws -> Set<String> { [] }
}
