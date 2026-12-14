import PDFKit
import SwiftUI

/// The PDFKit page a document or a citation opens at (#16 decisions 11 and 12). overlay is the hook the annotation
/// layers of #17 draw through, over the page and never into the file (decision 16).
enum PDFPane {
    @MainActor static func view(document: PDFDocument, page: Int, overlay: (any PDFPageOverlayViewProvider)?) -> PDFView {
        let view = PDFView(frame: CGRect(x: 0, y: 0, width: 768, height: 1024))
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.displayDirection = .vertical
        view.pageOverlayViewProvider = overlay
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
    }
}

/// The pane in a SwiftUI screen: page is where it was asked to be; turned hears each page the reader moves to.
struct PDFPaneView: UIViewRepresentable {
    let document: PDFDocument
    let page: Int
    let turned: (Int) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(turned: turned)
    }

    func makeUIView(context: Context) -> PDFView {
        let view = PDFPane.view(document: document, page: page, overlay: nil)
        context.coordinator.asked = page
        context.coordinator.watch(view)
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {
        context.coordinator.turned = turned
        if view.document !== document {
            view.document = document
            context.coordinator.asked = nil
        }
        if context.coordinator.asked != page {
            context.coordinator.asked = page
            PDFPane.go(view, to: page)
        }
    }

    @MainActor final class Coordinator: NSObject {
        var turned: (Int) -> Void
        /// The page last asked for, so a page the reader turned to is not taken back.
        var asked: Int?

        init(turned: @escaping (Int) -> Void) {
            self.turned = turned
        }

        func watch(_ view: PDFView) {
            NotificationCenter.default.addObserver(self, selector: #selector(changed(_:)), name: .PDFViewPageChanged, object: view)
        }

        @objc func changed(_ note: Notification) {
            guard let view = note.object as? PDFView, let document = view.document, let page = view.currentPage else { return }
            turned(document.index(for: page))
        }
    }
}
