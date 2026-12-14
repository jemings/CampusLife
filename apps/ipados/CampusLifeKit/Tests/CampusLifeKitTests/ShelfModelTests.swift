import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What "Hub의 자료" holds besides the open: the user's clear, which starts at once even while a kept file is fetched
/// (#16, orchestrator decision 2026-12-14), the offline keep, the text of the file open, and the copies saved elsewhere.
struct ShelfModelTests {
    let rig: MaterialRig
    let exports: URL

    init() throws {
        rig = try MaterialRig()
        exports = rig.root.appending(path: "exports", directoryHint: .isDirectory)
    }

    /// Work handed to run, each on a thread of its own, and a way to wait until all of it ended.
    final class Threads: @unchecked Sendable {
        let group = DispatchGroup()

        func run(_ work: @escaping @Sendable () -> Void) {
            group.enter()
            let group = group
            Thread {
                work()
                group.leave()
            }.start()
        }

        func ended() -> Bool {
            group.wait(timeout: .now() + 30) == .success
        }
    }

    /// Work handed to run, kept until the test runs it.
    final class Later: @unchecked Sendable {
        private let lock = NSLock()
        private var works: [@Sendable () -> Void] = []

        func run(_ work: @escaping @Sendable () -> Void) {
            lock.lock()
            works.append(work)
            lock.unlock()
        }

        var count: Int {
            lock.lock()
            defer { lock.unlock() }
            return works.count
        }

        subscript(_ index: Int) -> @Sendable () -> Void {
            lock.lock()
            defer { lock.unlock() }
            return works[index]
        }
    }

    func entry(_ sha256: String) throws -> MaterialShelf.Entry {
        let attachment = try WireJSON.decode(Attachment.self, from: Data("""
            {"id": "00000000-0000-4000-8000-000000000021", "capture_id": "00000000-0000-4000-8000-000000000011",
             "blob_sha256": "\(sha256)", "role": "file", "original_filename": "4주차.pdf", "detected_mime": "application/pdf",
             "cloud_policy": "local_only"}
            """.utf8))
        return MaterialShelf.Entry(attachment: attachment, createdAt: nil, material: .original(blob: sha256), session: nil)
    }

    func shelf(_ materials: MaterialFiles, rows: [CachedRow] = [], run: @escaping (@escaping @Sendable () -> Void) -> Void) -> ShelfModel {
        ShelfModel(rows: { rows }, files: materials, exports: exports, run: run)
    }

    /// The Hub sends the Blob's body 64 bytes a read and waits before its read number at until release is signalled.
    func held(at: Int) -> (started: DispatchSemaphore, release: DispatchSemaphore) {
        let started = DispatchSemaphore(value: 0)
        let release = DispatchSemaphore(value: 0)
        let head = rig.head(length: rig.slides.count)
        let body = rig.slides
        rig.hub.onceStreamed({ $0.method == "GET" }) { _ in
            (head, Paced(body, each: 64) { read in
                if read == at {
                    started.signal()
                    release.wait()
                }
            })
        }
        return (started, release)
    }

    // MARK: the user's clear

    @Test func clearingWhileAKeptFileIsFetchedRunsAtOnceAndTheFetchKeepsNothing() throws {
        let copies = rig.copies()
        let materials = rig.materials(copies)
        let threads = Threads()
        let shelf = shelf(materials, run: threads.run)
        let (started, release) = held(at: 2)
        try shelf.keep(try entry(rig.sha), true)
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("keeping never fetched the file")
            return
        }

        shelf.clear()
        let clearedWhileFetching = copies.clears
        release.signal()

        #expect(clearedWhileFetching == 1)
        #expect(threads.ended())
        #expect(rig.names().isEmpty)
        #expect(shelf.state.kept.isEmpty)
        #expect(shelf.state.clears == 1)
    }

    @Test func clearingWhileTheViewerFetchesEndsTheViewersFetchAsCleared() throws {
        let materials = rig.materials()
        let threads = Threads()
        let shelf = shelf(materials, run: threads.run)
        let model = MaterialsModel(open: { try materials.open($0, large: $1, stopped: $2, progress: $3) }, run: threads.run)
        let (started, release) = held(at: 2)
        model.view(try entry(rig.sha))
        guard started.wait(timeout: .now() + 30) == .success else {
            Issue.record("the viewer never fetched the file")
            return
        }

        shelf.clear()
        release.signal()

        #expect(threads.ended())
        #expect(model.session?.step == .unavailable(.cleared))
        #expect(rig.names().isEmpty)
    }

    // MARK: the offline keep

    @Test func keepingMarksTheFileAndFetchesItAndLettingGoUnmarksIt() throws {
        let copies = rig.copies()
        let threads = Threads()
        let shelf = shelf(rig.materials(copies), run: threads.run)

        try shelf.keep(try entry(rig.sha), true)
        #expect(threads.ended())
        #expect(copies.isKept(rig.sha))
        #expect(rig.exists(rig.copy()))
        #expect(shelf.state.kept == [rig.sha])

        try shelf.keep(try entry(rig.sha), false)
        #expect(!copies.isKept(rig.sha))
        #expect(shelf.state.kept.isEmpty)
    }

    @Test func aBlobNameFromTheHubThatIsNotASHA256IsRefusedNotKept() throws {
        let copies = rig.copies()
        let shelf = shelf(rig.materials(copies), run: { _ in })

        #expect(throws: HubCopies.NotSHA256.self) { try shelf.keep(try entry("../\(rig.sha.prefix(61))"), true) }
        #expect(throws: HubCopies.NotSHA256.self) { try copies.keep("ABC") }
        #expect(throws: HubCopies.NotSHA256.self) { try copies.unkeep("") }
        #expect(rig.names().isEmpty)
    }

    // MARK: a reload that ends after a clear or a keep

    /// count shelved PDFs, each its own Blob, the one with the lowest id first on the shelf.
    func shelved(_ count: Int) throws -> (rows: [CachedRow], blobs: [String]) {
        var rows: [CachedRow] = []
        var blobs: [String] = []
        for index in 0..<count {
            let blob = Self.padded(String(index + 1, radix: 16), to: 64)
            let id = "00000000-0000-4000-8000-" + Self.padded(String(index + 1), to: 12)
            rows.append(try MaterialShelfTests.row("attachment", id, [
                "id": .string(id), "capture_id": .string("00000000-0000-4000-8000-000000000011"), "blob_sha256": .string(blob),
                "role": .string("file"), "original_filename": .string("\(index).pdf"), "detected_mime": .string(Material.pdf),
                "cloud_policy": .string("local_only"),
            ]))
            blobs.append(blob)
        }
        return (rows, blobs)
    }

    static func padded(_ text: String, to length: Int) -> String {
        String(repeating: "0", count: length - text.count) + text
    }

    /// The reload reads the keeps of many files one by one; the user acts once it has begun. Each round is a race the
    /// old code lost when the user's act landed between the reload's reading of the keeps and its writing of them, so a
    /// few rounds show it; the state must match the disk whichever came first. Files that are no copy make each read of the
    /// keeps slow, so the reading lasts well past the moment the user acts.
    func raced(rounds: Int, _ act: (ShelfModel, [String]) throws -> Void, expect: (ShelfModel, HubCopies, [String]) -> Void) throws {
        let (rows, blobs) = try shelved(100)
        for _ in 0..<rounds {
            let copies = rig.copies()
            try FileManager.default.createDirectory(at: rig.copiesDir, withIntermediateDirectories: true)
            for index in 0..<2_000 {
                try Data().write(to: rig.copiesDir.appending(path: "other-\(index)"))
            }
            let begun = DispatchSemaphore(value: 0)
            let threads = Threads()
            let shelf = ShelfModel(
                rows: { begun.signal(); return rows }, files: rig.materials(copies), exports: exports, run: threads.run
            )
            for blob in blobs.dropFirst() {
                try copies.keep(blob)
            }
            shelf.reload()
            #expect(begun.wait(timeout: .now() + 30) == .success)
            Thread.sleep(forTimeInterval: 0.1)
            try act(shelf, blobs)
            #expect(threads.ended())
            expect(shelf, copies, blobs)
            shelf.clear()
        }
    }

    @Test func aClearDuringAReloadLeavesNoFileShownAsKept() throws {
        try raced(rounds: 3, { shelf, _ in shelf.clear() }) { shelf, _, _ in
            #expect(shelf.state.kept.isEmpty)
        }
    }

    @Test func aKeepDuringAReloadStaysShownAsKept() throws {
        try raced(rounds: 3, { shelf, blobs in
            try shelf.keep(try entry(blobs[0]), true)
        }) { shelf, copies, blobs in
            #expect(copies.isKept(blobs[0]))
            #expect(shelf.state.kept.contains(blobs[0]))
        }
    }

    // MARK: the text of the file open

    /// The rows of a file whose current extraction is body, the Hub holding body.
    func extracted(_ file: String, _ text: String, slide: Int) throws -> CachedRow {
        let body = try ExtractionTextTests.body([ExtractionTextTests.block(0, text, slide: slide)])
        let content = FakeHub.digest(body)
        rig.hub.stored[content] = body
        return try MaterialShelfTests.row("artifact", "artifact-\(text)", [
            "id": .string("artifact-\(text)"), "artifact_type": .string("extraction"), "subject_ref": .string("blob:\(file)"),
            "job_key": .string(String(repeating: "0", count: 64)), "pipeline_version": .string("pptx-1"),
            "input_hashes": .array([.string(file)]), "content_blob": .string(content), "created_at": .string("2026-03-02T00:00:00.000Z"),
        ])
    }

    @Test func theTextOfAnEarlierFileThatEndsLastDoesNotReplaceTheTextOfTheFileOpenNow() throws {
        let first = String(repeating: "a", count: 64)
        let second = String(repeating: "b", count: 64)
        let rows = [try extracted(first, "앞 문서", slide: 3), try extracted(second, "지금 문서", slide: 7)]
        let later = Later()
        let shelf = shelf(rig.materials(), rows: rows, run: later.run)
        shelf.readText(of: first)
        shelf.readText(of: second)
        try #require(later.count == 2)

        later[1]()
        later[0]()

        guard case .read(let text) = shelf.state.text else {
            Issue.record("no text: \(shelf.state.text)")
            return
        }
        #expect(text.blocks.map(\.text) == ["지금 문서"])
        #expect(text.lastSlide == 7)
    }

    @Test func theTextOfAFileClosedBeforeItEndsIsDropped() throws {
        let file = String(repeating: "a", count: 64)
        let later = Later()
        let shelf = shelf(rig.materials(), rows: [try extracted(file, "닫은 문서", slide: 1)], run: later.run)
        shelf.readText(of: file)
        try #require(later.count == 1)

        shelf.dropText()
        later[0]()

        #expect(shelf.state.text == .none)
    }

    // MARK: saved elsewhere

    @Test func theCopySavedUnderItsOwnNameGoesOnceSavedAndWithAClear() throws {
        let materials = rig.materials()
        let shelf = shelf(materials, run: { _ in })
        guard case .ready(let file) = try materials.open(rig.sha) else {
            Issue.record("the Blob did not open")
            return
        }

        let saved = shelf.exportCopy(of: file, name: "4주차.pdf")
        #expect(saved.lastPathComponent == "4주차.pdf")
        #expect(try Data(contentsOf: saved) == rig.slides)
        shelf.exported(saved)
        #expect(!rig.exists(saved))

        let again = shelf.exportCopy(of: file, name: "4주차.pdf")
        #expect(rig.exists(again))
        shelf.clear()
        #expect(!rig.exists(again))
        #expect(((try? FileManager.default.contentsOfDirectory(atPath: exports.path)) ?? []).isEmpty)
    }

    @Test func savingTheCopyItselfLeavesTheCopies() throws {
        let materials = rig.materials()
        let shelf = shelf(materials, run: { _ in })
        guard case .ready(let file) = try materials.open(rig.sha) else {
            Issue.record("the Blob did not open")
            return
        }

        let saved = shelf.exportCopy(of: file, name: nil)
        #expect(saved == file)
        shelf.exported(saved)

        #expect(rig.exists(file))
    }

    /// What a save sheet left when the app quit goes with the next start.
    @Test func theCopiesASaveSheetLeftGoWhenTheShelfStarts() throws {
        let left = exports.appending(path: "left", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: left, withIntermediateDirectories: true)
        try Data("x".utf8).write(to: left.appending(path: "4주차.pdf"))

        _ = shelf(rig.materials(), run: { _ in })

        #expect(!rig.exists(left.appending(path: "4주차.pdf")))
    }

    @Test func aNameThatIsNotAFileNameSavesTheCopyAsItIs() throws {
        let materials = rig.materials()
        let shelf = shelf(materials, run: { _ in })
        guard case .ready(let file) = try materials.open(rig.sha) else {
            Issue.record("the Blob did not open")
            return
        }

        for name in [nil, "", "a/b.pdf", "..", "."] {
            #expect(shelf.exportCopy(of: file, name: name) == file)
        }
    }
}
