import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Opening a Blob, case for case with Android's MaterialFilesTest where #16 PR7 asks for it: the order of the stores,
/// the sha check, Range resume, the eight reasons, a clear that stops a fetch, and the large-file question.
struct MaterialFilesTests {
    typealias Opened = MaterialFiles.Opened
    typealias Reason = MaterialFiles.Reason

    let rig: MaterialRig

    init() throws {
        rig = try MaterialRig()
    }

    var sha: String { rig.sha }
    var slides: Data { rig.slides }

    // MARK: the order: the original kept here, the copy fetched before, the Hub

    @Test func aMaterialNotHereComesWholeFromTheHubAndOpensAsTheCopyWhoseBytesHashToItsSHA256() throws {
        let opened = try rig.opened(rig.materials())

        #expect(opened.last == .ready(rig.copy()))
        #expect(try Data(contentsOf: rig.copy()) == slides)
        let download = try #require(rig.downloads().count == 1 ? rig.downloads().first : nil)
        #expect(download.header("Range") == nil)
        #expect(download.header("If-None-Match") == nil)
        #expect(!rig.exists(rig.part()))
        let progress = opened.compactMap { step -> (Int64, Int64)? in
            if case .progress(let bytes, let of) = step { return (bytes, of) }
            return nil
        }
        #expect(!progress.isEmpty)
        #expect(progress.allSatisfy { $0.1 == Int64(slides.count) && (0...Int64(slides.count)).contains($0.0) })
        #expect(progress.map(\.0) == progress.map(\.0).sorted())
    }

    @Test func aCopyFetchedBeforeOpensWithoutAskingTheHubAgain() throws {
        _ = try rig.opened(rig.materials())

        let again = try rig.opened(rig.materials())

        #expect(again == [.ready(rig.copy())])
        #expect(rig.downloads().count == 1)
    }

    @Test func theOriginalKeptHereOpensFirstAndTheHubIsNotAsked() throws {
        _ = try rig.originals.put(InputStream(data: slides))

        let opened = try rig.opened(rig.materials())

        #expect(opened == [.ready(rig.originals.file(sha))])
        #expect(rig.hub.requests.isEmpty)
        #expect(rig.names().isEmpty)
    }

    @Test func theOriginalKeptHereOpensBeforeACopyFetchedBefore() throws {
        _ = try rig.opened(rig.materials())
        _ = try rig.originals.put(InputStream(data: slides))

        let opened = try rig.opened(rig.materials())

        #expect(opened == [.ready(rig.originals.file(sha))])
        #expect(rig.downloads().count == 1)
    }

    // MARK: Range resume and the sha check

    @Test func aDownloadCutOnTheWayLeavesItsPartAndTheNextOpenTakesOnlyTheRest() throws {
        let half = slides.count / 2
        let head = rig.head(length: slides.count)
        let first = slides.prefix(half)
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in (head, CutAfter(Data(first))) }

        #expect(try rig.opened(rig.materials()).last == .unavailable(.offline))
        #expect(rig.size(rig.part()) == Int64(half))

        let again = try rig.opened(rig.materials())

        #expect(again.last == .ready(rig.copy()))
        #expect(try Data(contentsOf: rig.copy()) == slides)
        #expect(rig.downloads().last?.header("Range") == "bytes=\(half)-")
        #expect(!rig.exists(rig.part()))
    }

    @Test func aPartThatDoesNotStartTheBlobIsDroppedOnceTheWholeFailsItsHashAndTheBlobComesAgainFromTheStart() throws {
        let half = slides.count / 2
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try Data(repeating: UInt8(ascii: "x"), count: half).write(to: rig.part())

        let opened = try rig.opened(rig.materials())

        #expect(opened.last == .ready(rig.copy()))
        #expect(try Data(contentsOf: rig.copy()) == slides)
        #expect(rig.downloads().map { $0.header("Range") } == ["bytes=\(half)-", nil])
    }

    @Test func a206ThatStartsAnywhereButTheEndOfThePartIsDroppedAndTheBlobComesFromTheStart() throws {
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try slides.prefix(10).write(to: rig.part())
        let size = slides.count
        let head = rig.head(206, length: size - 5, range: "bytes 5-\(size - 1)/\(size)")
        let rest = slides.dropFirst(5)
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in (head, DataReader(Data(rest))) }

        let opened = try rig.opened(rig.materials())

        #expect(opened.last == .ready(rig.copy()))
        #expect(try Data(contentsOf: rig.copy()) == slides)
        #expect(rig.downloads().map { $0.header("Range") } == ["bytes=10-", nil])
    }

    @Test func aWholePartTheProcessDiedBeforeNamingIsCheckedAndOpensWhenTheHubSaysItIsWhole() throws {
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try slides.write(to: rig.part())

        let opened = try rig.opened(rig.materials())

        #expect(opened.last == .ready(rig.copy()))
        #expect(rig.downloads().map { $0.header("Range") } == ["bytes=\(slides.count)-"])
    }

    @Test func bytesThatNeverHashToTheSHA256AreDamagedFetchedTwiceFromTheStartAndLeaveNothing() throws {
        rig.hub.stored[sha] = Data("다른 바이트".utf8)

        let opened = try rig.opened(rig.materials())

        #expect(opened.last == .unavailable(.damaged))
        #expect(rig.downloads().map { $0.header("Range") } == [nil, nil])
        #expect(rig.names().isEmpty)
    }

    // MARK: the reasons

    @Test func withoutAPairingThereIsNoHubToFetchFrom() throws {
        rig.paired.value = false

        #expect(try rig.opened(rig.materials()) == [.unavailable(.notPaired)])
        #expect(rig.hub.requests.isEmpty)
    }

    @Test func noConnectionIsOffline() throws {
        rig.hub.once({ $0.method == "GET" }, FakeHub.cut)

        #expect(try rig.opened(rig.materials()).last == .unavailable(.offline))
    }

    @Test func anAnswerWithoutTheHubIdIsOffline() throws {
        rig.hub.once({ $0.method == "GET" }) { _ in HubResponse(status: 502) }

        #expect(try rig.opened(rig.materials()).last == .unavailable(.offline))
    }

    @Test func aBlobTheHubDoesNotHoldIsNotOnTheHub() throws {
        rig.hub.stored[sha] = nil

        #expect(try rig.opened(rig.materials()).last == .unavailable(.notOnHub))
    }

    @Test func aRefusedTokenIsLeftToTheReissueTheSyncAlreadyHas() throws {
        rig.hub.refuseToken = "unauthorized"

        #expect(try rig.opened(rig.materials()).last == .unavailable(.unauthorized))
        #expect(rig.hub.asked("POST", "/v1/devices/me/token").isEmpty)
    }

    @Test func anAnswerFromAnotherHubIsAnotherHub() throws {
        let other = FakeHub(hubID: StoreFixture.otherHubID)
        other.stored[sha] = slides

        #expect(try rig.opened(rig.materials(hub: other)).last == .unavailable(.otherHub))
        #expect(rig.names().isEmpty)
    }

    @Test func tooLittleRoomForTheRestOfTheBlobIsNoRoomBeforeAByteIsWritten() throws {
        rig.room.value = Int64(slides.count) + HubCopies.roomMargin - 1

        #expect(try rig.opened(rig.materials()).last == .unavailable(.noRoom))
        #expect(!rig.exists(rig.part()))
    }

    @Test func aSHA256ThatIsNot64LowercaseHexNamesNoFileAndAsksNoHub() throws {
        for name in ["../\(sha.dropFirst(3))", sha.uppercased(), String(sha.dropLast()), ""] {
            #expect(try rig.opened(rig.materials(), name) == [.unavailable(.damaged)])
        }
        #expect(rig.hub.requests.isEmpty)
    }

    @Test func everyReasonHasAndroidsName() {
        #expect(Reason.allCases.map(\.rawValue) == [
            "NOT_PAIRED", "OFFLINE", "NOT_ON_HUB", "UNAUTHORIZED", "OTHER_HUB", "DAMAGED", "NO_ROOM", "CLEARED",
        ])
    }

    // MARK: a clear stops a fetch

    @Test func clearingWhileABlobComesEndsTheFetchAsClearedAndLeavesNoCopy() throws {
        let materials = rig.materials()
        let head = rig.head(length: slides.count)
        let body = slides
        let lastRead = Box(-1)
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in
            (head, Paced(body, each: 64) { read in
                lastRead.value = read
                if read == 2 { materials.copies.clear() }
            })
        }

        let opened = try rig.opened(materials)

        #expect(opened.last == .unavailable(.cleared))
        #expect(lastRead.value == 2)
        #expect(rig.names().isEmpty)
        #expect(rig.downloads().count == 1)
    }

    @Test func clearingWhileTheRequestIsOnItsWayFetchesNothingAndEndsCleared() throws {
        let materials = rig.materials()
        let head = rig.head(length: slides.count)
        let body = slides
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in
            materials.copies.clear()
            return (head, DataReader(body))
        }

        #expect(try rig.opened(materials).last == .unavailable(.cleared))
        #expect(rig.names().isEmpty)
        #expect(rig.downloads().count == 1)
    }

    @Test func anOpenAfterAClearFetchesTheBlobAnew() throws {
        let materials = rig.materials()
        _ = try rig.opened(materials)
        materials.copies.clear()

        #expect(try rig.opened(materials).last == .ready(rig.copy()))
        #expect(rig.downloads().count == 2)
    }

    @Test func aStoppedOpenStopsTheFetchAndThePartKeepsWhatCame() throws {
        let materials = rig.materials()
        let head = rig.head(length: slides.count)
        let body = slides
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in (head, Paced(body, each: 64) { _ in }) }
        let stop = Box(false)

        #expect(throws: CancellationError.self) {
            _ = try materials.open(sha, stopped: { stop.value }, progress: { step in
                if case .progress(let bytes, _) = step, bytes >= 128 { stop.value = true }
            })
        }

        #expect((128..<Int64(slides.count)).contains(rig.size(rig.part())))
        #expect(!rig.exists(rig.copy()))
    }

    // MARK: the large-file question

    @Test func aBlobPastTheLargeSizeOnAMeteredNetworkAsksFirstAndNothingIsWritten() throws {
        rig.metered.value = true

        let opened = try rig.opened(rig.materials(largeBytes: 100))

        #expect(opened == [.large(bytes: Int64(slides.count))])
        #expect(rig.names().isEmpty)
    }

    @Test func theUsersYesFetchesALargeBlobOnAMeteredNetwork() throws {
        rig.metered.value = true
        let materials = rig.materials(largeBytes: 100)
        _ = try rig.opened(materials)

        #expect(try rig.opened(materials, large: true).last == .ready(rig.copy()))
    }

    @Test func aLargeBlobOnAnUnmeteredNetworkComesWithoutAsking() throws {
        #expect(try rig.opened(rig.materials(largeBytes: 100)).last == .ready(rig.copy()))
    }

    @Test func onlyTheBytesStillToComeCountTowardTheLargeSize() throws {
        rig.metered.value = true
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try slides.prefix(slides.count - 100).write(to: rig.part())

        #expect(try rig.opened(rig.materials(largeBytes: 100)).last == .ready(rig.copy()))
    }

    @Test func theLargeSizeIsTheOneD7SetsForUploads() {
        #expect(MaterialFiles.largeBytes == 50_000_000)
    }

    // MARK: one Blob, two opens

    @Test func twoOpensOfOneBlobFetchItOnce() throws {
        let materials = rig.materials()
        let head = rig.head(length: slides.count)
        let body = slides
        let started = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in
            (head, Paced(body, each: 64) { read in
                if read == 0 {
                    started.signal()
                    release.wait()
                }
            })
        }
        let firstEnd = Box<Opened?>(nil)
        let firstDone = DispatchSemaphore(value: 0)
        let sha = sha
        Thread {
            firstEnd.value = try? materials.open(sha)
            firstDone.signal()
        }.start()
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the first open never asked the Hub")
            return
        }
        let secondEnd = Box<Opened?>(nil)
        let secondDone = DispatchSemaphore(value: 0)
        Thread {
            secondEnd.value = try? materials.open(sha)
            secondDone.signal()
        }.start()
        Thread.sleep(forTimeInterval: 0.2)
        release.signal()
        #expect(firstDone.wait(timeout: .now() + 30) == .success)
        #expect(secondDone.wait(timeout: .now() + 30) == .success)

        #expect(firstEnd.value == .ready(rig.copy()))
        #expect(secondEnd.value == .ready(rig.copy()))
        #expect(rig.downloads().count == 1)
    }

    // MARK: through a real connection

    @Test func aBlobComesThroughURLSessionAsItsBodyIsRead() throws {
        let hubID = FakeHub.hubID
        let server = try LoopbackServer { _ in
            .answer(status: 200, headers: ["CampusLife-Hub-Id": hubID, "Content-Type": "application/octet-stream"], body: "트리와 순회")
        }
        let client = HubClient(
            base: URL(string: "http://127.0.0.1:\(server.port)/")!, hubID: hubID, token: FakeHub.token, transport: URLSessionTransport()
        )

        let answer = try client.blob(sha256: sha, from: 0) { bytes -> Data in
            var read = Data()
            while true {
                let next = try bytes.body.read(max: 4)
                if next.isEmpty { break }
                read.append(next)
            }
            #expect(bytes.start == 0)
            #expect(bytes.size == Int64(Data("트리와 순회".utf8).count))
            return read
        }

        guard case .ok(let read) = answer else {
            Issue.record("refused: \(answer)")
            return
        }
        #expect(String(decoding: read, as: UTF8.self) == "트리와 순회")
    }

    @Test func aConnectionCutInTheBodyIsTheHubNotReached() throws {
        let hubID = FakeHub.hubID
        let server = try LoopbackServer { _ in
            .cutAfter(status: 200, headers: ["CampusLife-Hub-Id": hubID], body: "트리", length: 100)
        }
        let client = HubClient(
            base: URL(string: "http://127.0.0.1:\(server.port)/")!, hubID: hubID, token: FakeHub.token, transport: URLSessionTransport()
        )

        do {
            _ = try client.blob(sha256: sha, from: 0) { bytes -> Data in
                var read = Data()
                while true {
                    let next = try bytes.body.read(max: 4)
                    if next.isEmpty { break }
                    read.append(next)
                }
                return read
            }
            Issue.record("a body cut short was read as whole")
        } catch let trouble as HubTrouble {
            guard case .notReached = trouble else {
                Issue.record("\(trouble)")
                return
            }
        }
    }

    @Test func aRangeGoesAsBytesFromAndA206IsReadByItsContentRange() throws {
        let opened = try rig.client().blob(sha256: sha, from: 7) { bytes in (bytes.start, bytes.size) }

        guard case .ok(let read) = opened else {
            Issue.record("refused: \(opened)")
            return
        }
        #expect(read.0 == 7)
        #expect(read.1 == Int64(slides.count))
        #expect(rig.downloads().first?.header("Range") == "bytes=7-")
    }

    // MARK: what Android also keeps to (#16 PR7 review)

    @Test func clearingWhileTheRequestOfALargeBlobIsOnItsWayOverAMeteredNetworkEndsCleared() throws {
        rig.metered.value = true
        let materials = rig.materials(largeBytes: 100)
        let head = rig.head(length: slides.count)
        let body = slides
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in
            materials.copies.clear()
            return (head, DataReader(body))
        }

        #expect(try rig.opened(materials) == [.unavailable(.cleared)])
        #expect(rig.names().isEmpty)
    }

    @Test func aPartThatCannotBeWrittenWithRoomLeftIsDamaged() throws {
        try FileManager.default.createDirectory(at: rig.part(), withIntermediateDirectories: true)

        #expect(try rig.opened(rig.materials()).last == .unavailable(.damaged))
        #expect(!rig.exists(rig.copy()))
    }

    @Test func aWholePartThatCannotBeNamedAsTheCopyIsDamaged() throws {
        try FileManager.default.createDirectory(at: rig.copy(), withIntermediateDirectories: true)

        #expect(try rig.opened(rig.materials()).last == .unavailable(.damaged))
    }

    @Test func aVolumeThatFillsBeforeTheCopyIsNamedIsNoRoom() throws {
        try FileManager.default.createDirectory(at: rig.copy(), withIntermediateDirectories: true)
        let room = rig.room
        let materials = rig.materials()

        let end = try materials.open(sha, progress: { step in
            if case .progress(let bytes, let of) = step, bytes == of { room.value = HubCopies.roomMargin - 1 }
        })

        #expect(end == .unavailable(.noRoom))
    }

    /// A write of the body that fails as a full volume does.
    struct Full: Error {}

    @Test func aVolumeThatFillsWhileTheBodyIsWrittenIsNoRoom() throws {
        let room = rig.room
        let materials = rig.materials { _, _ in
            room.value = HubCopies.roomMargin - 1
            throw Full()
        }

        #expect(try rig.opened(materials).last == .unavailable(.noRoom))
        #expect(!rig.exists(rig.copy()))
    }

    @Test func aWriteOfTheBodyThatFailsWithRoomLeftIsDamaged() throws {
        let materials = rig.materials { _, _ in throw Full() }

        #expect(try rig.opened(materials).last == .unavailable(.damaged))
        #expect(!rig.exists(rig.copy()))
    }

    @Test func a200ToARangeRequestIsTheWholeBlobKeptFromOneDownload() throws {
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try slides.prefix(100).write(to: rig.part())
        let head = rig.head(length: slides.count)
        let body = slides
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in (head, DataReader(body)) }

        #expect(try rig.opened(rig.materials()).last == .ready(rig.copy()))
        #expect(try Data(contentsOf: rig.copy()) == slides)
        #expect(rig.downloads().map { $0.header("Range") } == ["bytes=100-"])
    }

    @Test func aBlobAtTheLargeSizeOnAMeteredNetworkComesWithoutAsking() throws {
        rig.metered.value = true

        #expect(try rig.opened(rig.materials(largeBytes: Int64(slides.count))).last == .ready(rig.copy()))
    }

    @Test func resumingNeedsRoomOnlyForTheRestOfTheBlob() throws {
        let half = slides.count / 2
        try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
        try slides.prefix(half).write(to: rig.part())
        rig.room.value = Int64(slides.count - half) + HubCopies.roomMargin

        #expect(try rig.opened(rig.materials()).last == .ready(rig.copy()))
    }

    @Test func aRedirectOfABlobIsNotFollowedSoTheTokenGoesNowhereElse() throws {
        let hubID = FakeHub.hubID
        let reached = Box(0)
        let elsewhere = try LoopbackServer { _ in
            reached.value += 1
            return .answer(status: 200, headers: ["CampusLife-Hub-Id": hubID], body: "x")
        }
        let port = elsewhere.port
        let server = try LoopbackServer { _ in
            .answer(status: 302, headers: ["CampusLife-Hub-Id": hubID, "Location": "http://127.0.0.1:\(port)/elsewhere"], body: "")
        }
        let client = HubClient(
            base: URL(string: "http://127.0.0.1:\(server.port)/")!, hubID: hubID, token: FakeHub.token, transport: URLSessionTransport()
        )

        let answer = try client.blob(sha256: sha, from: 0) { _ in () }

        guard case .refused(let refusal) = answer else {
            Issue.record("the redirect was followed: \(answer)")
            return
        }
        #expect(refusal.status == 302)
        #expect(reached.value == 0)
        #expect(elsewhere.connections == 0)
    }

    // Linux's FoundationNetworking starts a suspended data task again from the first byte on resume, so the session
    // delivers the held bytes twice there (run 49213554593); the app runs on Apple's URLSession only.
    #if canImport(Darwin)
    @Test func aBodyLargerThanWhatIsHeldBeforeReadingComesWholeThroughURLSession() throws {
        let hubID = FakeHub.hubID
        let length = 20 << 20
        let server = try LoopbackServer { _ in
            .trickle(status: 200, headers: ["CampusLife-Hub-Id": hubID], length: length, each: 1 << 20, pause: 0.02)
        }
        let client = HubClient(
            base: URL(string: "http://127.0.0.1:\(server.port)/")!, hubID: hubID, token: FakeHub.token, transport: URLSessionTransport()
        )

        let sha = sha
        let read = Box<Answer<Int>?>(nil)
        let done = DispatchSemaphore(value: 0)
        Thread {
            read.value = try? client.blob(sha256: sha, from: 0) { bytes -> Int in
                Thread.sleep(forTimeInterval: 2)
                var read = 0
                while true {
                    let next = try bytes.body.read(max: 1 << 16)
                    if next.isEmpty { break }
                    read += next.count
                }
                return read
            }
            done.signal()
        }.start()

        guard done.wait(timeout: .now() + 60) == .success else {
            Issue.record("the body stopped coming once the reader fell behind")
            return
        }
        guard case .ok(let bytes)? = read.value else {
            Issue.record("refused: \(String(describing: read.value))")
            return
        }
        #expect(bytes == length)
    }
    #endif
}
