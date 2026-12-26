import Foundation
import Wire

/// What the order of the Outbox goes by and the body does not say: the page a layer.adopt or layer.resolve is on, and the
/// two PDFs of the accept of a carry_ink. Only the cache tells them, and a restore clears it while the row goes again.
enum Editions: Sendable, Hashable, Codable {
    case on(InkPage)
    case carry(from: String, to: String)

    /// The page of a layer.adopt or layer.resolve.
    var page: InkPage? { if case .on(let page) = self { page } else { nil } }
}

/// The member of result the device keeps an Editions in, beside the Hub's answer once there is one.
private let editionsMember = "editions"

extension OutboxRow {
    var editions: Editions? {
        guard let result, case .object(let members)? = try? jsonValue(JSONValue.self, from: result), let noted = members[editionsMember]
        else { return nil }
        return try? jsonValue(Editions.self, from: jsonText(noted))
    }
}

/// What a member of result is in SQL when the answer in it goes: the Editions stay.
let resultWithoutAnswer = """
    CASE WHEN json_valid(result) THEN CASE WHEN json_type(result, '$.\(editionsMember)') = 'object'
        THEN json_object('\(editionsMember)', json_extract(result, '$.\(editionsMember)')) END END
    """

extension StoreDatabase {
    func note(_ editions: Editions, seq: Int64) throws {
        try connection.run(
            "UPDATE mutation_outbox SET result = json_set(COALESCE(result, '{}'), '$.\(editionsMember)', json(?)) WHERE seq = ?",
            [.text(try jsonText(editions)), .integer(seq)]
        )
    }

    /// The seqs of the rows that may not go now, each with those it waits for: none for handwriting that is held or of an op in
    /// withheld. Nothing but handwriting and the accepts of carry_ink waits.
    ///
    /// A row only ever waits for rows before it, so there is no cycle, and a wait ends with the answer to the first of them, a
    /// refusal too. It waits for
    /// - handwriting that waits and shares a name with it (inkNames), as a page goes in its order,
    /// - as an accept, every save on the old edition that has no answer, as the Hub copies what it holds then,
    /// - as an accept, one that waits and carries onto its old edition. A choice or an adopt there waits only while one of these
    ///   two does,
    /// - as handwriting on the old edition of an accept that waits, that accept, as the Hub would copy it as it is since,
    /// - as handwriting on the new edition of an accept that waits, that accept, which makes the layers it names. The Hub takes a
    ///   save that comes first, but the copy it makes is then in no conflict.
    func rowsThatWait(withholding withheld: Set<String> = []) throws -> [Int64: Set<Int64>] {
        var waits: [Int64: Set<Int64>] = [:]
        // of those that wait: by a name of handwriting, and by each side of an accept
        var named: [String: Set<Int64>] = [:], from: [String: Set<Int64>] = [:], onto: [String: Set<Int64>] = [:]
        // waiting or not, by the PDF
        var saves: [String: Set<Int64>] = [:]
        let rows = try outboxRows(
            "WHERE entity IN ('annotation_layer', 'suggestion') AND state IN (\(placeholders(unsentStates.count))) ORDER BY seq",
            unsentStates.map { .text($0.column) }
        )
        for row in rows {
            if case .carry(let old, let new)? = row.editions {
                let behind = saves[old, default: []].union(onto[old, default: []])
                if behind.isEmpty { continue }
                waits[row.seq] = behind
                from[old, default: []].insert(row.seq)
                onto[new, default: []].insert(row.seq)
            } else if row.isInk {
                let save = row.savedLayer?.layer.targetBlobSHA256, names = row.inkNames
                var behind = names.reduce(into: Set<Int64>()) { $0.formUnion(named[$1, default: []]) }
                if let pdf = save ?? row.editions?.page?.target { behind.formUnion(from[pdf, default: []].union(onto[pdf, default: []])) }
                if let save { saves[save, default: []].insert(row.seq) }
                guard !behind.isEmpty || row.state == TransferState.held.column || withheld.contains(row.op) else { continue }
                waits[row.seq] = behind
                for name in names { named[name, default: []].insert(row.seq) }
            }
        }
        return waits
    }

    /// Whether the accept of a carry_ink from pdf or onto it stands behind the save mutationID: what is written on pdf since is
    /// no part of that save. One the Hub answered counts, as it goes again in its place after a restore.
    func isCarried(_ pdf: String, behind mutationID: String) throws -> Bool {
        guard let save = try outbox(mutationID: mutationID) else { return false }
        return try outboxRows(in: unsentStates + keptAsSentStates, entity: EntityName.suggestion.rawValue).contains { row in
            if case .carry(let from, let to)? = row.editions { [from, to].contains(pdf) && row.seq > save.seq } else { false }
        }
    }
}
