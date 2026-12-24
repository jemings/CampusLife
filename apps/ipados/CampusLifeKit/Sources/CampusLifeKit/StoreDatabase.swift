import Foundation
import Wire

/// The client store (#16 decision 4): the tables of the contract's ddl/client.sql, run from the copy this package
/// carries, over one SQLite connection. A pass holds that one while it waits for the Hub, so what a screen must not wait for
/// is read through a second (snapshot).
public final class StoreDatabase {
    /// The schema this build writes; a store of another version is refused, as no migration exists yet.
    public static let schemaVersion: Int64 = 1

    let connection: SQLiteConnection
    private let path: String
    private let reading = NSLock()
    /// Only reads; guarded by reading.
    private(set) var reader: StoreDatabase?

    /// Opens the store at path, creating its tables when the file is new; ":memory:" opens a private one. creating runs
    /// before the tables are made, and one that throws leaves the store unmade: the next open is as new, and runs it again.
    /// A file that is no database, or a damaged one, is refused as it is.
    public init(path: String, creating: () throws -> Void = {}) throws {
        connection = try SQLiteConnection(path: path)
        self.path = path
        try connection.execute(script: Self.waitsForTheOther)
        // EXTRA: SQLite syncs a commit, its journal's removal too, before it returns, so a system that stops is less likely
        // to lose the row of a Blob file that stays; a process that dies loses no commit at any setting. On Apple's devices
        // the sync is an fsync, which may leave the bytes in the drive's own cache unless fullfsync is on, and this store
        // does not ask for it: a power cut may still lose the last commits.
        try connection.execute(script: "PRAGMA foreign_keys = ON; PRAGMA synchronous = EXTRA")
        let version = try connection.rows("PRAGMA user_version").first?.integer("user_version") ?? 0
        switch version {
        case 0:
            try creating()
            try connection.transaction {
                try connection.execute(script: Self.clientSchema())
                try connection.execute(script: "PRAGMA user_version = \(Self.schemaVersion)")
            }
        case Self.schemaVersion:
            break
        default:
            throw SQLiteError(code: 0, description: "the store at \(path) has schema version \(version), this build \(Self.schemaVersion)")
        }
    }

    private init(reading path: String) throws {
        self.path = path
        connection = try SQLiteConnection(path: path)
        try connection.execute(script: "\(Self.waitsForTheOther); PRAGMA query_only = ON")
    }

    /// A commit waits for a snapshot being read, and a snapshot for a commit: each is over in milliseconds.
    private static let waitsForTheOther = "PRAGMA busy_timeout = 5000"

    /// Runs body on the store as the last commit left it, whatever transaction runs on the connection, from any thread.
    func snapshot<T>(_ body: (StoreDatabase) throws -> T) throws -> T {
        if path == ":memory:" { return try inTransaction { try body(self) } }
        reading.lock()
        defer { reading.unlock() }
        let reader = try self.reader ?? StoreDatabase(reading: path)
        self.reader = reader
        return try reader.inTransaction { try body(reader) }
    }

    /// The text of the contract's ddl/client.sql as this package carries it.
    public static func clientSchema() throws -> String {
        guard let url = Bundle.module.url(forResource: "client", withExtension: "sql") else {
            throw SQLiteError(code: 0, description: "client.sql is not in the Store bundle")
        }
        return try String(contentsOf: url, encoding: .utf8)
    }

    /// Runs body in one transaction; nested calls join it.
    public func inTransaction<T>(_ body: () throws -> T) throws -> T {
        try connection.transaction(body)
    }
}
