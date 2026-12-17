import CampusLifeKit
import Combine
import Foundation
import Wire

/// "수집" (#16 PR6 P13): the latest Captures with their transfer, and the ways in: files imported, a file another app
/// opened in this one, text pasted (P10).
@MainActor
final class CaptureScreen: ObservableObject {
    enum Notice: Equatable {
        case kept
        /// Nothing came: blank text, or no file.
        case nothing
        /// A folder was picked; only files are taken.
        case folder
        case failed(String)
    }

    @Published private(set) var rows: [CaptureOutbox.Listed] = []
    @Published private(set) var courses: [Campus.Course] = []
    @Published private(set) var notice: Notice?

    init(parts: Parts, inbox: URL, time: any BackgroundTime, run: @escaping @Sendable (@escaping @Sendable () -> Void) -> Void) {}

    func reload() {}

    /// The import function: the file picker's answer, and a UI test's synthetic file, come here.
    func importFiles(_ urls: [URL], into lecture: Shares.Lecture?) {}

    /// "Open in": each file the system put in the Inbox folder is a Capture of its own, and leaves the folder.
    func takeInbox() {}

    func paste(_ texts: [String]) {}

    func discard(_ id: String) {}
}
