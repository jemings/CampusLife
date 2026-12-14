import PDFKit
import SwiftUI

/// The PDFKit view a material opens in.
enum PDFPane {
    @MainActor static func view(document: PDFDocument, page: Int, overlay: (any PDFPageOverlayViewProvider)?) -> PDFView {
        PDFView()
    }
}
