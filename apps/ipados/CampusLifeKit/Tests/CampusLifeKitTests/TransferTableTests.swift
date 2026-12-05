import Testing

@testable import CampusLifeKit

/// The transition table, case for case with Android's TransferTableTest.
struct TransferTableTests {
    let events = TransferEvent.allCases
    let blobStates: [TransferState] = [.waiting, .uploading, .retryWait, .stored]
    let outboxStates: [TransferState] = [.held, .pending, .acked, .pulling, .settled, .rejected, .previousHub]

    @Test func aBlobRowMovesOnlyOnBlobEventsAndAnOutboxRowOnlyOnOutboxEvents() {
        for state in blobStates {
            for event in OutboxEvent.allCases {
                #expect(state.after(event) == state, "\(state) \(event)")
            }
        }
        for state in outboxStates {
            for event in BlobEvent.allCases {
                #expect(state.after(event) == state, "\(state) \(event)")
            }
        }
    }

    @Test func aBlobRowStaysInsideTheBlobStatesAndAnOutboxRowInsideTheOutboxStates() {
        for state in blobStates {
            for event in events {
                #expect(blobStates.contains(state.after(event)), "\(state) \(event)")
            }
        }
        for state in outboxStates {
            for event in events {
                #expect(outboxStates.contains(state.after(event)), "\(state) \(event)")
            }
        }
    }

    @Test func aStoredBlobLeavesStoredOnlyWhenTheHubSaysItLostTheBlob() {
        for event in events {
            #expect(TransferState.stored.after(event) == (event == .blob(.hubLostBlob) ? .waiting : .stored), "\(event)")
        }
    }

    @Test func onlyAChangedEpochOrHubTakesARowOutOfSettledAndOnlyAChangedHubOutOfRejected() {
        for event in events where event != .outbox(.epochChanged) && event != .outbox(.hubChanged) {
            #expect(TransferState.settled.after(event) == .settled, "\(event)")
        }
        for event in events where event != .outbox(.hubChanged) {
            #expect(TransferState.rejected.after(event) == .rejected, "\(event)")
        }
    }

    @Test func aChangedHubSendsTheRejectedToItKeepsWhatThePreviousHubAnsweredApartAndMovesNoOtherRow() {
        #expect(TransferState.rejected.after(.hubChanged) == .pending)
        let answered: [TransferState] = [.acked, .pulling, .settled]
        for state in answered {
            #expect(state.after(.hubChanged) == .previousHub, "\(state)")
        }
        for state in blobStates + outboxStates where state != .rejected && !answered.contains(state) {
            #expect(state.after(.hubChanged) == state, "\(state)")
        }
    }

    @Test func aCommitThePreviousHubAnsweredStaysApartWhateverHappens() {
        for event in events {
            #expect(TransferState.previousHub.after(event) == .previousHub, "\(event)")
        }
    }

    @Test func aChangedEpochSendsEveryMutationKeptAsSentAgainAndLeavesTheUnsentAndTheRejected() {
        for state in [TransferState.acked, .pulling, .settled] {
            #expect(state.after(.epochChanged) == .pending, "\(state)")
        }
        for state in [TransferState.held, .pending, .rejected] {
            #expect(state.after(.epochChanged) == state, "\(state)")
        }
    }

    @Test func aMutationTheHubCannotReadInAnyBatchIsSetAsideWithTheRejected() {
        #expect(TransferState.pending.after(.unsendable) == .rejected)
    }

    @Test func anAnswerToAMutationMovesOnlyAPendingRow() {
        let answers: [OutboxEvent] = [
            .applied, .conflicted, .recorded, .partlyApplied, .refused, .blobsMissing, .blobsGone, .retriesSpent,
            .unsendable,
        ]
        for state in outboxStates where state != .pending {
            for event in answers {
                #expect(state.after(event) == state, "\(state) \(event)")
            }
        }
    }

    @Test func aConflictInWhichTheHubWroteSomeKeysWaitsForAPullAsAnAppliedMutationDoes() {
        #expect(TransferState.pending.after(.partlyApplied) == TransferState.pending.after(.applied))
        #expect(TransferState.pending.after(.conflicted) == .settled)
    }

    @Test func aRefusalKeptInAConflictRecordSettlesAsAConflictThatWroteNothingDoes() {
        #expect(TransferState.pending.after(.recorded) == TransferState.pending.after(.conflicted))
    }

    @Test func aCommitThatSpentItsRetryAnswersNeedsAttention() {
        #expect(TransferState.pending.after(.retriesSpent) == .rejected)
    }

    @Test func aHeldCommitWhoseBlobIsLostNeedsAttention() {
        #expect(TransferState.held.after(.blobLost) == .rejected)
        for state in outboxStates where state != .held {
            #expect(state.after(.blobLost) == state, "\(state)")
        }
    }

    @Test func everyStateIsReachedFromWhereRowsStart() {
        var reached: Set<TransferState> = [.waiting, .held, .pending]
        var frontier = Array(reached)
        while !frontier.isEmpty {
            frontier = frontier.flatMap { state in events.map { state.after($0) } }.filter { reached.insert($0).inserted }
        }
        #expect(reached == Set(TransferState.allCases))
    }

    @Test func eachStateHasItsOwnColumnText() throws {
        for state in TransferState.allCases {
            #expect(try TransferState.of(state.column) == state)
        }
        #expect(throws: StoreError.self) { try TransferState.of("sent") }
    }

    @Test func theColumnTextsAreTheOnesClientSQLLists() {
        #expect(blobStates.map(\.column) == ["waiting", "uploading", "retry_wait", "stored"])
        #expect(
            outboxStates.map(\.column) == ["held", "pending", "acked", "pulling", "settled", "rejected", "previous_hub"]
        )
    }
}
