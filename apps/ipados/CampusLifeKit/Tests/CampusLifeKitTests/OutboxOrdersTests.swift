import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Random queues of handwriting on three editions of one PDF, of accepts that carry it from any to any other, and of what has
/// nothing to do with it (#17 decision 17 (바), (바2)): nothing goes before what it depends on, nothing else is held, and every wait ends.
struct OutboxOrdersTests {
    /// Others for a run by hand, as OUTBOX_ORDERS=1000-20000.
    private static let seeds: Range<UInt64> = {
        let ends = ProcessInfo.processInfo.environment["OUTBOX_ORDERS"]?.split(separator: "-").compactMap { UInt64($0) } ?? []
        return ends.count == 2 ? ends[0]..<ends[1] : 0..<(Queue.isInMemory ? 100 : 10)
    }()

    enum Mode: CaseIterable {
        case carrying
        /// The Hub is restored once or twice from before all of it.
        case restored
        /// No accept is of a carry: the batches are those of before there were carries.
        case without
    }

    @Test(arguments: Mode.allCases) func nothingGoesBeforeWhatItDependsOnAndEveryWaitEnds(mode: Mode) throws {
        var tally = Queue.Tally()
        defer { print("OutboxOrders \(mode) \(Self.seeds): \(tally)") }
        for seed in Self.seeds {
            let queue = try Queue(seed: seed, mode: mode)
            try queue.run()
            tally.add(queue.tally)
            if !queue.wrong.isEmpty {
                Issue.record("seed \(seed): \(queue.wrong.joined(separator: "\n"))\n\(queue.trace.joined(separator: "\n"))")
                return
            }
        }
        #expect(tally.saves > 0 && tally.changes > 0 && tally.refused > 0 && tally.lost > 0)
        #expect(mode == .without ? tally.waitingAccepts == 0 : tally.waitingAccepts > 0 && tally.behindAccepts > 0)
        #expect(mode != .restored || tally.asked > 0)
        #expect(mode == .restored || tally.behindSaves > 0, "no choice or adopt came after a save of its page that waited")
    }

    /// The Hub answers not_attempted after the files it asks for. If it took what comes behind them, that would go first
    /// after a restore, and none of the seeds above shows it.
    @Test func aHubThatAsksForFilesTakesNothingBehindThem() throws {
        let queue = try Queue(seed: 134, mode: .restored)
        try queue.run()
        #expect(queue.wrong.isEmpty, "\(queue.wrong.joined(separator: "\n"))\n\(queue.trace.joined(separator: "\n"))")
        #expect(queue.tally.asked > 0)
    }
}

private typealias F = StoreFixture

private final class Queue {
    /// What was done, by the test's own account of it: the store may know less, as after a restore.
    enum Act {
        case save(on: InkPage)
        case change(on: InkPage)
        case accept(from: String, to: String)
        case other

        /// The page of handwriting.
        var page: InkPage? {
            switch self {
            case .save(let page), .change(let page): page
            case .accept, .other: nil
            }
        }

        func dependsOn(_ earlier: Act) -> Bool {
            if let page, let its = earlier.page { return page == its }
            return switch (self, earlier) {
            case (.accept(let from, _), .save(let page)), (.accept(let from, _), .change(let page)): page.target == from
            case (.accept(let from, _), .accept(_, let pdf)): pdf == from
            case (.save(let page), .accept(let from, let to)), (.change(let page), .accept(let from, let to)): [from, to].contains(page.target)
            default: false
            }
        }
    }

    struct Tally: CustomStringConvertible {
        var saves = 0, changes = 0, accepts = 0, others = 0, batches = 0, refused = 0, lost = 0, asked = 0
        var waitingAccepts = 0, behindAccepts = 0, behindSaves = 0

        mutating func add(_ other: Tally) {
            for path in [
                \Tally.saves, \.changes, \.accepts, \.others, \.batches, \.refused, \.lost, \.asked, \.waitingAccepts, \.behindAccepts,
                \.behindSaves,
            ] { self[keyPath: path] += other[keyPath: path] }
        }

        var description: String {
            "\(saves) saves, \(changes) choices and adopts, \(accepts) accepts, \(others) others in \(batches) batches; \(refused) refused, "
                + "\(lost) files lost, \(asked) asked for again; \(waitingAccepts) accepts and \(behindAccepts) behind them seen waiting, "
                + "\(behindSaves) choices and adopts behind a save"
        }
    }

    private static let pdfs = ["a", "b", "c"].map { String(repeating: $0, count: 64) }
    private static let other = "5b0d6d0e-2f4c-4a6e-9c5a-0a1b2c3d4e02"

    private static let memory = URL(filePath: "/dev/shm", directoryHint: .isDirectory)
    static let isInMemory = FileManager.default.isWritableFile(atPath: memory.path)

    let mode: OutboxOrdersTests.Mode
    let store: StoreFixture
    let review: Review
    var dice: Dice
    /// In the order they were done.
    var acts: [(id: String, act: Act)] = []
    var cards: [(id: String, from: String, to: String)] = []
    var theirs: [Handwriting.Layer] = []
    var conflicts: [(Handwriting.Layer, Handwriting.Layer)] = []
    var restores: Int
    /// The cache is empty then: no layer to go on in, nor a card.
    var isRestored = false
    var tally = Tally()
    var trace: [String] = []
    var wrong: [String] = []

    init(seed: UInt64, mode: OutboxOrdersTests.Mode) throws {
        self.mode = mode
        dice = Dice(state: seed &* 0x9E37_79B9 &+ 29)
        store = try StoreFixture(under: Self.isInMemory ? Self.memory : FileManager.default.temporaryDirectory)
        review = Review(db: store.db, files: store.files, copies: store.copies)
        restores = mode == .restored ? 1 + Int(seed % 2) : 0
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        try fillCache()
    }

    func run() throws {
        for _ in 0..<40 where wrong.isEmpty {
            switch roll(20) {
            case 0..<12: try act()
            case 12..<15: try upload(all: false)
            case 15..<19: try send()
            default: if restores > 0 { try restore() }
            }
        }
        while restores > 0 { try restore() }
        var rounds = 0
        while try wrong.isEmpty && !unsent().isEmpty {
            rounds += 1
            if rounds > 300 { return wrong.append("a wait does not end: \(try store.db.rowsThatWait())") }
            try upload(all: true)
            try send()
        }
    }

    private func roll(_ count: Int) -> Int { Int.random(in: 0..<count, using: &dice) }
    private func unsent() throws -> [OutboxRow] { try store.db.outboxRows(in: unsentStates) }

    private func strokes(_ n: Int) -> Strokes {
        let x = Double(n % 997) / 1000
        return Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: [
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: x, y: 0.1), StrokePoint(x: x, y: 0.2)]),
        ])
    }

    private func drawing(_ n: Int) -> Data { Data("synthetic drawing \(n)".utf8) }
    private func sha(_ data: Data) -> String { HandwritingTests.sha(data) }

    /// Layers of another Device to go on in, pairs to choose of, and a card for each way between two editions, twice.
    private func fillCache() throws {
        var changes: [Change] = []
        func layer(_ id: String, _ n: Int, on pdf: String, _ number: Int64, conflictOf: String? = nil) throws {
            var data: [String: JSONValue] = [
                "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(pdf), "page_number": .integer(number),
                "author_device_id": .string(Self.other), "drawing_blob": .string(sha(drawing(n))),
                "strokes_blob": .string(sha(try strokes(n).written())), "has_ink": .bool(true),
            ]
            if let conflictOf { data["conflict_of"] = .string(conflictOf) }
            changes.append(Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data))
        }
        for (index, pdf) in Self.pdfs.enumerated() {
            for n in 1...3 {
                try layer("theirs-\(index)-\(n)", index * 10 + n, on: pdf, Int64(10 + n))
                try layer("one-\(index)-\(n)", 100 + index * 10 + n, on: pdf, Int64(20 + n))
                try layer("two-\(index)-\(n)", 200 + index * 10 + n, on: pdf, Int64(20 + n), conflictOf: "one-\(index)-\(n)")
            }
        }
        for from in Self.pdfs {
            for to in Self.pdfs + Self.pdfs where to != from {
                let id = newID()
                cards.append((id, from, to))
                changes.append(Change(entity: .suggestion, id: id, rev: 1, deleted: false, data: [
                    "id": .string(id), "source_artifact_id": .string(newID()), "action": .string("carry_ink"),
                    "proposed": .object(["from": .string(from), "to": .string(to)]), "evidence": .array([]),
                    "fingerprint": .string(id), "state": .string("open"),
                ]))
            }
        }
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: 1, changes))
        for pdf in Self.pdfs {
            for n in 1...3 {
                theirs += try store.ink.shown(on: InkPage(target: pdf, number: Int64(10 + n))).layers
                conflicts += try store.ink.shown(on: InkPage(target: pdf, number: Int64(20 + n))).conflicts.map { ($0.0, $0.1) }
            }
        }
        cards.shuffle(using: &dice); theirs.shuffle(using: &dice); conflicts.shuffle(using: &dice)
    }

    // MARK: what the user does

    private func act() throws {
        let before = Set(try store.db.outboxRows(in: TransferState.allCases).map(\.mutationID))
        var did = Act.other
        switch roll(12) {
        case 0..<5: did = try write()
        case 5..<7: if !isRestored, let source = theirs.popLast() { did = try adopt(source) }
        case 7..<8:
            if !isRestored, let (sibling, original) = conflicts.popLast() {
                let keep = [LayerKept.original, .sibling, .both][roll(3)]
                _ = try store.ink.resolve(sibling, original, keep: keep, seen: [sibling.strokes, original.strokes])
                did = .change(on: sibling.page)
            }
        case 8..<10:
            if !isRestored, let card = cards.popLast() {
                if mode == .without || roll(6) == 0 {
                    _ = try review.dismiss(card.id)
                } else if try review.accept(card.id) {
                    did = .accept(from: card.from, to: card.to)
                }
            }
        default: _ = try store.items.create(store.course("합성 과목 \(acts.count)"))
        }
        let after = try store.db.outboxRows(in: TransferState.allCases)
        let gone = before.subtracting(after.map(\.mutationID))
        for row in after where !before.contains(row.mutationID) {
            // the copy as seen comes with its adopt
            let act = row.savedLayer.map { Act.save(on: InkPage($0.layer)) } ?? did
            // a save that takes in the one before it goes in that one's place
            if case .save = did, let place = acts.firstIndex(where: { gone.contains($0.id) }) {
                acts[place] = (row.mutationID, act)
            } else {
                acts.append((row.mutationID, act))
            }
            trace.append("\(row.op) \(name(row.mutationID)): \(told(act))")
            switch act {
            case .save: tally.saves += 1
            case .change: tally.changes += 1
            case .accept: tally.accepts += 1
            case .other: tally.others += 1
            }
        }
    }

    /// On a page of its own, or on one with a layer to go on in or a pair to choose of.
    private func write() throws -> Act {
        let page = InkPage(target: Self.pdfs[roll(3)], number: [1, 11, 12, 21, 22][roll(5)])
        let n = 300 + roll(600)
        _ = try store.ink.save(strokes(n), drawing: drawing(n), on: page, from: store.ink.shown(on: page).canvas)
        return .save(on: page)
    }

    private func adopt(_ source: Handwriting.Layer) throws -> Act {
        let n = try #require((1...30).first { sha(drawing($0)) == source.drawing })
        let (one, two) = (store.root.appending(path: "drawing"), store.root.appending(path: "strokes"))
        try drawing(n).write(to: one)
        try strokes(n).written().write(to: two)
        _ = try store.ink.adopt(source, drawing: one, strokes: two)
        return .change(on: source.page)
    }

    private func name(_ id: String) -> String { String(id.prefix(4)) }

    private func told(_ act: Act) -> String {
        switch act {
        case .save(let page), .change(let page): "on \(page.target.prefix(1)) \(page.number)"
        case .accept(let from, let to): "\(from.prefix(1)) to \(to.prefix(1))"
        case .other: "-"
        }
    }

    // MARK: what the Hub does

    private func upload(all: Bool) throws {
        for blob in try store.sync.uploads() where all || roll(3) == 0 {
            if roll(15) == 0 {
                try store.deleteBlobFile(blob.sha256)
                try store.sync.onUpload(sha256: blob.sha256, event: .copyLost)
                tally.lost += 1
                trace.append("the file \(name(blob.sha256)) is gone")
            } else {
                try store.storeBlob(blob.sha256)
            }
        }
    }

    private func restore() throws {
        restores -= 1
        isRestored = true
        trace.append("the Hub is restored")
        try store.sync.epochChanged(newID())
    }

    private func send() throws {
        try checkWaits()
        let batch = try store.batch()
        tally.batches += 1
        trace.append("sends \(batch.map(name))")
        let unanswered = Set(try unsent().map(\.mutationID))
        for (place, id) in batch.enumerated() {
            guard let at = acts.firstIndex(where: { $0.id == id }) else { return wrong.append("\(name(id)) is none that was made") }
            let ahead = Set(batch[..<place])
            for earlier in acts[..<at] where unanswered.contains(earlier.id) && !ahead.contains(earlier.id) {
                if acts[at].act.dependsOn(earlier.act) {
                    wrong.append("\(name(id)), \(told(acts[at].act)), goes before \(name(earlier.id)), \(told(earlier.act))")
                }
            }
        }
        var isStopped = false
        try store.sync.onResults(try batch.map { id in
            if isStopped { return MutationResult(mutationID: id, result: .notAttempted) }
            if let save = try store.db.outbox(mutationID: id)?.savedLayer, mode == .restored, roll(4) == 0 {
                tally.asked += 1
                trace.append("asks for the files of \(name(id))")
                isStopped = true
                return MutationResult(mutationID: id, result: .retry, missingBlobs: [save.layer.strokesBlob])
            }
            if roll(10) == 0 {
                tally.refused += 1
                trace.append("refuses \(name(id))")
                return MutationResult(mutationID: id, result: .rejected, reason: .schema)
            }
            return MutationResult(mutationID: id, result: .applied)
        })
    }

    /// Each wait is for rows before it, and for a reason; what has none does not wait.
    private func checkWaits() throws {
        let rows = try unsent(), waits = try store.db.rowsThatWait()
        let bySeq = Dictionary(uniqueKeysWithValues: rows.map { ($0.seq, $0) })
        let act = Dictionary(uniqueKeysWithValues: acts.map { ($0.id, $0.act) })
        for (seq, behind) in waits {
            guard let row = bySeq[seq], let mine = act[row.mutationID] else { return wrong.append("a wait of no row: \(seq)") }
            if behind.isEmpty && row.state != TransferState.held.column { wrong.append("\(name(row.mutationID)) waits for nothing") }
            if case .other = mine { wrong.append("\(name(row.mutationID)) has nothing to do with handwriting and waits") }
            if case .accept = mine { tally.waitingAccepts += 1 }
            for before in behind {
                guard let earlier = bySeq[before], let its = act[earlier.mutationID], before < seq else {
                    wrong.append("\(name(row.mutationID)), \(seq), waits for \(before)")
                    continue
                }
                if !mine.dependsOn(its) { wrong.append("\(name(row.mutationID)) waits for \(name(earlier.mutationID)) in vain") }
                if case .accept = its { tally.behindAccepts += 1 }
                if case .change = mine, case .save = its { tally.behindSaves += 1 }
            }
        }
        if mode == .without, Set(waits.keys) != (try waitsOfPages(rows)) { wrong.append("without a carry the batch is another") }
    }

    /// The rule there was before carries: held, or behind such a one of the same page.
    private func waitsOfPages(_ rows: [OutboxRow]) throws -> Set<Int64> {
        var waits: Set<Int64> = [], ahead: Set<String> = []
        for row in rows where row.isInk {
            guard row.state == TransferState.held.column || !row.inkNames.isDisjoint(with: ahead) else { continue }
            waits.insert(row.seq)
            ahead.formUnion(row.inkNames)
        }
        return waits
    }
}
