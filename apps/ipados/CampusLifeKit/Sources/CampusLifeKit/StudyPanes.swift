/// Where the detail of a window puts its two panes, the document open and the screen chosen in the sidebar (#178 decisions
/// 1 to 4). It keeps no state: what is open and how it stands is the window's (ViewerWindow), and the views draw the answer.
public struct StudyPanes: Sendable, Hashable {
    public enum Pane: Sendable, Hashable, CaseIterable {
        case document
        case screen
    }

    /// How the document open stands to the screen.
    public enum Stand: Sendable, Hashable {
        /// Beside the screen, and before it where there is room for one.
        case beside
        /// Beside the screen, and behind it where there is room for one.
        case behind
        /// Without the screen, also where there is room for both.
        case alone
    }

    public struct Place: Sendable, Hashable {
        /// From the leading edge of the detail.
        public let x: Double
        public let width: Double
        /// Whether it is on the screen. One that is not keeps its content and a width.
        public let isShown: Bool
    }

    /// From the leading edge (decision 2).
    public static let order: [Pane] = [.document, .screen]

    public let document: Place
    public let screen: Place
    /// Whether the detail is wide enough for both, shown or not.
    public let fitsTwo: Bool

    public var isSplit: Bool { document.isShown && screen.isShown }

    public subscript(pane: Pane) -> Place {
        switch pane {
        case .document: document
        case .screen: screen
        }
    }

    /// Of a detail width wide. largeText: the size of the text is one of the accessibility sizes. document: nil while
    /// nothing is open.
    public static func of(width: Double, largeText: Bool, document stand: Stand?) -> StudyPanes {
        let fitsTwo = width >= (largeText ? 1100 : 760)
        // No window is narrower: SwiftUI asks with 0 before it knows, and a PDF laid out at 0 loses its page.
        let whole = max(width, 320)
        let screen = min(max((width * 0.36).rounded(), 340), 440)
        func beside(_ pane: Pane, isShown: Bool) -> Place {
            func room(_ pane: Pane) -> Double { pane == .screen ? screen : width - screen }
            return Place(x: order.prefix { $0 != pane }.map(room).reduce(0, +), width: room(pane), isShown: isShown)
        }
        if fitsTwo, stand == .beside || stand == .behind {
            return StudyPanes(document: beside(.document, isShown: true), screen: beside(.screen, isShown: true), fitsTwo: true)
        }
        let showsDocument = stand == .beside || stand == .alone
        return StudyPanes(
            document: Place(x: 0, width: whole, isShown: showsDocument),
            screen: showsDocument && fitsTwo ? beside(.screen, isShown: false) : Place(x: 0, width: whole, isShown: !showsDocument),
            fitsTwo: fitsTwo
        )
    }
}
