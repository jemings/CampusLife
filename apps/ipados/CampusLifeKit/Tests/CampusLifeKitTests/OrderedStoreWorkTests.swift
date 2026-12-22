import Foundation
import Testing

@testable import CampusLifeKit

/// Work on the store in the order it was asked for (#176 decision 4).
struct OrderedStoreWorkTests {
    final class Notes: @unchecked Sendable {
        private let lock = NSLock()
        private var lines: [String] = []

        func add(_ line: String) {
            lock.lock()
            lines.append(line)
            lock.unlock()
        }

        var all: [String] {
            lock.lock()
            defer { lock.unlock() }
            return lines
        }
    }

    @Test func eachPieceEndsBeforeTheNextOneBeginsWhateverTheGatesOrder() {
        let gate = AgendaModelTests.HeldGate()
        let work = OrderedStoreWork(gate: gate)
        let notes = Notes()
        gate.hold()
        for piece in 1...4 {
            work.perform({ notes.add("work \(piece)") }, then: { _ in notes.add("done \(piece)") })
        }
        #expect(!gate.waits(for: 2, seconds: 0.3))

        gate.release()
        work.idle()

        #expect(notes.all == (1...4).flatMap { ["work \($0)", "done \($0)"] })
    }

    @Test func aPieceThatThrowsHandsItsErrorOnAndTheNextStillRuns() {
        let work = OrderedStoreWork(gate: Ungated())
        let notes = Notes()

        work.perform({ throw StoreError.refused("no") }, then: { (result: Result<Void, any Error>) in
            if case .failure = result { notes.add("failed") }
        })
        work.perform({ 2 }, then: { result in notes.add("\((try? result.get()) ?? 0)") })
        work.idle()

        #expect(notes.all == ["failed", "2"])
    }
}
