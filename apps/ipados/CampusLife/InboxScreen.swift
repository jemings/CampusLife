import CampusLifeKit
import Combine
import Foundation
import Wire

/// "Inbox" as every window shows it alike (#16 PR8 decision 12, as Android's ui/InboxScreen): the Suggestions to decide, the
/// unclassified Captures, and what this device decided. The rules are InboxModel's; what a window has of its own is in the
/// InboxWindowScreen it makes here. Of an excerpt the screen keeps only the state of its fetch: what was read stays in
/// Excerpts alone, which drops it at a clear of the copies and past its last 256 asks.
@MainActor
final class InboxScreen: ObservableObject {
    @Published private(set) var state: InboxModel.State
    /// Of each excerpt asked, the state of its fetch while nothing read of it is kept: coming, large, unavailable.
    @Published private var fetching: [Excerpts.Ask: Excerpt] = [:]
    private let model: InboxModel
    private let reader: Excerpts
    private let fetch: StoreWork

    init(review: Review, excerpts: Excerpts, work: StoreWork, fetch: StoreWork) {
        model = InboxModel(review: review, work: work)
        reader = excerpts
        self.fetch = fetch
        state = model.state
        model.changed = { [weak self] in self?.take() }
    }

    /// The state of one window of its own.
    func window() -> InboxWindowScreen { InboxWindowScreen(window: model.window()) }

    /// Reads the Inbox again, as after a pass.
    func reload() { model.reload() }

    /// No card of the Hub before is offered any more.
    func hubMoved() { model.hubMoved() }

    func noticeSeen() { model.noticeSeen() }

    func decideAgain(_ card: Review.Card) { model.decideAgain(card) }

    /// Accepts card as it was proposed.
    func accept(_ card: Review.Card) { model.accept(card) }

    func dismiss(_ card: Review.Card) { model.dismiss(card) }

    /// Whether a piece of evidence opens in "Hub의 자료": a pdf_page only, as on Android.
    static func opens(_ locator: Locator) -> Bool {
        if case .pdfPage = locator { return true }
        return false
    }

    /// What ask shows now: what Excerpts keeps of it, else the state of its fetch; nil when it is to be asked.
    func excerpt(of ask: Excerpts.Ask) -> Excerpt? {
        reader.kept(ask) ?? fetching[ask]
    }

    /// Evidence came into view: ask is asked when nothing shows of it or it did not come for a reason a retry mends.
    func appeared(_ ask: Excerpts.Ask) {
        if Self.asksAgain(excerpt(of: ask)) { excerpt(ask) }
    }

    static func asksAgain(_ excerpt: Excerpt?) -> Bool {
        switch excerpt {
        case nil: true
        case .unavailable(let reason)?: retries(reason)
        default: false
        }
    }

    /// The reasons "다시 시도" mends, as on Android; the others are mended elsewhere or not at all.
    static func retries(_ reason: MaterialFiles.Reason) -> Bool {
        switch reason {
        case .offline, .damaged, .cleared: true
        default: false
        }
    }

    /// Reads ask off the main thread; large is the user's yes. What is read is kept by Excerpts, not here.
    func excerpt(_ ask: Excerpts.Ask, large: Bool = false) {
        if !large, reader.kept(ask) != nil {
            fetching[ask] = nil
            return
        }
        fetching[ask] = .coming
        let reader = reader
        fetch.perform({ try reader.of(ask, large: large) }, then: { [weak self] result in
            switch result {
            // Kept by Excerpts, unless the copies were cleared while it was read: then it is as gone as they are.
            case .success(.shown), .success(.nothing): self?.fetching[ask] = reader.kept(ask) == nil ? .unavailable(.cleared) : nil
            case .success(let excerpt): self?.fetching[ask] = excerpt
            case .failure: self?.fetching[ask] = .unavailable(.offline)
            }
        })
    }

    private func take() { state = model.state }
}
