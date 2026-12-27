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

    enum Mode: CaseIterable {
        case alone
        /// The user chooses between two layers too, as one of two windows showed them, maybe a while ago.
        case choosing
        /// The same with another Device on the page: the user goes on in its layers too, and the PDF is purged and put in again.
        case withAnother
        /// The same, and the files of the handwriting go up late, or not before the Hub is restored: most passes find it so, the
        /// answers get lost more often, and the user takes back what was just written. The copy as the user saw it may then go up
        /// beside what was written on in it, or a save go on in a later copy of the same strokes, so only strokes are counted.
        case late
    }

    @Test(arguments: Mode.allCases) func thePageShowsWhatTheHubEndsWithInAnyOrder(mode: Mode) throws {
        var tally = InkOrder.Tally()
        defer { print("InkOrders \(mode) \(Self.seeds): \(tally)") }
        for seed in Self.seeds {
            let order = try InkOrder(seed: seed, mode: mode)
            try order.run()
            tally.add(order.tally)
            if !order.wrong.isEmpty {
                Issue.record("seed \(seed): \(order.wrong.joined(separator: "\n"))\n\(order.trace.joined(separator: "\n"))")
                return
            }
        }
        #expect(mode == .alone || tally.effects > 0, "no order chose, so nothing is said of choices")
        #expect(mode == .alone || mode == .choosing || tally.adopts > 0)
        #expect(mode != .late || tally.late > 0 && tally.asked > 0, "no save waited for its files")
    }
}

/// The layers of one page as services/agent/src/campuslife_hub/handwriting.py keeps them.
private struct HubModel {
    struct Layer: Hashable {
        var strokes: String
        var drawing: String
        var isMine = true
        var conflictOf: String?
        var adoptedBy: String?
        /// The layer chosen over it.
        var lostTo: String?

        var isDrawn: Bool { adoptedBy == nil && lostTo == nil }
    }

    var layers: [String: Layer] = [:]
    var purged: Set<String> = []
    var answers: [String: MutationResult] = [:]
    /// The files it holds. A save of others is asked for them when asksForFiles, which only late has: a choice kept for a restored
    /// Hub goes after that save, as all of its page does.
    var blobs: Set<String> = []
    var asksForFiles = false

    var refusals: Int { answers.values.filter { $0.result == .rejected }.count }

    mutating func take(_ mutation: Mutation, refuses: Bool = false, isMine: Bool = true) -> MutationResult {
        if asksForFiles, case .saveLayer(let save) = mutation, isMine, answers[mutation.mutationID] == nil, !refuses {
            let missing = InkBlobs(save.layer).payload.subtracting(blobs)
            if !missing.isEmpty { return MutationResult(mutationID: mutation.mutationID, result: .retry, missingBlobs: missing.sorted()) }
        }
        if let first = answers[mutation.mutationID] {
            return MutationResult(
                mutationID: first.mutationID, result: .duplicate,
                original: FirstResult(mutationID: first.mutationID, result: first.result, reason: first.reason)
            )
        }
        let reason = refuses ? .schema : apply(mutation, isMine)
        let answer = MutationResult(mutationID: mutation.mutationID, result: reason == nil ? .applied : .rejected, reason: reason)
        answers[mutation.mutationID] = answer
        return answer
    }

    /// The layer that is drawn in place of the layer id, or was until another was chosen over it.
    func copy(of id: String) -> String {
        var id = id
        while let copy = layers[id]?.adoptedBy { id = copy }
        return id
    }

    mutating func purge() {
        purged.formUnion(layers.keys)
        layers = [:]
    }

    private mutating func apply(_ mutation: Mutation, _ isMine: Bool) -> RejectReason? {
        switch mutation {
        case .saveLayer(let save): return apply(save, isMine)
        case .adoptLayer(let adopt): return apply(adopt, isMine)
        case .resolveLayer(let resolve): apply(resolve)
        default: break
        }
        return nil
    }

    private mutating func apply(_ save: SaveLayer, _ isMine: Bool) -> RejectReason? {
        let sent = save.layer
        if purged.contains(sent.id) { return .deleted }
        guard layers[sent.id] != nil else {
            layers[sent.id] = Layer(strokes: sent.strokesBlob, drawing: sent.drawingBlob, isMine: isMine)
            return nil
        }
        let root = root(of: sent.id)
        let holding = layers.filter { id, layer in
            layer.isDrawn && layer.isMine == isMine && layer.strokes == save.baseStrokes && (id == sent.id || id == root || layer.conflictOf == root)
        }.keys
        if let id = holding.contains(sent.id) ? sent.id : holding.min() {
            layers[id]?.strokes = sent.strokesBlob
            layers[id]?.drawing = sent.drawingBlob
        } else if layers[save.mutationID] != nil || purged.contains(save.mutationID) {
            return .idReuse
        } else {
            layers[save.mutationID] = Layer(strokes: sent.strokesBlob, drawing: sent.drawingBlob, isMine: isMine, conflictOf: root)
        }
        return nil
    }

    private mutating func apply(_ adopt: AdoptLayer, _ isMine: Bool) -> RejectReason? {
        if layers[adopt.id] != nil || purged.contains(adopt.id) { return .idReuse }
        if purged.contains(adopt.sourceID) {
            purged.insert(adopt.id)
            return .deleted
        }
        guard let source = layers[adopt.sourceID] else { return .linkTargetMissing }
        var copy = Layer(strokes: source.strokes, drawing: source.drawing, isMine: isMine)
        if source.isDrawn {
            copy.conflictOf = source.conflictOf
            layers[adopt.sourceID]?.conflictOf = nil
            layers[adopt.sourceID]?.adoptedBy = adopt.id
            moveSiblings(adopt.sourceID, adopt.id)
        } else {
            copy.conflictOf = root(of: adopt.sourceID)
        }
        layers[adopt.id] = copy
        return nil
    }

    private mutating func apply(_ resolve: ResolveLayer) {
        guard let sibling = layers[resolve.siblingID], let original = layers[resolve.originalID], sibling.isDrawn, original.isDrawn,
              sibling.conflictOf == resolve.originalID,
              sibling.strokes == resolve.siblingStrokes, original.strokes == resolve.originalStrokes
        else { return }
        if resolve.keep != .original { layers[resolve.siblingID]?.conflictOf = nil }
        if resolve.keep == .both { return }
        let (stays, lost) = resolve.keep == .sibling ? (resolve.siblingID, resolve.originalID) : (resolve.originalID, resolve.siblingID)
        moveSiblings(lost, stays)
        layers[lost]?.conflictOf = nil
        layers[lost]?.lostTo = stays
    }

    private mutating func moveSiblings(_ from: String, _ to: String) {
        for id in layers.keys where layers[id]?.conflictOf == from { layers[id]?.conflictOf = to }
    }

    private func root(of id: String) -> String {
        var root = id
        while let layer = layers[root], let onward = layer.adoptedBy ?? layer.lostTo ?? layer.conflictOf { root = onward }
        return root
    }
}

struct Dice: RandomNumberGenerator {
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
        /// The other Device wrote it.
        var isTheirs = false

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

    struct Tally {
        /// What was taken of what the user pressed.
        var choices = 0, adopts = 0
        /// The choices that changed something on the Hub.
        var effects = 0
        /// The passes in which no file went up though some waited, and the saves the Hub asked for the files of.
        var late = 0, asked = 0

        mutating func add(_ other: Tally) {
            choices += other.choices
            adopts += other.adopts
            effects += other.effects
            late += other.late
            asked += other.asked
        }
    }

    let mode: InkOrdersTests.Mode
    var tally = Tally()
    /// How many conflicts ended with both kept: each leaves one more layer beside no other.
    var parted = 0
    var wasRestored = false

    // With another Device on the page.
    var withAnother: Bool { mode == .withAnother || mode == .late }
    /// No file goes up in this pass.
    var isSlow = false
    private var ahead: [LateStep] = []
    /// Every layer it wrote with what it held there, as it may write on from an old look.
    var theirs: [(id: String, strokes: String)] = []
    /// What the Hub had and has no more. An undo here that comes back to such strokes sends nothing, as the feed still has them.
    var over: Set<[Int]> = []
    /// Older looks a Device that did not hear of the last may show.
    var mayShow: Set<[Int]> = []
    /// What each window shows, since it last read the page.
    var windows: [Handwriting.Shown?] = [nil, nil]
    var chosen: [ResolveLayer] = []
    /// What was seen of the layer adopted, by the id of the copy.
    var adopts: [String: [Int]] = [:]
    /// What the Hub made copies of that this device has not heard of yet.
    var copied: [[Int]] = []
    /// The looks of those copies, once this device heard of them.
    var heard: [Look] = []
    /// The strokes someone erased, chose another over, dropped or purged, and those of the other Device that a restored Hub
    /// does not have and this one did not go on in: they may be nowhere.
    var away: Set<Int> = []
    /// Copies the Hub made otherwise than this device can tell.
    var surprises = 0
    /// The other Device chose another over a layer of this one's, or over its copy of one. The feed does not tell which, so not
    /// what a save of it stands beside.
    var tookMine = false
    /// The Hub's layers are not those last pulled.
    var isBehind = false

    lazy var desk = Desk(
        save: { [unowned self] ids, page, canvas, writing in
            if fails { throw Broken() }
            let at = try hand.save(Self.strokes(ids), drawing: Data("d\(ids)".utf8), on: page, from: canvas, by: writing as? Handwriting.Writing, sends: false)
            note(ids, savedOver: canvas.flatMap { names[$0.strokes] })
            trace.append("\(ids) is saved over \(canvas.map { "\(names[$0.strokes] ?? []) of \($0.layerID.prefix(4))" } ?? "nothing")")
            return at
        },
        send: {}, run: { [unowned self] in work.append($0) }, after: { _, _ in }, writing: { [ink] in ink.write(on: $0) }
    )

    init(seed: UInt64, mode: InkOrdersTests.Mode) throws {
        self.mode = mode
        hub.asksForFiles = mode == .late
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
        for _ in 0..<(mode == .alone ? 40 : 70) where wrong.isEmpty {
            try mode == .late && roll(8) > 0 ? stepLate() : step()
            if work.isEmpty && !fails && desk.troubles().isEmpty { try check() }
        }
        try end()
    }

    private func roll(_ count: Int) -> Int { Int.random(in: 0..<count, using: &dice) }

    private func step() throws {
        switch roll([.alone: 30, .choosing: 58, .withAnother: 64, .late: 64][mode] ?? 0) {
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
        case 29: if roll(3) == 0 { try restore() } else { drop() }
        case 30..<34:
            let window = roll(2)
            windows[window] = try ink.shown(on: page)
            trace.append("window \(window) shows \(try shown())")
        case 34..<40: if let seen = windows[roll(2)] { try press(seen) }
        case 40..<46:
            leave()
            if roll(3) > 0 { try passWhole() }
            try press(ink.shown(on: page))
        case 46..<50: leave()
        case 50..<55: try passWhole()
        case 55..<58: try diverge()
        case 58..<62: theyWrite()
        case 62: theyChoose()
        default: if roll(3) == 0 { purge() }
        }
    }

    private enum LateStep: CaseIterable {
        case theyWrite, backup, restore, goOn, writeOn, takeBack, save, pass, passWhole, pushWithoutFiles, losePass
    }

    /// The user goes on in a layer the other Device wrote on since the backup, the Hub is restored and its answer to that is lost,
    /// and what the user writes on waits for its files until it is taken back. Any other step may come between two of these.
    private static let plot: [LateStep] = [
        .theyWrite, .passWhole, .backup, .theyWrite, .passWhole, .goOn, .passWhole, .restore, .losePass, .writeOn, .save, .pushWithoutFiles, .takeBack, .save, .passWhole,
    ]

    private func stepLate() throws {
        if ahead.isEmpty { ahead = Self.plot }
        switch roll(8) > 0 ? ahead.removeFirst() : LateStep.allCases[roll(LateStep.allCases.count)] {
        case .theyWrite: theyWrite(onTheLast: roll(4) > 0)
        case .backup:
            backups.append(hub)
            trace.append("backup")
        case .restore: try restore()
        case .goOn:
            leave()
            let last = theirs.last?.id
            if try !isPassing && ink.shown(on: page).conflicts.isEmpty { try press(ink.shown(on: page), last) }
        case .writeOn:
            if canvases.last?.isPutAway != false { begin() }
            if reading != nil { try open() }
            write(canvases.count - 1, more: true)
        case .takeBack: takeBack()
        case .save: while !work.isEmpty { work.removeFirst()() }
        case .pass: try pass()
        case .passWhole: try passWhole()
        case .pushWithoutFiles:
            if !isPassing { try pass() }
            isSlow = true
            _ = try push()
        case .losePass:
            guard isPassing else { return }
            _ = try push(isLost: true)
            isPassing = false
        }
    }

    // MARK: the user

    /// The last stroke of the open canvas goes again.
    private func takeBack() {
        guard let canvas = canvases.last, !canvas.isPutAway, let from = canvas.look.from, canvas.look.ids.dropLast() == from.ids[...] else { return }
        let next = look(from.ids, from: canvas.look)
        canvases[canvases.count - 1].look = next
        desk.keep(from.ids, by: canvas.turn)
        trace.append("c\(canvas.name) takes \(canvas.look.ids.suffix(1)) back")
    }

    /// What a canvas put away hands over still is a stroke more.
    private func write(_ index: Int, more: Bool = false) {
        guard canvases.indices.contains(index) else { return }
        var ids = canvases[index].look.ids
        if !more, !canvases[index].isPutAway, !ids.isEmpty, roll(3) == 0 {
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

    @discardableResult
    private func look(_ ids: [Int], from: Look?) -> Look {
        looks.append(Look(ids, from: from))
        away.formUnion(Set(from?.ids ?? []).subtracting(ids))
        names[Self.sha(ids)] = ids
        return looks[looks.count - 1]
    }

    /// The canvas that holds ids goes on from the last look of them. Those that were not saved are its own to save.
    private func add(_ ids: [Int], _ turn: Desk.Turn, isUnsaved: Bool = false) {
        opened += 1
        for copy in heard where copy.ids == ids { copy.wentOn = true }
        let last = looks.last { $0.ids == ids && !$0.isTheirs }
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

    /// The page is closed for longer than a stroke may come late: nothing is written on.
    private func leave() {
        if fails { return }
        reading = nil
        putAway()
        canvases = []
        while !work.isEmpty { work.removeFirst()() }
        trace.append("the page is left")
    }

    /// Two saves of one look, as with a stroke that came late: the Hub makes the second a sibling.
    private func diverge() throws {
        leave()
        let shown = try ink.shown(on: page)
        guard !isBusy, !isPassing, work.isEmpty, let canvas = shown.canvas, let ids = names[canvas.strokes] else { return }
        if let own = shown.layers.first(where: { $0.id == shown.own }), ink.file(own.strokes) == nil, !keepsFetched(own) { return }
        for copy in heard where copy.ids == ids { copy.wentOn = true }
        let from = looks.last { $0.ids == ids && !$0.isTheirs }
        for _ in 0..<2 {
            stroke += 1
            let next = ids + [stroke]
            look(next, from: from)
            _ = try ink.save(Self.strokes(next), drawing: Data("d\(next)".utf8), on: page, from: canvas, sends: false)
            note(next, savedOver: ids)
            trace.append("\(next) is saved over \(ids) of \(canvas.layerID.prefix(4)) by a canvas of its own")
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
            guard let shown = try? ink.shown(on: page) else { return }
            if let own = shown.layers.first(where: { $0.id == shown.own }), ink.file(own.strokes) == nil {
                guard keepsFetched(own) else { return }
            }
            reading = (begun, shown.canvas)
            trace.append("the page is read")
        }
    }

    /// A copy the Hub made of more than the user saw is fetched before it is gone on in. That waits for the pass to end.
    private func keepsFetched(_ layer: Handwriting.Layer) -> Bool {
        guard !isPassing, let ids = names[layer.strokes], let files = try? fetched(ids),
              (try? ink.goOn(in: layer, drawing: files.0, strokes: files.1)) != nil
        else { return false }
        let fetched = look(ids, from: looks.last { $0.ids == ids && $0.isTheirs })
        fetched.isSaved = true
        // the page may have shown it a while after it went
        fetched.mayBeGone = !hub.layers.values.contains { $0.isDrawn && $0.strokes == layer.strokes }
        trace.append("\(ids) is fetched")
        return true
    }

    private func fetched(_ ids: [Int]) throws -> (URL, URL) {
        let drawing = store.root.appending(path: "drawing"), strokes = store.root.appending(path: "strokes")
        try Data("d\(ids)".utf8).write(to: drawing)
        try Self.strokes(ids).written().write(to: strokes)
        return (drawing, strokes)
    }

    private func open() throws {
        guard let read = reading else { return }
        reading = nil
        guard let turn = desk.open(read.reading, from: read.from) else { return begin() }
        if read.from == nil, !looks.isEmpty || !canvases.isEmpty { mayPart = true }
        add(read.from.flatMap { names[$0.strokes] } ?? [], turn)
    }

    private func drop() {
        let troubles = desk.troublesLeft()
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
            away.formUnion(now.ids)
            look = now.from
        }
    }

    private func answerRefused() throws {
        guard let asked = try ink.refused().randomElement(using: &dice) else { return }
        let ids = names[asked.strokes] ?? []
        if roll(2) == 0 {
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

    private var isBusy: Bool {
        !canvases.isEmpty || reading != nil || desk.unsaved(on: page) != nil || !desk.troubles().isEmpty
    }

    /// Goes on in a layer of the other Device's, or chooses between two, as the window showed them. A choice waits for the
    /// pass to end.
    private func press(_ seen: Handwriting.Shown, _ wanted: String? = nil) throws {
        func ids(_ layer: Handwriting.Layer) -> [Int] { names[layer.strokes] ?? [] }
        let conflicts = seen.conflicts.sorted { Self.isBefore(ids($0.sibling) + [0] + ids($0.original), ids($1.sibling) + [0] + ids($1.original)) }
        let others = seen.layers.filter { !$0.isOwn }.sorted { Self.isBefore(ids($0), ids($1)) }
        let before = try shown(), isStale = try ink.shown(on: page).layers != seen.layers
        if !isPassing, !conflicts.isEmpty, others.isEmpty || roll(2) == 0 {
            let (sibling, original) = conflicts[roll(conflicts.count)], keep = LayerKept.allCases[roll(3)]
            let told = "chooses \(keep) of \(names[sibling.strokes] ?? []) beside \(names[original.strokes] ?? [])"
            let isThere = try ink.shown(on: page).conflicts.contains { $0 == (sibling, original) }
            chosen.append(ResolveLayer(
                mutationID: "", siblingID: sibling.id, siblingStrokes: sibling.strokes, originalID: original.id,
                originalStrokes: original.strokes, keep: keep
            ))
            let isTaken = try choose(sibling, original, keep), isAhead = try isAhead()
            trace.append("\(told): \(isTaken)")
            guard try expect(isTaken, isThere: isThere && !isAhead, before) else { return }
            tally.choices += 1
            var left = before.map(\.ids)
            if keep != .both {
                let lost = names[(keep == .sibling ? original : sibling).strokes] ?? []
                left.remove(at: left.firstIndex(of: lost) ?? 0)
                away.formUnion(lost)
                for look in looks where look.ids == lost { look.mayBeGone = true }
            } else {
                mayRepeat = true
                parted += 1
            }
            let after = try shown()
            if mode != .late, after.map(\.ids).sorted(by: Self.isBefore) != left.sorted(by: Self.isBefore) { wrong.append("\(before) became \(after)") }
        } else if !others.isEmpty {
            let source = others.first { $0.id == wanted } ?? others[roll(others.count)], ids = names[source.strokes] ?? []
            let isThere = try ink.shown(on: page).layers.contains(source)
            let isTaken = try goOn(in: source, ids)
            trace.append("goes on in \(ids)\(isStale ? " as shown before" : ""): \(isTaken)")
            guard try expect(isTaken, isThere: isThere, before) else { return }
            tally.adopts += 1
            look(ids, from: looks.last { $0.ids == ids && $0.isTheirs }).isSaved = true
            if let copy = try ink.shown(on: page).canvas?.layerID { adopts[copy] = ids }
            let after = try shown()
            if mode != .late && after.map(\.ids).sorted(by: Self.isBefore) != before.map(\.ids).sorted(by: Self.isBefore) || after.contains(where: { $0.id == source.id }) {
                wrong.append("\(before) became \(after)")
            }
        }
    }

    /// Whether a save of this device's is not on the page the Hub last told of.
    private func isAhead() throws -> Bool {
        try store.db.inkRows(in: overlaidStates).contains { $0.savedLayer != nil }
    }

    /// A press is taken when the page still shows what the user saw and is not written on; otherwise it changes nothing.
    /// Returns whether it was taken.
    private func expect(_ isTaken: Bool, isThere: Bool, _ before: [Shown]) throws -> Bool {
        if isTaken && isBusy { wrong.append("taken while the page was written on") }
        if isTaken && !isThere { wrong.append("taken though the page shows other handwriting now, or before the Hub knew it") }
        if !isTaken && isThere && !isBusy && work.isEmpty { wrong.append("not taken, with nothing open or unsaved") }
        if !isTaken, mode != .late, case let after = try shown(), after != before { wrong.append("not taken, and \(before) became \(after)") }
        return isTaken
    }

    private func choose(_ sibling: Handwriting.Layer, _ original: Handwriting.Layer, _ keep: LayerKept) throws -> Bool {
        try ink.resolve(sibling, original, keep: keep, seen: [sibling.strokes, original.strokes]) == .done
    }

    private func goOn(in source: Handwriting.Layer, _ ids: [Int]) throws -> Bool {
        let files = try fetched(ids)
        return try hand.adopt(source, drawing: files.0, strokes: files.1).done != nil
    }

    private static func isBefore(_ one: [Int], _ other: [Int]) -> Bool { one.lexicographicallyPrecedes(other) }

    // MARK: the other Device

    /// It writes at the Hub at once, but maybe from what it saw a while ago.
    private func theyWrite(onTheLast isNext: Bool = false) {
        let base = isNext ? theirs.last : theirs.isEmpty || roll(4) == 0 ? nil : theirs[roll(2) == 0 ? theirs.count - 1 : roll(theirs.count)]
        let from = base.flatMap { names[$0.strokes] }
        var ids = from ?? []
        if !isNext && ids.count > 1 && roll(4) == 0 {
            ids.remove(at: roll(ids.count))
        } else {
            stroke += 1
            ids.append(stroke)
        }
        let strokes = Self.sha(ids), id = base?.id ?? newID()
        let layer = LayerRevision(id: id, targetBlobSHA256: page.target, pageNumber: page.number, drawingBlob: Self.drawing(ids), strokesBlob: strokes)
        let before = hub.layers
        let answer = hub.take(.saveLayer(SaveLayer(mutationID: newID(), layer: layer, baseStrokes: base?.strokes)), isMine: false)
        trace.append("the other writes \(ids) over \(from ?? []): \(answer.reason.map { "\($0)" } ?? "applied")")
        guard answer.result == .applied else { return }
        let last = looks.last { $0.ids == from }
        let isOver = before.contains { hub.layers[$0.key] != $0.value }
        if let from, isOver {
            mayShow.insert(from)
            over.insert(from)
            for look in looks where look.ids == from { look.mayBeGone = true }
        }
        look(ids, from: isOver ? last : nil).isTheirs = true
        theirs.append((id, strokes))
        isBehind = true
    }

    private func theyChoose() {
        let drawn = hub.layers.filter(\.value.isDrawn).sorted { Self.isBefore(names[$0.value.strokes] ?? [], names[$1.value.strokes] ?? []) }
        if let sibling = drawn.filter({ $0.value.conflictOf != nil }).randomElement(using: &dice), roll(2) == 0 {
            let id = sibling.value.conflictOf ?? "", original = hub.layers[id], keep = LayerKept.allCases[roll(3)]
            let gone = [LayerKept.sibling: original, .original: sibling.value][keep].flatMap { $0 }, lost = gone.flatMap { names[$0.strokes] }
            let goneID = keep == .sibling ? id : sibling.key
            if gone != nil, hub.layers.contains(where: { $0.value.isMine && hub.copy(of: $0.key) == goneID }) { tookMine = true }
            // an undo here that comes back to them sends nothing
            if let lost {
                over.insert(lost)
                away.formUnion(lost)
            }
            _ = hub.take(.resolveLayer(ResolveLayer(
                mutationID: newID(), siblingID: sibling.key, siblingStrokes: sibling.value.strokes, originalID: id,
                originalStrokes: original?.strokes ?? "", keep: keep
            )), isMine: false)
            trace.append("the other chooses \(keep), \(lost ?? []) goes")
            for look in looks where look.ids == lost { look.mayBeGone = true }
            // what goes on from either may stand beside it from now on (HARNESS, condition 5)
            mayShow.formUnion([original, sibling.value].compactMap { $0.flatMap { names[$0.strokes] } })
            mayRepeat = true
        } else if let source = drawn.filter(\.value.isMine).randomElement(using: &dice) {
            let id = newID()
            _ = hub.take(.adoptLayer(AdoptLayer(mutationID: newID(), sourceID: source.key, id: id)), isMine: false)
            mayShow.formUnion(names[source.value.strokes].map { [$0] } ?? [])
            theirs.append((id, source.value.strokes))
            trace.append("the other goes on in \(names[source.value.strokes] ?? [])")
        } else {
            return
        }
        isBehind = true
    }

    /// The user purges the PDF on the Hub and puts it in again.
    private func purge() {
        for ids in hub.layers.values.compactMap({ names[$0.strokes] }) {
            mayShow.insert(ids)
            over.insert(ids)
            away.formUnion(ids)
            for look in looks where look.ids == ids { look.mayBeGone = true }
        }
        hub.purge()
        mayRepeat = true
        isBehind = true
        trace.append("the PDF is purged")
    }

    // MARK: the pass

    /// A step of the pass that runs, or its start: SyncEngine pushes until nothing is left, and only then pulls.
    private func pass() throws {
        if !isPassing {
            try store.sync.queueWrittenInk()
            isPassing = true
            isSlow = mode == .late && roll(3) > 0
            trace.append(isSlow ? "a pass starts, and no file goes up" : "a pass starts")
            return
        }
        let how = roll(mode == .late ? 4 : 8)
        if try push(isLost: how == 0, refuses: how == 1) {
            if how == 0 { isPassing = false }
            return
        }
        try pull()
        isPassing = false
        trace.append("the pass pulls and ends")
    }

    private func passWhole() throws {
        if !isPassing { try pass() }
        while isPassing { try pass() }
    }

    private func push(isLost: Bool = false, refuses: Bool = false) throws -> Bool {
        let waiting = try store.sync.uploads()
        if isSlow { tally.late += waiting.isEmpty ? 0 : 1 }
        for blob in isSlow ? [] : waiting {
            try store.storeBlob(blob.sha256)
            hub.blobs.insert(blob.sha256)
        }
        let sent = try store.batch().compactMap { try store.db.outbox(mutationID: $0).map { try jsonValue(Mutation.self, from: $0.body) } }
        var isStopped = false
        for mutation in sent {
            if isStopped {
                if !isLost { try store.sync.onResults([MutationResult(mutationID: mutation.mutationID, result: .notAttempted)]) }
                continue
            }
            var ids: [Int] = [], refuses = refuses
            switch mutation {
            case .saveLayer(let save): ids = names[save.layer.strokesBlob] ?? []
            case .resolveLayer(var resolve):
                resolve.mutationID = ""
                if !chosen.contains(resolve) { wrong.append("a choice the user did not make is sent") }
                refuses = false
            default: refuses = false
            }
            if case .adoptLayer(let adopt) = mutation, let source = hub.layers[adopt.sourceID], hub.layers[adopt.id] == nil {
                noteCopy(of: source, by: adopt)
            }
            let isNew = hub.answers[mutation.mutationID] == nil, layers = hub.layers
            let answer = hub.take(mutation, refuses: refuses)
            if case .resolveLayer(let resolve) = mutation, isNew {
                if hub.layers != layers {
                    tally.effects += 1
                    // the other may have come back since to the strokes the user saw
                    let lost = [LayerKept.sibling: resolve.originalStrokes, .original: resolve.siblingStrokes][resolve.keep].flatMap { names[$0] }
                    for look in looks where look.ids == lost { look.mayBeGone = true }
                } else if !withAnother && !wasRestored && hub.refusals == 0 {
                    wrong.append("what the user chose has no effect")
                }
            }
            if answer.result == .retry {
                tally.asked += 1
                trace.append("the Hub asks for the files of \(ids)\(isLost ? ", and that is lost" : "")")
                if !isLost { try store.sync.onResults([answer]) }
                isStopped = true
                continue
            }
            let isRefused = (answer.original?.result ?? answer.result) == .rejected
            trace.append("the Hub \(isRefused ? "refuses" : "takes") \(Self.what(mutation)) \(ids)\(isLost ? ", and its answer is lost" : "")")
            if isRefused {
                mayPart = true
                mayRepeat = true
                for look in looks where look.ids == ids { giveUp(look, to: &refused) }
            }
            if !isLost { try store.sync.onResults([answer]) }
            if isLost && withAnother { isBehind = true }
        }
        return !sent.isEmpty
    }

    /// README, "Hub를 복원한 뒤": the save that made a sibling went on in the original this time, as the restored Hub has no
    /// other look of it. What was written on in that sibling makes a layer of its own there, and the look before stays.
    private func noteOlderLooks(_ shown: [Shown]) throws {
        let written = try store.files.written.entries().map(\.note)
        for save in try store.db.inkSteps(on: page, device: F.deviceID, written: written).compactMap(\.save) {
            guard let ids = save.baseStrokes.flatMap({ names[$0] }), shown.contains(where: { $0.id == save.layer.id }) else { continue }
            if shown.contains(where: { $0.id != save.layer.id && $0.ids == ids }) { mayShow.insert(ids) }
        }
    }

    /// README, "Hub를 복원한 뒤": the page was opened before the restored Hub told that another was chosen over its layer. Not
    /// told as a conflict until the Hub answers the save.
    private func isSavedInALostLayer() throws -> Bool {
        try wasRestored && store.db.inkRows(in: unsentStates).contains { row in
            row.savedLayer.map { hub.layers[$0.layer.id]?.lostTo != nil } == true
        }
    }

    /// The Hub copies the layer as it is by then, not as the user saw it: the other wrote on, and the feed tells of it.
    private func noteCopy(of source: HubModel.Layer, by adopt: AdoptLayer) {
        guard let seen = adopts[adopt.id], let now = names[source.strokes] else { return }
        let holding = hub.layers.values.filter { $0.isDrawn && !$0.isMine && $0.strokes == source.strokes }.count
        let standing = looks.filter { $0.isTheirs && $0.ids == now && !$0.wentOn }
        for look in standing.dropLast(max(holding - 1, 0)) { look.wentOn = true }
        // the feed does not tell which layer was chosen over a lost one, so not what the copy stands beside either
        if seen != now || source.lostTo != nil { surprises += 1 }
        if seen == now { return }
        copied.append(now)
        mayShow.formUnion([seen, now])
        for look in looks where look.ids == seen { look.mayBeGone = true }
        isBehind = true
    }

    private static func what(_ mutation: Mutation) -> String {
        switch mutation {
        case .adoptLayer: "an adopt"
        case .resolveLayer(let resolve): "the choice of \(resolve.keep)"
        default: "the save of"
        }
    }

    private func pull() throws {
        seq += 1
        let changes = hub.layers.sorted { $0.key < $1.key }.map { id, layer in
            var data: [String: JSONValue] = [
                "id": .string(id), "rev": .integer(1), "target_blob_sha256": .string(page.target), "page_number": .integer(page.number),
                "author_device_id": .string(layer.isMine ? F.deviceID : "the other"), "drawing_blob": .string(layer.drawing), "strokes_blob": .string(layer.strokes),
                "has_ink": .bool(true),
            ]
            if let root = layer.conflictOf { data["conflict_of"] = .string(root) }
            if let copy = layer.adoptedBy { data["adopted_by"] = .string(copy) }
            return Change(entity: .annotationLayer, id: id, rev: 1, deleted: layer.lostTo != nil, data: layer.lostTo == nil ? data : nil)
        } + hub.purged.sorted().map { Change(entity: .annotationLayer, id: $0, rev: 2, deleted: true, data: nil) }
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: seq, changes))
        isBehind = false
        let drawn = Set(hub.layers.values.filter(\.isDrawn).compactMap { names[$0.strokes] })
        // nothing here keeps it for a restored Hub until the user goes on in it
        for ids in copied where drawn.contains(ids) {
            let copy = look(ids, from: nil)
            copy.isTheirs = true
            heard.append(copy)
        }
        copied = []
    }

    /// The pass that learns of a restored Hub sends all that is kept, and reads the feed anew.
    private func restore() throws {
        guard !isPassing, let backup = mode == .late && roll(4) > 0 ? backups.last : backups.randomElement(using: &dice) else { return }
        try store.sync.queueWrittenInk()
        if withAnother {
            mayShow.formUnion(backup.layers.values.compactMap { names[$0.strokes] })
            let kept = Set(backup.layers.values.filter { $0.isDrawn && !$0.isMine }.compactMap { names[$0.strokes] })
            // nobody here keeps what the other wrote for a restored Hub
            for look in looks where look.isTheirs && !kept.contains(look.ids) { look.mayBeGone = true }
            away.formUnion(strokes(of: \.isTheirs).subtracting(kept.joined()).subtracting(strokes(of: { !$0.isTheirs })))
            mayRepeat = true
            isBehind = true
        }
        hub = backup
        wasRestored = true
        epochs += 1
        isPassing = true
        isSlow = mode == .late && roll(3) > 0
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

    private func strokes(of which: (Look) -> Bool) -> Set<Int> { Set(looks.filter(which).flatMap(\.ids)) }

    private func check() throws {
        let shown = try shown()
        let refusals = try ink.refused().compactMap { names[$0.strokes] }
        if mode == .late {
            // a save that waits for its files may hide what the Hub holds of its layer until it goes
            let held = hub.layers.values.filter(\.isDrawn).compactMap { names[$0.strokes] }
            let lost = strokes(of: { !$0.isTheirs }).subtracting(away).subtracting((shown.map(\.ids) + refusals + held).joined())
            if !lost.isEmpty { wrong += ["the strokes \(lost.sorted()) are nowhere", "the page: \(shown)"] }
            return
        }
        let there = Set(shown.map(\.ids)).union(refusals)
        for look in looks where !look.wentOn && !look.mayBeGone && !look.ids.isEmpty && !dropped.contains(look.ids) {
            if !there.contains(look.ids) && !look.isTheirs && !over.contains(look.ids) { wrong.append("\(look.ids) is not there") }
        }
        if wasRestored { try noteOlderLooks(shown) }
        let last = Set(looks.filter { !$0.wentOn }.map(\.ids)).union(mayShow)
        for layer in shown where !last.contains(layer.ids) && !refused.contains(layer.ids) && !dropped.contains(layer.ids) {
            wrong.append("\(layer.ids) was written over and is on the page")
        }
        if !withAnother && !mayPart && shown.filter({ $0.conflictOf == nil }).count > 1 + parted { wrong.append("two layers that nothing ties") }
        if try !mayRepeat && (!withAnother || !isBehind && store.db.inkRows(in: unsentStates).isEmpty) {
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
        let before = try shown(), isBehind = isBehind, refusals = hub.refusals, surprises = surprises
        isPassing = false
        isSlow = false
        try store.sync.queueWrittenInk()
        let isLate = try isSavedInALostLayer()
        while try push() {}
        try pull()
        let after = try shown()
        let held = hub.layers.filter(\.value.isDrawn).map { Shown(ids: names[$0.value.strokes] ?? [], id: $0.key, conflictOf: $0.value.conflictOf) }
        let late = after.filter { layer in !before.contains { $0.description == layer.description } }
        // Whether the Hub took a save whose answer did not come cannot be told. When it did not, one more layer comes with the
        // strokes of one that is on the page. After a refusal it may have fewer, or those the refused one was made from.
        let isTold = !late.allSatisfy { layer in
            before.contains { $0.ids == layer.ids || !refused.isEmpty && Set(layer.ids).isSubset(of: $0.ids) } || refused.contains(layer.ids)
        }
        // What is refused is told of, and on the page no more. A copy is shown as the user saw the layer until the Hub made it.
        let isForeseen = mode != .late && !isBehind && !tookMine && !isLate && refusals == hub.refusals && surprises == self.surprises
        if isForeseen, before.count + (isTold ? 0 : late.count) != after.count || isTold && !late.isEmpty { wrong.append("shown before the Hub answered: \(before)") }
        if mode == .late, case let lost = strokes(of: \.isTheirs).subtracting(away).subtracting(held.flatMap(\.ids)), !lost.isEmpty {
            wrong.append("the strokes \(lost.sorted()) of the other Device's are nowhere: \(held)")
        }
        for look in looks where mode != .late && !look.wentOn && !look.mayBeGone && !look.ids.isEmpty && look.isTheirs {
            if !held.contains(where: { $0.ids == look.ids }) { wrong.append("\(look.ids) of the other Device's is not there") }
        }
        if Set(after) != Set(held) { wrong.append("shown \(after), and the Hub has \(held)") }
        if try !store.db.inkRows(in: unsentStates).isEmpty { wrong.append("not all is sent") }
        try check()
    }

    private static func drawing(_ ids: [Int]) -> String { HandwritingTests.sha("d\(ids)") }

    private static func strokes(_ ids: [Int]) -> Strokes {
        Strokes(pageBox: PageBox(w: 600, h: 800, rotation: 0), strokes: ids.map { n in
            Stroke(ink: .pen, color: "#000000ff", width: 2, points: [StrokePoint(x: Double(n) / 1000, y: 0.1)])
        })
    }

    private static func sha(_ ids: [Int]) -> String {
        HandwritingTests.sha(String(decoding: (try? strokes(ids).written()) ?? Data(), as: UTF8.self))
    }
}
