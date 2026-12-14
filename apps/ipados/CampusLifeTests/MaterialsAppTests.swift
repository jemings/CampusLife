import Foundation
import PDFKit
import Testing
import UIKit

@testable import CampusLife

/// What only the app shows of #16 PR7: the copies' folder at rest (decision 13) and the PDFKit pane a jump opens at its
/// page, with the overlay hook #17 draws through (decision 16).
struct MaterialsAppTests {
    /// The app opened its store and the copies' folder as it launched, before this test ran.
    @Test func theCopiesFetchedFromTheHubAreLeftOutOfBackups() throws {
        let directory = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: false
        ).appending(path: "CampusLife", directoryHint: .isDirectory)
        let copies = directory.appending(path: "hub-copies", directoryHint: .isDirectory)

        var isDirectory: ObjCBool = false
        #expect(FileManager.default.fileExists(atPath: copies.path, isDirectory: &isDirectory) && isDirectory.boolValue)
        #expect(try copies.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    /// The simulator reports no file protection (PR5, run 47549607563), so a device checks the class itself (#115).
    /// Here giving it to the copies' folder must not fail.
    @Test func theCopiesFolderIsGivenItsProtectionWithoutFailing() throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "protect-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }

        let copies = try Parts.copiesDirectory(in: directory)

        #expect(FileManager.default.fileExists(atPath: copies.path))
        try Parts.protect(copies)
    }

    static func pages(_ count: Int) -> PDFDocument? {
        let renderer = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 200, height: 300))
        let data = renderer.pdfData { context in
            for page in 1...count {
                context.beginPage()
                ("\(page)쪽" as NSString).draw(at: CGPoint(x: 20, y: 20), withAttributes: nil)
            }
        }
        return PDFDocument(data: data)
    }

    @MainActor final class Overlay: NSObject, @preconcurrency PDFPageOverlayViewProvider {
        func pdfView(_ view: PDFView, overlayViewFor page: PDFPage) -> UIView? {
            nil
        }
    }

    @Test @MainActor func thePaneOpensAtThePageItIsGivenCountedFromZero() throws {
        let document = try #require(Self.pages(3))

        let view = PDFPane.view(document: document, page: 2, overlay: nil)

        #expect(view.document === document)
        #expect(view.currentPage.map { document.index(for: $0) } == 2)
    }

    @Test @MainActor func aPagePastTheEndOpensTheLastPage() throws {
        let document = try #require(Self.pages(3))

        let view = PDFPane.view(document: document, page: 9, overlay: nil)

        #expect(view.currentPage.map { document.index(for: $0) } == 2)
    }

    @Test @MainActor func thePaneDrawsPagesThroughTheOverlayItIsGiven() throws {
        let document = try #require(Self.pages(1))
        let overlay = Overlay()

        let view = PDFPane.view(document: document, page: 0, overlay: overlay)

        #expect(view.pageOverlayViewProvider === overlay)
    }
}
