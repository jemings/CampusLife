import Foundation
#if canImport(SQLite3)
import SQLite3
#else
import CSQLite
#endif

/// A value of one SQLite column or parameter.
public enum SQLValue: Sendable, Hashable {
    case null
    case integer(Int64)
    case real(Double)
    case text(String)
}

/// One result row, by column name.
public struct SQLRow: Sendable, Hashable {
    public let values: [String: SQLValue]

    public subscript(column: String) -> SQLValue {
        values[column] ?? .null
    }

    public func text(_ column: String) -> String? {
        if case .text(let value) = self[column] { return value }
        return nil
    }

    public func integer(_ column: String) -> Int64? {
        if case .integer(let value) = self[column] { return value }
        return nil
    }
}

public struct SQLiteError: Error, CustomStringConvertible, Sendable {
    public let code: Int32
    public let description: String
}

/// A thin wrapper over one SQLite connection (#16 decision 4). Statements run one at a time on the caller's thread.
public final class SQLiteConnection {
    private var handle: OpaquePointer?
    private var savepoints = 0
    /// Runs when a transaction has ended: what another connection waits to commit can land there, and nowhere inside one.
    var ended: (() -> Void)?

    /// Opens or creates the database at path; ":memory:" is a private in-memory one.
    public init(path: String) throws {
        let flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_NOMUTEX
        let code = sqlite3_open_v2(path, &handle, flags, nil)
        guard code == SQLITE_OK else {
            let error = SQLiteError(code: code, description: "cannot open \(path): \(Self.message(of: handle))")
            sqlite3_close_v2(handle)
            handle = nil
            throw error
        }
    }

    deinit {
        sqlite3_close_v2(handle)
    }

    /// Runs every statement of script, as a schema file holds them.
    public func execute(script: String) throws {
        var message: UnsafeMutablePointer<CChar>?
        let code = sqlite3_exec(handle, script, nil, nil, &message)
        guard code == SQLITE_OK else {
            let text = message.map { String(cString: $0) } ?? Self.message(of: handle)
            sqlite3_free(message)
            throw SQLiteError(code: code, description: text)
        }
    }

    /// Runs one statement and gives how many rows it changed.
    @discardableResult
    public func run(_ sql: String, _ arguments: [SQLValue] = []) throws -> Int {
        _ = try rows(sql, arguments)
        return Int(sqlite3_changes(handle))
    }

    /// Runs one statement and gives the rows it read.
    public func rows(_ sql: String, _ arguments: [SQLValue] = []) throws -> [SQLRow] {
        var statement: OpaquePointer?
        try check(sqlite3_prepare_v2(handle, sql, -1, &statement, nil), sql)
        defer { sqlite3_finalize(statement) }
        for (offset, argument) in arguments.enumerated() {
            try check(bind(argument, at: Int32(offset + 1), in: statement), sql)
        }
        var rows: [SQLRow] = []
        while true {
            let code = sqlite3_step(statement)
            if code == SQLITE_DONE { return rows }
            guard code == SQLITE_ROW else {
                throw SQLiteError(code: code, description: "\(Self.message(of: handle)) in \(sql)")
            }
            var values: [String: SQLValue] = [:]
            for column in 0..<sqlite3_column_count(statement) {
                values[String(cString: sqlite3_column_name(statement, column))] = value(at: column, in: statement)
            }
            rows.append(SQLRow(values: values))
        }
    }

    public var lastInsertRowID: Int64 {
        sqlite3_last_insert_rowid(handle)
    }

    /// Runs body in a transaction, nested ones as savepoints; an error thrown in it rolls back what it wrote.
    public func transaction<T>(_ body: () throws -> T) throws -> T {
        savepoints += 1
        let name = "s\(savepoints)"
        defer { savepoints -= 1 }
        try execute(script: "SAVEPOINT \(name)")
        do {
            let result = try body()
            try execute(script: "RELEASE \(name)")
            if savepoints == 1 { ended?() }
            return result
        } catch {
            try? execute(script: "ROLLBACK TO \(name); RELEASE \(name)")
            throw error
        }
    }

    private func bind(_ value: SQLValue, at index: Int32, in statement: OpaquePointer?) -> Int32 {
        switch value {
        case .null:
            return sqlite3_bind_null(statement, index)
        case .integer(let number):
            return sqlite3_bind_int64(statement, index, number)
        case .real(let number):
            return sqlite3_bind_double(statement, index, number)
        case .text(let text):
            let length = Int32(text.utf8.count)
            return text.withCString { sqlite3_bind_text(statement, index, $0, length, transient) }
        }
    }

    private func value(at column: Int32, in statement: OpaquePointer?) -> SQLValue {
        switch sqlite3_column_type(statement, column) {
        case SQLITE_NULL:
            return .null
        case SQLITE_INTEGER:
            return .integer(sqlite3_column_int64(statement, column))
        case SQLITE_FLOAT:
            return .real(sqlite3_column_double(statement, column))
        default:
            let count = Int(sqlite3_column_bytes(statement, column))
            guard let bytes = sqlite3_column_text(statement, column) else { return .text("") }
            return .text(String(decoding: UnsafeBufferPointer(start: bytes, count: count), as: UTF8.self))
        }
    }

    private func check(_ code: Int32, _ sql: String) throws {
        guard code == SQLITE_OK else {
            throw SQLiteError(code: code, description: "\(Self.message(of: handle)) in \(sql)")
        }
    }

    private static func message(of handle: OpaquePointer?) -> String {
        sqlite3_errmsg(handle).map { String(cString: $0) } ?? "no SQLite message"
    }
}

/// SQLITE_TRANSIENT: SQLite copies a bound text before the call returns. The C macro does not import.
private var transient: sqlite3_destructor_type {
    unsafeBitCast(-1, to: sqlite3_destructor_type.self)
}
