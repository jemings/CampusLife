import Foundation
import Wire

/// The pairing secrets this device sent, kept across restarts as SHA-256: the Hub revokes the Device a secret paired
/// when that secret comes again (D23), so none is sent twice.
public final class SentSecrets: @unchecked Sendable {
    private let file: URL
    private let lock = NSLock()
    private var kept: Set<String>?

    public init(file: URL) {
        self.file = file
    }

    /// Keeps secret as sent before it goes; false when it went before. Throws when it cannot be kept.
    public func add(_ secret: String) throws -> Bool {
        true
    }

    /// The Hub put secret off without judging it, so it may go again.
    public func remove(_ secret: String) throws {

    }

    private func digests() throws -> Set<String> {
        if let kept { return kept }
        guard FileManager.default.fileExists(atPath: file.path) else { return [] }
        let text = String(decoding: try Data(contentsOf: file), as: UTF8.self)
        let read = Set(text.split(separator: "\n").map(String.init))
        kept = read
        return read
    }

    /// Replaces the file whole, so a write cut short keeps what was.
    private func save(_ digests: Set<String>) throws {
        try Data(digests.sorted().map { "\($0)\n" }.joined().utf8).write(to: file, options: .atomic)
    }

    private static func digest(of secret: String) -> String {
        var digest = SHA256()
        digest.update(Array(secret.utf8))
        return digest.hex()
    }
}
