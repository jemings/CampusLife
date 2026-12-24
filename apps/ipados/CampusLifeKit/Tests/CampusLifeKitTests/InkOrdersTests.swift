import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Random orders of what the user, the canvases, the passes and the Hub do to one page, against a model of the Hub (#17 PR6):
/// the page shows what the Hub ends with, no stroke is lost and none that was erased comes back.
struct InkOrdersTests {
    /// Others for a run by hand, as INK_ORDERS=1000-20000.
    private static let seeds: Range<UInt64> = {
        let ends = ProcessInfo.processInfo.environment["INK_ORDERS"]?.split(separator: "-").compactMap { UInt64($0) } ?? []
        return ends.count == 2 ? ends[0]..<ends[1] : 0..<(InkOrder.isInMemory ? 200 : 20)
    }()

    @Test func thePageShowsWhatTheHubEndsWithInAnyOrder() throws {
        for seed in Self.seeds {
            let order = try InkOrder(seed: seed)
            try order.run()
            if !order.wrong.isEmpty {
                Issue.record("seed \(seed): \(order.wrong.joined(separator: "\n"))\n\(order.trace.joined(separator: "\n"))")
                return
            }
        }
    }
}

/// layer.save as services/agent/src/campuslife_hub/handwriting.py applies it for one Device.
private struct HubModel {
    struct Layer: Hashable {
        var strokes: String
        var drawing: String
        var conflictOf: String?
    }

    var layers: [String: Layer] = [:]
    var answers: [String: MutationResult] = [:]

    mutating func take(_ save: SaveLayer, refuses: Bool) -> MutationResult {
        if let answer = answers[save.mutationID] { return answer }
        let answer = MutationResult(mutationID: save.mutationID, result: refuses ? .rejected : .applied, reason: refuses ? .schema : nil)
        answers[save.mutationID] = answer
        if refuses { return answer }
        let sent = save.layer
        guard let named = layers[sent.id] else {
            layers[sent.id] = Layer(strokes: sent.strokesBlob, drawing: sent.drawingBlob)
            return answer
        }
        let root = named.conflictOf ?? sent.id
        let holding = layers.filter { ($0.key == root || $0.value.conflictOf == root) && $0.value.strokes == save.baseStrokes }.keys
        if let id = holding.contains(sent.id) ? sent.id : holding.min() {
            layers[id]?.strokes = sent.strokesBlob
            layers[id]?.drawing = sent.drawingBlob
        } else {
            layers[save.mutationID] = Layer(strokes: sent.strokesBlob, drawing: sent.drawingBlob, conflictOf: root)
        }
        return answer
    }
}

private struct Dice: RandomNumberGenerator {
    var state: UInt64

    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

private final class InkOrder: @unchecked Sendable {
    typealias F = StoreFixture
    typealias Desk = InkDesk<[Int]>
    struct Broken: Error {}

    /// What one lift of the pen left, and what it was made from.
    final class Look {
        let ids: [Int]
        let from: Look?
        /// Something was made from it on its canvas.
        var wentOn = false
        /// Something was made from the same strokes on another. The Hub goes by the strokes, so it may stand no more.
        var mayBeGone = false
        var isSaved = false

        init(_ ids: [Int], from: Look?) {
            (self.ids, self.from) = (ids, from)
            from?.wentOn = true
        }
    }

    struct Canvas {
        let turn: Desk.Turn
        var look: Look
        let name: Int
        var isPutAway = false
    }

    struct Shown: Hashable, CustomStringConvertible {
        let ids: [Int]
        let id: String
        let conflictOf: String?
        /// Without the id of a sibling, which is that of the last save of it until the Hub has it.
        var description: String { "\(ids) \(conflictOf.map { "beside \($0.prefix(4))" } ?? "root")" }
    }

    /// A save is synced to the disk several times, which takes nearly all of the time.
    private static let memory = URL(filePath: "/dev/shm", directoryHint: .isDirectory)
    static let isInMemory = FileManager.default.isWritableFile(atPath: memory.path)

    let store: StoreFixture
    let ink: Handwriting
    let inPass: Handwriting
    let page = InkPage(target: F.abcSHA, number: 1)
    var dice: Dice
    var trace: [String] = []
    var wrong: [String] = []

    var work: [@Sendable () -> Void] = []
    var fails = false
    var isPassing = false
    var hub = HubModel()
    var backups: [HubModel] = []
    var seq: Int64 = 0
    var epochs = 0

    /// The canvases that can still hand something over; the last may be open.
    var canvases: [Canvas] = []
    var reading: (reading: Desk.Reading, from: Handwriting.Canvas?)?
    var opened = 0
    var stroke = 0
    var looks: [Look] = []
    var names: [String: [Int]] = [:]
    /// The strokes that others were saved over, and that were not saved anew since.
    var continued: Set<[Int]> = []
    /// What the Hub refused, with all it was made from: that may be on the page or not.
    var refused: Set<[Int]> = []
    var dropped: Set<[Int]> = []
    /// Two layers may stand on the page with nothing between them.
    var mayPart = false
    /// The same stroke may be in both.
    var mayRepeat = false

    lazy var desk = Desk(
        save: { [unowned self] ids, page, canvas in
            if fails { throw Broken() }
            let at = try hand.save(Self.strokes(ids), drawing: Data("d\(ids)".utf8), on: page, from: canvas, sends: false)
            note(ids, savedOver: canvas.flatMap { names[$0.strokes] })
            trace.append("\(ids) is saved over \(canvas.map { "\(names[$0.strokes] ?? []) of \($0.layerID.prefix(4))" } ?? "nothing")")
            return at
        },
        send: {}, run: { [unowned self] in work.append($0) }, after: { _, _ in }, writing: { [ink] in ink.write(on: $0) }
    )

    init(seed: UInt64) throws {
        dice = Dice(state: seed &* 0x9E37_79B9 &+ 17)
        store = try StoreFixture(under: Self.isInMemory ? Self.memory : FileManager.default.temporaryDirectory)
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        ink = store.ink
        inPass = Handwriting(
            db: store.db, files: store.files, copies: store.copies, gate: HandwritingTests.PassRuns(), deviceID: { F.deviceID }
        )
    }

    private var hand: Handwriting { isPassing ? inPass : ink }

    func run() throws {
        for _ in 0..<40 where wrong.isEmpty {
            try step()
            if work.isEmpty && !fails && desk.troubles().isEmpty { try check() }
        }
        try end()
    }

    private func roll(_ count: Int) -> Int { Int.random(in: 0..<count, using: &dice) }

    private func step() throws {
        switch roll(30) {
        case 0..<7: write(canvases.count - 1)
        case 7..<10: write(roll(max(canvases.count, 1)))
        case 10..<14:
            if reading == nil { begin() } else { try open() }
        case 14..<19: if !work.isEmpty { work.removeFirst()() }
        case 19:
            fails.toggle()
            trace.append(fails ? "the disk is full" : "the disk has room")
        case 20:
            putAway()
        case 21: if !canvases.isEmpty { trace.append("c\(canvases.remove(at: roll(canvases.count)).name) is gone") }
        case 22..<27: try pass()
        case 27: if !isPassing { try answerRefused() }
        case 28:
            backups.append(hub)
            trace.append("backup")
        default: if roll(3) == 0 { try restore() } else { drop() }
        }
    }

    // MARK: the user

    /// What a canvas put away hands over still is a stroke more.
    private func write(_ index: Int) {
        guard canvases.indices.contains(index) else { return }
        var ids = canvases[index].look.ids
        if !canvases[index].isPutAway, !ids.isEmpty, roll(3) == 0 {
            ids.remove(at: roll(2) == 0 ? ids.count - 1 : roll(ids.count))
        } else {
            stroke += 1
            ids.append(stroke)
        }
        let canvas = canvases[index]
        canvases[index].look = look(ids, from: canvas.look)
        desk.keep(ids, by: canvas.turn)
        trace.append("c\(canvas.name) writes \(ids)")
    }

    private func look(_ ids: [Int], from: Look?) -> Look {
        looks.append(Look(ids, from: from))
        names[Self.sha(ids)] = ids
        return looks[looks.count - 1]
    }

    /// The canvas that holds ids goes on from the last look of them. Those that were not saved are its own to save.
    private func add(_ ids: [Int], _ turn: Desk.Turn, isUnsaved: Bool = false) {
        opened += 1
        let last = looks.last { $0.ids == ids }
        canvases.append(Canvas(turn: turn, look: isUnsaved ? look(ids, from: last) : last ?? look(ids, from: nil), name: opened))
        trace.append("c\(opened) opens with \(ids)")
        if canvases.count > 4 { canvases.removeFirst() }
    }

    private func putAway() {
        for index in canvases.indices where !canvases[index].isPutAway {
            desk.putAway(canvases[index].turn)
            canvases[index].isPutAway = true
            trace.append("c\(canvases[index].name) is put away")
        }
    }

    private func begin() {
        putAway()
        switch desk.start(on: page) {
        case .unsaved(let ids, let turn):
            // The canvas before has no layer yet, so what it still hands over ties to nothing.
            if desk.openCanvas(on: page)?.at == nil { (mayPart, mayRepeat) = (true, true) }
            add(ids, turn, isUnsaved: true)
        case .read(let begun):
            reading = (begun, (try? ink.shown(on: page))?.canvas)
            trace.append("the page is read")
        }
    }

    private func open() throws {
        guard let read = reading else { return }
        reading = nil
        guard let turn = desk.open(read.reading, from: read.from) else { return begin() }
        if read.from == nil, !looks.isEmpty || !canvases.isEmpty { mayPart = true }
        add(read.from.flatMap { names[$0.strokes] } ?? [], turn)
    }

    private func drop() {
        let troubles = desk.troubles()
        guard !troubles.isEmpty else { return }
        for canvas in canvases { giveUp(canvas.look, to: &dropped) }
        for look in looks where !look.wentOn && !look.mayBeGone { giveUp(look, to: &dropped) }
        desk.drop(troubles)
        trace.append("what was not saved is dropped")
    }

    private func giveUp(_ look: Look, to set: inout Set<[Int]>) {
        var look: Look? = look
        while let now = look {
            set.insert(now.ids)
            look = now.from
        }
    }

    private func answerRefused() throws {
        guard let asked = try ink.refused().randomElement(using: &dice) else { return }
        let ids = names[asked.strokes] ?? []
        if roll(2) == 0 {
            let isBusy = !canvases.isEmpty || reading != nil || desk.unsaved(on: page) != nil || !desk.troubles().isEmpty
            let answer = try ink.saveAgain(asked.seq)
            trace.append("saves \(ids) again: \(answer)")
            if case .saved = answer {
                (mayPart, mayRepeat) = (true, true)
                if isBusy { wrong.append("saved again while the page was written on") }
            } else if !isBusy && work.isEmpty {
                wrong.append("not saved again, with nothing open or unsaved")
            }
        } else if try ink.discard(asked) == .dropped {
            for look in looks where look.ids == ids { giveUp(look, to: &dropped) }
            trace.append("drops the refused \(ids)")
        }
    }

    // MARK: the pass

    /// A step of the pass that runs, or its start: SyncEngine pushes until nothing is left, and only then pulls.
    private func pass() throws {
        if !isPassing {
            try store.sync.queueWrittenInk()
            isPassing = true
            trace.append("a pass starts")
            return
        }
        let how = roll(8)
        if try push(isLost: how == 0, refuses: how == 1) {
            if how == 0 { isPassing = false }
            return
        }
        try pull()
        isPassing = false
        trace.append("the pass pulls and ends")
    }

    private func push(isLost: Bool = false, refuses: Bool = false) throws -> Bool {
        for blob in try store.sync.uploads() { try store.storeBlob(blob.sha256) }
        let saves = try store.batch().compactMap { try store.db.outbox(mutationID: $0)?.savedLayer }
        for save in saves {
            let answer = hub.take(save, refuses: refuses)
            let ids = names[save.layer.strokesBlob] ?? []
            trace.append("the Hub \(answer.result == .rejected ? "refuses" : "takes") \(ids)\(isLost ? ", and its answer is lost" : "")")
            if answer.result == .rejected {
                mayPart = true
                mayRepeat = true
                for look in looks where look.ids == ids { giveUp(look, to: &refused) }
            }
            if !isLost { try store.sync.onResults([answer]) }
        }
        return !saves.isEmpty
    }

    private func pull() throws {
        seq += 1
        let changes = hub.layers.sorted { $0.key < $1.key }.map { id, layer in
            var data: [String: JSONValue] = [
                "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(page.target), "page_number": .integer(page.number),
                "author_device_id": .string(F.deviceID), "drawing_blob": .string(layer.drawing), "strokes_blob": .string(layer.strokes),
                "has_ink": .bool(true),
            ]
            if let root = layer.conflictOf { data["conflict_of"] = .string(root) }
            return Change(entity: .annotationLayer, id: id, rev: 1, deleted: false, data: data)
        }
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: seq, changes))
    }

    /// The pass that learns of a restored Hub sends all that is kept, and reads the feed anew.
    private func restore() throws {
        guard !isPassing, let backup = backups.randomElement(using: &dice) else { return }
        try store.sync.queueWrittenInk()
        hub = backup
        epochs += 1
        isPassing = true
        try store.sync.epochChanged(String(format: "1e2d3c4b-5a69-4788-9a0b-%012d", epochs))
        trace.append("a restored Hub is met")
    }

    // MARK: what must hold

    /// What is saved over some strokes may go on from any look of them that was saved. A canvas that ends as it began changes
    /// nothing, whatever became of that since.
    private func note(_ ids: [Int], savedOver base: [Int]?) {
        for look in looks where look.ids == ids { look.isSaved = true }
        if base != ids {
            continued.remove(ids)
            if let base { continued.insert(base) }
        }
        for look in looks where look.isSaved && look.ids == base && continued.contains(look.ids) { look.mayBeGone = true }
    }

    private func shown() throws -> [Shown] {
        try ink.shown(on: page).layers.map { Shown(ids: names[$0.strokes] ?? [], id: $0.id, conflictOf: $0.conflictOf) }
    }

    private func check() throws {
        let shown = try shown()
        let refusals = try ink.refused().compactMap { names[$0.strokes] }
        let there = Set(shown.map(\.ids)).union(refusals)
        for look in looks where !look.wentOn && !look.mayBeGone && !look.ids.isEmpty && !dropped.contains(look.ids) {
            if !there.contains(look.ids) { wrong.append("\(look.ids) is not there") }
        }
        let last = Set(looks.filter { !$0.wentOn }.map(\.ids))
        for layer in shown where !last.contains(layer.ids) && !refused.contains(layer.ids) && !dropped.contains(layer.ids) {
            wrong.append("\(layer.ids) was written over and is on the page")
        }
        if !mayPart && shown.filter({ $0.conflictOf == nil }).count > 1 { wrong.append("two layers that nothing ties") }
        if !mayRepeat {
            for (id, layers) in Dictionary(grouping: shown.flatMap { layer in layer.ids.map { ($0, layer) } }, by: \.0)
            where Set(layers.map { $0.1.conflictOf ?? $0.1.id }).count > 1 {
                wrong.append("stroke \(id) is twice on the page and the user is not told")
            }
        }
        if !wrong.isEmpty { wrong.append("the page: \(shown)") }
    }

    private func end() throws {
        guard wrong.isEmpty else { return }
        trace.append("the end")
        reading = nil
        putAway()
        canvases = []
        fails = false
        desk.again()
        while !work.isEmpty { work.removeFirst()() }
        if !desk.troubles().isEmpty { wrong.append("not saved, with room on the disk") }
        if store.files.written.isWritten(on: page) { wrong.append("written on for ever") }
        try check()
        let before = try shown()
        isPassing = false
        try store.sync.queueWrittenInk()
        while try push() {}
        try pull()
        let after = try shown()
        let held = hub.layers.map { Shown(ids: names[$0.value.strokes] ?? [], id: $0.key, conflictOf: $0.value.conflictOf) }
        let late = after.filter { layer in !before.contains { $0.description == layer.description } }
        // Whether the Hub took a save whose answer did not come cannot be told. When it did not, one more layer comes with the
        // strokes of one that is on the page. After a refusal it may have fewer, or those the refused one was made from.
        let isTold = !late.allSatisfy { layer in
            before.contains { $0.ids == layer.ids || !refused.isEmpty && Set(layer.ids).isSubset(of: $0.ids) } || refused.contains(layer.ids)
        }
        if before.count + (isTold ? 0 : late.count) != after.count || isTold && !late.isEmpty { wrong.append("shown before the Hub answered: \(before)") }
        if Set(after) != Set(held) { wrong.append("shown \(after), and the Hub has \(held)") }
        if try !store.db.inkRows(in: unsentStates).isEmpty { wrong.append("not all is sent") }
        try check()
    }

    private static func strokes(_ ids: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: ids.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 1000, y: 0.1)])
        })
    }

    private static func sha(_ ids: [Int]) -> String {
        HandwritingTests.sha(String(decoding: (try? strokes(ids).written()) ?? Data(), as: UTF8.self))
    }
}
