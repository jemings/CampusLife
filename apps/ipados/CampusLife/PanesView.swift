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
    /// Whether the user went back from the screen to the sidebar of a compact window.
    let isScreenLeft: Bool
    /// nil in a compact window, where the bar of the screen leads to the sidebar.
    let toSidebar: (() -> Void)?
    @ViewBuilder let columns: Columns
    /// Given what shows the sidebar where the document has to offer it.
    @ViewBuilder let document: (StudyPanes, (() -> Void)?) -> Document
    /// Under the screen while the document is behind it.
    @ViewBuilder let behind: Behind
    @StateObject private var detail = Detail()
    @State private var behindHeight: CGFloat = 0
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(\.horizontalSizeClass) private var width

    @MainActor private final class Detail: ObservableObject {
        @Published var room = DetailRoom()
    }

    var body: some View {
        let panes = StudyPanes.of(width: detail.room.width, largeText: textSize.isAccessibilitySize, document: stand)
        let isBehind = stand != nil && !panes.document.isShown
        columns
            .environment(\.pane, ScreenPane(
                panes: panes, isCompact: width == .compact, isLeft: width == .compact && isScreenLeft, under: isBehind ? behindHeight : 0,
                measured: { if detail.room != $0 { detail.room = $0 } }
            ))
            .overlay {
                GeometryReader { window in
                    let frame = window.frame(in: .global)
                    let (left, top) = (detail.room.left - frame.minX, max(0, detail.room.top - frame.minY))
                    ZStack(alignment: .topLeading) {
                        document(panes, panes.screen.isShown || left > 0 ? nil : toSidebar)
                            .frame(width: panes.document.width, height: max(320, window.size.height - top))
                            .overlay(alignment: .trailing) { if panes.isSplit { Color(uiColor: .separator).frame(width: 1).ignoresSafeArea() } }
                            .shown(panes.document.isShown).disabled(!panes.document.isShown)
                            .padding(.leading, left + panes.document.x).padding(.top, top)
                        if isBehind {
                            behind
                                .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { behindHeight = $0 }
                                .frame(width: panes.screen.width, height: window.size.height, alignment: .bottom)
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
    /// Whether the window has the sidebar in the place of the screen and not beside it. A column has a size class of its own.
    let isCompact: Bool
    /// Whether the sidebar is there now.
    let isLeft: Bool
    /// How high what stands under the screen is.
    let under: CGFloat
    let measured: @MainActor (DetailRoom) -> Void
}

extension EnvironmentValues {
    /// nil in what is in no window of the app's.
    @Entry var pane: ScreenPane?

    /// Whether the user has the screen before them: what it draws behind the document, under the sidebar of a compact window
    /// or while the app is behind, nobody saw.
    var isScreenSeen: Bool { scenePhase == .active && pane?.panes.screen.isShown != false && pane?.isLeft != true }
}

extension View {
    /// On each page of the NavigationStack of a screen, its root and what is pushed. title: how the page has its title where
    /// the screen is alone.
    func pageOfTheScreen(title: NavigationBarItem.TitleDisplayMode = .automatic) -> some View { modifier(PageOfTheScreen(title: title)) }

    /// On the sidebar, which in a compact window is a page in the place of the screen, and as that behind the document.
    func pageOfTheSidebar() -> some View { modifier(PageOfTheSidebar()) }

    /// What is not shown keeps its size, and offers nothing to a touch or VoiceOver. A key it can still have.
    fileprivate func shown(_ isShown: Bool) -> some View {
        opacity(isShown ? 1 : 0).allowsHitTesting(isShown).accessibilityHidden(!isShown)
    }
}

private struct PageOfTheSidebar: ViewModifier {
    @Environment(\.pane) private var pane

    func body(content: Content) -> some View {
        let isCompact = pane?.isCompact == true, isShown = !isCompact || pane?.panes.screen.isShown != false
        content
            .safeAreaPadding(.bottom, isCompact ? pane?.under ?? 0 : 0)
            .shown(isShown)
            .background { Keys(areTaken: isShown) }
            .modifier(Measured(isAsked: isCompact))
            .toolbar(isShown ? .automatic : .hidden, for: .navigationBar)
    }
}

/// The page tells the panes the room it has, while it is asked and before the user or the document.
private struct Measured: ViewModifier {
    let isAsked: Bool
    @Environment(\.pane) private var pane
    @State private var room = DetailRoom()

    func body(content: Content) -> some View {
        content
            // Behind the page and not on it: on it, no sheet of the page opened by a state its body does not read comes up.
            .background {
                Color.clear.onGeometryChange(for: DetailRoom.self) { page in
                    DetailRoom(left: page.safeAreaInsets.leading, top: page.safeAreaInsets.top, width: page.size.width)
                } action: { now in
                    room = now
                    tell()
                }
            }
            // Back from a page pushed over it, which told of itself.
            .onAppear { tell() }
            .onChange(of: isAsked) { tell() }
    }

    private func tell() {
        if isAsked, room != DetailRoom() { pane?.measured(room) }
    }
}

private struct PageOfTheScreen: ViewModifier {
    let title: NavigationBarItem.TitleDisplayMode
    @Environment(\.pane) private var pane

    func body(content: Content) -> some View {
        let panes = pane?.panes, isShown = panes?.screen.isShown != false
        content
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .safeAreaPadding(.leading, panes?.screen.x ?? 0)
            .safeAreaPadding(.bottom, pane?.under ?? 0)
            .shown(isShown)
            .background { Keys(areTaken: isShown) }
            .modifier(Measured(isAsked: true))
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
                view.enclosingController?.navigationController?.navigationBar.sizeToFit()
            }
        }
    }
}

/// A page that is not shown takes no key. It is not `disabled` for that: a sheet, an alert or a question it presents is
/// before the user whatever is before the page, and would be disabled with it.
private struct Keys: UIViewRepresentable {
    let areTaken: Bool

    final class Gate: UIView {
        /// The gates that hold a page off, as SwiftUI may have two under one controller while a page takes another's place.
        private static let closed = NSHashTable<Gate>.weakObjects()

        var isOpen = true { didSet { apply() } }
        /// The view this one switched off, to give back whatever became of the page meanwhile.
        private weak var held: UIView?

        init() {
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            // The Tab key takes SwiftUI to a field of the page whatever the page's view allows.
            for name in [UITextField.textDidBeginEditingNotification, UITextView.textDidBeginEditingNotification] {
                NotificationCenter.default.addObserver(self, selector: #selector(began(_:)), name: name, object: nil)
            }
        }

        @available(*, unavailable) required init?(coder: NSCoder) { fatalError("not from a nib") }

        override func didMoveToWindow() {
            super.didMoveToWindow()
            apply()
        }

        private var page: UIView? { window == nil ? nil : enclosingController?.viewIfLoaded }

        private func apply() {
            let asked = isOpen ? nil : page, before = held
            guard asked !== before else { return }
            held = asked
            if asked == nil { Gate.closed.remove(self) } else { Gate.closed.add(self) }
            if let before, !Gate.closed.allObjects.contains(where: { $0.held === before }) { before.isUserInteractionEnabled = true }
            guard let asked else { return }
            asked.isUserInteractionEnabled = false
            endInput()
        }

        @objc private func began(_ note: Notification) {
            guard !isOpen, let page, (note.object as? UIView)?.isDescendant(of: page) == true else { return }
            endInput()
        }

        /// Not at once: SwiftUI may be updating the page, whose focus is a state of it, and a field that begins cannot end.
        private func endInput() {
            DispatchQueue.main.async { if !self.isOpen { self.page?.endEditing(true) } }
        }
    }

    func makeUIView(context: Context) -> Gate { Gate() }

    func updateUIView(_ view: Gate, context: Context) { view.isOpen = areTaken }
}

private extension UIView {
    /// Of a view in a page of a NavigationStack, the controller of that page alone.
    var enclosingController: UIViewController? {
        sequence(first: self as UIResponder, next: \.next).lazy.compactMap { $0 as? UIViewController }.first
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
