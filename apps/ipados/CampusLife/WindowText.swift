import CampusLifeKit
import SwiftUI

/// What one window does with a screen that comes to it while text is typed there (#176 decision 3). The note's editors,
/// the accept editor, a conflict's "새로 쓰기", the edits of an Item's due time and reminders and the form of a new Item join
/// with keepsText(_:), a capture's title and the Hub's address with keepsText(while:); the window asks nothing else. While
/// one of them is changed a tapped reminder's Item waits, and a file another app opened here is taken in without moving the
/// window.
@MainActor
final class WindowText: ObservableObject {
    @Published private(set) var unsaved = UnsavedText()
    /// How taking in the file opened here meanwhile went, until the text is gone.
    @Published private(set) var received: CaptureScreen.Notice?
    let routes: ItemRoutes
    private let announcer: Announcer

    init(routes: ItemRoutes, announcer: Announcer) {
        self.routes = routes
        self.announcer = announcer
    }

    /// The user changed the text of editor.
    func changed(_ editor: UUID) { unsaved.changed(editor) }

    /// editor closed, its text saved or thrown away.
    func closed(_ editor: UUID) {
        unsaved.closed(editor)
        if unsaved.isEmpty { received = nil }
    }

    /// The Item this window opens now, if it is in front, has no unsaved text and no other window took it. One that waits
    /// for the text of a window in front is told.
    func take(inFront: Bool) -> String? {
        let itemID = routes.take(inFront: inFront, over: unsaved)
        if itemID == nil, inFront { tellWhatWaits() }
        return itemID
    }

    /// Once the other windows had their turn: the Item does not wait if one of them opens it.
    private func tellWhatWaits() {
        let route = routes.route
        guard route.waiting != nil else { return }
        Task {
            if routes.route == route { announcer.tell(Self.waiting, once: route) }
        }
    }

    /// Takes in the file at url that another app opened in this window; false when the window stays where it is.
    func open(_ url: URL, with services: AppServices) -> Bool {
        services.opened(url) { [weak self] notice in
            guard let self, !self.unsaved.isEmpty else { return }
            self.received = notice
            if let notice { self.announcer.tell(Self.text(notice), once: UUID()) }
        }
        return unsaved.isEmpty
    }

    static let waiting = "알림의 항목이 기다립니다. 저장하거나 버리면 엽니다."

    static func text(_ received: CaptureScreen.Notice) -> String {
        received == .kept ? "다른 앱에서 연 파일을 담았습니다. \"수집\"에 있습니다." : "다른 앱에서 연 파일: \(CaptureView.text(received))"
    }
}

extension View {
    /// Joins an editor to its window: typed while its text differs from what it opened with. From the first change until
    /// the editor closes the window stays with it, a text cleared to be typed again too, and shows what waits for it. So it does
    /// until another screen takes the place of a note's editor, which keeps its text.
    func keepsText(_ typed: Bool) -> some View { modifier(KeptText(typed: typed, closes: true)) }

    /// Joins an input that no editor closes over, as a title in the Inbox: the window stays with it for as long as typed
    /// says that something is.
    func keepsText(while typed: Bool) -> some View { modifier(KeptText(typed: typed, closes: false)) }
}

private struct KeptText: ViewModifier {
    let typed: Bool
    /// The text is over as this closes, not as typed ends.
    let closes: Bool
    @EnvironmentObject private var window: WindowText
    @State private var editor = UUID()

    func body(content: Content) -> some View {
        content
            .onChange(of: typed, initial: true) { _, typed in
                if typed { window.changed(editor) } else if !closes { window.closed(editor) }
            }
            .onDisappear { window.closed(editor) }
            .safeAreaInset(edge: .bottom) {
                WaitingLines(window: window, routes: window.routes)
            }
    }
}

/// What came to a window that stays with the text typed in it.
struct WaitingLines: View {
    @ObservedObject var window: WindowText
    @ObservedObject var routes: ItemRoutes

    var body: some View {
        if !window.unsaved.isEmpty, routes.route.waiting != nil || window.received != nil {
            VStack(alignment: .leading) {
                if routes.route.waiting != nil {
                    HStack {
                        Text(WindowText.waiting)
                            .accessibilityIdentifier("window.waiting")
                        Spacer()
                        Button("열지 않기") { routes.drop() }
                            .accessibilityIdentifier("window.decline")
                    }
                }
                if let received = window.received {
                    Text(WindowText.text(received))
                        .accessibilityIdentifier("window.received")
                }
            }
            .padding()
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.bar)
        }
    }
}
