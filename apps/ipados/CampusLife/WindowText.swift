import CampusLifeKit
import SwiftUI

/// What one window does with a screen that comes to it while text is typed there (#176 decision 3). Every editor whose
/// typed text goes when its screen is left joins with keepsText(_:); the window asks nothing else. While there is such
/// text a tapped reminder's Item waits, and a file another app opened here is taken in without moving the window.
@MainActor
final class WindowText: ObservableObject {
    @Published private(set) var unsaved = UnsavedText()
    /// How taking in the file opened here meanwhile went, until the text is gone.
    @Published private(set) var received: CaptureScreen.Notice?
    let routes: ItemRoutes

    init(routes: ItemRoutes) {
        self.routes = routes
    }

    /// editor has typed text not saved, or has none any more.
    func set(_ editor: UUID, typed: Bool) {
        unsaved.set(editor, typed: typed)
        if unsaved.isEmpty { received = nil }
    }

    /// The Item this window opens now, if it is in front, has no unsaved text and no other window took it.
    func take(inFront: Bool) -> String? { routes.take(inFront: inFront, over: unsaved) }

    /// Takes in the file at url that another app opened in this window; false when the window stays where it is.
    func open(_ url: URL, with services: AppServices) -> Bool {
        services.opened(url) { [weak self] notice in
            guard let self, !self.unsaved.isEmpty else { return }
            self.received = notice
        }
        return unsaved.isEmpty
    }
}

extension View {
    /// Joins an editor to its window: typed while it has text that is not saved and that leaving would lose. With it the
    /// editor shows what waits for the text.
    func keepsText(_ typed: Bool) -> some View { modifier(KeptText(typed: typed)) }
}

private struct KeptText: ViewModifier {
    let typed: Bool
    @EnvironmentObject private var window: WindowText
    @State private var editor = UUID()

    func body(content: Content) -> some View {
        content
            .onAppear { window.set(editor, typed: typed) }
            .onChange(of: typed) { _, typed in window.set(editor, typed: typed) }
            .onDisappear { window.set(editor, typed: false) }
            .safeAreaInset(edge: .bottom) {
                if typed { WaitingLines(window: window, routes: window.routes) }
            }
    }
}

/// What came to a window that stays with the text typed in it.
private struct WaitingLines: View {
    @ObservedObject var window: WindowText
    @ObservedObject var routes: ItemRoutes

    var body: some View {
        if routes.route.waiting != nil || window.received != nil {
            VStack(alignment: .leading) {
                if routes.route.waiting != nil {
                    HStack {
                        Text("알림의 항목이 기다립니다. 저장하거나 버리면 엽니다.")
                            .accessibilityIdentifier("window.waiting")
                        Spacer()
                        Button("열지 않기") { routes.drop() }
                            .accessibilityIdentifier("window.decline")
                    }
                }
                if let received = window.received {
                    Text(Self.text(received))
                        .accessibilityIdentifier("window.received")
                }
            }
            .padding()
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.bar)
        }
    }

    private static func text(_ received: CaptureScreen.Notice) -> String {
        received == .kept ? "다른 앱에서 연 파일을 담았습니다. \"수집\"에 있습니다." : "다른 앱에서 연 파일: \(CaptureView.text(received))"
    }
}
