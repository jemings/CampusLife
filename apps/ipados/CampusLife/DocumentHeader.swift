import CampusLifeKit
import PDFKit
import SwiftUI

/// The row over the document in its pane: its name and all that is done with it. The document has no NavigationStack, whose
/// bar would be one with the bar of the screen beside it (#178 decision 1).
///
/// What the width has no room for is in a menu, and the row is as high whatever is in it: the page under it does not move as
/// the pen comes and goes.
struct DocumentHeader: View {
    @ObservedObject var viewer: ViewerScreen
    let session: MaterialsModel.Session
    let panes: StudyPanes
    /// Shows the sidebar; nil while it is there, or while the bar of the screen offers it.
    let toSidebar: (() -> Void)?
    let close: () -> Void
    @Environment(\.dynamicTypeSize) private var textSize

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if let written {
                Following(object: written.ink) { row(Pen(ink: $0, document: written.document)) }
            } else {
                row(nil)
            }
            if textSize.isAccessibilitySize { title.lineLimit(2).padding(.bottom, 8) }
        }
        .padding(.horizontal)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.bar)
        .overlay(alignment: .bottom) { Divider() }
    }

    /// Draws again as object changes.
    private struct Following<Object: ObservableObject, Content: View>: View {
        @ObservedObject var object: Object
        @ViewBuilder let content: (Object) -> Content

        var body: some View { content(object) }
    }

    /// The PDF drawn now, which is written on.
    private var written: (ink: InkScreen, document: PDFDocument)? {
        guard case .showing = session.step, !session.showsText, viewer.playback == nil, let ink = viewer.ink, let document = viewer.document
        else { return nil }
        return (ink, document)
    }

    private var hasText: Bool {
        if case .shelved = session.subject { return session.step != .purged }
        return false
    }

    private var title: some View {
        Text(session.subject.name ?? "이름 없는 파일").font(.headline).truncationMode(.middle)
            .accessibilityAddTraits(.isHeader)
            .accessibilityIdentifier("panes.title")
    }

    // MARK: the row

    /// What stands in the row itself; the rest is in its menu.
    private struct Room {
        var words = true
        var kind = true
        var matters = true
        var pen = true
        var way = true
    }

    private func row(_ pen: Pen?) -> some View {
        ViewThatFits(in: .horizontal) {
            row(pen, Room())
            row(pen, Room(kind: false, matters: false))
            row(pen, Room(words: false, kind: false, matters: false))
            row(pen, Room(words: false, kind: false, matters: false, pen: false, way: false))
        }
    }

    private func row(_ pen: Pen?, _ room: Room) -> some View {
        HStack(spacing: 8) {
            if let toSidebar {
                Button("사이드바 보기", systemImage: "sidebar.leading", action: toSidebar).accessibilityIdentifier("panes.sidebar").modifier(Target())
            }
            if room.words {
                Button("닫기", action: close).modifier(Target())
            } else {
                Button("닫기", systemImage: "xmark", action: close).modifier(Target())
            }
            if room.way { way.modifier(Target()) }
            if textSize.isAccessibilitySize {
                Spacer(minLength: 0)
            } else {
                title.lineLimit(1).frame(minWidth: 80, idealWidth: 120, maxWidth: .infinity)
            }
            if room.kind, hasText { kind.pickerStyle(.segmented).fixedSize() }
            if let pen {
                if room.matters, pen.hasMatters { pen.matters.modifier(Target()) }
                if room.pen { pen.button(inWords: room.words).modifier(Target()) }
            }
            if !room.way || (!room.kind && hasText) || (!room.matters && pen?.hasMatters == true) {
                Menu("더 보기", systemImage: "ellipsis.circle") {
                    if !room.way { way }
                    if !room.pen { pen?.button(inWords: true) }
                    if !room.matters { pen?.matters }
                    if !room.kind, hasText { kind }
                }
                .modifier(Target())
                .accessibilityIdentifier("panes.more")
            }
        }
        .labelStyle(.iconOnly)
    }

    /// Room for a finger.
    private struct Target: ViewModifier {
        func body(content: Content) -> some View { content.fixedSize().frame(minWidth: 44, minHeight: 52).contentShape(Rectangle()) }
    }

    /// To the document alone, and from there back to both or, where there is room for one, to the screen.
    @ViewBuilder private var way: some View {
        if panes.isSplit {
            Button("문서만 보기", systemImage: "arrow.up.left.and.arrow.down.right") { viewer.showAlone(true) }
                .accessibilityIdentifier("panes.alone")
        } else if panes.fitsTwo {
            Button("나란히 보기", systemImage: "rectangle.split.2x1") { viewer.showAlone(false) }
                .accessibilityIdentifier("panes.both")
        } else {
            Button("화면으로", systemImage: "chevron.backward") { viewer.showScreen() }
                .accessibilityIdentifier("panes.screen")
        }
    }

    private var kind: some View {
        Picker("보기", selection: Binding(get: { session.showsText }, set: { viewer.show(text: $0) })) {
            Text("문서").tag(false)
            Text("텍스트").tag(true)
        }
    }
}

/// What the header offers of the handwriting.
@MainActor private struct Pen {
    let ink: InkScreen
    let document: PDFDocument

    var hasMatters: Bool {
        ink.pages[ink.number].map { $0.conflicts + $0.refused + $0.others + $0.pickable > 0 } == true
    }

    @ViewBuilder var matters: some View {
        if hasMatters {
            Button("이 쪽의 필기", systemImage: "square.3.layers.3d") { ink.openMatters(on: paper) }
                .accessibilityIdentifier("ink.matters")
        }
    }

    @ViewBuilder func button(inWords: Bool) -> some View {
        if ink.mode == .writing {
            if inWords {
                Button("필기 마침") { ink.stop() }.accessibilityIdentifier("ink.stop")
            } else {
                Button("필기 마침", systemImage: "checkmark") { ink.stop() }.accessibilityIdentifier("ink.stop")
            }
        } else {
            Button("필기", systemImage: "pencil.tip.crop.circle") { ink.write() }.accessibilityIdentifier("ink.write")
        }
    }

    private var paper: UIImage? {
        document.page(at: Int(ink.number) - 1).map { $0.thumbnail(of: CGSize(width: 900, height: 900), for: .cropBox) }
    }
}
