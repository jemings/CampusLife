import Testing

@testable import CampusLifeKit

/// The transition table, case for case with Android's TransferTableTest.
struct TransferTableTests {
    let events = TransferEvent.allCases
    let blobStates: [TransferState] = [.waiting, .uploading, .retryWait, .stored]
    let outboxStates: [TransferState] = [.held, .pending, .acked, .pulling, .settled, .rejected, .previousHub]

    /// Android's TRANSITIONS as written in apps/android/app/src/main/kotlin/campuslife/android/data/Transfer.kt:99-127
    /// (main dabe3e0), one entry per line there, and those #218 and #253 added.
    static let android: [(TransferState, TransferEvent, TransferState)] = [
        (.waiting, .blob(.sessionOpened), .uploading),  // Transfer.kt:99
        (.retryWait, .blob(.sessionOpened), .uploading),  // :100
        (.waiting, .blob(.hubHasBlob), .stored),  // :101
        (.uploading, .blob(.hubHasBlob), .stored),  // :102
        (.retryWait, .blob(.hubHasBlob), .stored),  // :103
        (.uploading, .blob(.sessionLost), .waiting),  // :104
        (.waiting, .blob(.deferred), .retryWait),  // :105
        (.uploading, .blob(.deferred), .retryWait),  // :106
        (.stored, .blob(.hubLostBlob), .waiting),  // :107
        (.pending, .outbox(.applied), .acked),  // :108
        (.pending, .outbox(.conflicted), .settled),  // :109
        (.pending, .outbox(.recorded), .settled),  // :110
        (.pending, .outbox(.partlyApplied), .acked),  // :111
        (.pending, .outbox(.refused), .rejected),  // :112
        (.pending, .outbox(.blobsMissing), .held),  // :113
        (.pending, .outbox(.blobsGone), .rejected),  // :114
        (.pending, .outbox(.blobsPartlyGone), .held),  // #218 decision 7
        (.pending, .outbox(.retriesSpent), .rejected),  // :115
        (.held, .outbox(.blobsStored), .pending),  // :116
        (.held, .outbox(.blobLost), .rejected),  // :117
        (.acked, .outbox(.pullBegun), .pulling),  // :118
        (.pulling, .outbox(.pullDone), .settled),  // :119
        (.pending, .outbox(.unsendable), .rejected),  // :120
        (.acked, .outbox(.epochChanged), .pending),  // :121
        (.pulling, .outbox(.epochChanged), .pending),  // :122
        (.settled, .outbox(.epochChanged), .pending),  // :123
        (.rejected, .outbox(.targetsBack), .pending),  // #253
        (.rejected, .outbox(.hubChanged), .pending),  // :124
        (.acked, .outbox(.hubChanged), .previousHub),  // :125
        (.pulling, .outbox(.hubChanged), .previousHub),  // :126
        (.settled, .outbox(.hubChanged), .previousHub),  // :127
    ]

    /// The moves of handwriting (#17), which only the iPad sends.
    static let ink: [(TransferState, TransferEvent, TransferState)] = [
        (.waiting, .blob(.askedAgain), .stored),
        (.uploading, .blob(.askedAgain), .stored),
        (.retryWait, .blob(.askedAgain), .stored),
        (.acked, .outbox(.copyMayDiffer), .held),
        (.pulling, .outbox(.copyMayDiffer), .held),
        (.settled, .outbox(.copyMayDiffer), .held),
        (.held, .outbox(.copyNeedNotGo), .settled),
    ]

    @Test func everyStateAndEventMovesAsAndroidsTableAndThatOfHandwritingSayAndAPairNeitherListsStays() {
        #expect(Self.android.count == 31)
        for state in TransferState.allCases {
            for event in events {
                let listed = (Self.android + Self.ink).first { $0.0 == state && $0.1 == event }?.2
                #expect(state.after(event) == (listed ?? state), "\(state) \(event)")
            }
        }
    }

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

    @Test func onlyAChangedEpochOrHubOrADoubtedCopyTakesARowOutOfSettledAndOnlyTargetsThatAreBackOrAChangedHubOutOfRejected() {
        for event in events where ![.epochChanged, .hubChanged, .copyMayDiffer].map(TransferEvent.outbox).contains(event) {
            #expect(TransferState.settled.after(event) == .settled, "\(event)")
        }
        for event in events where event != .outbox(.targetsBack) && event != .outbox(.hubChanged) {
            #expect(TransferState.rejected.after(event) == .rejected, "\(event)")
        }
    }

    @Test func targetsThatAreBackSendARefusedMutationAgainAndMoveNoOtherRow() {
        for state in blobStates + outboxStates {
            #expect(state.after(.targetsBack) == (state == .rejected ? .pending : state), "\(state)")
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
            .applied, .conflicted, .recorded, .partlyApplied, .refused, .blobsMissing, .blobsGone, .blobsPartlyGone, .retriesSpent,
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
