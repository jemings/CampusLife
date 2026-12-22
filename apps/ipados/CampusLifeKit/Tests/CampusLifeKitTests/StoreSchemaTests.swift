import Foundation
import Testing

@testable import CampusLifeKit

/// The store runs the copy of the contract's ddl/client.sql it carries (#16 decision 4).
struct StoreSchemaTests {
    static let contractDDL = URL(
        filePath: "../../../../../packages/api-contracts/ddl/client.sql",
        relativeTo: URL(filePath: #filePath)
    ).standardizedFileURL

    @Test func theCarriedSchemaIsTheContractFileByteForByte() throws {
        let carried = try StoreDatabase.clientSchema()
        let contract = try Data(contentsOf: Self.contractDDL)
        #expect(Data(carried.utf8) == contract)
    }

    @Test func aNewStoreHasTheTablesKeysAndIndexesTheContractFileMakes() throws {
        let reference = try SQLiteConnection(path: ":memory:")
        try reference.execute(script: String(decoding: try Data(contentsOf: Self.contractDDL), as: UTF8.self))
        let store = try StoreDatabase(path: ":memory:")

        let expected = try shape(of: reference)
        #expect(expected.count == 6)
        #expect(try shape(of: store.connection) == expected)
    }

    @Test func aStoreHoldsForeignKeysAndItsSchemaVersion() throws {
        let store = try StoreDatabase(path: ":memory:")

        #expect(try store.connection.rows("PRAGMA foreign_keys").first?.integer("foreign_keys") == 1)
        #expect(try store.connection.rows("PRAGMA user_version").first?.integer("user_version") == StoreDatabase.schemaVersion)
    }

    @Test func aStoreOpenedAgainKeepsWhatItHeld() throws {
        let fixture = try StoreFixture()
        try fixture.sync.knowHub(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch)
        let edit = try fixture.create("A")

        try fixture.reopen()

        #expect(try fixture.batch() == [edit])
        #expect(try fixture.sync.standing() == SyncMeta(hubID: StoreFixture.hubID, epoch: StoreFixture.epoch, cursor: 0))
    }

    @Test func aStoreOfAnotherSchemaVersionIsRefused() throws {
        let fixture = try StoreFixture()
        let path = fixture.root.appending(path: "store.db").path
        try fixture.db.connection.execute(script: "PRAGMA user_version = 2")

        #expect(throws: SQLiteError.self) { try StoreDatabase(path: path) }
    }

    /// A Capture's file is on the disk before its rows are written; a commit that a power cut undoes would leave a file
    /// no row names, which LocalCleanup.sweepUnnamed deletes. In DELETE mode only EXTRA (3) syncs the folder the journal is
    /// unlinked from, which is what commits.
    @Test func aCommitIsOnTheDiskBeforeItReturns() throws {
        let fixture = try StoreFixture()

        #expect(try fixture.db.connection.rows("PRAGMA journal_mode").first?.text("journal_mode") == "delete")
        #expect(try fixture.db.connection.rows("PRAGMA synchronous").first?.integer("synchronous") == 3)
    }

    @Test func aStoreThatIsNoDatabaseIsRefusedAndLeftAsItIs() throws {
        let fixture = try StoreFixture()
        try fixture.loseDatabase()
        let file = fixture.root.appending(path: "store.db")
        let garbage = Data(repeating: UInt8(ascii: "x"), count: 8192)
        try garbage.write(to: file)
        var created = false

        #expect(throws: SQLiteError.self) { try StoreDatabase(path: file.path, creating: { created = true }) }

        #expect(!created)
        #expect(try Data(contentsOf: file) == garbage)
    }

    @Test func creatingRunsOnlyAsAStoreIsMadeAndAStoreItFailsForIsNotMade() throws {
        let fixture = try StoreFixture()
        let path = fixture.root.appending(path: "store.db").path
        var created = 0
        _ = try StoreDatabase(path: path, creating: { created += 1 })
        #expect(created == 0)

        let losses: [() throws -> Void] = [{ try fixture.loseDatabase() }, { try Data().write(to: URL(filePath: path)) }]
        for lose in losses {
            try lose()
            #expect(throws: StoreError.self) {
                try StoreDatabase(path: path, creating: { throw StoreError.refused("the disk is full") })
            }
            _ = try StoreDatabase(path: path, creating: { created += 1 })
        }

        #expect(created == 2)
    }

    @Test func aWriteThatFailsInATransactionLeavesNothing() throws {
        let store = try StoreDatabase(path: ":memory:")

        #expect(throws: StoreError.self) {
            try store.inTransaction {
                try store.putCached(CachedRow(entity: "item", id: "x", rev: 1, data: "{}"))
                throw StoreError.refused("stop")
            }
        }
        #expect(try store.cached(entity: "item", id: "x") == nil)
    }

    @Test func textGoesInAndComesOutAsWritten() throws {
        let connection = try SQLiteConnection(path: ":memory:")
        try connection.execute(script: "CREATE TABLE t (v)")
        let decomposed = "강의".decomposedStringWithCanonicalMapping
        let values: [SQLValue] = [
            .null, .integer(Int64.max), .integer(Int64.min), .real(2.5), .text("가\u{0}나 🎓"), .text(decomposed),
        ]
        for value in values {
            try connection.run("INSERT INTO t (v) VALUES (?)", [value])
        }

        let read = try connection.rows("SELECT v FROM t ORDER BY rowid").map { $0["v"] }
        #expect(read == values)
        // String == holds canonically equivalent texts equal, so the code points are compared apart.
        let texts = read.compactMap { value -> String? in
            if case .text(let text) = value { return text }
            return nil
        }
        #expect(texts.last?.unicodeScalars.elementsEqual(decomposed.unicodeScalars) == true)
        #expect(texts.last?.unicodeScalars.count == 5)
    }

    private struct Column: Hashable {
        let name: String?
        let type: String?
        let notNull: Int64?
        let defaultValue: String?
        let primaryKey: Int64?
        let hidden: Int64?
    }

    private struct Index: Hashable {
        let name: String?
        let unique: Int64?
        let origin: String?
        let partial: Int64?
        let columns: [[SQLValue]]
    }

    private struct Table: Hashable {
        let columns: [Column]
        let autoincrement: Bool
        let indexes: Set<Index>
        let foreignKeys: Set<[SQLValue]>
    }

    /// What PRAGMA reads of each table, as Android's ReferenceDdlTest compares it.
    private func shape(of connection: SQLiteConnection) throws -> [String: Table] {
        let tables = try connection.rows(
            "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'"
        )
        var shape: [String: Table] = [:]
        for table in tables {
            let name = try #require(table.text("name"))
            let columns = try connection.rows("PRAGMA table_xinfo(`\(name)`)").map { row in
                Column(
                    name: row.text("name"), type: row.text("type"), notNull: row.integer("notnull"),
                    defaultValue: row.text("dflt_value"), primaryKey: row.integer("pk"), hidden: row.integer("hidden")
                )
            }
            let indexes = try connection.rows("PRAGMA index_list(`\(name)`)").map { row in
                let index = row.text("name") ?? ""
                let columns = try connection.rows("PRAGMA index_xinfo(`\(index)`)").map { column in
                    ["seqno", "cid", "name", "desc", "coll", "key"].map { column[$0] }
                }
                return Index(
                    name: index, unique: row.integer("unique"), origin: row.text("origin"),
                    partial: row.integer("partial"), columns: columns
                )
            }
            let foreignKeys = try connection.rows("PRAGMA foreign_key_list(`\(name)`)").map { row in
                ["id", "seq", "table", "from", "to", "on_update", "on_delete", "match"].map { row[$0] }
            }
            shape[name] = Table(
                columns: columns,
                autoincrement: (table.text("sql") ?? "").uppercased().contains("AUTOINCREMENT"),
                indexes: Set(indexes),
                foreignKeys: Set(foreignKeys)
            )
        }
        return shape
    }
}
