import CampusLifeKit
import SwiftUI
import UserNotifications
import Wire

@main
struct CampusLifeApp: App {
    /// Takes the system's call that hands over ended chunk tasks (#16 PR6 P6).
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @State private var opened = AppServices.open()
    @Environment(\.scenePhase) private var phase

    /// The delegate is set before the launch ends, so an alarm tapped while the app was closed reaches it.
    init() {
        UNUserNotificationCenter.current().delegate = AlarmPresenter.shared
    }

    var body: some Scene {
        WindowGroup {
            switch opened {
            case .success(let services):
                RootView(services: services)
            case .failure(let failure):
                ContentUnavailableView(
                    "저장소를 열 수 없습니다", systemImage: "externaldrive.badge.exclamationmark",
                    description: Text(failure.description)
                )
            }
        }
        .onChange(of: phase) { _, phase in
            guard case .success(let services) = opened else { return }
            switch phase {
            case .active:
                services.schedule.becameActive()
                Task { await services.becameActive() }
            case .background:
                services.ink.settle()
                services.schedule.wentToBackground()
            // The passes still run here: what was written is sent before the app is stopped.
            case .inactive: services.ink.settle()
            default: break
            }
        }
    }
}

/// The sidebar sections of the shell; each scene keeps the one chosen.
enum SidebarSection: String, CaseIterable, Identifiable {
    case inbox
    case agenda
    case cards
    case capture
    case lectures
    case materials
    case notes
    case conflicts
    case rejected
    case alarms
    case link
    case sync
    case storage

    var id: String { rawValue }

    var title: String {
        switch self {
        case .inbox: "Inbox"
        case .agenda: "할 일"
        case .cards: "카드 복습"
        case .capture: "수집"
        case .lectures: "강의"
        case .materials: "Hub의 자료"
        case .notes: "노트"
        case .conflicts: "충돌"
        case .rejected: "확인 필요"
        case .alarms: "알림"
        case .link: "Hub 연결"
        case .sync: "동기화"
        case .storage: "저장 공간"
        }
    }

    var symbol: String {
        switch self {
        case .inbox: "tray"
        case .agenda: "checklist"
        case .cards: "rectangle.on.rectangle"
        case .capture: "square.and.arrow.down"
        case .lectures: "graduationcap"
        case .materials: "folder"
        case .notes: "note.text"
        case .conflicts: "exclamationmark.2"
        case .rejected: "tray.full"
        case .alarms: "bell"
        case .link: "qrcode.viewfinder"
        case .sync: "arrow.triangle.2.circlepath"
        case .storage: "internaldrive"
        }
    }

    /// The count a section's row shows: what waits on the user in the Inbox, the cards due today, the open conflicts, the refused writes.
    func badge(inbox: Int, cards: Int, conflicts: Int, rejected: Int) -> Int {
        switch self {
        case .inbox: inbox
        case .cards: cards
        case .conflicts: conflicts
        case .rejected: rejected
        default: 0
        }
    }
}

struct RootView: View {
    let services: AppServices
    @ObservedObject var conflicts: ConflictsScreen
    @ObservedObject var rejected: RejectedScreen
    @ObservedObject var notes: NotesScreen
    @ObservedObject var inbox: InboxScreen
    @ObservedObject var lectures: LecturesScreen
    @ObservedObject var cards: CardsScreen
    @ObservedObject var routes: ItemRoutes
    /// This window's part of the Inbox, of "노트", of "할 일" and of "카드 복습".
    @StateObject private var inboxWindow: InboxWindowScreen
    @StateObject private var notesWindow: NotesWindowScreen
    @StateObject private var agenda: AgendaWindowScreen
    @StateObject private var review: CardsWindowScreen
    /// What this window has open of "Hub의 자료", whatever section it shows (#178).
    @StateObject private var viewer: ViewerScreen
    /// This window's own phase: two windows on screen may both be active.
    @Environment(\.scenePhase) private var phase
    /// The Item open in "할 일", kept for when the system makes this window again; an edit of it is not (#176 decision 9).
    @SceneStorage("agenda.item") private var keptItem: String?
    /// So is the form of a new Item once something is typed in it, as text.
    @SceneStorage("agenda.new") private var keptNew: String?
    /// The course chosen in "카드 복습" and the review going on there (#210), as text.
    @SceneStorage("cards") private var keptCards: String?
    @SceneStorage private var chosen: String
    /// The note or the record another screen asked to open.
    @State private var noteFocus: String?
    @State private var conflictFocus: String?
    /// The lecture session another screen asked to open.
    @State private var lectureFocus: String?
    /// The document of the shelf this window has open and its page, for when the system makes the window again.
    @SceneStorage("materials.course") private var keptCourse: String?
    @SceneStorage("materials.document") private var keptDocument: String?
    @SceneStorage("materials.page") private var keptPage = 0
    /// Whether the window has the sidebar beside the detail or before it, as NavigationSplitView goes by.
    @Environment(\.horizontalSizeClass) private var width
    @State private var columns = NavigationSplitViewVisibility.automatic
    /// The user went back from the screen to the sidebar of a compact window. With a row still selected NavigationSplitView
    /// would go to its screen again.
    @State private var isRowLeft = false
    /// What is typed here to pair with a Hub.
    @State private var pairing = PairingDraft()
    /// The unsaved text of this window's editors.
    @StateObject private var text: WindowText

    /// section: the one a window that kept none starts with. text: the window's own, which a test reads beside it. viewer
    /// makes the window's own, so that a test sees it without holding it.
    init(
        services: AppServices, section: SidebarSection = .link, text: WindowText? = nil, viewer: (@MainActor () -> ViewerScreen)? = nil
    ) {
        self.services = services
        conflicts = services.conflicts
        rejected = services.rejected
        notes = services.notes
        inbox = services.inbox
        lectures = services.lectures
        cards = services.cards
        routes = services.routes
        _inboxWindow = StateObject(wrappedValue: services.inbox.window())
        _notesWindow = StateObject(wrappedValue: services.notes.window())
        _agenda = StateObject(wrappedValue: services.agenda.window())
        _review = StateObject(wrappedValue: services.cards.window())
        _viewer = StateObject(wrappedValue: viewer?() ?? services.materials.window(works: services.ink))
        _chosen = SceneStorage(wrappedValue: section.rawValue, "section")
        _text = StateObject(wrappedValue: text ?? WindowText(routes: services.routes, announcer: services.announcer))
    }

    var body: some View {
        PanesView(stand: viewer.state.stand, isScreenLeft: isRowLeft, toSidebar: width == .compact ? nil : { columns = .all }) {
            NavigationSplitView(columnVisibility: $columns) {
                List(SidebarSection.allCases, selection: selection) { section in
                    Label(section.title, systemImage: section.symbol)
                        .badge(section.badge(
                            inbox: inbox.state.waiting, cards: cards.state.dueToday, conflicts: conflicts.records.count, rejected: rejected.entries.count
                        ))
                        .accessibilityIdentifier("sidebar.\(section.rawValue)")
                }
                .navigationTitle("CampusLife")
                .pageOfTheSidebar()
            } detail: {
                screen
            }
        } document: { panes, toSidebar in
            if let open = viewer.state.open {
                VStack(spacing: 0) {
                    MaterialViewer(
                        viewer: viewer, session: open, panes: panes, toSidebar: toSidebar, close: { viewer.close(.view) },
                        toPairing: {
                            viewer.close(.view)
                            go(.link)
                        }
                    )
                    // Said on the screen, which the document hides.
                    if !panes.screen.isShown { WaitingLines(window: text, routes: routes) }
                }
            }
        } behind: {
            if let open = viewer.state.open {
                BehindBar(session: open, toDocument: { viewer.showDocument() }, close: { viewer.close(.view) })
            }
        }
        .modifier(ViewerDialogs(viewer: viewer, toPairing: { go(.link) }))
        .environmentObject(text)
        .overlay(alignment: .bottomLeading) {
            // Read as RootView draws again, which it does as the Inbox reads again after a pass.
            if let took = services.took?(), !took.isEmpty {
                Text(took).font(.caption2).padding(4).allowsHitTesting(false).accessibilityIdentifier("uitest.took")
            }
        }
        .task {
            services.pairing.load()
            services.reload()
        }
        .onAppear {
            agenda.restore(keptItem)
            agenda.restore(new: keptNew)
            review.restore(keptCards)
        }
        .onChange(of: agenda.state.openItem) { _, itemID in keptItem = itemID }
        .onChange(of: agenda.state.kept) { _, kept in keptNew = kept }
        .onChange(of: review.state.kept) { _, kept in keptCards = kept }
        .onChange(of: viewer.state.open) { _, open in keep(open) }
        .onChange(of: width == .compact && isRowLeft ? nil : chosen, initial: true) { _, section in
            if section == SidebarSection.agenda.rawValue { agenda.enter() } else { agenda.leave() }
            if section != SidebarSection.inbox.rawValue { inboxWindow.leave() }
        }
        .onChange(of: width) { isRowLeft = false }
        .onChange(of: [phase == .active, text.unsaved.isEmpty], initial: true) { takeRoute() }
        .onChange(of: routes.route) { takeRoute() }
        // "Open in": the system put a copy of the file in Documents/Inbox (#16 PR6 P10).
        .onOpenURL { arrived($0) }
        #if DEBUG
        .onReceive(NotificationCenter.default.publisher(for: UITestHub.fileOpened)) { note in
            if let url = note.object as? URL { arrived(url) }
        }
        #endif
    }

    @ViewBuilder private var screen: some View {
        switch SidebarSection(rawValue: chosen) ?? .link {
        case .agenda:
            AgendaView(
                screen: services.agenda, window: agenda, conflicts: services.conflicts, announcer: services.announcer, toConflict: open(conflict:)
            )
        case .lectures:
            LecturesView(
                screen: services.lectures, focus: $lectureFocus, jump: open(evidence:), toNote: open(note:),
                toMaterial: { viewer.view($0) }, play: { services.play($0, in: viewer) }
            )
        case .notes:
            NotesView(
                screen: services.notes, window: notesWindow, conflicts: services.conflicts, focus: $noteFocus, forks: lectures.forks,
                toConflict: open(conflict:), jump: open(evidence:),
                toLecture: { session in
                    lectureFocus = session
                    go(.lectures)
                }
            )
        case let section:
            root(of: section).pageOfTheScreen()
        }
    }

    @ViewBuilder private func root(of section: SidebarSection) -> some View {
        switch section {
        case .inbox:
            InboxView(
                screen: services.inbox, window: inboxWindow, announcer: services.announcer, jump: open(evidence:), toItem: open(item:)
            )
        case .cards:
            CardsView(
                screen: services.cards, window: review, announcer: services.announcer, jump: open(evidence:), toItem: open(item:),
                toRejected: { go(.rejected) }
            )
        case .capture:
            CaptureView(screen: services.capture)
        case .materials:
            MaterialsView(
                screen: services.materials, viewer: viewer, works: services.ink,
                open: { entry, course in
                    keptCourse = course
                    viewer.view(entry)
                },
                restore: restoreDocument
            )
        case .conflicts:
            ConflictsView(screen: services.conflicts, focus: $conflictFocus)
        case .rejected:
            RejectedView(
                screen: services.rejected, notes: Set(notes.notes.map(\.id)), records: Set(conflicts.records.map(\.id)),
                toConflict: open(conflict:), toNote: open(note:)
            )
        case .alarms:
            AlarmsView(screen: services.alarms)
        case .link:
            PairingView(screen: services.pairing, draft: $pairing)
        case .sync:
            SyncView(status: services.status)
        case .storage:
            StorageView(screen: services.storage)
        case .agenda, .lectures, .notes:
            EmptyView()
        }
    }

    /// Keeps the document of the shelf open; one opened as evidence is not kept, and one closed is forgotten.
    private func keep(_ open: MaterialsModel.Session?) {
        guard case .shelved(let entry)? = open?.subject else {
            keptDocument = nil
            keptPage = 0
            return
        }
        keptDocument = entry.id
        keptPage = open?.page ?? 0
    }

    /// Opens again the document the window had open, once the shelf holds it.
    private func restoreDocument() {
        guard viewer.state.open == nil, let keptDocument,
              let entry = services.materials.entry(keptDocument, under: keptCourse)
        else { return }
        viewer.view(entry, page: keptPage)
    }

    private func arrived(_ url: URL) {
        if text.open(url, with: services) { show(.capture) }
    }

    /// Opens the Item a tapped notification led to, unless it waits for this window's text or another window took it.
    private func takeRoute() {
        guard let itemID = text.take(inFront: phase == .active) else { return }
        agenda.open(itemID)
        show(.agenda)
    }

    private func open(item itemID: String) {
        agenda.open(itemID)
        go(.agenda)
    }

    private func open(conflict id: String) {
        conflictFocus = id
        go(.conflicts)
    }

    private func open(note id: String) {
        noteFocus = id
        go(.notes)
    }

    /// Opens what is cited beside the screen that cites it, which stays.
    private func open(evidence locator: Locator) {
        services.open(locator, in: viewer)
    }

    /// The user goes to section on their own: a way that waited is no longer theirs.
    private func go(_ section: SidebarSection) {
        routes.drop()
        show(section)
    }

    private func show(_ section: SidebarSection) {
        chosen = section.rawValue
        isRowLeft = false
        viewer.showScreen()
    }

    private var selection: Binding<String?> {
        Binding(
            get: { isRowLeft ? nil : chosen },
            set: { row in
                if let section = row.flatMap(SidebarSection.init(rawValue:)) { go(section) } else { isRowLeft = true }
            }
        )
    }
}
