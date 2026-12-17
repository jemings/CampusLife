import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What came in, a file imported, a file opened in this app or text pasted, made into one Capture, case for case with
/// Android's SharesTest; and a file imported into a lecture, with its course's policy (#16 PR6 P10, P11).
final class SharesTests {
    typealias F = StoreFixture

    let store: StoreFixture
    let shares: Shares
    let origin = Origin(type: .share)
    let monday = LocalDay(date: CalendarDate(year: 2026, month: 3, day: 2)!, tz: "Asia/Seoul")
    var rev: Int64 = 0

    init() throws {
        let store = try StoreFixture()
        try store.sync.knowHub(hubID: F.hubID, epoch: F.epoch)
        self.store = store
        shares = Shares(captures: store.captures, campus: Campus(data: store.items))
    }

    @Test func aSingleURLIsTheCapturesURLWithNoFile() throws {
        let id = try shares.keep(origin: origin, text: "  https://example.invalid/notice?id=7\n", files: [])

        let capture = try #require(try sent().first)
        #expect(capture.id == id)
        #expect(capture.origin == origin)
        #expect(capture.url == "https://example.invalid/notice?id=7")
        #expect(capture.attachments.isEmpty)
        #expect(capture.userNote == nil)
    }

    @Test func anyOtherTextIsATextFileOfItsUTF8BytesLocalOnlyNotANote() throws {
        let text = "내일 3교시 휴강입니다 https://example.invalid/notice"

        _ = try shares.keep(origin: origin, text: text, files: [])

        let capture = try #require(try sent().first)
        #expect(capture.url == nil)
        #expect(capture.userNote == nil)
        let files = capture.attachments
        try #require(files.count == 1)
        #expect(files[0].role == .text)
        var digest = SHA256()
        digest.update(Data(text.utf8))
        #expect(files[0].blobSHA256 == digest.hex())
        #expect(files[0].declaredMime == "text/plain")
        #expect(files[0].cloudPolicy == .localOnly)
        #expect(files[0].seq == nil)
    }

    @Test func twoURLsAURLOfAnotherSchemeOrAURLWithASpaceIsText() throws {
        for text in ["https://a.example.invalid https://b.example.invalid", "ftp://example.invalid/a", "https://example.invalid/a b"] {
            _ = try shares.keep(origin: origin, text: text, files: [])
        }

        let captures = try sent()
        #expect(captures.count == 3)
        for capture in captures {
            #expect(capture.url == nil)
            #expect(capture.attachments.map(\.role) == [.text])
        }
    }

    @Test func filesAreFilesOfOneCaptureWithTheirNamesAndOnlyTypesThatAreTypes() throws {
        _ = try shares.keep(origin: origin, text: nil, files: [
            .bytes(Data("abc".utf8), filename: "강의자료.pdf", mime: "Application/PDF"),
            .bytes(Data("de".utf8), filename: nil, mime: "*/*"),
            .bytes(Data("f".utf8), filename: "", mime: nil),
        ])

        let captures = try sent()
        try #require(captures.count == 1)
        let files = captures[0].attachments
        #expect(files.map(\.role) == [.file, .file, .file])
        #expect(files.map(\.originalFilename) == ["강의자료.pdf", nil, nil])
        #expect(files.map(\.declaredMime) == ["application/pdf", nil, nil])
        #expect(Set(files.map(\.cloudPolicy)) == [.localOnly])
    }

    @Test func textWithFilesGoesInTheSameCaptureAfterThemAndAURLWithFilesIsTheURL() throws {
        _ = try shares.keep(origin: origin, text: "슬라이드 보냅니다", files: [.bytes(Data("abc".utf8), filename: "a.pdf", mime: "application/pdf")])
        _ = try shares.keep(origin: origin, text: "https://example.invalid/a", files: [.bytes(Data("de".utf8), filename: "b.pdf", mime: "application/pdf")])

        let captures = try sent()
        try #require(captures.count == 2)
        #expect(captures[0].attachments.map(\.role) == [.file, .text])
        #expect(captures[0].url == nil)
        #expect(captures[1].attachments.map(\.role) == [.file])
        #expect(captures[1].url == "https://example.invalid/a")
    }

    @Test func nothingOrBlankTextAloneIsNoCapture() throws {
        #expect(try shares.keep(origin: origin, text: nil, files: []) == nil)
        #expect(try shares.keep(origin: origin, text: " \n\t", files: []) == nil)

        #expect(try sent().isEmpty)
        #expect(try store.captures.recent().isEmpty)
    }

    // MARK: into a lecture

    /// P11: the day's session of the course is found or made in the transaction that writes the Capture, and the
    /// Capture is about it.
    @Test func aFileImportedIntoALectureIsAboutThatDaysSessionFoundOrMade() throws {
        let course = try store.items.create(ItemData(kind: .course, title: "자료구조", fields: [:]))
        let lecture = Shares.Lecture(courseID: course, day: monday)

        let first = try shares.keep(origin: Origin(type: .import), text: nil, files: [.bytes(Data("abc".utf8), filename: "1.pdf", mime: nil)], into: lecture)
        let second = try shares.keep(origin: Origin(type: .import), text: nil, files: [.bytes(Data("de".utf8), filename: "2.pdf", mime: nil)], into: lecture)

        let sessions = try store.items.items().filter { $0.kind == .lectureSession }
        try #require(sessions.count == 1)
        #expect(sessions[0].title == "자료구조 2026-03-02")
        #expect(sessions[0].fields["course_id"] == .string(course))
        let about = [CaptureLink(type: .about, to: "item:\(sessions[0].id)")]
        let captures = try sent()
        #expect(captures.map(\.id) == [first, second])
        #expect(captures.map(\.links) == [about, about])
    }

    @Test func aFileImportedIntoACourseNotShownIsRefusedAndLeavesNothing() throws {
        let term = try store.items.create(ItemData(kind: .term, title: "1학기", fields: [:]))
        let queued = try store.sync.nextBatch().count

        for id in [term, UUID().uuidString.lowercased()] {
            #expect(throws: StoreError.self) {
                try self.shares.keep(
                    origin: Origin(type: .import), text: nil, files: [.bytes(Data("abc".utf8), filename: "1.pdf", mime: nil)],
                    into: Shares.Lecture(courseID: id, day: self.monday)
                )
            }
        }

        #expect(try store.captures.recent().isEmpty)
        #expect(try store.sync.nextBatch().count == queued)
    }

    /// P10: a file goes out with its course's default_cloud_policy, and local only when no course names one (D8).
    @Test func aFileTakesTheDefaultPolicyOfItsCourseAndIsLocalOnlyOtherwise() throws {
        let open = try store.items.create(ItemData(kind: .course, title: "공개 강의", fields: ["default_cloud_policy": .string("cloud_allowed")]))
        let closed = try store.items.create(ItemData(kind: .course, title: "비공개 강의", fields: ["default_cloud_policy": .string("blocked")]))
        let plain = try store.items.create(ItemData(kind: .course, title: "자료구조", fields: [:]))

        for (course, content) in [(open, "a"), (closed, "b"), (plain, "c")] {
            _ = try shares.keep(
                origin: Origin(type: .import), text: nil, files: [.bytes(Data(content.utf8), filename: "\(content).pdf", mime: nil)],
                into: Shares.Lecture(courseID: course, day: monday)
            )
        }
        _ = try shares.keep(origin: Origin(type: .import), text: nil, files: [.bytes(Data("d".utf8), filename: "d.pdf", mime: nil)])

        #expect(try sent().map { $0.attachments.map(\.cloudPolicy) } == [[.cloudAllowed], [.blocked], [.localOnly], [.localOnly]])
    }

    @Test func aCoursesPolicyIsItsDefaultThenLocalOnly() {
        #expect(Shares.cloudPolicy(of: ["default_cloud_policy": .string("cloud_allowed")]) == .cloudAllowed)
        #expect(Shares.cloudPolicy(of: ["default_cloud_policy": .string("blocked")]) == .blocked)
        #expect(Shares.cloudPolicy(of: ["default_cloud_policy": .string("local_only")]) == .localOnly)
        #expect(Shares.cloudPolicy(of: [:]) == .localOnly)
        #expect(Shares.cloudPolicy(of: ["default_cloud_policy": .string("everywhere")]) == .localOnly)
        #expect(Shares.cloudPolicy(of: nil) == .localOnly)
    }

    /// The captures a pass sends once every Blob is stored, each read once: the creates of sessions are passed over.
    private func sent() throws -> [CaptureCommit] {
        for upload in try store.sync.uploads() {
            try store.storeBlob(upload.sha256)
        }
        let batch = try store.sync.nextBatch()
        var captures: [CaptureCommit] = []
        var answers: [MutationResult] = []
        for row in batch {
            if case .commitCapture(let commit) = try WireJSON.decode(Mutation.self, from: Data(row.body.utf8)) {
                captures.append(commit.capture)
            }
            answers.append(MutationResult(mutationID: row.mutationID, result: .applied))
        }
        try store.sync.onResults(answers)
        return captures
    }
}
