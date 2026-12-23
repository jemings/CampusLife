import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Random lives of two windows of the Inbox (#239): cards edited, accepted, closed, left and opened again, titles typed and
/// made, while a pass holds the store, the disk is full, the Hub refuses, and other devices sort the same cards and
/// captures. Each text typed is a new one, so where it is can be told: it is open, lost, on its way or sent until its user
/// threw it away, and one thrown away never goes out. A title whose window closed as its Item was being made has no row to
/// go back to: a notice says that nothing was made.
@MainActor
final class InboxLivesTests {
    struct Random {
        var state: UInt64

        mutating func next(_ count: Int) -> Int {
            state ^= state << 13
            state ^= state >> 7
            state ^= state << 17
            return Int((state &* 0x2545_F491_4F6C_DD1D) >> 33) % count
        }
    }

    @Test(arguments: 1...20) func noTextVanishesAndNothingThrownAwayGoesOut(seed: Int) throws {
        let life = try Life(seed: UInt64(seed))
        for _ in 0..<120 {
            try life.act()
            if let broken = try life.broken() {
                Issue.record("\(broken) after \(life.log.joined(separator: ", "))")
                return
            }
        }
    }

    @MainActor final class Life {
        let rig: InboxModelTests
        var random: Random
        var log: [String] = []
        private var windows: [InboxWindow?]
        private var disk = false
        private var texts = 0
        /// Typed, and neither thrown away nor known to have gone out.
        private var typed: Set<String> = []
        private var thrown: Set<String> = []
        /// Asked to be stored since the store was last quiet.
        private var asked: Set<String> = []
        /// Of those, the titles whose window closed.
        private var orphans: Set<String> = []
        /// The editors that opened a lost accept again.
        private var again: Set<String> = []
        private var classified: Set<String> = []

        init(seed: UInt64) throws {
            rig = try InboxModelTests()
            random = Random(state: seed &* 0x9E37_79B9_7F4A_7C15 | 1)
            for _ in 0..<5 { _ = random.next(2) }
            for _ in 0..<3 {
                _ = try rig.suggestion(InboxModelTests.note("메모"))
                _ = try rig.capture()
            }
            rig.model.reload()
            windows = [rig.model.window(), rig.model.window()]
        }

        private var model: InboxModel { rig.model }

        private func text() -> String {
            texts += 1
            return "글 \(texts)"
        }

        private func title(_ editor: AcceptEditor?) -> String? {
            if case .text(let text)? = editor?.changes[.title] { text } else { nil }
        }

        func act() throws {
            let at = random.next(2)
            guard let window = windows[at] else {
                windows[at] = model.window()
                return log.append("w\(at) opened")
            }
            let card = model.state.cards.isEmpty ? nil : model.state.cards[random.next(model.state.cards.count)]
            let capture = model.state.captures.isEmpty ? nil : model.state.captures[random.next(model.state.captures.count)].id
            switch random.next(26) {
            case 0, 1:
                // The sheet covers the list.
                guard window.open == nil, let card, model.state.offersDecisions(card) else { return }
                window.edit(card)
                log.append("w\(at) edits")
            case 2, 3, 4:
                guard let before = window.open?.editor else { return }
                let new = text()
                window.change(.title, .text(new))
                guard title(window.open?.editor) == new else { return log.append("w\(at) is locked") }
                if let old = title(before) { throwAway(old) }
                typed.insert(new)
                log.append("w\(at) types \(new)")
            case 5:
                guard let before = window.open?.editor else { return }
                window.undo(.title)
                if let old = title(before), title(window.open?.editor) == nil { throwAway(old) }
                log.append("w\(at) takes back")
            case 6, 7, 8:
                guard let before = window.open?.editor else { return }
                window.accept()
                if let text = title(before) { asked.insert(text) }
                log.append("w\(at) accepts \(title(before) ?? "as it is")")
            case 9, 10:
                window.requestClose()
                log.append("w\(at) closes")
            case 11:
                guard let before = window.open?.editor, before.asking else { return }
                window.discard()
                if window.open == nil, let old = title(before) { throwAway(old) }
                log.append("w\(at) throws away \(title(before) ?? "")")
            case 12:
                window.leave()
                log.append("w\(at) leaves")
            case 22:
                window.wentBehind()
                log.append("w\(at) goes behind")
            case 23:
                // A swipe ends: one that began while the accept was stored may end after it failed.
                guard let open = window.open?.editor, open.saving != .notYet || !open.isChanged else { return }
                window.close()
                window.dismissed()
                log.append("w\(at) is swiped away")
            case 13:
                // What is typed in a window goes with it, but for what was asked to go out, now or before it was opened again.
                // It went behind before.
                window.wentBehind()
                if let editor = window.open?.editor, !again.contains(editor.id) { forget(title(editor)) }
                for title in Array(typed) where isTitled(title, in: window) {
                    if asked.contains(title) { orphans.insert(title) } else { forget(title) }
                }
                windows[at] = nil
                log.append("w\(at) is closed")
            case 14:
                guard let lost = model.state.lost.randomElement(using: &random) else { return }
                let before = window.open?.editor.id
                window.reopen(lost)
                if let editor = window.open?.editor, editor.id != before { again.insert(editor.id) }
                log.append("w\(at) opens \(lost.changes) again")
            case 15:
                guard random.next(3) == 0, window.open == nil, let lost = model.state.lost.randomElement(using: &random) else { return }
                window.drop(lost)
                if case .text(let text)? = lost.changes[.title] { throwAway(text) }
                log.append("w\(at) drops \(lost.changes)")
            case 16:
                guard let capture else { return }
                let old = window.making(of: capture).title
                let new = text()
                window.type(new, for: capture)
                guard window.making(of: capture).title == new else { return log.append("w\(at) title is locked") }
                if !old.isEmpty { throwAway(old) }
                typed.insert(new)
                log.append("w\(at) titles \(new)")
            case 17:
                guard let capture, !window.making(of: capture).title.isEmpty else { return }
                let title = window.making(of: capture).title
                asked.insert(title)
                window.make(capture)
                log.append("w\(at) makes \(title)")
            case 18:
                guard random.next(3) == 0, let stray = window.strays.first else { return }
                window.dropTitle(of: stray.id)
                throwAway(stray.title)
                log.append("w\(at) drops \(stray.title)")
            case 19:
                rig.work.hold()
                log.append("a pass begins")
            case 20:
                model.noticeSeen()
                rig.work.release()
                log.append("the pass ends")
            case 21:
                if disk { try rig.emptyTheDisk() } else { try rig.fillTheDisk() }
                disk.toggle()
                log.append("disk \(disk ? "full" : "free")")
            case 24:
                try sortElsewhere(card, capture)
            default:
                guard !disk else { return }
                try rig.refuseAll()
                model.reload()
                log.append("the Hub refuses")
            }
            if rig.work.count == 0 { asked = [] }
        }

        /// Another device decides a card, classifies a capture or takes one's class back; new ones come.
        private func sortElsewhere(_ card: Review.Card?, _ capture: String?) throws {
            switch random.next(4) {
            case 0:
                if let card { try rig.pull(Change(entity: .suggestion, id: card.id, rev: rig.rev + 1, deleted: true)) }
                _ = try rig.suggestion(InboxModelTests.note("메모"))
            case 1:
                if let capture {
                    try rig.classify(capture)
                    classified.insert(capture)
                }
                _ = try rig.capture()
            case 2:
                if let back = classified.sorted().first {
                    try rig.classify(back, deleted: true)
                    classified.remove(back)
                }
            default:
                if let card, !disk { _ = try rig.review.dismiss(card.id) }
            }
            model.reload()
            log.append("others sort")
        }

        private func isTitled(_ text: String, in window: InboxWindow) -> Bool {
            window.strays.contains { $0.title == text } || model.state.captures.contains { window.making(of: $0.id).title == text }
        }

        private func throwAway(_ text: String) {
            typed.remove(text)
            thrown.insert(text)
        }

        private func forget(_ text: String?) {
            if let text { typed.remove(text) }
        }

        /// What does not hold now, if anything.
        func broken() throws -> String? {
            let out = try sent()
            if let back = thrown.first(where: out.contains) { return "\(back) was thrown away and went out" }
            typed.subtract(out)
            if rig.work.count == 0 {
                orphans.subtract(out)
                if let orphan = orphans.first, model.state.notice == nil { return "nothing says that \(orphan) was not made" }
                typed.subtract(orphans)
                orphans = []
            }
            for text in typed where !asked.contains(text) {
                let isThere = windows.compactMap { $0 }.contains { title($0.open?.editor) == text || isTitled(text, in: $0) }
                    || model.state.lost.contains { $0.changes[.title] == .text(text) }
                if !isThere { return "\(text) is nowhere" }
            }
            guard rig.work.count == 0 else { return nil }
            if !model.state.pressed.isEmpty { return "a press never ends" }
            if windows.contains(where: { $0?.open?.editor.saving == .storing }) { return "an editor stores for ever" }
            return nil
        }

        /// The titles of all that the Outbox ever took in: it is not pruned here.
        private func sent() throws -> Set<String> {
            var titles: Set<String> = []
            for row in try rig.store.db.outboxRows(in: TransferState.allCases) {
                switch try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) {
                case .acceptSuggestion(let accept):
                    if case .string(let title)? = accept.edits?["title"] { titles.insert(title) }
                case .createItem(let create): titles.insert(create.data.title)
                default: break
                }
            }
            return titles
        }
    }
}

extension InboxLivesTests.Random: RandomNumberGenerator {
    mutating func next() -> UInt64 {
        state ^= state << 13
        state ^= state >> 7
        state ^= state << 17
        return state &* 0x2545_F491_4F6C_DD1D
    }
}
