import CampusLifeKit
import Combine
import Foundation
import UIKit
import UniformTypeIdentifiers
import Wire

/// "수집" (#16 PR6 P13): the latest Captures with their transfer, and the ways in (P10): files imported (origin import),
/// a file another app opened in this one (share), text pasted (manual). Each file is copied and hashed where it comes
/// in, inside its security scope and a coordinated read, in time the system gives the app to finish it (P9).
@MainActor
final class CaptureScreen: ObservableObject {
    enum Notice: Equatable {
        case kept
        /// Nothing came: blank text, or no file.
        case nothing
        /// A folder was picked; only files are taken.
        case folder
        case failed(String)
        /// "버리기" left the Capture id: it was not as the user was asked any more, or the store could not do it (why). Until
        /// its row changes, another is dropped, or the screen is left.
        case notDropped(id: String, why: String?)
    }

    /// A folder among the files picked.
    struct Folder: Error {}

    @Published private(set) var rows: [CaptureOutbox.Listed] = []
    @Published private(set) var courses: [Campus.Course] = []
    @Published private(set) var notice: Notice?
    /// The files a UI test's launch hands the import in place of the system's picker; nil outside one.
    let picks: [URL]?
    /// The day the import sheet starts on for a UI test's launch, as if picked there; nil for today.
    let firstDay: Date?

    private let captures: CaptureOutbox
    private let shares: Shares
    private let campus: Campus
    private let gate: any StoreGate
    private let inbox: URL
    private let time: any BackgroundTime
    private let announcer: Announcer
    /// CaptureOutbox holds the gate itself, for its record alone; so the work here does not.
    private let work: StoreWork

    /// inbox: where the system puts a file another app opens in this one (Documents/Inbox).
    init(
        parts: Parts, inbox: URL, time: any BackgroundTime = SystemBackgroundTime(name: "campuslife.capture"), picks: [URL]? = nil,
        firstDay: Date? = nil, announcer: Announcer, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void
    ) {
        captures = parts.captures
        shares = parts.shares
        campus = Campus(data: parts.items)
        gate = parts.link
        self.inbox = inbox
        self.time = time
        self.picks = picks
        self.firstDay = firstDay
        self.announcer = announcer
        work = StoreWork(gate: Ungated(), run: run)
    }

    func reload(then: (@MainActor () -> Void)? = nil) {
        let captures = captures
        let campus = campus
        let gate = gate
        work.perform({ () -> Shown in
            Shown(rows: try captures.recent(), courses: try gate.betweenPasses { try campus.courses() })
        }, then: { result in
            switch result {
            case .success(let shown):
                if case .notDropped(let id, _) = self.notice {
                    let before = self.rows.first { $0.id == id }
                    if shown.rows.first(where: { $0.id == id }) != before { self.notice = nil }
                }
                self.rows = shown.rows
                self.courses = shown.courses
            case .failure(let error):
                self.notice = .failed("\(error)")
            }
            then?()
        })
    }

    /// The import function: the file picker's answer, and a UI test's synthetic file, come here. The files are one
    /// Capture; into a lecture, it is about the day's session.
    func importFiles(_ urls: [URL], into lecture: Shares.Lecture?) {
        let shares = shares
        let shared = urls.map(Self.shared)
        keep(quietWhenNothing: false) {
            try shares.keep(origin: Origin(type: .import), text: nil, files: shared, into: lecture)
        }
    }

    /// "Open in": each file the system put in the Inbox folder is a Capture of its own, and leaves the folder once it
    /// is one. A file left there by a launch that ended first is taken as the app starts. told is given how it went; nil
    /// when the folder was empty.
    func takeInbox(told: @escaping @MainActor @Sendable (Notice?) -> Void = { _ in }) {
        let inbox = inbox
        let shares = shares
        keep(quietWhenNothing: true, told: told) { try Self.take(inbox, into: shares) }
    }

    func paste(_ texts: [String]) {
        let shares = shares
        let text = texts.joined(separator: "\n")
        keep(quietWhenNothing: false) { try shares.keep(origin: Origin(type: .manual), text: text, files: []) }
    }

    /// The user agreed to drop the refused Capture asked about, with its files no other Capture holds (P12).
    func discard(_ asked: CaptureOutbox.Refused) {
        let captures = captures
        seen()
        work.perform({ try captures.discardRejected(asked) }, then: { result in
            // Said of the row as it is by then.
            switch result {
            case .success(.changed): self.reload { self.left(asked.captureID) }
            case .success: self.reload()
            case .failure(let error): self.reload { self.left(asked.captureID, why: "\(error)") }
            }
        })
    }

    /// The user leaves the screen: what a row said there and was seen is not said again on return.
    func seen() {
        if case .notDropped = notice { notice = nil }
    }

    private func left(_ id: String, why: String? = nil) {
        let left = Notice.notDropped(id: id, why: why)
        notice = left
        if let text = CaptureView.left(id, left) { announcer.tell(text, once: UUID()) }
    }

    /// A day picked in the import sheet, as the date of that day in Asia/Seoul.
    nonisolated static func localDay(_ date: Date) -> LocalDay? {
        var calendar = Calendar(identifier: .gregorian)
        guard let zone = TimeZone(identifier: displayZone) else { return nil }
        calendar.timeZone = zone
        let parts = calendar.dateComponents([.year, .month, .day], from: date)
        guard let year = parts.year, let month = parts.month, let day = parts.day,
              let date = CalendarDate(year: year, month: month, day: day) else { return nil }
        return LocalDay(date: date, tz: displayZone)
    }

    /// The lecture the import sheet chose: the course's session on the day picked, as that day is in Asia/Seoul; none
    /// for "Inbox에만" (an empty course).
    nonisolated static func lecture(course: String, on day: Date) -> Shares.Lecture? {
        guard !course.isEmpty else { return nil }
        return localDay(day).map { Shares.Lecture(courseID: course, day: $0) }
    }

    /// The copy runs in time the system gives the app, so leaving the app during a large copy does not cut it.
    private func keep(
        quietWhenNothing: Bool, told: @escaping @MainActor @Sendable (Notice?) -> Void = { _ in },
        _ making: @escaping @Sendable () throws -> String?
    ) {
        let held = AskedTime(time)
        work.perform(making, then: { result in
            held.end()
            let notice: Notice? = switch result {
            case .success(nil): quietWhenNothing ? nil : .nothing
            case .success: .kept
            case .failure(let error) where error is Folder: .folder
            case .failure(let error): .failed("\(error)")
            }
            if let notice { self.notice = notice }
            told(notice)
            self.reload()
        })
    }

    nonisolated private static let taking = NSLock()

    /// Each file in inbox made a Capture of its own, then deleted; one at a time across calls, so none is taken twice.
    /// An entry that fails does not hold back the rest: a folder, which can never be taken, is deleted; any other stays
    /// for a later launch. Once every entry has been tried, a failure that leaves its file is thrown, so the notice says
    /// what will be tried again; a folder's only when folders alone failed.
    nonisolated private static func take(_ inbox: URL, into shares: Shares) throws -> String? {
        taking.lock()
        defer { taking.unlock() }
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: inbox.path) else { return nil }
        var last: String?
        var staying: (any Error)?
        var folder: (any Error)?
        for name in names.sorted() where !name.hasPrefix(".") {
            let file = inbox.appending(path: name, directoryHint: .notDirectory)
            do {
                last = try shares.keep(origin: Origin(type: .share), text: nil, files: [shared(file)]) ?? last
                try? FileManager.default.removeItem(at: file)
            } catch {
                if error is Folder {
                    try? FileManager.default.removeItem(at: file)
                    folder = error
                } else {
                    staying = error
                }
            }
        }
        if let failure = staying ?? folder { throw failure }
        return last
    }

    nonisolated static func shared(_ url: URL) -> Shares.Shared {
        Shares.Shared(
            read: { copy in try read(url, copy) }, filename: url.lastPathComponent,
            mime: UTType(filenameExtension: url.pathExtension)?.preferredMIMEType
        )
    }

    /// Reads url inside its security scope, coordinated with whoever else writes it, without asking it to save its
    /// changes first; a folder is refused.
    nonisolated private static func read(_ url: URL, _ copy: (InputStream) throws -> Void) throws {
        let scoped = url.startAccessingSecurityScopedResource()
        defer {
            if scoped { url.stopAccessingSecurityScopedResource() }
        }
        if (try? url.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true { throw Folder() }
        var coordination: NSError?
        var failure: (any Error)?
        NSFileCoordinator().coordinate(readingItemAt: url, options: .withoutChanges, error: &coordination) { readable in
            do {
                guard let source = InputStream(url: readable) else {
                    throw StoreError.refused("cannot read \(readable.lastPathComponent)")
                }
                try copy(source)
            } catch {
                failure = error
            }
        }
        if let error = coordination ?? failure { throw error }
    }
}

/// What the screen reads in one go.
private struct Shown: Sendable {
    let rows: [CaptureOutbox.Listed]
    let courses: [Campus.Course]
}
