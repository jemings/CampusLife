/// Where a blob_transfer or mutation_outbox row stands; the raw value is its text in the state column. The names are
/// Android's (data/Transfer.kt), so both clients read one table; the events of handwriting are the iPad's alone.
///
/// held is a Mutation that waits for its Blobs or, for handwriting, for the answer to an earlier one of its page. What is
/// behind it goes on.
public enum TransferState: String, Sendable, Hashable, CaseIterable {
    case waiting
    case uploading
    case retryWait = "retry_wait"
    case stored
    case held
    case pending
    case acked
    case pulling
    case settled
    case rejected

    /// A capture.commit the previous Hub answered, kept after the user moved to another Hub as long as its originals
    /// are: it is not sent again.
    case previousHub = "previous_hub"

    public var column: String {
        rawValue
    }

    public static func of(_ column: String) throws -> TransferState {
        guard let state = TransferState(rawValue: column) else {
            throw StoreError.corrupt("no transfer state \(column)")
        }
        return state
    }

    public func after(_ event: TransferEvent) -> TransferState {
        transitions[Move(from: self, event: event)] ?? self
    }

    public func after(_ event: BlobEvent) -> TransferState {
        after(.blob(event))
    }

    public func after(_ event: OutboxEvent) -> TransferState {
        after(.outbox(event))
    }
}

public enum TransferEvent: Sendable, Hashable {
    case blob(BlobEvent)
    case outbox(OutboxEvent)

    public static let allCases: [TransferEvent] =
        BlobEvent.allCases.map(TransferEvent.blob) + OutboxEvent.allCases.map(TransferEvent.outbox)
}

/// What an upload call learned about one Blob.
public enum BlobEvent: Sendable, Hashable, CaseIterable {
    case sessionOpened
    case hubHasBlob
    case sessionLost
    case deferred
    case hubLostBlob

    /// The copy is not there, or the Hub answered hash_mismatch; the store hashes the copy again before it drops
    /// anything. A read that fails and may pass is deferred.
    case copyLost

    /// The Mutation the Hub asked this Blob for goes to it again before a byte does: the user may have purged the PDF
    /// since, and an upload would bring it back (#17). Until the Hub asks again the Blob counts as stored.
    case askedAgain
}

/// What a mutation result or a pull means for one outbox row.
public enum OutboxEvent: Sendable, Hashable, CaseIterable {
    case applied

    /// A conflict in which no key was written.
    case conflicted

    /// A refusal the Hub kept in a ConflictRecord: kept as sent, so a restored Hub gets it again (D24).
    case recorded

    /// A conflict in which the Hub wrote applied_fields.
    case partlyApplied
    case refused
    case blobsMissing
    case blobsGone

    /// Copies a capture.commit names are gone from this device and others are not, and a Hub took it before: a commit
    /// of those left takes its place (#218 decision 7).
    case blobsPartlyGone

    /// A capture.commit got its commitRetries-th retry answer in a row, its Blobs uploaded after each (D24).
    case retriesSpent
    case blobsStored

    /// A Blob of a held capture.commit can no longer be uploaded from this device.
    case blobLost

    /// The Hub refused the whole batch for this Mutation alone (400), so no result will ever come for it.
    case unsendable
    case pullBegun
    case pullDone

    /// The Hub answered 409 epoch_changed: a Mutation kept as sent goes to it again; the rejected stay as they are.
    case epochChanged

    /// The whole feed is read and holds every row that a Mutation refused with link_target_missing names (#253).
    case targetsBack

    /// The Hub may hold another copy than the one the user adopted: the layer.adopt goes to a restored Hub again, or was
    /// refused. Its copy as seen, a layer.save kept beside it, waits for the answer (#17).
    case copyMayDiffer

    /// The Hub remembers the layer.adopt, and a save made from the copy as seen takes its strokes there.
    case copyNeedNotGo

    /// The device paired with another Hub: a Mutation the previous Hub refused goes to the new one.
    case hubChanged
}

private struct Move: Hashable {
    let from: TransferState
    let event: TransferEvent
}

/// The one table every transfer row moves by; a pair it does not list leaves the row where it is.
private let transitions: [Move: TransferState] = {
    var table: [Move: TransferState] = [:]
    func add(_ from: [TransferState], _ event: TransferEvent, _ to: TransferState) {
        for state in from {
            table[Move(from: state, event: event)] = to
        }
    }
    add([.waiting, .retryWait], .blob(.sessionOpened), .uploading)
    add([.waiting, .uploading, .retryWait], .blob(.hubHasBlob), .stored)
    add([.uploading], .blob(.sessionLost), .waiting)
    add([.waiting, .uploading], .blob(.deferred), .retryWait)
    add([.stored], .blob(.hubLostBlob), .waiting)
    add([.waiting, .uploading, .retryWait], .blob(.askedAgain), .stored)

    add([.pending], .outbox(.applied), .acked)
    add([.pending], .outbox(.partlyApplied), .acked)
    add([.pending], .outbox(.conflicted), .settled)
    add([.pending], .outbox(.recorded), .settled)
    for refusal in [OutboxEvent.refused, .blobsGone, .retriesSpent, .unsendable] {
        add([.pending], .outbox(refusal), .rejected)
    }
    add([.pending], .outbox(.blobsMissing), .held)
    add([.pending], .outbox(.blobsPartlyGone), .held)
    add([.held], .outbox(.blobsStored), .pending)
    add([.held], .outbox(.blobLost), .rejected)
    add([.acked], .outbox(.pullBegun), .pulling)
    add([.pulling], .outbox(.pullDone), .settled)
    add([.acked, .pulling, .settled], .outbox(.epochChanged), .pending)
    add([.acked, .pulling, .settled], .outbox(.copyMayDiffer), .held)
    add([.held], .outbox(.copyNeedNotGo), .settled)
    add([.rejected], .outbox(.targetsBack), .pending)
    add([.rejected], .outbox(.hubChanged), .pending)
    add([.acked, .pulling, .settled], .outbox(.hubChanged), .previousHub)
    return table
}()
