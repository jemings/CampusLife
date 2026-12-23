import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Which local originals go (D14, #168), by themselves, by the user's "공간 확보" and as no row names them, and which
/// never do; case for case with Android's LocalCleanupTest where it has the case.
final class LocalCleanupTests {
    typealias F = StoreFixture

    static let anotherCapture = "0b0e0c1e-0000-4000-8000-000000000001"
    static let abcd = "abcd"
    static let abcdSHA = "88d4266fd4e6338d13b845fcf289579d209c897823b9217da3e161936f031589"
    static let a = "a"
    static let aSHA = "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb"
    static let b = "b"
    static let bSHA = "3e23e8160039594a33894f6564e1b1348bbd7a0088d42c4acb73eeaed59c009d"
    static let empty = ""
    static let emptySHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    /// The delete of Blob files: it fails for failing, and runs before once as the next file is about to go.
    final class Removal: @unchecked Sendable {
        var failing: Set<String> = []
        var before: (() -> Void)?

        func remove(_ file: URL) throws {
            let before = before
            self.before = nil
            before?()
            if failing.contains(file.lastPathComponent) { throw StoreError.refused("\(file.lastPathComponent) is held") }
            try FileManager.default.removeItem(at: file)
        }
    }

    let store: StoreFixture
    /// When the Hub put the originals in a backup: the clock as the test starts.
    let backup: Instant
    let removal = Removal()
    let files: BlobFiles
    let captures: CaptureOutbox
    var retentionDays = 7

    init() throws {
        let store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        self.store = store
        backup = store.clock.now
        files = Self.files(of: store, removal)
        let clock = store.clock
        captures = CaptureOutbox(db: store.db, files: files, now: { clock.now })
    }

    static func files(of store: StoreFixture, _ removal: Removal) -> BlobFiles {
        BlobFiles(directory: store.files.directory) { try removal.remove($0) }
    }

    func cleanup(gate: any StoreGate = Ungated()) -> LocalCleanup {
        let clock = store.clock
        return LocalCleanup(db: store.db, files: files, gate: gate, now: { clock.now }, retentionDays: { [unowned self] in retentionDays })
    }

    // MARK: by itself

    @Test func anOriginalGoesOnceCommittedInAHubBackupAndKeptTheRetentionDaysAfterThatBackup() throws {
        let id = try committed(F.abc)
        try backedUp(id, backup)

        try store.clock.advance(days: 7, milliseconds: -1)
        #expect(try cleanup().auto().deleted == [])
        #expect(files.has(F.abcSHA))

        try store.clock.advance(milliseconds: 1)
        #expect(try cleanup().auto() == LocalCleanup.Dropped(deleted: [F.abcSHA], left: []))

        #expect(!files.has(F.abcSHA))
        #expect(try store.db.blob(sha256: F.abcSHA) == nil)
        #expect(try captures.recent().isEmpty)
        #expect(try commits(of: id).isEmpty)
        #expect(try cleanup().auto().deleted == [])
    }

    @Test func anOriginalTheHubHasNotAcknowledgedStaysWhateverItsAgeAndBackup() throws {
        let pending = try sealed([F.abc])
        try store.storeBlob(F.abcSHA)
        let held = try sealed([F.nist448])
        let refused = try sealed([Self.a])
        try store.storeBlob(Self.aSHA)
        try store.answer(try store.commitOf(refused), .rejected)
        let open = try captures.open(origin: Origin(type: .camera))
        try add(Self.b, to: open)
        for id in [pending, held, refused, open] {
            try backedUp(id, backup)
        }
        try store.clock.advance(days: 3650)

        #expect(try cleanup().auto().deleted == [])
        let plan = try cleanup().plan()
        #expect(plan == LocalCleanup.Plan(copies: [], bytes: 0, notBackedUp: [], previousHubOnly: []))
        #expect(try cleanup().free(plan).deleted == [])
        #expect(try cleanup().free(Self.everything).deleted == [])

        for sha256 in [F.abcSHA, F.nist448SHA, Self.aSHA, Self.bSHA] {
            #expect(files.has(sha256))
        }
        #expect(try captures.recent().count == 4)
    }

    @Test func anOriginalInNoHubBackupStaysByItselfAsWhenNoBackupEverRan() throws {
        let id = try committed(F.abc)
        try store.clock.advance(days: 3650)
        #expect(try cleanup().auto().deleted == [])

        for row in ["{}", #"{"backed_up_at":null}"#, #"{"backed_up_at":"soon"}"#, #"{"backed_up_at":1}"#, "not JSON"] {
            try feed(id, row)
            #expect(try cleanup().auto().deleted == [], "\(row)")
            #expect(try cleanup().plan().notBackedUp == [F.abcSHA], "\(row)")
        }
        #expect(files.has(F.abcSHA))
        #expect(try captures.recent().map(\.id) == [id])
    }

    @Test func aCopyGoesOnlyOnceEveryAttachmentOfItQualifies() throws {
        let first = try committed(F.abc)
        let second = try committed(F.abc)
        try backedUp(first, backup)
        try store.clock.advance(days: 30)

        #expect(try cleanup().auto().deleted == [])
        #expect(files.has(F.abcSHA))
        #expect(try Set(captures.recent().map(\.id)) == [first, second])

        try backedUp(second, store.clock.now)
        try store.clock.advance(days: 6)
        #expect(try cleanup().auto().deleted == [])

        try store.clock.advance(days: 1)
        #expect(try cleanup().auto().deleted == [F.abcSHA])
        #expect(!files.has(F.abcSHA))
        #expect(try captures.recent().isEmpty)
    }

    @Test func theRetentionIsTheUsersToSet() throws {
        try backedUp(try committed(F.abc), backup)
        retentionDays = 30

        try store.clock.advance(days: 29)
        #expect(try cleanup().auto().deleted == [])
        retentionDays = 29
        #expect(try cleanup().auto().deleted == [F.abcSHA])
    }

    @Test func aCaptureKeepsItsRowsWhileACopyOfItStaysAndGoesWithItsCommitOnceTheLastGoes() throws {
        let both = try sealed([F.abc, F.nist448])
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        try settle(both)
        try backedUp(both, backup)
        let waiting = try sealed([F.nist448])
        try store.clock.advance(days: 7)

        #expect(try cleanup().auto().deleted == [F.abcSHA])

        #expect(try store.db.blob(sha256: F.abcSHA) == nil)
        #expect(files.has(F.nist448SHA))
        #expect(try Set(captures.recent().map(\.id)) == [both, waiting])
        #expect(try commits(of: both).count == 1)

        try settle(waiting)
        try backedUp(waiting, backup)
        #expect(try cleanup().auto().deleted == [F.nist448SHA])
        #expect(try captures.recent().isEmpty)
        #expect(try commits(of: both).isEmpty)
    }

    @Test func aCommitThePreviousHubAnsweredIsNeverDroppedByItselfEvenOnceABackupOfItShowsUpAgain() throws {
        let id = try committed(F.abc)
        try backedUp(id, backup)
        try moveToAnotherHub()
        try store.clock.advance(days: 3650)
        #expect(try cleanup().auto().deleted == [])

        // Paired again with the Hub there was: its feed from since=0 brings the backup back.
        try backedUp(id, backup)
        #expect(try cleanup().auto().deleted == [])
        #expect(files.has(F.abcSHA))
    }

    // MARK: "공간 확보"

    @Test func freeUpSpaceNamesWhatItWouldDropAndItsWarningsThenDropsEveryCommittedCopyAndNothingElse() throws {
        let previous = try committed(F.abc)
        try backedUp(previous, backup)
        try moveToAnotherHub()
        try backedUp(try committed(F.nist448), backup)
        _ = try committed(Self.empty)
        let pending = try sealed([Self.abcd])
        try store.storeBlob(Self.abcdSHA)
        let refused = try sealed([Self.a])
        try store.storeBlob(Self.aSHA)
        try store.answer(try store.commitOf(refused), .rejected)
        let open = try captures.open(origin: Origin(type: .camera))
        try add(Self.b, to: open)

        let plan = try cleanup().plan()
        #expect(plan == LocalCleanup.Plan(copies: [F.abcSHA, F.nist448SHA, Self.emptySHA], bytes: 59, notBackedUp: [Self.emptySHA], previousHubOnly: [F.abcSHA]))
        #expect([F.abcSHA, F.nist448SHA, Self.emptySHA].allSatisfy(files.has), "nothing goes as the user is asked")

        #expect(try cleanup().free(plan) == LocalCleanup.Dropped(deleted: plan.copies, left: []))

        #expect(try left() == [Self.abcdSHA, Self.aSHA, Self.bSHA].sorted())
        #expect(try Set(captures.recent().map(\.id)) == [pending, refused, open])
        #expect(try commits(of: previous).isEmpty)
        #expect(try cleanup().plan().copies.isEmpty)
    }

    @Test func freeUpSpaceDropsOnlyWhatTheUserWasWarnedOf() throws {
        try backedUp(try committed(F.abc), backup)
        let plan = try cleanup().plan()
        // A pass acknowledges another Capture while the question is up: the user was not told of it.
        _ = try committed(F.nist448)

        #expect(try cleanup().free(plan).deleted == [F.abcSHA])

        #expect(files.has(F.nist448SHA))
    }

    @Test func freeUpSpaceKeepsACopyTheUserWasWarnedOfThatNoLongerQualifies() throws {
        _ = try committed(F.abc)
        let plan = try cleanup().plan()
        #expect(plan.copies == [F.abcSHA])
        // Another Capture of the same bytes comes before the user confirms, and the Hub has not acknowledged it.
        _ = try sealed([F.abc])

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
    }

    @Test func aCommittedCaptureOfAURLAloneKeepsItsCommitAsItHoldsNoOriginal() throws {
        let id = try captures.capture(origin: Origin(type: .share), files: [], url: "https://example.invalid/notice")
        try settle(id)
        try store.clock.advance(days: 3650)

        _ = try cleanup().free(try cleanup().plan())
        _ = try cleanup().auto()
        _ = try cleanup().sweepUnnamed()

        #expect(try captures.recent().map(\.id) == [id])
        #expect(try commits(of: id).count == 1)
    }

    // MARK: a question whose answer no longer holds (#218)

    /// What the user was told of a copy no longer holds, so it waits until they are asked again.
    @Test func freeUpSpaceKeepsACopyThatIsOnlyOnThePreviousHubSinceTheUserWasAsked() throws {
        try backedUp(try committed(F.abc), backup)
        let plan = try cleanup().plan()
        #expect(plan.previousHubOnly == [])
        try moveToAnotherHub()

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
        #expect(try cleanup().plan().previousHubOnly == [F.abcSHA])
    }

    /// The Hub was restored while the question was up, and took the Capture again, in no backup of it.
    @Test func freeUpSpaceKeepsACopyThatIsInNoBackupSinceTheUserWasAsked() throws {
        let id = try committed(F.abc)
        try backedUp(id, backup)
        let plan = try cleanup().plan()
        #expect(plan.notBackedUp == [])
        try store.sync.epochChanged(F.epoch2)
        try settle(id)

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA])
    }

    @Test func freeUpSpaceKeepsACopyTheUserWasToldIsOnlyOnTheLaptopThatIsNowOnlyOnThePreviousHub() throws {
        _ = try committed(F.abc)
        let plan = try cleanup().plan()
        #expect(plan.notBackedUp == [F.abcSHA])
        try moveToAnotherHub()

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
        let again = try cleanup().plan()
        #expect(try cleanup().free(again).deleted == [F.abcSHA])
    }

    @Test func freeUpSpaceKeepsACopyTheUserWasToldIsOnlyOnThePreviousHubThatIsNowOnlyOnTheLaptopToo() throws {
        _ = try committed(F.abc)
        try moveToAnotherHub()
        let plan = try cleanup().plan()
        #expect(plan.previousHubOnly == [F.abcSHA])
        #expect(plan.notBackedUp == [])
        // The new Hub takes another Capture of the same bytes, in no backup of it yet.
        _ = try committed(F.abc)

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
        let again = try cleanup().plan()
        #expect(try cleanup().free(again).deleted == [F.abcSHA])
    }

    @Test func freeUpSpaceDropsACopyTheUserWasToldIsOnlyOnTheLaptopThatIsBackedUpSince() throws {
        let id = try committed(F.abc)
        let plan = try cleanup().plan()
        #expect(plan.notBackedUp == [F.abcSHA])
        try backedUp(id, backup)

        #expect(try cleanup().free(plan).deleted == [F.abcSHA])
    }

    @Test func freeUpSpaceTakesNoCopyThatCameToQualifySinceTheUserWasAsked() throws {
        let plan = try cleanup().plan()
        try backedUp(try committed(F.abc), backup)

        #expect(try cleanup().free(plan).deleted == [])

        #expect(files.has(F.abcSHA))
    }

    // MARK: what the Hub purged (#218)

    /// A purge is for a deletion an instructor or a participant asks for, so the originals here follow it.
    @Test func anOriginalTheHubPurgedGoesWithTheNextCleanupWhateverTheRetentionAndItsBackup() throws {
        retentionDays = 365
        let inNoBackup = try committed(F.abc)
        let inABackup = try committed(F.nist448)
        try backedUp(inABackup, backup)
        #expect(try cleanup().auto().deleted == [])
        try purge(inNoBackup, F.abcSHA)
        try purge(inABackup, F.nist448SHA)

        #expect(try cleanup().auto() == LocalCleanup.Dropped(deleted: [F.abcSHA, F.nist448SHA], left: []))

        #expect(try left() == [])
        #expect(try store.db.namedBlobs(waiting: []).isEmpty)
        #expect(try captures.recent().isEmpty)
        #expect(try commits(of: inNoBackup).isEmpty)
        #expect(try commits(of: inABackup).isEmpty)
    }

    @Test func anOriginalTheHubPurgedIsNotCountedAsOnlyOnTheLaptopAndGoesAsTheUserFreesUpSpace() throws {
        let purged = try committed(F.abc)
        _ = try committed(F.nist448)
        try purge(purged, F.abcSHA)

        let plan = try cleanup().plan()
        #expect(plan.copies == [F.abcSHA, F.nist448SHA])
        #expect(plan.notBackedUp == [F.nist448SHA])

        #expect(try cleanup().free(plan).deleted == [F.abcSHA, F.nist448SHA])
    }

    @Test func freeUpSpaceDropsACopyTheHubPurgedSinceTheUserWasAsked() throws {
        let id = try committed(F.abc)
        try backedUp(id, backup)
        let plan = try cleanup().plan()
        try purge(id, F.abcSHA)

        #expect(try cleanup().free(plan).deleted == [F.abcSHA])
    }

    @Test func purgingOneFileOfACaptureLeavesItsOtherFileAndItsCommit() throws {
        let both = try sealed([F.abc, F.nist448])
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        try settle(both)
        try purge(both, F.abcSHA)

        #expect(try cleanup().auto().deleted == [F.abcSHA])

        #expect(try left() == [F.nist448SHA])
        #expect(try captures.recent().map(\.id) == [both])
        #expect(try commits(of: both).count == 1)
    }

    @Test func aCopyWithAPurgedAttachmentFollowsTheBackupAndTheRetentionOfItsLiveOne() throws {
        let purged = try committed(F.abc)
        let live = try committed(F.abc)
        try purge(purged, F.abcSHA)

        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA])

        try backedUp(live, backup)
        #expect(try cleanup().plan().notBackedUp == [])
        try store.clock.advance(days: 7, milliseconds: -1)
        #expect(try cleanup().auto().deleted == [])
        #expect(files.has(F.abcSHA))

        try store.clock.advance(milliseconds: 1)
        #expect(try cleanup().auto().deleted == [F.abcSHA])
        #expect(try captures.recent().isEmpty)
    }

    @Test func aPurgedOriginalStaysWhileTheHubHasNotAcknowledgedAnotherCaptureOfTheSameBytes() throws {
        let purged = try committed(F.abc)
        let waiting = try sealed([F.abc])
        try purge(purged, F.abcSHA)

        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().free(Self.everything).deleted == [])
        try store.answer(try store.commitOf(waiting), .rejected)
        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().free(Self.everything).deleted == [])

        #expect(try cleanup().plan().copies == [])
        #expect(files.has(F.abcSHA))
        #expect(try captures.recent().count == 2)
    }

    /// The feed's rows of a Capture may come over two pages, so only a pull that ended tells what the Hub does not have.
    @Test func anOriginalWhoseAttachmentRowIsNotHereIsNotTakenForPurgedBeforeThePullAfterItsCommitEnds() throws {
        let id = try sealed([F.abc])
        try store.storeBlob(F.abcSHA)
        try store.db.putCached(CachedRow(entity: "capture", id: id, rev: 1, data: "{}"))

        try store.answer(try store.commitOf(id), .applied)
        #expect(try cleanup().auto().deleted == [], "acked")
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA], "acked")

        try store.sync.beginPull()
        try store.sync.applyPage(
            ChangesPage(hubID: F.hubID, epoch: F.epoch, changes: [row(.capture, id)], nextSince: 1, hasMore: true)
        )
        #expect(try cleanup().auto().deleted == [], "pulling")
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA], "pulling")
        #expect(files.has(F.abcSHA))
    }

    @Test func anOriginalWhoseCapturesRowIsNotHereEitherIsNotTakenForPurged() throws {
        let id = try sealed([F.abc])
        try store.storeBlob(F.abcSHA)
        try store.answer(try store.commitOf(id), .applied)
        try pull([])

        #expect(try cleanup().auto().deleted == [])

        #expect(files.has(F.abcSHA))
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA])
    }

    @Test func anOriginalIsNotTakenForPurgedAfterAnEpochChangeUntilTheFeedIsReadAgain() throws {
        let id = try committed(F.abc)
        try backedUp(id, backup)
        try store.sync.epochChanged(F.epoch2)
        #expect(try cleanup().auto().deleted == [], "pending")
        #expect(try cleanup().plan().copies == [], "pending")

        try store.answer(try store.commitOf(id), .applied)
        #expect(try cleanup().auto().deleted == [], "acked")
        try store.sync.beginPull()
        #expect(try cleanup().auto().deleted == [], "pulling")

        #expect(files.has(F.abcSHA))
    }

    /// The Hub was restored to before the purge, before a cleanup ran here: what it holds again is kept as any other.
    @Test func aRestoreThatUndoesThePurgeHasTheOriginalKeptUntilItsBackupIsOldEnough() throws {
        let id = try committed(F.abc)
        try purge(id, F.abcSHA)
        try store.sync.epochChanged(F.epoch2)
        try settle(id)

        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA])

        try backedUp(id, backup)
        try store.clock.advance(days: 7)
        #expect(try cleanup().auto().deleted == [F.abcSHA])
    }

    @Test func anOriginalOnlyThePreviousHubAcknowledgedIsNotTakenForPurged() throws {
        let id = try committed(F.abc)
        try moveToAnotherHub()
        #expect(try cleanup().auto().deleted == [])
        // Paired again with the Hub there was, which purged the file meanwhile.
        try store.db.putCached(CachedRow(entity: "capture", id: id, rev: 1, data: "{}"))

        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().plan().previousHubOnly == [F.abcSHA])
        #expect(files.has(F.abcSHA))
    }

    @Test func aPurgedOriginalStaysWhileThePreviousHubAcknowledgedAnotherCaptureOfTheSameBytes() throws {
        _ = try committed(F.abc)
        try moveToAnotherHub()
        try purge(try committed(F.abc), F.abcSHA)

        #expect(try cleanup().auto().deleted == [])

        let plan = try cleanup().plan()
        #expect(plan.previousHubOnly == [F.abcSHA])
        #expect(plan.notBackedUp == [])
        #expect(files.has(F.abcSHA))
    }

    @Test func theRowOfAnotherCaptureIsNoEvidenceThatTheHubPurgedAFileOfThisOne() throws {
        let id = try sealed([F.abc])
        try store.storeBlob(F.abcSHA)
        try store.answer(try store.commitOf(id), .applied)
        try pull([row(.capture, Self.anotherCapture)])

        #expect(try cleanup().auto().deleted == [])

        #expect(files.has(F.abcSHA))
        #expect(try cleanup().plan().notBackedUp == [F.abcSHA])
    }

    // MARK: a Capture some of whose copies are gone, sent to a restored Hub (#218 decision 7)

    @Test func aCaptureTheHubPurgedAFileOfComesBackToARestoredHubWithoutIt() throws {
        let id = try recording()
        let sent = try commit(id)
        try purge(id, F.abcSHA)
        #expect(try cleanup().auto().deleted == [F.abcSHA])
        try store.sync.epochChanged(F.epoch2)

        try lacks(id, [F.abcSHA, F.nist448SHA])

        try expectOnlyTheRestIsCommitted(sent, id)
    }

    @Test func aCaptureTheUserFreedAFileOfComesBackToARestoredHubWithoutIt() throws {
        let id = try recording()
        let sent = try commit(id)
        try add(F.nist448, to: try captures.open(origin: Origin(type: .camera)))
        let plan = try cleanup().plan()
        #expect(plan.copies == [F.abcSHA])
        #expect(try cleanup().free(plan).deleted == [F.abcSHA])
        try store.sync.epochChanged(F.epoch2)

        try lacks(id, [F.abcSHA, F.nist448SHA])

        try expectOnlyTheRestIsCommitted(sent, id)
    }

    /// The Capture id, whose commit was sent, waits for the one file it has left under a new commit, which the Hub then
    /// takes.
    private func expectOnlyTheRestIsCommitted(_ sent: CommitCapture, _ id: String) throws {
        let rest = try commit(id)
        #expect(rest.mutationID != sent.mutationID)
        var left = sent.capture
        left.attachments.removeFirst()
        #expect(rest.capture == left)
        #expect(try store.db.outbox(mutationID: sent.mutationID) == nil)
        #expect(try store.state(of: rest.mutationID) == .held)
        #expect(try store.sync.uploads().map(\.sha256) == [F.nist448SHA], "only the file left is asked for")
        #expect(try captures.recent().first { $0.id == id }?.files == 1)

        try store.storeBlob(F.nist448SHA)
        #expect(try store.batch() == [rest.mutationID])
        try settle(id)

        #expect(try store.state(of: rest.mutationID) == .settled)
        #expect(try store.sync.backlog().rejectedMutations == 0)
        #expect(try self.left() == [F.nist448SHA])
    }

    @Test func theNewCommitGoesAtOnceWhenTheRestoredHubLacksOnlyTheFileThatIsGoneHere() throws {
        let sent = try partlyPurged()

        try lacks(sent.capture.id, [F.abcSHA])

        let rest = try commit(sent.capture.id)
        #expect(try store.batch() == [rest.mutationID])
        #expect(rest.capture.attachments == Array(sent.capture.attachments.dropFirst()))
        #expect(try store.sync.uploads().isEmpty)
    }

    @Test func aFileThatIsGoneHereIsLeftOutThoughTheRestoredHubLacksOnlyAnother() throws {
        let sent = try partlyPurged()

        try lacks(sent.capture.id, [F.nist448SHA])
        try store.storeBlob(F.nist448SHA)

        let rest = try commit(sent.capture.id)
        #expect(try store.batch() == [rest.mutationID])
        #expect(rest.capture.attachments == Array(sent.capture.attachments.dropFirst()))
    }

    /// One transaction (decision 7): a process that dies in it has the old commit, whole, and is answered the same again.
    @Test func aNewCommitThatIsCutAsItTakesThePlaceOfTheOldOneLeavesTheOldOne() throws {
        let sent = try partlyPurged()
        let id = sent.capture.id
        try store.db.connection.execute(
            script: "CREATE TRIGGER cut BEFORE DELETE ON local_attachment BEGIN SELECT RAISE(ABORT, 'cut'); END"
        )

        #expect(throws: (any Error).self) { try lacks(id, [F.abcSHA, F.nist448SHA]) }

        #expect(try commit(id) == sent)
        #expect(try store.state(of: sent.mutationID) == .pending)
        #expect(try store.db.attachments(captureID: id).count == 2)
        #expect(try store.sync.uploads().isEmpty)

        try store.db.connection.execute(script: "DROP TRIGGER cut")
        try lacks(id, [F.abcSHA, F.nist448SHA])
        #expect(try commit(id).capture.attachments.count == 1)
        #expect(try store.db.attachments(captureID: id).count == 1)
    }

    @Test func oneCommitIsLeftWhenTheAnswerToItIsLostOrOneToTheOldCommitComesLate() throws {
        let sent = try partlyPurged()
        try lacks(sent.capture.id, [F.abcSHA])
        let rest = try commit(sent.capture.id)

        try store.sync.onResults([MutationResult(mutationID: sent.mutationID, result: .applied)])
        #expect(try store.state(of: rest.mutationID) == .pending)
        let first = FirstResult(mutationID: rest.mutationID, result: .applied)
        try store.sync.onResults([MutationResult(mutationID: rest.mutationID, result: .duplicate, original: first)])

        #expect(try commit(sent.capture.id) == rest)
        #expect(try store.state(of: rest.mutationID) == .acked)
        #expect(try store.batch() == [])
    }

    /// A Hub restored after that from a backup of the whole Capture holds other content under its id: the Capture, with at
    /// least the files the new commit names. So it took it, but which copies may go is for the rows it sends to say.
    @Test func aHubThatHasTheWholeCaptureTookTheRestOfItAndNoCopyGoesByThat() throws {
        let sent = try partlyPurged()
        let id = sent.capture.id
        try lacks(id, [F.abcSHA])
        let rest = try commit(id)

        try refuse(rest, .idReuse)

        #expect(try store.state(of: rest.mutationID) == .acked)
        #expect(try store.sync.backlog().rejectedMutations == 0)
        try store.clock.advance(days: 400)
        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().plan().notBackedUp == [F.nist448SHA])

        try pull(whole(sent))

        #expect(try store.state(of: rest.mutationID) == .settled)
        #expect(try cleanup().auto().deleted == [])
        #expect(try cleanup().plan().notBackedUp == [F.nist448SHA])
        #expect(try captures.recent().map(\.transfer) == [.committed])
        #expect(files.has(F.nist448SHA))
    }

    /// The dialog was open since before the restore, when the copy left was in a backup: it said nothing of "노트북에만 있음".
    @Test func aPlanMadeBeforeTheRestoreTakesNoCopyItDidNotWarnOf() throws {
        let id = try partlyPurged().capture.id
        try lacks(id, [F.abcSHA, F.nist448SHA])
        try store.storeBlob(F.nist448SHA)
        try settle(id)
        let rest = try commit(id)
        try backedUp(id, backup)
        let asked = try cleanup().plan()
        #expect(asked.copies == [F.nist448SHA] && asked.notBackedUp.isEmpty)

        try store.sync.epochChanged(F.epoch)
        try refuse(rest, .idReuse)

        #expect(try cleanup().free(asked).deleted == [])
    }

    @Test func anIDReuseOfAnyOtherMutationAHubTookIsRefusedAsBefore() throws {
        let item = try store.create("자료구조")
        try store.answer(item, .applied)
        try pull([])
        try store.sync.epochChanged(F.epoch2)

        try store.sync.onResults([MutationResult(mutationID: item, result: .rejected, reason: .idReuse)])

        #expect(try store.state(of: item) == .rejected)
    }

    @Test func theAnswerOfAHubThatHasTheWholeCaptureCountsWhenItComesAsADuplicate() throws {
        let sent = try partlyPurged()
        try lacks(sent.capture.id, [F.abcSHA])
        let rest = try commit(sent.capture.id)

        let first = FirstResult(mutationID: rest.mutationID, result: .rejected, reason: .idReuse)
        try store.sync.onResults([MutationResult(mutationID: rest.mutationID, result: .duplicate, original: first)])

        #expect(try store.state(of: rest.mutationID) == .acked)
    }

    @Test func aCaptureComesBackEachTimeThoughAHubThatHasAllOfItAnsweredBetweenAndAPurgeThereIsFollowed() throws {
        let sent = try partlyPurged()
        let id = sent.capture.id
        try lacks(id, [F.abcSHA, F.nist448SHA])
        try store.storeBlob(F.nist448SHA)
        try settle(id)
        let rest = try commit(id)

        for _ in 0..<2 {
            try store.sync.epochChanged(F.epoch)
            #expect(try store.batch() == [rest.mutationID])
            try refuse(rest, .idReuse)
            try pull(whole(sent))
            #expect(try cleanup().auto().deleted == [])

            try store.sync.epochChanged(F.epoch2)
            try lacks(id, [F.nist448SHA])
            #expect(try store.sync.uploads().map(\.sha256) == [F.nist448SHA])
            try store.storeBlob(F.nist448SHA)
            try settle(id)
            #expect(try commit(id) == rest)
        }
        try store.sync.epochChanged(F.epoch)
        try refuse(rest, .idReuse)
        try pull(whole(sent))
        try purge(id, F.nist448SHA)

        #expect(try cleanup().auto().deleted == [F.nist448SHA])
        #expect(try captures.recent().isEmpty)
    }

    @Test func theMaterialOfAHubThatHasTheWholeCaptureListsTheFileThatIsGoneHere() throws {
        let sent = try partlyPurged([F.abc, F.nist448], role: .file)
        let id = sent.capture.id
        try lacks(id, [F.abcSHA])
        try refuse(try commit(id), .idReuse)

        try pull(whole(sent))

        let listed = MaterialShelf.of(try store.db.cachedRows(entity: "attachment")).unfiled.map(\.attachment.blobSHA256)
        #expect(Set(listed) == [F.abcSHA, F.nist448SHA])
        #expect(listed.filter(files.has) == [F.nist448SHA])
    }

    @Test func aCommitNoHubTookIsRefusedByAHubThatHasOtherContentUnderItsId() throws {
        let id = try recording(taken: false)

        try refuse(try commit(id), .idReuse)

        #expect(try captures.recent().map(\.transfer) == [.needsAttention])
        #expect(try cleanup().free(Self.everything).deleted == [])
    }

    @Test func aCommitAHubTookIsRefusedForAnyOtherReasonAsBefore() throws {
        let sent = try partlyPurged()
        try lacks(sent.capture.id, [F.abcSHA])

        try refuse(try commit(sent.capture.id), .linkTargetMissing)

        #expect(try captures.recent().map(\.transfer) == [.needsAttention])
        #expect(try cleanup().free(Self.everything).deleted == [])
    }

    @Test func eachFileThatIsGoneIsLeftOutWhenMoreThanOneIs() throws {
        let sent = try partlyPurged([F.abc, Self.abcd, F.nist448])

        try lacks(sent.capture.id, [F.abcSHA, Self.abcdSHA, F.nist448SHA])

        #expect(try commit(sent.capture.id).capture.attachments == Array(sent.capture.attachments.suffix(1)))
        #expect(try store.db.attachments(captureID: sent.capture.id).map(\.sha256) == [F.nist448SHA])
    }

    @Test func twoCapturesOfOneFileThatIsGoneEachComeBackWithTheirOwnRest() throws {
        let one = try taken([F.abc, F.nist448])
        let other = try taken([F.abc, Self.abcd])
        try purge(one, F.abcSHA)
        try purge(other, F.abcSHA)
        #expect(try cleanup().auto().deleted == [F.abcSHA])
        try store.sync.epochChanged(F.epoch2)

        try lacks(one, [F.abcSHA, F.nist448SHA])
        #expect(try store.db.attachments(captureID: other).map(\.sha256) == [F.abcSHA, Self.abcdSHA])
        try lacks(other, [F.abcSHA, Self.abcdSHA])

        #expect(try commit(one).capture.attachments.map(\.blobSHA256) == [F.nist448SHA])
        #expect(try commit(other).capture.attachments.map(\.blobSHA256) == [Self.abcdSHA])
        #expect(try store.sync.uploads().map(\.sha256).sorted() == [F.nist448SHA, Self.abcdSHA].sorted())
    }

    /// A process that died as it cleaned up left the copy without its row.
    @Test func aCopyThatIsLeftGoesUpThoughItsRowWent() throws {
        let sent = try partlyPurged()
        try store.db.removeBlob(sha256: F.nist448SHA)

        try lacks(sent.capture.id, [F.abcSHA, F.nist448SHA])

        #expect(try store.sync.uploads().map(\.sha256) == [F.nist448SHA])
        #expect(try store.state(of: try store.commitOf(sent.capture.id)) == .held)
    }

    @Test func theRetryAnswersInARowOfTheOldCommitDoNotCountForTheNewOne() throws {
        let id = try recording()
        try store.sync.epochChanged(F.epoch2)
        for _ in 0..<2 {
            try lacks(id, [F.abcSHA, F.nist448SHA])
            try store.storeBlob(F.abcSHA)
            try store.storeBlob(F.nist448SHA)
        }
        try store.deleteBlobFile(F.abcSHA)
        try lacks(id, [F.abcSHA])

        try lacks(id, [F.nist448SHA])

        #expect(try store.state(of: try store.commitOf(id)) == .held)
    }

    /// Decision 7: only what a Hub took before is sent without a file, since one lost before that is an accident.
    @Test func aCommitNoHubTookGoesToNeedsAttentionWholeWhenACopyOfItIsGone() throws {
        let id = try recording(taken: false)
        let sent = try commit(id)
        try store.deleteBlobFile(F.abcSHA)

        try lacks(id, [F.abcSHA, F.nist448SHA])

        #expect(try commit(id) == sent)
        #expect(try store.state(of: sent.mutationID) == .rejected)
        #expect(try store.db.attachments(captureID: id).count == 2)
        #expect(files.has(F.nist448SHA))
    }

    @Test func aCommitAHubRefusedCountsAsOneNoHubTookAfterTheUserMovedToAnother() throws {
        let id = try recording(taken: false)
        let sent = try commit(id)
        try store.answer(sent.mutationID, .rejected)
        try moveToAnotherHub()
        try store.deleteBlobFile(F.abcSHA)

        try lacks(id, [F.abcSHA, F.nist448SHA])

        #expect(try commit(id) == sent)
        #expect(try store.state(of: sent.mutationID) == .rejected)
    }

    /// The user moved to another Hub before the restored one answered: the commit goes to the new one.
    @Test func aCommitAHubTookBeforeTheUserMovedToAnotherGoesToThatOneWithoutTheFileThatIsGone() throws {
        let sent = try partlyPurged()
        let id = sent.capture.id
        try moveToAnotherHub()

        try lacks(id, [F.abcSHA, F.nist448SHA])

        let rest = try commit(id)
        #expect(rest.capture.attachments == Array(sent.capture.attachments.dropFirst()))
        #expect(try store.state(of: rest.mutationID) == .held)
    }

    @Test func aChangeOfHubKeepsWhoTookACommitStillToSendAndForgetsTheOtherAnswers() throws {
        let held = try partlyPurged().capture.id
        let pending = try taken([Self.abcd])
        let item = try store.create("자료구조")
        try store.answer(item, .applied)
        try pull([])
        try store.sync.epochChanged(F.epoch)
        try store.retry(try store.commitOf(held), missing: [F.abcSHA, F.nist448SHA])

        try moveToAnotherHub()

        let rows = try [store.commitOf(held), store.commitOf(pending), item].map { try #require(try store.db.outbox(mutationID: $0)) }
        #expect(rows.map(\.state) == ["held", "pending", "pending"])
        #expect(rows.map { $0.answeredAtMs != nil } == [true, true, false])
    }

    @Test func aCommitAHubTookGoesToNeedsAttentionWhenNoCopyOfItIsLeft() throws {
        let sent = try partlyPurged()
        try store.deleteBlobFile(F.nist448SHA)

        try lacks(sent.capture.id, [F.abcSHA, F.nist448SHA])

        #expect(try commit(sent.capture.id) == sent)
        #expect(try store.state(of: sent.mutationID) == .rejected)
    }

    // MARK: copies no row names

    @Test func onlyTheCopiesNoRowNamesAreSweptAndAHalfWayCopyStays() throws {
        _ = try sealed([F.abc])
        try backedUp(try committed(F.nist448), backup)
        // A row of either table alone names its file: an Attachment whose Blob row went, a Blob row with no Attachment.
        _ = try sealed([Self.a])
        try store.db.removeBlob(sha256: Self.aSHA)
        try put(Self.b)
        try store.db.addBlobIfAbsent(sha256: Self.bSHA, size: 1, state: .waiting)
        try put(Self.abcd)
        let part = "incoming-\(UUID().uuidString).part"
        for name in [part, "notes.txt"] {
            try Data("half".utf8).write(to: files.directory.appending(path: name))
        }

        #expect(try cleanup().sweepUnnamed() == LocalCleanup.Dropped(deleted: [Self.abcdSHA], left: []))

        #expect(try left() == [F.abcSHA, F.nist448SHA, Self.aSHA, Self.bSHA, part, "notes.txt"].sorted())
        #expect(try cleanup().sweepUnnamed().deleted == [])
    }

    @Test func aStoreThatNeverHeldAFileIsSweptWithoutAnError() throws {
        #expect(!FileManager.default.fileExists(atPath: files.directory.path))
        #expect(try cleanup().sweepUnnamed() == LocalCleanup.Dropped(deleted: [], left: []))
    }

    /// A delete that fails is as a process that died after the rows went: the file is named by nothing, and a sweep of
    /// the next process finishes it.
    @Test func aCopyWhoseDeleteFailsIsLeftTheOthersStillGoAndALaterSweepDeletesIt() throws {
        for content in [F.abc, F.nist448] {
            try backedUp(try committed(content), backup)
        }
        try store.clock.advance(days: 7)
        removal.failing = [F.abcSHA]

        let dropped = try cleanup().auto()

        #expect(dropped.deleted == [F.nist448SHA])
        #expect(dropped.left.map(\.sha256) == [F.abcSHA])
        #expect(files.has(F.abcSHA))
        #expect(try store.db.keptAttachments().isEmpty)
        #expect(try store.db.namedBlobs(waiting: []).isEmpty)
        #expect(try cleanup().sweepUnnamed().left.map(\.sha256) == [F.abcSHA])

        removal.failing = []
        try store.reopen()
        #expect(try cleanup().sweepUnnamed().deleted == [F.abcSHA])
        #expect(try left() == [])
    }

    /// A Capture another copy keeps still names the file whose delete failed, so the next auto takes it, not the sweep.
    @Test func aCopyWhoseDeleteFailsWhileItsCaptureStaysGoesAtTheNextCleanup() throws {
        let both = try sealed([F.abc, F.nist448])
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        try settle(both)
        try backedUp(both, backup)
        _ = try sealed([F.nist448])
        try store.clock.advance(days: 7)
        removal.failing = [F.abcSHA]
        #expect(try cleanup().auto().left.map(\.sha256) == [F.abcSHA])
        #expect(try cleanup().sweepUnnamed().deleted == [])

        removal.failing = []
        #expect(try cleanup().auto().deleted == [F.abcSHA])
        #expect(try left() == [F.nist448SHA])
    }

    // MARK: a store made anew

    /// The database lost and made anew names nothing, and what it named may be on no Hub: those files are never swept.
    @Test func theOriginalsOfADatabaseThatWasLostAreNeverSwept() throws {
        _ = try sealed([F.abc])
        try put(Self.abcd)
        try store.loseDatabase()
        try store.reopen()

        #expect(try store.db.namedBlobs(waiting: []).isEmpty)
        #expect(try cleanup().sweepUnnamed().deleted == [])
        try store.reopen()
        #expect(try cleanup().sweepUnnamed().deleted == [])
        #expect(files.has(F.abcSHA))
        #expect(files.has(Self.abcdSHA))

        try put(Self.b)
        #expect(try cleanup().sweepUnnamed().deleted == [Self.bSHA])

        // Lost once more: what was kept the first time is still kept.
        try put(Self.a)
        try store.loseDatabase()
        try store.reopen()
        #expect(try cleanup().sweepUnnamed().deleted == [])
        #expect([F.abcSHA, Self.abcdSHA, Self.aSHA].allSatisfy(files.has))
    }

    /// The same bytes captured again after the database was lost, by a Capture that is not recorded.
    @Test func aCaptureThatFailsLeavesTheOriginalOfALostDatabase() throws {
        _ = try sealed([F.abc])
        try store.loseDatabase()
        try store.reopen()
        let clock = store.clock
        let captures = CaptureOutbox(db: store.db, files: files, now: { clock.now })

        #expect(throws: StoreError.self) {
            _ = try captures.capture(
                origin: Origin(type: .share), files: [CaptureImportTests.file(F.abc), CaptureImportTests.file(F.nist448)]
            ) {
                throw StoreError.refused("no such course")
            }
        }

        #expect(files.has(F.abcSHA))
        #expect(!files.has(F.nist448SHA))
    }

    @Test func aDatabaseIsNotMadeAnewWhileTheOriginalsItLostCannotBeNoted() throws {
        _ = try sealed([F.abc])
        try store.loseDatabase()
        let note = files.directory.appending(path: "kept-unnamed", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: note, withIntermediateDirectories: true)

        #expect(throws: StoreError.self) { try self.store.reopen() }

        try FileManager.default.removeItem(at: note)
        try store.reopen()
        #expect(try cleanup().sweepUnnamed().deleted == [])
        #expect(files.has(F.abcSHA))
    }

    @Test func nothingIsSweptWhileTheNoteOfTheOriginalsKeptDoesNotRead() throws {
        try put(Self.abcd)
        let note = files.directory.appending(path: "kept-unnamed", directoryHint: .notDirectory)
        for bad in ["not a sha256\n", String(F.abcSHA.dropLast()) + "\n"] {
            try Data(bad.utf8).write(to: note)
            #expect(throws: StoreError.self) { try self.cleanup().sweepUnnamed() }
        }
        try FileManager.default.removeItem(at: note)
        try FileManager.default.createDirectory(at: note, withIntermediateDirectories: true)
        #expect(throws: (any Error).self) { try self.cleanup().sweepUnnamed() }

        #expect(files.has(Self.abcdSHA))
    }

    /// A database whose tables do not read any more: the cleanup fails and deletes nothing.
    @Test func nothingGoesWhileTheRowsDoNotRead() throws {
        try backedUp(try committed(F.abc), backup)
        try store.clock.advance(days: 7)
        let plan = LocalCleanup.Plan(copies: [F.abcSHA], bytes: 3, notBackedUp: [], previousHubOnly: [])
        for table in ["local_attachment", "blob_transfer"] {
            try store.db.connection.execute(script: "PRAGMA foreign_keys = OFF; ALTER TABLE \(table) RENAME TO lost_\(table)")
        }

        #expect(throws: SQLiteError.self) { try self.cleanup().auto() }
        #expect(throws: SQLiteError.self) { try self.cleanup().free(plan) }
        #expect(throws: SQLiteError.self) { try self.cleanup().sweepUnnamed() }

        #expect(files.has(F.abcSHA))
    }

    // MARK: the gate (#136)

    /// The rows are gone, and committed, before the first file is, and one hold of the gate covers both.
    @Test func theFilesGoAfterTheirRowsInOneHoldOfTheGate() throws {
        try backedUp(try committed(F.abc), backup)
        try store.clock.advance(days: 7)
        let gate = CaptureImportTests.Gate()
        let reader = Box(try StoreDatabase(path: store.root.appending(path: "store.db").path))
        let seen = Box<[String]>([])
        removal.before = {
            let named = (try? reader.value.namedBlobs(waiting: []))?.count ?? -1
            seen.value.append("held \(gate.holding), rows \(named)")
        }

        #expect(try cleanup(gate: gate).auto().deleted == [F.abcSHA])
        #expect(seen.value == ["held true, rows 0"])
        #expect(gate.taken == 1)

        try put(Self.abcd)
        removal.before = { seen.value.append("held \(gate.holding)") }
        #expect(try cleanup(gate: gate).sweepUnnamed().deleted == [Self.abcdSHA])
        #expect(seen.value.last == "held true")
        #expect(gate.taken == 2)
    }

    /// The same bytes captured again while cleanup deletes their old copy, the link's real lock as the gate: the Capture
    /// waits, and keeps the copy it brought.
    @Test func bytesCapturedAgainAsCleanupDeletesTheirOldCopyKeepTheNewCopy() throws {
        let rig = try Overlap(self)
        let old = try committed(F.abc)
        try backedUp(old, backup)
        try store.clock.advance(days: 7)
        let captures = rig.captures
        let copied = DispatchSemaphore(value: 0)
        let done = DispatchSemaphore(value: 0)
        let again = Box<Result<String, any Error>?>(nil)
        let waited = Box(false)
        removal.before = {
            Thread {
                again.value = Result {
                    try captures.capture(origin: Origin(type: .share), files: [
                        CaptureOutbox.Incoming(read: { copy in
                            try copy(InputStream(data: Data(F.abc.utf8)))
                            copied.signal()
                        }, role: .file),
                    ])
                }
                done.signal()
            }.start()
            waited.value = copied.wait(timeout: .now() + 30) == .success && done.wait(timeout: .now() + 1) == .timedOut
        }

        #expect(try rig.cleanup.auto().deleted == [F.abcSHA])

        #expect(waited.value, "the capture did not wait for the cleanup")
        #expect(done.wait(timeout: .now() + 30) == .success)
        let id = try #require(try again.value?.get())
        #expect(try captures.recent().map(\.id) == [id])
        #expect(try store.db.blob(sha256: F.abcSHA)?.state == TransferState.waiting.column)
        #expect(try files.verify(F.abcSHA))
        #expect(try rig.cleanup.sweepUnnamed().deleted == [])
    }

    enum Cleaning: CaseIterable, Sendable {
        case auto
        case free
        case sweep

        func run(_ cleanup: LocalCleanup, _ plan: LocalCleanup.Plan) throws -> Set<String> {
            switch self {
            case .auto: try cleanup.auto().deleted
            case .free: try cleanup.free(plan).deleted
            case .sweep: try cleanup.sweepUnnamed().deleted
            }
        }
    }

    /// A Capture whose files are in place and whose rows are not written yet: a cleanup that starts now reads the rows
    /// only once they are written. Each cleanup runs alone, as one waiting would hide what the next reads before its gate.
    @Test(arguments: Cleaning.allCases)
    func aCleanupReadsNoRowWhileACaptureWritesTheRowsNamingItsCopies(_ cleaning: Cleaning) throws {
        let rig = try Overlap(self)
        let old = try committed(F.abc)
        try backedUp(old, backup)
        try store.clock.advance(days: 7)
        let cleanup = rig.cleanup
        let plan = try cleanup.plan()
        #expect(plan.copies == [F.abcSHA])
        let files = files
        let done = DispatchSemaphore(value: 0)
        let dropped = Box<Set<String>?>(nil)
        let inPlace = Box(false)
        let waited = Box(false)

        let again = try rig.captures.capture(
            origin: Origin(type: .share), files: [CaptureImportTests.file(F.abc), CaptureImportTests.file(Self.abcd)]
        ) {
            inPlace.value = files.has(Self.abcdSHA)
            Thread {
                dropped.value = try? cleaning.run(cleanup, plan)
                done.signal()
            }.start()
            waited.value = done.wait(timeout: .now() + 1) == .timedOut
            return CaptureOutbox.Placement()
        }

        #expect(done.wait(timeout: .now() + 30) == .success)
        #expect(inPlace.value)
        #expect(waited.value, "the cleanup ran before the rows were written")
        #expect(dropped.value == [])
        #expect(try Set(rig.captures.recent().map(\.id)) == [old, again])
        #expect(try files.verify(F.abcSHA))
        #expect(try files.verify(Self.abcdSHA))
    }

    /// The same bytes copied in, with the gate free, as every cleanup runs: the copy goes in place after it.
    @Test func bytesCopiedInAgainAsCleanupRunsKeepTheNewCopy() throws {
        let rig = try Overlap(self)
        let old = try committed(F.abc)
        try backedUp(old, backup)
        try store.clock.advance(days: 7)
        let cleanup = rig.cleanup
        let dropped = Box<Set<String>?>(nil)

        let again = try rig.captures.capture(origin: Origin(type: .share), files: [
            CaptureImportTests.file(F.abc),
            CaptureOutbox.Incoming(read: { copy in
                dropped.value = try cleanup.auto().deleted.union(cleanup.sweepUnnamed().deleted)
                try copy(InputStream(data: Data(Self.abcd.utf8)))
            }, role: .file),
        ])

        #expect(dropped.value == [F.abcSHA])
        #expect(try captures.recent().map(\.id) == [again])
        #expect(try files.verify(F.abcSHA))
        #expect(try files.verify(Self.abcdSHA))
    }

    /// The write seam and the cleanup of one store behind one DeviceLink, whose lock is the gate as in the app.
    struct Overlap {
        let captures: CaptureOutbox
        let cleanup: LocalCleanup

        init(_ test: LocalCleanupTests) throws {
            let store = test.store
            let clock = store.clock
            let hub = FakeHub()
            let sync = store.sync
            let link = DeviceLink(
                vault: PairingVault(store: MemorySecretStore()), store: sync, schedule: RecordedSchedule(), pairing: Pairing(transport: hub),
                client: { HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: hub) },
                engine: { SyncEngine(store: sync, hub: $0, appVersion: "0.1.0", now: { clock.now }) }, appVersion: "0.1.0"
            )
            captures = CaptureOutbox(db: store.db, files: test.files, now: { clock.now }, gate: link)
            cleanup = LocalCleanup(db: store.db, files: test.files, gate: link, now: { clock.now }, retentionDays: { 7 })
        }
    }

    // MARK: the setting

    @Test func theRetentionIsSevenDaysUntilSetAndStaysWithinADayAndAYear() {
        let kept = AlarmSchedulerTests.Store()
        let settings = StorageSettings(store: kept)
        #expect(settings.retentionDays() == 7)

        for (days, read) in [(30, 30), (1, 1), (365, 365), (0, 1), (-3, 1), (400, 365)] {
            settings.setRetentionDays(days)
            #expect(settings.retentionDays() == read)
            #expect(StorageSettings(store: kept).retentionDays() == read)
        }
        kept.set(0, forKey: "retention_days")
        #expect(settings.retentionDays() == 1)
    }

    // MARK: -

    private static let shas = [F.abc: F.abcSHA, F.nist448: F.nist448SHA, abcd: abcdSHA, a: aSHA, b: bSHA, empty: emptySHA]

    /// A plan naming every copy the tests make, as if the user had been warned of all in both ways.
    private static let everything = LocalCleanup.Plan(
        copies: Set(shas.values), bytes: 0, notBackedUp: Set(shas.values), previousHubOnly: Set(shas.values)
    )

    /// A sealed Capture of one photo, its commit applied and pulled.
    private func committed(_ content: String) throws -> String {
        let id = try sealed([content])
        try store.storeBlob(try #require(Self.shas[content]))
        try settle(id)
        return id
    }

    private func sealed(_ contents: [String]) throws -> String {
        let id = try captures.open(origin: Origin(type: .camera))
        for content in contents {
            try add(content, to: id)
        }
        try captures.seal(captureID: id)
        return id
    }

    private func add(_ content: String, to id: String) throws {
        _ = try captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: F.photo)
    }

    private func put(_ content: String) throws {
        _ = try files.put(InputStream(data: Data(content.utf8)))
    }

    /// A recording of two segments with all a commit may hold; taken by the Hub, and pulled, or on its way.
    private func recording(taken: Bool = true) throws -> String {
        let id = try captures.open(
            origin: Origin(type: .record), links: [CaptureLink(type: .about, to: "item:\(Self.anotherCapture)")], userNote: "자료구조 3주차"
        )
        for (seq, content) in [F.abc, F.nist448].enumerated() {
            let segment = CaptureOutbox.NewFile(role: .audioSegment, cloudPolicy: .localOnly, declaredMime: "audio/mp4", seq: Int64(seq))
            _ = try captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: segment)
        }
        let timeline = #"""
            {"boot_id":"boot","anchors":[{"wall_ms":1772413200123,"mono_ns":7}],"events":[{"type":"start","mono_ns":7,"media_pos_ms":0}]}
            """#
        try captures.seal(captureID: id, timeline: try WireJSON.decode(Timeline.self, from: Data(timeline.utf8)))
        try store.storeBlob(F.abcSHA)
        try store.storeBlob(F.nist448SHA)
        if taken { try settle(id) }
        return id
    }

    /// The commit of a recording the Hub took, whose first segment it then purged, pending for a restored Hub.
    private func partlyPurged() throws -> CommitCapture {
        try purgedButTheLast(try recording())
    }

    private func partlyPurged(_ contents: [String], role: AttachmentRole = .photo) throws -> CommitCapture {
        try purgedButTheLast(try taken(contents, role: role))
    }

    private func purgedButTheLast(_ id: String) throws -> CommitCapture {
        let gone = try store.db.attachments(captureID: id).dropLast().map(\.sha256)
        for sha256 in gone { try purge(id, sha256) }
        #expect(try cleanup().auto().deleted.sorted() == gone.sorted())
        try store.sync.epochChanged(F.epoch2)
        return try commit(id)
    }

    /// A sealed Capture of contents the Hub took, and pulled.
    private func taken(_ contents: [String], role: AttachmentRole = .photo) throws -> String {
        let id = try captures.open(origin: Origin(type: .camera))
        for content in contents {
            let file = CaptureOutbox.NewFile(role: role, cloudPolicy: .localOnly, declaredMime: "image/jpeg")
            _ = try captures.addFile(captureID: id, source: InputStream(data: Data(content.utf8)), file: file)
        }
        try captures.seal(captureID: id)
        for content in contents { try store.storeBlob(try #require(Self.shas[content])) }
        try settle(id)
        return id
    }

    private func refuse(_ commit: CommitCapture, _ reason: RejectReason) throws {
        #expect(try store.batch().first == commit.mutationID)
        try store.sync.onResults([MutationResult(mutationID: commit.mutationID, result: .rejected, reason: reason)])
    }

    /// The rows of a Hub that has all the files of the commit sent, in no backup yet.
    private func whole(_ sent: CommitCapture) -> [Change] {
        [row(.capture, sent.capture.id)] + sent.capture.attachments.map { attachment in
            Change(entity: .attachment, id: attachment.id, rev: 1, deleted: false, data: [
                "id": .string(attachment.id), "capture_id": .string(sent.capture.id), "blob_sha256": .string(attachment.blobSHA256),
                "role": .string(attachment.role.rawValue), "cloud_policy": .string(attachment.cloudPolicy.rawValue),
            ])
        }
    }

    /// The Hub answers the commit of the Capture id that it lacks missing.
    private func lacks(_ id: String, _ missing: [String]) throws {
        #expect(try store.batch().first == store.commitOf(id))
        try store.retry(try store.commitOf(id), missing: missing)
    }

    /// The one commit of the Capture id.
    private func commit(_ id: String) throws -> CommitCapture {
        let row = try #require(try store.db.outbox(mutationID: try store.commitOf(id)))
        guard case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) else {
            throw StoreError.corrupt("\(row.op) is no commit")
        }
        return commit
    }

    /// The commit of the Capture id applied, and the pull that brings the rows the Hub made of it, in no backup yet.
    private func settle(_ id: String) throws {
        try store.answer(try store.commitOf(id), .applied)
        try pull([row(.capture, id)] + store.db.attachments(captureID: id).map { row(.attachment, $0.id) })
    }

    /// The Hub purged sha256, a file of the Capture id, and a pull brings that: the Capture keeps its row.
    private func purge(_ id: String, _ sha256: String) throws {
        try pull(store.db.attachments(captureID: id).filter { $0.sha256 == sha256 }.map {
            Change(entity: .attachment, id: $0.id, rev: 2, deleted: true)
        })
    }

    private func pull(_ changes: [Change]) throws {
        try store.sync.beginPull()
        try store.sync.applyPage(store.lastPage(cursor: 1, changes))
    }

    private func row(_ entity: EntityName, _ id: String) -> Change {
        Change(entity: entity, id: id, rev: 1, deleted: false, data: [:])
    }

    private func moveToAnotherHub() throws {
        try store.sync.changeHub()
        try store.sync.knowHub(hubID: F.otherHubID, epoch: F.epoch)
    }

    /// The Hub's feed row of each Attachment of the Capture id, put in a backup at at.
    private func backedUp(_ id: String, _ at: Instant) throws {
        try feed(id, #"{"backed_up_at":"\#(at.text)"}"#)
    }

    private func feed(_ id: String, _ row: String) throws {
        for attachment in try store.db.attachments(captureID: id) {
            try store.db.putCached(CachedRow(entity: "attachment", id: attachment.id, rev: 1, data: row))
        }
    }

    private func commits(of id: String) throws -> [OutboxRow] {
        try store.db.outboxRows(in: TransferState.allCases).filter { $0.entityID == id }
    }

    private func left() throws -> [String] {
        try FileManager.default.contentsOfDirectory(atPath: files.directory.path).sorted()
    }
}
