import CampusLifeKit
import PDFKit
import SwiftUI

/// The PDFKit page a document or a citation opens at (#16 decisions 11 and 12). overlay is the hook the annotation
/// layers of #17 draw through, over the page and never into the file (decision 16).
enum PDFPane {
    @MainActor static func view(document: PDFDocument, page: Int, overlay: (any PDFPageOverlayViewProvider)?) -> PDFView {
        let view = PagesView(frame: CGRect(x: 0, y: 0, width: 768, height: 1024))
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.displayDirection = .vertical
        view.pageOverlayViewProvider = overlay
        view.accessibilityIdentifier = "pdf-pane"
        view.document = document
        view.layoutDocumentView()
        go(view, to: page)
        return view
    }

    /// Shows page, counted from 0; a page past the end shows the last.
    @MainActor static func go(_ view: PDFView, to page: Int) {
        guard let document = view.document, document.pageCount > 0,
              let target = document.page(at: min(max(0, page), document.pageCount - 1))
        else { return }
        view.go(to: target)
        (view as? PagesView)?.asked = target
    }
}

/// Goes to the page asked for once more as it is laid out in its window: PDFKit lays the pages out anew for the size it gets
/// there, and what was the top of the page is not any more.
private final class PagesView: PDFView {
    var asked: PDFPage? {
        didSet { if asked != nil { setNeedsLayout() } }
    }

    // The PDF has the input whenever nobody types (#178 decision 9). PDFKit asks for it as it is made, and UIKit gives it to a
    // view that asked before it was in a window once it is, from under whoever types beside the document: that is taken back,
    // and given once the typing ends. Where nobody had the input as "이 쪽의 필기" came up, UIKit took it from the canvas once
    // that sheet was gone (#280).

    override func willMove(toWindow new: UIWindow?) {
        super.willMove(toWindow: new)
        if window == nil, new?.hasInput() == true { takeBack(self) }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        for name in [UITextField.textDidEndEditingNotification, UITextView.textDidEndEditingNotification] {
            NotificationCenter.default.addObserver(self, selector: #selector(typingEnded), name: name, object: nil)
        }
    }

    @available(*, unavailable) required init?(coder: NSCoder) { fatalError("not from a nib") }

    private func takeBack(_ view: UIView) {
        view.resignFirstResponder()
        view.subviews.forEach(takeBack)
    }

    /// Not at once: another field may take over.
    @objc private func typingEnded() {
        DispatchQueue.main.async { [weak self] in
            guard let self, let window, !window.hasInput(), isBeforeTheUser(in: window) else { return }
            documentView?.becomeFirstResponder()
        }
    }

    /// Neither behind the screen nor under a sheet.
    private func isBeforeTheUser(in window: UIWindow) -> Bool {
        window.rootViewController?.presentedViewController == nil
            && sequence(first: self as UIView, next: \.superview).allSatisfy(\.isUserInteractionEnabled)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard window != nil, let page = asked else { return }
        asked = nil
        go(to: page)
    }
}

extension UIView {
    /// Whether this view or anything in it, but for other, has the input.
    func hasInput(besides other: UIView? = nil) -> Bool {
        self !== other && (isFirstResponder || subviews.contains { $0.hasInput(besides: other) })
    }
}

/// The pane in a SwiftUI screen: page is where it was asked to be; turned hears each page the reader moves to.
struct PDFPaneView: UIViewRepresentable {
    typealias Ask = MaterialsModel.Ask

    let document: PDFDocument
    let page: Ask
    /// Where the reader is, from 0: a pane made anew opens there, as it is for each PDF.
    let current: Int
    var ink: (any PDFPageOverlayViewProvider)? = nil
    /// Whether the page is written on: it is alone on the screen then, and the touches are its canvas's.
    var writes = false
    let turned: (Int) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(turned: turned)
    }

    func makeUIView(context: Context) -> PDFView {
        let view = PDFPane.view(document: document, page: current, overlay: ink)
        context.coordinator.asked = page
        context.coordinator.watch(view)
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {
        context.coordinator.turned = turned
        if context.coordinator.asked != page {
            context.coordinator.asked = page
            PDFPane.go(view, to: page.page)
        }
        if view.isInMarkupMode != writes {
            let current = view.currentPage
            view.isInMarkupMode = writes
            view.displayMode = writes ? .singlePage : .singlePageContinuous
            view.layoutDocumentView()
            if let current { view.go(to: current) }
        }
    }

    /// The handwriting stays open as the pane goes, but not on the pages of this one.
    static func dismantleUIView(_ view: PDFView, coordinator: Coordinator) {
        (view.pageOverlayViewProvider as? InkScreen)?.gone(view)
    }

    @MainActor final class Coordinator: NSObject {
        var turned: (Int) -> Void
        /// The page last asked for, so a page the reader turned to is not taken back.
        var asked: Ask?

        init(turned: @escaping (Int) -> Void) {
            self.turned = turned
        }

        func watch(_ view: PDFView) {
            NotificationCenter.default.addObserver(self, selector: #selector(changed(_:)), name: .PDFViewPageChanged, object: view)
        }

        @objc func changed(_ note: Notification) {
            guard let view = note.object as? PDFView, let document = view.document, let page = view.currentPage else { return }
            let index = document.index(for: page)
            // PDFKit tells of a page this view asked for while SwiftUI updates it, when a change of its state is lost.
            Task { @MainActor in self.turned(index) }
        }
    }
}
