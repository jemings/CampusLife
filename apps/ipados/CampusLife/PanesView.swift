import CampusLifeKit
import SwiftUI

/// A window: its sidebar and screen, and the document open, where StudyPanes puts them in the detail (#178).
///
/// The document is over the NavigationSplitView and not in its detail: the NavigationStack of a screen is one with the
/// column's, so what it pushes covers all that is in the column. The pages of the screen keep clear of the document instead
/// (pageOfTheScreen). Each has one place here whatever is shown, so neither is made anew as the panes come, go or change
/// width.
///
/// The bar of the column is the screen's. It goes where the document has the whole detail, and with it the system's button
/// that shows the sidebar, which the document then offers.
struct PanesView<Columns: View, Document: View, Behind: View>: View {
    /// How the document stands; nil while nothing is open.
    let stand: StudyPanes.Stand?
    /// Whether the window has room for one column and shows the sidebar in it.
    let isSidebarAlone: Bool
    let toSidebar: () -> Void
    @ViewBuilder let columns: Columns
    /// Given what shows the sidebar where the document has to offer it.
    @ViewBuilder let document: (StudyPanes, (() -> Void)?) -> Document
    /// Under the screen while the document is behind it.
    @ViewBuilder let behind: Behind
    @StateObject private var detail = Detail()
    @State private var behindHeight: CGFloat = 0
    @Environment(\.dynamicTypeSize) private var textSize

    @MainActor private final class Detail: ObservableObject {
        @Published var room = DetailRoom()
    }

    var body: some View {
        let panes = StudyPanes.of(width: detail.room.width, largeText: textSize.isAccessibilitySize, document: stand)
        let isBehind = stand != nil && !panes.document.isShown
        columns
            .environment(\.pane, ScreenPane(panes: panes, under: isBehind ? behindHeight : 0, measured: { if detail.room != $0 { detail.room = $0 } }))
            .overlay {
                GeometryReader { window in
                    let frame = window.frame(in: .global)
                    let (left, top) = (detail.room.left - frame.minX, max(0, detail.room.top - frame.minY))
                    ZStack(alignment: .topLeading) {
                        document(panes, panes.screen.isShown || left > 0 ? nil : toSidebar)
                            .frame(width: panes.document.width, height: max(320, window.size.height - top))
                            .overlay(alignment: .trailing) { if panes.isSplit { Color(uiColor: .separator).frame(width: 1).ignoresSafeArea() } }
                            .shown(panes.document.isShown && !isSidebarAlone)
                            .padding(.leading, left + panes.document.x).padding(.top, top)
                        if isBehind {
                            behind
                                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { behindHeight = $0 }
                                .frame(width: panes.screen.width, height: window.size.height, alignment: .bottom)
                                .shown(!isSidebarAlone)
                                .padding(.leading, left + panes.screen.x)
                        }
                    }
                }
                // The page does not move as a keyboard comes up for the screen.
                .ignoresSafeArea(.keyboard)
            }
    }
}

/// The part of the window the detail has to itself, beside the sidebar and under the bar, as the page shown there tells: the
/// column goes under both.
struct DetailRoom: Equatable {
    var left: CGFloat = 0
    var top: CGFloat = 0
    var width: CGFloat = 0
}

/// What the pages of the screen know of the panes.
struct ScreenPane {
    let panes: StudyPanes
    /// How high what stands under the screen is.
    let under: CGFloat
    let measured: @MainActor (DetailRoom) -> Void
}

extension EnvironmentValues {
    /// nil in what is in no window of the app's.
    @Entry var pane: ScreenPane?
}

extension View {
    /// On each page of the NavigationStack of a screen, its root and what is pushed. title: how the page has its title where
    /// the screen is alone.
    func pageOfTheScreen(title: NavigationBarItem.TitleDisplayMode = .automatic) -> some View { modifier(PageOfTheScreen(title: title)) }

    /// What is not shown keeps its size, and offers nothing to a touch, a key or VoiceOver.
    fileprivate func shown(_ isShown: Bool) -> some View {
        opacity(isShown ? 1 : 0).disabled(!isShown).allowsHitTesting(isShown).accessibilityHidden(!isShown)
    }
}

private struct PageOfTheScreen: ViewModifier {
    let title: NavigationBarItem.TitleDisplayMode
    @Environment(\.pane) private var pane
    @State private var room = DetailRoom()

    func body(content: Content) -> some View {
        let panes = pane?.panes, isShown = panes?.screen.isShown != false
        content
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .safeAreaPadding(.leading, panes?.screen.x ?? 0)
            .safeAreaPadding(.bottom, pane?.under ?? 0)
            .shown(isShown)
            // Behind the page and not on it: on it, no sheet of the page opened by a state its body does not read comes up.
            .background {
                Color.clear.onGeometryChange(for: DetailRoom.self) { page in
                    DetailRoom(left: page.safeAreaInsets.leading, top: page.safeAreaInsets.top, width: page.size.width)
                } action: { now in
                    room = now
                    pane?.measured(now)
                }
            }
            // Back from a page pushed over it, which told of itself.
            .onAppear { if room != DetailRoom() { pane?.measured(room) } }
            // The bar goes over both panes, and a large title would stand over the document.
            .navigationBarTitleDisplayMode(panes?.isSplit == true ? .inline : title)
            .toolbar(isShown ? .automatic : .hidden, for: .navigationBar)
            .background { LargeTitle(isAsked: panes?.isSplit != true && title != .inline) }
    }

    /// Opens the bar for its large title again once it may be large: UIKit leaves it small until the page is scrolled.
    private struct LargeTitle: UIViewRepresentable {
        let isAsked: Bool

        final class Coordinator { var wasAsked = true }

        func makeCoordinator() -> Coordinator { Coordinator() }

        func makeUIView(context: Context) -> UIView {
            let view = UIView()
            view.isUserInteractionEnabled = false
            return view
        }

        func updateUIView(_ view: UIView, context: Context) {
            defer { context.coordinator.wasAsked = isAsked }
            guard isAsked, !context.coordinator.wasAsked else { return }
            DispatchQueue.main.async {
                let page = sequence(first: view as UIResponder, next: \.next).lazy.compactMap { $0 as? UIViewController }.first
                page?.navigationController?.navigationBar.sizeToFit()
            }
        }
    }
}

/// Under a screen that is before the document: what is behind it, and the way there. Of one the Hub purged it says so, as
/// the user is here and not there.
struct BehindBar: View {
    let session: MaterialsModel.Session
    let toDocument: () -> Void
    let close: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(session.subject.name ?? "이름 없는 파일").lineLimit(1)
                if session.step == .purged {
                    Text("\(MaterialViewer.purged). \(MaterialViewer.whyPurged)").font(.caption).foregroundStyle(.secondary)
                        .accessibilityIdentifier("panes.purged")
                }
            }
            Spacer()
            if session.step == .purged {
                Button("닫기", action: close).accessibilityIdentifier("panes.close")
            } else {
                Button("문서로", action: toDocument).accessibilityIdentifier("panes.document")
            }
        }
        .padding(.horizontal)
        .padding(.vertical, 10)
        .background(.bar)
        .overlay(alignment: .top) { Divider() }
    }
}
