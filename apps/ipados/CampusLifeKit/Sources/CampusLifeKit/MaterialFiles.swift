import Foundation

/// The file a screen opens for a Blob (#76 decision 5, as Android's MaterialFiles).
public final class MaterialFiles: @unchecked Sendable {
    /// Where opening a Blob stands; open ends with ready, unavailable or large.
    public enum Opened: Sendable, Hashable {
        case ready(URL)
        case progress(bytes: Int64, of: Int64)
        case unavailable(Reason)
        case large(bytes: Int64)
    }

    /// Why a Blob did not open, under Android's names.
    public enum Reason: String, Sendable, Hashable, CaseIterable {
        case notPaired = "NOT_PAIRED"
        case offline = "OFFLINE"
        case notOnHub = "NOT_ON_HUB"
        case unauthorized = "UNAUTHORIZED"
        case otherHub = "OTHER_HUB"
        case damaged = "DAMAGED"
        case noRoom = "NO_ROOM"
        case cleared = "CLEARED"
    }

    /// D7's large size, the one the uploads keep to.
    public static let largeBytes = SyncEngine.largeBlobBytes

    public let copies: HubCopies

    public init(
        originals: BlobFiles, copies: HubCopies, hub: @escaping @Sendable () -> HubClient?,
        metered: @escaping @Sendable () -> Bool, largeBytes: Int64 = MaterialFiles.largeBytes
    ) {
        self.copies = copies
    }

    public func open(
        _ sha256: String, large: Bool = false, stopped: () -> Bool = { false }, progress: (Opened) -> Void = { _ in }
    ) throws -> Opened {
        throw Unimplemented()
    }

    public func clear() {}
}
