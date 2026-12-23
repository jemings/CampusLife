import Wire

/// This device's presses on one key of one Item, in their order: what stands there, for the next write to go over (D18),
/// and what "되돌리기" takes back. A write is told from another by its place here, never by its value: another device may
/// write the same one (#176 PR3).
///
/// How each way a write can end answers the three questions asked of it:
///
/// | its end | its value stands | it was an act | "되돌리기" may use it |
/// |---|---|---|---|
/// | waits, or the Hub took it (this key at least) | yes | yes | yes |
/// | not stored, refused, or set aside with no answer | no | no | no |
/// | another device's value kept instead (conflict) | no | yes | no |
///
/// One that goes to the Hub again after an epoch change (D24) waits again.
struct OwnPresses {
    /// A value on the key, and who put it there.
    struct Stood {
        enum Writer {
            /// The press at this index.
            case press(Int)
            /// The Hub, as the read of this number drew it.
            case hub(Int)
        }

        let value: JSONValue
        let by: Writer

        func isPress(_ index: Int) -> Bool {
            if case .press(index) = by { true } else { false }
        }
    }

    /// Why what a press wrote does not stand.
    enum End {
        /// It was not stored or was refused, and is as if it was never made.
        case undone
        /// The Hub kept another device's value instead, so the press was made.
        case conflict
    }

    private struct Press {
        let number: Int
        /// The first read that may show it: its own, or the one that found it waiting or standing again.
        var since: Int
        /// The check a 되돌리기 takes back.
        let undoes: Int?
        /// What it was pressed on, as the screen drew it.
        let on: Stood
        /// What it goes over and what it writes: as expected while it waits, and from its run on as its Mutation says.
        var over: Stood
        var wrote: JSONValue
        var hasRun = false
        /// It ran and has something to write.
        var goesOut = false
        /// Once it is stored; nil for one that changed nothing.
        var mutation: String?
        var isAnswered = false
        var end: End?

        var changes: Bool { over.value != wrote }
        /// Its Mutation has no answer yet.
        var waits: Bool { goesOut && !isAnswered && end == nil }
    }

    private var presses: [Press] = []
    /// Whose value the key showed from the read of that number on: the press at an index, or the Hub's for nil.
    private var drew: [(read: Int, press: Int?)] = []

    /// The Mutations of all these presses: the answer to one may change, as after an epoch change.
    var mutations: [String] { presses.compactMap(\.mutation) }

    var last: Int? { presses.last?.number }

    /// The last act of this device here, by its number, while it can be taken back, and what that puts back.
    var undo: (press: Int, putsBack: JSONValue)? {
        guard let undo = undo(before: presses.count), case .press(let left) = undo.left.by else { return nil }
        // Another device's value came over it. One pressed before that goes out all the same.
        if let drew = drew.last, drew.press == nil, drew.read >= presses[left].since { return nil }
        return (undo.press, undo.putsBack)
    }

    /// What an edit of a screen goes over, where the read drawing drew value.
    func standing(_ value: JSONValue, drawing: Int) -> JSONValue {
        standing(on: drawn(value, drawing), before: presses.count).value
    }

    /// The press number of a control that the read drawing drew at value.
    mutating func press(_ number: Int, to wrote: JSONValue, on value: JSONValue, drawing: Int, undoes: Int?) {
        let on = drawn(value, drawing)
        presses.append(Press(number: number, since: number, undoes: undoes, on: on, over: on, wrote: wrote))
        expect(presses.count - 1)
    }

    /// The press number runs, with shown on the key now: what its Mutation goes over and writes, which may be one value, or
    /// nil for nothing to write.
    mutating func run(_ number: Int, showing shown: JSONValue) -> (from: JSONValue, to: JSONValue)? {
        guard let index = presses.lastIndex(where: { $0.number == number }) else { return nil }
        presses[index].goesOut = presses[index].changes
        // What the user chose is what it goes over already. That is at the Hub, or will be, unless a later write of this
        // device is not gone over, as another device's value came between, or that value is here. Left out the choice would
        // be lost without a word, so it goes out over what the user saw, though that be the same (D39). A 되돌리기 chose
        // nothing.
        if !presses[index].changes, presses[index].undoes == nil {
            let on = presses[index].on, chosen = presses[index].wrote
            let last = lastSent(since: on, before: index)
            let later = last.flatMap { presses[index].over.isPress($0) ? nil : $0 }
            // The value drawn is a choice only once this device wrote since.
            let isChoice = on.value != chosen || last.map { !on.isPress($0) } ?? false
            if let later, presses[later].waits, presses[later].wrote == chosen {
                presses[index].over = wrote(later)
            } else if later != nil || isChoice && shown != chosen {
                presses[index].over = on
                presses[index].goesOut = true
            }
        }
        presses[index].hasRun = true
        expectAll()
        return presses[index].goesOut ? (presses[index].over.value, presses[index].wrote) : nil
    }

    /// The last press before end that went out and was not refused, of the one a screen drew as on and those since.
    private func lastSent(since on: Stood, before end: Int) -> Int? {
        let first = switch on.by {
        case .press(let index): index
        case .hub(let drawing): presses.firstIndex { $0.since > drawing } ?? end
        }
        return presses[..<end].indices.dropFirst(first).last { presses[$0].goesOut && presses[$0].end != .undone }
    }

    /// The press number was stored as mutation, nil when it changed nothing.
    mutating func stored(_ number: Int, as mutation: String?) {
        if let index = presses.lastIndex(where: { $0.number == number }) { presses[index].mutation = mutation }
    }

    /// The press number was not stored.
    mutating func failed(_ number: Int) {
        guard let index = presses.lastIndex(where: { $0.number == number }) else { return }
        presses[index].hasRun = true
        presses[index].end = .undone
        expectAll()
    }

    /// The read of that number takes in the answers to the Mutations of these presses, whose key is key; one with none keeps
    /// the end it has.
    mutating func learn(_ answers: [String: UserData.Answer], at key: String, read: Int) {
        for index in presses.indices {
            guard let answer = presses[index].mutation.flatMap({ answers[$0] }) else { continue }
            let (isAnswered, end): (Bool, End?) = switch answer {
            case .waits: (false, nil)
            case .refused: (true, .undone)
            case .decided(let result): (true, result.result == .conflict && result.appliedFields?.contains(key) != true ? .conflict : nil)
            }
            if presses[index].isAnswered && !isAnswered || presses[index].end != nil && end == nil { presses[index].since = read }
            presses[index].isAnswered = isAnswered
            presses[index].end = end
        }
        expectAll()
    }

    /// The read of that number, in which all presses up to it had ended, showed value.
    mutating func drew(_ value: JSONValue, read: Int) {
        let press = writer(of: value, before: presses.firstIndex { $0.number > read } ?? presses.count)
        if press != drew.last.flatMap(\.press) { drew.append((read, press)) }
    }

    /// Whose write value is, among the presses before end: the last that stands, or nil when that wrote another value, or
    /// one of the Hub showed after it already, as when another device wrote the same later.
    private func writer(of value: JSONValue, before end: Int) -> Int? {
        guard let last = lastStanding(before: end), presses[last].wrote == value else { return nil }
        if let drew = drew.last, drew.press == nil, drew.read >= presses[last].since { return nil }
        return last
    }

    /// The write that shows on this device, as long as no value of another one came over it.
    private func lastStanding(before end: Int) -> Int? {
        presses[..<end].indices.last(where: stands)
    }

    private func stands(_ index: Int) -> Bool { presses[index].changes && presses[index].end == nil }

    private func drawn(_ value: JSONValue, _ drawing: Int) -> Stood {
        let press = drew.last { $0.read <= drawing }.flatMap(\.press)
        return Stood(value: value, by: press.map { .press($0) } ?? .hub(drawing))
    }

    /// stood, or while that is a write which does not stand, what it went over.
    private func root(_ stood: Stood) -> Stood {
        var stood = stood
        while case .press(let index) = stood.by, presses[index].end != nil { stood = presses[index].over }
        return stood
    }

    /// What stands where a screen drew on: that, taken on through the presses before end for as long as each went over the
    /// one before. A value of another device breaks that off, so writing over it unseen is a conflict (D18).
    private func standing(on: Stood, before end: Int) -> Stood {
        var at = root(on)
        let since = switch at.by {
        case .press(let index): index + 1
        case .hub(let drawing): presses.firstIndex { $0.since > drawing } ?? end
        }
        for index in presses[..<end].indices.dropFirst(since) where stands(index) && isSame(root(presses[index].over), at) {
            at = wrote(index)
        }
        return at
    }

    private func wrote(_ index: Int) -> Stood { Stood(value: presses[index].wrote, by: .press(index)) }

    /// Two reads of one value of the Hub are the same: its compare-and-set is by value too.
    private func isSame(_ one: Stood, _ other: Stood) -> Bool {
        switch (one.by, other.by) {
        case (.press(let one), .press(let other)): one == other
        case (.hub, .hub): one.value == other.value
        default: false
        }
    }

    /// The press to take back as those before end stand, what it left there and what to put back: the last act of this
    /// device on the Item alone, in whichever window (decision 3 of 2026-12-23), and only while what it left stands.
    private func undo(before end: Int) -> (press: Int, left: Stood, putsBack: JSONValue)? {
        guard let last = presses[..<end].last(where: { $0.end != .undone }) else { return nil }
        // One that changed nothing says again what the press under it wrote.
        guard let left = lastStanding(before: end), last.changes ? presses[left].number == last.number : last.over.isPress(left) else { return nil }
        let before = root(presses[left].over).value
        return before == presses[left].wrote ? nil : (last.number, wrote(left), before)
    }

    /// Fixes what the press at index, which waits, goes over as things stand, and what it writes if it is a 되돌리기. That goes
    /// over what its check left, whatever the row it was pressed on would lead to now, and writes nothing once the check
    /// takes nothing back.
    private mutating func expect(_ index: Int) {
        if let check = presses[index].undoes, let undo = undo(before: index), undo.press == check {
            presses[index].over = undo.left
            presses[index].wrote = undo.putsBack
            return
        }
        presses[index].over = standing(on: presses[index].on, before: index)
        if presses[index].undoes != nil { presses[index].wrote = presses[index].over.value }
    }

    /// Those that wait go over what stands now.
    private mutating func expectAll() {
        for index in presses.indices where !presses[index].hasRun { expect(index) }
    }
}
