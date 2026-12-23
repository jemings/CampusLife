import CampusLifeKit
import Foundation
import SwiftUI
import Testing
import UIKit
import Wire

@testable import CampusLife

/// "Inbox" as its windows draw and speak it (#239): an accept that is not taken once its editor has closed, and a title
/// whose record left. The rules are the kit's (InboxModelTests); the services, the held store and what VoiceOver was told
/// are AgendaAppTests'.
@MainActor
@Suite(.serialized)
final class InboxAppTests {
    static let lost = "'새 항목: 트리 순회 정리'에 고친 수락을 보내지 못했습니다. 다시 열면 고친 것이 그대로 있습니다. 앱이 끝나면 사라집니다."
    static let stray = "제목을 적던 기록이 이미 분류되었거나 이 iPad에 없어 '스터디룸' 항목을 만들지 않았습니다. 창을 닫거나 앱이 끝나면 사라지고, 그 전에 기록이 다시 보이면 제목도 돌아옵니다."

    let app: AgendaAppTests
    var inbox: InboxScreen { app.services.inbox }

    init() throws {
        app = try AgendaAppTests()
    }

    /// The Inbox of window drawn as in a window of the app in phase.
    func draw(_ window: InboxWindowScreen, in phase: ScenePhase, keeping text: WindowText? = nil) -> AnyView {
        AnyView(
            InboxView(screen: inbox, window: window, announcer: app.services.announcer, jump: { _ in }, toItem: { _ in })
                .environmentObject(text ?? WindowText(routes: app.services.routes, announcer: app.services.announcer))
                .environment(\.scenePhase, phase)
        )
    }

    func card() async throws -> Review.Card {
        inbox.reload()
        #expect(try await app.eventually { inbox.state.shown != nil })
        return try #require(inbox.state.cards.first)
    }

    func fillTheDisk() throws {
        try app.parts.link.betweenPasses { try UITestHub.fillTheDisk(in: app.directory) }
    }

    /// An accept of card from window that fails after its editor closed, with its title changed unless title is nil.
    func lose(_ card: Review.Card, in window: InboxWindowScreen, title: String? = "트리 순회 정리 2") async throws {
        let release = await app.holdTheStore()
        window.edit(card)
        if let title { window.change(.title, .text(title)) }
        window.accept()
        #expect(window.open?.editor.saving == .storing)
        window.requestClose()
        #expect(window.open == nil)
        release.signal()
    }

    /// Each window's list says it, VoiceOver once, and either window opens it again as it was changed.
    @Test func aChangedAcceptNotTakenOnceItsEditorClosedIsToldOnceAndOpensAgainInEitherWindow() async throws {
        let card = try await card()
        let first = inbox.window()
        let second = inbox.window()
        let shown = [try app.show(draw(first, in: .active)), try app.show(draw(second, in: .active))]
        defer { shown.forEach { $0.0.isHidden = true } }
        try fillTheDisk()

        try await lose(card, in: first)

        #expect(try await app.eventually { !app.told.texts.isEmpty })
        #expect(try await !app.eventually(times: 20) { app.told.texts.count > 1 })
        #expect(app.told.texts == [Self.lost])

        second.reopen(try #require(inbox.state.lost.first))
        #expect(second.open?.editor.changes[.title] == .text("트리 순회 정리 2"))
        #expect(first.open == nil)
        #expect(try await app.eventually { inbox.state.lost.isEmpty && shown[1].1.presentedViewController != nil })
    }

    /// Under the editor open, or behind another app, nobody sees the line: it is told once it can be seen.
    @Test func aLineOverTheListIsToldOnceTheListIsSeen() async throws {
        let card = try await card()
        let other = inbox.window()
        let window = inbox.window()
        let (shown, host) = try app.show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.edit(card)
        #expect(try await app.eventually { host.presentedViewController != nil })
        try fillTheDisk()

        try await lose(card, in: other)
        #expect(try await app.eventually { !inbox.state.lost.isEmpty })
        #expect(try await !app.eventually(times: 20) { !app.told.texts.isEmpty })

        host.rootView = draw(window, in: .inactive)
        window.close()
        #expect(try await app.eventually { host.presentedViewController == nil })
        #expect(try await !app.eventually(times: 20) { !app.told.texts.isEmpty })

        host.rootView = draw(window, in: .active)
        #expect(try await app.eventually { app.told.texts == [Self.lost] })
    }

    /// The window is behind as its accept fails, and may be closed there: its editor does not keep the failure to itself. It
    /// is a line, told as a window comes to the front.
    @Test(arguments: [ScenePhase.inactive, .background]) func anAcceptThatFailsBehindIsALine(phase: ScenePhase) async throws {
        let card = try await card()
        let window = inbox.window()
        let (shown, host) = try app.show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.edit(card)
        window.change(.title, .text("트리 순회 정리 2"))
        #expect(try await app.eventually { host.presentedViewController != nil })
        try fillTheDisk()
        let release = await app.holdTheStore()
        window.accept()
        host.rootView = draw(window, in: phase)
        host.view.layoutIfNeeded()
        release.signal()

        #expect(try await app.eventually { inbox.state.lost.count == 1 && host.presentedViewController == nil })
        #expect(window.open == nil)
        #expect(app.told.texts.isEmpty)
        host.rootView = draw(window, in: .active)
        #expect(try await app.eventually { app.told.texts == [Self.lost] })
    }

    /// Open as its accept fails, the editor stays and says so, each time.
    @Test func eachFailureInTheOpenEditorIsTold() async throws {
        let card = try await card()
        let window = inbox.window()
        let (shown, host) = try app.show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.edit(card)
        window.change(.title, .text("트리 순회 정리 2"))
        #expect(try await app.eventually { host.presentedViewController != nil })
        try fillTheDisk()

        for times in 1...2 {
            window.accept()
            #expect(try await app.eventually { app.told.texts.count == times })
        }

        #expect(app.told.texts == Array(repeating: "고친 수락을 보내지 못했습니다. 카드를 다시 확인하세요.", count: 2))
        #expect(host.presentedViewController != nil)
        #expect(inbox.state.lost.isEmpty)
    }

    /// Nothing was changed, so there is nothing to open again: the notice says it, once the editor that covers the list in
    /// this window is gone.
    @Test func aNoticeComesOverTheListOnceTheEditorIsGone() async throws {
        let card = try await card()
        let other = inbox.window()
        let window = inbox.window()
        let (shown, host) = try app.show(draw(window, in: .active))
        defer { shown.isHidden = true }
        window.edit(card)
        #expect(try await app.eventually { host.presentedViewController != nil })
        try fillTheDisk()

        let sheet = host.presentedViewController
        try await lose(card, in: other, title: nil)
        #expect(try await app.eventually { inbox.state.notice != nil })
        #expect(try await !app.eventually(times: 20) { inbox.state.notice == nil || host.presentedViewController !== sheet })
        #expect(inbox.state.lost.isEmpty)

        window.close()
        #expect(try await app.eventually { host.presentedViewController is UIAlertController }, "\(String(describing: host.presentedViewController))")
        #expect(inbox.state.notice != nil)
    }

    /// It fails while the sheet of its own editor still closes.
    @Test func aNoticeThatComesAsTheEditorClosesIsShown() async throws {
        let card = try await card()
        let window = inbox.window()
        let (shown, host) = try app.show(draw(window, in: .active))
        defer { shown.isHidden = true }
        try fillTheDisk()
        let release = await app.holdTheStore()
        window.edit(card)
        #expect(try await app.eventually { host.presentedViewController != nil })
        window.accept()
        window.requestClose()
        release.signal()

        #expect(try await app.eventually { host.presentedViewController is UIAlertController }, "\(String(describing: host.presentedViewController))")
    }

    /// Another device classified the record: the window says so of the title typed there, once, and is free again.
    @Test func aTitleWhoseRecordWasClassifiedElsewhereIsToldOnceAndHoldsNoWindow() async throws {
        _ = try await card()
        let memo = try #require(inbox.state.captures.first).id
        let window = inbox.window()
        let text = WindowText(routes: app.services.routes, announcer: app.services.announcer)
        let shown = [try app.show(draw(window, in: .active, keeping: text)), try app.show(draw(inbox.window(), in: .active))]
        defer { shown.forEach { $0.0.isHidden = true } }
        window.type("스터디룸", for: memo)
        #expect(try await app.eventually { !text.unsaved.isEmpty })

        let id = "item:\(UITestHub.task)|evidence|capture:\(memo)"
        try app.pull(Change(entity: .relation, id: id, rev: 100_000, deleted: false, data: [
            "id": .string(id), "from": .string("item:\(UITestHub.task)"), "type": .string("evidence"), "to": .string("capture:\(memo)"),
            "rev": .integer(100_000),
        ]))
        inbox.reload()

        #expect(try await app.eventually { !app.told.texts.isEmpty && text.unsaved.isEmpty })
        #expect(try await !app.eventually(times: 20) { app.told.texts.count > 1 })
        #expect(app.told.texts == [Self.stray])
        window.dropTitle(of: memo)
        #expect(window.strays.isEmpty)
    }

    @Test func aLostAcceptAndANoticeSayWhatTheyAreAbout() async throws {
        let card = try await card()
        let window = inbox.window()
        try fillTheDisk()
        try await lose(card, in: window)
        #expect(try await app.eventually { !inbox.state.lost.isEmpty })
        let lost = try #require(inbox.state.lost.first)

        #expect(InboxView.text(lost, takes: true) == Self.lost)
        #expect(InboxView.text(lost, takes: false)
            == "'새 항목: 트리 순회 정리' 제안은 이미 결정되었거나 이 iPad에 없어 고친 수락을 보낼 수 없습니다. 다시 열면 고친 것을 볼 수 있습니다. 앱이 끝나면 사라집니다.")
        #expect(InboxView.text(.notTaken) == "그 사이 결정됐거나 사라진 제안이라 보내지 않았습니다.")
        #expect(InboxView.text(.notMade) == "그 사이 분류됐거나 이 iPad에 없는 기록이라 항목을 만들지 않았습니다.")
        #expect(InboxView.text(nil) == nil)
    }
}
