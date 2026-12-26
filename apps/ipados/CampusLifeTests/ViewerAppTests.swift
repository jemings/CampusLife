import CampusLifeKit
import Foundation
import SwiftUI
import Testing
import UIKit

@testable import CampusLife

/// What two windows of the app show of the documents (#178): each its own.
@MainActor
@Suite(.serialized)
final class ViewerAppTests {
    /// Its store has "트리.pdf".
    let store: LecturesAppTests
    let services: AppServices

    init() throws {
        store = try LecturesAppTests()
        try store.pullMaterial()
        services = AppServices(parts: store.parts)
    }

    /// A window with "Hub의 자료" in front, on the simulator's screen.
    @MainActor struct Window {
        let shown: UIWindow

        /// The name over the document the window shows; nil while it shows the list.
        var document: String? {
            shown.rootViewController?.presentedViewController.flatMap { Self.title(in: $0.view) }
        }

        private static func title(in view: UIView) -> String? {
            if let bar = view as? UINavigationBar { return bar.topItem?.title }
            return view.subviews.lazy.compactMap { title(in: $0) }.first
        }
    }

    func window() throws -> Window {
        let scene = try #require(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        let shown = UIWindow(windowScene: scene)
        shown.rootViewController = UIHostingController(rootView: NavigationStack {
            MaterialsView(screen: services.materials, works: services.ink, toPairing: {})
        })
        shown.isHidden = false
        return Window(shown: shown)
    }

    func entry(_ name: String) async throws -> MaterialShelf.Entry {
        services.reload()
        func found() -> MaterialShelf.Entry? {
            services.materials.shelf.unfiled.first { $0.attachment.originalFilename == name }
        }
        #expect(await store.eventually { found() != nil })
        return try #require(found())
    }

    @Test func aDocumentOpenedInOneWindowIsNotOverTheOther() async throws {
        let entry = try await entry("트리.pdf")
        let (one, other) = (try window(), try window())
        defer { [one, other].forEach { $0.shown.isHidden = true } }

        services.materials.view(entry)

        #expect(await store.eventually { one.document == "트리.pdf" })
        try await Task.sleep(for: .seconds(1))
        #expect(other.document == nil)
    }

    @Test func aDocumentClosedInOneWindowStaysInTheOther() async throws {
        let entry = try await entry("트리.pdf")
        let (one, other) = (try window(), try window())
        defer { [one, other].forEach { $0.shown.isHidden = true } }
        services.materials.view(entry)
        #expect(await store.eventually { one.document == "트리.pdf" && other.document == "트리.pdf" })

        services.materials.close()

        #expect(await store.eventually { one.document == nil })
        try await Task.sleep(for: .seconds(1))
        #expect(other.document == "트리.pdf")
    }
}
