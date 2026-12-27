import CampusLifeKit
import Foundation
import OSLog
import UIKit
import UserNotifications
import Wire

/// Why the app could not open its store.
struct OpenFailure: Error, CustomStringConvertible {
    let description: String
}

/// The app's parts, made once as it starts: the store, the link with the Hub kept in the Keychain, and the models the
/// screens show.
@MainActor
final class AppServices {
    let pairing: PairingScreen
    let status: SyncStatus
    let schedule: ForegroundSchedule
    let materials: MaterialsScreen
    /// The handwriting on the documents of "Hub의 자료" (#17).
    let ink: InkWorks
    let inbox: InboxScreen
    let notes: NotesScreen
    let lectures: LecturesScreen
    /// "할 일" (#176): what its windows show alike.
    let agenda: AgendaScreen
    /// "카드 복습" (#210), likewise.
    let cards: CardsScreen
    /// The way from a tapped notification to its Item.
    let routes: ItemRoutes
    let announcer: Announcer
    let conflicts: ConflictsScreen
    let rejected: RejectedScreen
    let alarms: AlarmsScreen
    /// "수집" (#16 PR6 6b).
    let capture: CaptureScreen
    /// "저장 공간" (#168).
    let storage: StorageScreen
    /// What a UI test's Hub took in the last accept's edits; nil outside a UI test launch.
    private(set) var took: (@Sendable () -> String)?
    private let link: DeviceLink
    private let scheduler: AlarmScheduler
    private var clockChanges: [NSObjectProtocol] = []
    private let work: StoreWork

    /// Builds the screens on parts, and runs each pass of parts' schedule against the link. permission reads whether
    /// the device lets the alarms ring.
    /// wake: where the system's wake for ended chunk tasks runs a pass (#16 PR6 P6). opened: where the system puts a file
    /// another app opens in this one; picks: the files a UI test's launch hands the import (#16 PR6 6b). now and timer:
    /// the clock "할 일" reads today from, and what runs its midnight. checkTime: what its checks ask for to be stored in;
    /// cardTime: what the answers of "카드 복습" do.
    init(
        parts: Parts, opened: URL = Parts.inboxDirectory(), picks: [URL]? = nil, firstDay: Date? = nil, wake: Wake = .shared,
        routes: ItemRoutes = AlarmPresenter.shared.routes, now: @escaping @Sendable () -> Instant = { Instant.current() },
        timer: any PassTimer = QueueTimer(), checkTime: any BackgroundTime = SystemBackgroundTime(name: "campuslife.check"),
        cardTime: any BackgroundTime = SystemBackgroundTime(name: "campuslife.card"),
        announcer: Announcer = Announcer(),
        permission: @escaping @MainActor () async -> AlarmPermission = { await AlarmPermission.current() }
    ) {
        let link = parts.link
        let status = SyncStatus(schedule: parts.schedule, transfer: parts.transfer)
        let work = StoreWork(gate: link, run: { DispatchQueue.global(qos: .userInitiated).async(execute: $0) })
        pairing = PairingScreen(model: parts.pairing)
        self.status = status
        schedule = parts.schedule
        materials = MaterialsScreen(
            link: link, feed: parts.feed, files: parts.materials, exports: parts.exports,
            clearCopies: { [ink = parts.ink] in ink.clearCopies() }
        )
        inbox = InboxScreen(
            review: parts.review, excerpts: parts.excerpts, work: work,
            fetch: StoreWork(gate: Ungated(), run: { DispatchQueue.global(qos: .userInitiated).async(execute: $0) })
        )
        notes = NotesScreen(notes: Notes(data: parts.items), work: work)
        lectures = LecturesScreen(link: link, files: parts.materials)
        agenda = AgendaScreen(
            model: AgendaModel(data: parts.items, work: OrderedStoreWork(gate: link), now: now, timer: timer), time: checkTime
        )
        cards = CardsScreen(model: CardsModel(data: parts.recalls, gate: link, hub: parts.hubClock, now: now, timer: timer), time: cardTime)
        self.routes = routes
        self.announcer = announcer
        conflicts = ConflictsScreen(conflicts: parts.conflicts, work: work)
        rejected = RejectedScreen(
            rejected: parts.rejected, work: work, announcer: announcer, discarded: { [cards = self.cards] in cards.reload() }
        )
        ink = InkWorks(ink: parts.ink, files: parts.materials, rejected: rejected)
        capture = CaptureScreen(
            parts: parts, inbox: opened, picks: picks, firstDay: firstDay, announcer: announcer,
            run: { DispatchQueue.global(qos: .userInitiated).async(execute: $0) }
        )
        let captured = capture
        storage = StorageScreen(
            cleanup: parts.cleanup, settings: parts.storageSettings, freed: { captured.reload() },
            run: { DispatchQueue.global(qos: .userInitiated).async(execute: $0) }
        )
        let scheduler = parts.alarms
        alarms = AlarmsScreen(
            settings: parts.alarmSettings, replan: { scheduler.replanSoon() },
            authorize: { (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) ?? false },
            permission: permission
        )
        self.scheduler = scheduler
        self.link = link
        self.work = work
        let agenda = agenda, cards = cards
        let clockSet: [Notification.Name] = [
            .NSSystemTimeZoneDidChange, .NSSystemClockDidChange, UIApplication.significantTimeChangeNotification,
        ]
        clockChanges = clockSet.map { name in
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { _ in
                if name == .NSSystemTimeZoneDidChange { scheduler.replanSoon() }
                Task { @MainActor in
                    agenda.lookAgain()
                    cards.lookAgain()
                }
            }
        }
        // Large Blobs go in every pass: the system holds their chunk tasks for a network that is not expensive (P8).
        let pass: @Sendable (_ stopping: @escaping @Sendable () -> Bool) throws -> SyncOutcome = { stopping in
            try link.sync(allowLarge: true, stopping: stopping)
        }
        let ended: @Sendable (Result<SyncOutcome, any Error>) -> Void = { outcome in
            scheduler.replanSoon()
            Task { @MainActor in
                status.ended(outcome)
                self.reload()
            }
        }
        parts.feed.followMoves { [weak self] in Task { @MainActor in self?.hubMoved() } }
        parts.schedule.use(pass: { try pass({ false }) }, ended: ended)
        wake.use { stopping, done in
            DispatchQueue.global(qos: .utility).async {
                ended(Result { try pass(stopping) })
                done()
            }
        }
    }

    /// The app came to the front: the alarms are planned again, as days went by and the Hub may have changed, and the
    /// alarm screen reads the permission again, as the user may have changed it in Settings. "할 일" and "카드 복습" read today
    /// again: a timer does not run on a sleeping iPad.
    func becameActive() async {
        scheduler.replanSoon()
        agenda.lookAgain()
        cards.lookAgain()
        await alarms.readPermission()
    }

    static func open() -> Result<AppServices, OpenFailure> {
        do {
            let launch = try Launch.current()
            let parts = try Parts(
                at: launch.directory, deviceName: UIDevice.current.name, keychainService: launch.keychainService,
                transports: launch.transports, active: UIApplication.shared.applicationState != .background
            )
            return .success(started(parts, launch))
        } catch {
            return .failure(OpenFailure(description: "\(error)"))
        }
    }

    /// The services of a launch on its parts, with its passes started. A file another app opened in this one while it
    /// was not running, or one a launch that ended left, is taken now.
    static func started(_ parts: Parts, _ launch: Launch, wake: Wake = .shared) -> AppServices {
        let services = AppServices(parts: parts, opened: launch.inbox, picks: launch.picks, firstDay: launch.firstDay, wake: wake, now: launch.now)
        services.took = launch.took
        launch.started(parts)
        services.capture.takeInbox()
        return services
    }

    /// "Open in" while the app runs (#16 PR6 P10): the system put a copy of the file in the Inbox folder, and all of
    /// the folder is taken, as one an earlier launch could not take is there too. told is given how it went.
    func opened(_ url: URL, told: @escaping @MainActor @Sendable (CaptureScreen.Notice?) -> Void = { _ in }) {
        capture.takeInbox(told: told)
    }

    /// Reads every screen from the store again, as after a pass.
    func reload() {
        materials.reload()
        ink.reload()
        lectures.reload()
        agenda.reload()
        cards.reload()
        inbox.reload()
        notes.reload()
        conflicts.reload()
        rejected.reload()
        capture.reload()
        storage.reload()
    }

    /// Nothing of the Hub before is offered any more, though the first pass at the new one, after which every screen is read
    /// again, has yet to end. ShelfModel follows the moves itself, and "카드 복습" shows no card while the feed is read anew.
    private func hubMoved() {
        lectures.hubMoved()
        inbox.hubMoved()
        notes.hubMoved()
    }

    /// Opens what locator cites in viewer, the window's own (#16 decision 12), as an evidence card does; a place in a
    /// recording the cache cannot find says so (#16 PR8d decision 4).
    func open(_ locator: Locator, in viewer: ViewerScreen) {
        let link = link
        work.perform({ () -> Cited in
            let rows = try link.shelfRows()
            let jump = Jump.of(locator, recording: { MaterialShelf.recording($0, in: rows) })
            let named = jump.map { MaterialShelf.named($0.blob, in: rows) }
            return Cited(jump: jump, name: named?.name, mediaType: named?.mediaType)
        }, then: { result in
            guard case .success(let cited) = result else { return }
            if let jump = cited.jump {
                viewer.open(jump, name: cited.name, mediaType: cited.mediaType)
            } else if case .mediaTime(.capture, _, _) = locator {
                viewer.miss("녹음에서 이 자리를 찾지 못함")
            } else {
                viewer.miss("이 근거를 이 iPad에서 열지 못함")
            }
        })
    }
}

extension AppServices {
    /// Opens a recording's segment in viewer at its start, beside its transcript.
    func play(_ segment: Lectures.Segment, in viewer: ViewerScreen) {
        let name = segment.seq.map { "녹음 \($0 + 1)" } ?? "녹음"
        viewer.open(.media(blob: segment.blob, offsetMs: 0), name: name, mediaType: segment.mediaType)
    }
}

/// Where a citation opens, and the name and media type of the file it opens.
private struct Cited: Sendable {
    let jump: Jump?
    let name: String?
    let mediaType: String?
}

/// How the app was started: as itself, or in a Debug build for a UI test against UITestHub (#16 PR8 decision 8).
struct Launch {
    let directory: URL
    let keychainService: String
    let transports: Transports
    /// Runs once the passes can run.
    let started: (Parts) -> Void
    /// What the UI test's Hub took in the last accept's edits.
    var took: (@Sendable () -> String)? = nil
    /// Where the system puts a file another app opens in this one.
    var inbox = Parts.inboxDirectory()
    /// The files a UI test hands the import in place of the system's picker (-UITestHubPicks).
    var picks: [URL]? = nil
    /// The day the import sheet starts on in a UI test (-UITestHubDay); nil for today.
    var firstDay: Date? = nil
    /// The clock "할 일" reads today from; a UI test's starts at -UITestHubNow.
    var now: @Sendable () -> Instant = { Instant.current() }

    static func current() throws -> Launch {
        #if DEBUG
        if let scenario = UserDefaults.standard.string(forKey: "UITestHub") {
            return try UITestHub.launch(
                scenario, trouble: UserDefaults.standard.string(forKey: "UITestHubTrouble"),
                picks: UserDefaults.standard.string(forKey: "UITestHubPicks"),
                day: UserDefaults.standard.string(forKey: "UITestHubDay"), now: UserDefaults.standard.string(forKey: "UITestHubNow"),
                later: UserDefaults.standard.string(forKey: "UITestHubLater")
            )
        }
        #endif
        return Launch(directory: try Parts.dataDirectory(), keychainService: Parts.keychainService, transports: .live, started: { _ in })
    }
}

/// What Parts reaches the Hub through: the pairing's transport, which never reuses a connection or sends twice, the
/// one every other call makes a client on, and the system's chunk tasks, which hand each ended one to the function
/// given (#16 PR6). Without chunk tasks, as with a UI test's Hub, a pass sends each chunk itself.
struct Transports: Sendable {
    typealias Ended = @Sendable (ChunkTask, HubResponse?) -> Void

    let pairing: any HubTransport
    let hub: @Sendable () -> any HubTransport
    var chunks: (@Sendable (_ ended: @escaping Ended) -> any ChunkTasks)? = nil

    static var live: Transports {
        Transports(pairing: PairingTransport(), hub: { URLSessionTransport() }, chunks: { URLSessionChunkTasks.shared.ending($0) })
    }
}

/// What the app is made of below its screens, built off the main actor's isolation as none of it is tied to a screen.
struct Parts {
    static let keychainService = "campuslife.link"

    let schedule: ForegroundSchedule
    let link: DeviceLink
    /// How the chunks go: by the system's tasks, or in the pass (#16 PR6).
    let sender: any ChunkSender
    let transfer: TransferSettings
    let pairing: PairingModel
    let materials: MaterialFiles
    /// How much of the Hub's feed the store holds.
    let feed: Feed
    /// The write seams of user data; each write that queued something starts the passes and plans the alarms again.
    let items: UserData
    /// The write seam for reviews (#210), and how this iPad's clock stands against the Hub's, which refuses one from too far ahead.
    let recalls: Recalls
    let hubClock: HubClock
    /// The write seam for Captures, and the ways in made over it (#16 PR6 P9, P10).
    let captures: CaptureOutbox
    let shares: Shares
    /// The write seam for handwriting (#17).
    let ink: Handwriting
    /// Drops the originals the Hub holds (D14, #168): by itself after each pass, and as the user frees up space.
    let cleanup: LocalCleanup
    let storageSettings: StorageSettings
    let conflicts: Conflicts
    let review: Review
    let excerpts: Excerpts
    let rejected: Rejected
    let alarmSettings: AlarmSettings
    let alarms: AlarmScheduler
    let cost = NetworkCost()
    /// Where the save sheet's copies are linked, on the volume of the copies; ShelfModel empties it as it starts.
    let exports = FileManager.default.temporaryDirectory.appending(path: "hub-exports", directoryHint: .isDirectory)

    /// active: false when the system started the app in the background (#16 PR6 P6). largeBlobBytes: the size over
    /// which a Blob's chunks wait for a network that is not expensive.
    init(
        at directory: URL, deviceName: String, keychainService: String = Parts.keychainService, transports: Transports = .live,
        notifications: any NotificationCenterPort = UserNotificationCenterPort(center: .current()),
        settings: any SettingsStore = DefaultsStore(defaults: .standard), active: Bool = true,
        largeBlobBytes: Int64 = SyncEngine.largeBlobBytes
    ) throws {
        let schedule = ForegroundSchedule(timer: QueueTimer(), active: active)
        self.schedule = schedule
        let now = { Instant.current() }
        let files = BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory))
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path, creating: files.keepUnnamed)
        try Self.protect(directory)
        // A copy a process left half way is named by nothing; nothing copies yet as the app starts (#16 PR6 P9). A cleanup
        // that fails is tried again at the next launch, not a reason to stop.
        try? files.dropParts()
        let copiesDirectory = try Self.copiesDirectory(in: directory)
        try Self.protect(copiesDirectory)
        let copies = HubCopies(directory: copiesDirectory, now: { Instant.current().millisecondsSinceEpoch })
        let vault = PairingVault(store: KeychainItem(service: keychainService, account: "link"))
        let store = SyncStore(db: db, files: files, copies: copies, deviceID: { vault.read()?.deviceID }, now: now)
        feed = store.feed
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        let transport = transports.hub
        let transfer = TransferSettings(store: settings)
        self.transfer = transfer
        let sender = try Self.sender(
            transports, directory: directory, largeBlobBytes: largeBlobBytes,
            largeOnAnyNetwork: { transfer.largeOnAnyNetwork() }, requestPass: { schedule.requestSync() }
        )
        self.sender = sender
        let hubClock = HubClock(now: { Instant.current() })
        self.hubClock = hubClock
        let client: @Sendable (HubLink) -> HubClient = {
            HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: transport(), heard: { hubClock.hear($0) })
        }
        let cleaning = Made<LocalCleanup>()
        link = DeviceLink(
            vault: vault, store: store, schedule: schedule, pairing: Pairing(transport: transports.pairing),
            client: client,
            engine: { SyncEngine(store: store, hub: $0, sender: sender, appVersion: version, largeBlobBytes: largeBlobBytes, now: now) },
            appVersion: version,
            passed: { if let cleanup = cleaning.part { Self.cleanUp(cleanup) } }
        )
        let paired = link
        let storageSettings = StorageSettings(store: settings)
        self.storageSettings = storageSettings
        cleanup = LocalCleanup(db: db, files: files, gate: paired, now: now, retentionDays: { storageSettings.retentionDays() })
        cleaning.part = cleanup
        let network = cost
        materials = MaterialFiles(
            originals: files, copies: copies,
            hub: { paired.current().map(client) },
            metered: { network.isExpensive }
        )
        let shown = UserData(db: db)
        alarmSettings = AlarmSettings(store: settings)
        let alarms = AlarmScheduler(
            center: notifications, items: { try await Self.betweenPasses(paired) { try shown.items() } }, settings: alarmSettings,
            now: { Instant.current() }, zone: { TimeZone.current }
        )
        self.alarms = alarms
        let wrote: @Sendable () -> Void = {
            paired.wrote()
            alarms.replanSoon()
        }
        items = UserData(db: db, wrote: wrote)
        recalls = Recalls(db: db, feed: store.feed, wrote: { paired.wrote() })
        captures = CaptureOutbox(db: db, files: files, now: now, gate: paired, wrote: wrote)
        shares = Shares(captures: captures, campus: Campus(data: items))
        conflicts = Conflicts(db: db, wrote: wrote)
        review = Review(db: db, files: files, copies: copies, wrote: wrote)
        let fetched = materials
        excerpts = Excerpts(open: { try fetched.open($0, large: $1, progress: $2) }, clears: { copies.clears })
        ink = Handwriting(
            db: db, files: files, copies: copies, gate: paired, deviceID: { vault.read()?.deviceID }, wrote: { paired.wrote() }
        )
        rejected = Rejected(db: db, ink: ink)
        pairing = PairingModel(
            link: link,
            run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) },
            deviceName: PairingInput.deviceName(deviceName),
            sent: SentSecrets(file: directory.appending(path: "sent-secrets"))
        )
    }

    /// After each pass, which may have brought backups: a cleanup that fails waits for the next pass and is no trouble of
    /// the pass before it.
    static func cleanUp(_ cleanup: LocalCleanup) {
        for step in [cleanup.auto, cleanup.sweepUnnamed] {
            do {
                for failure in try step().left {
                    log.error("the local copy \(failure.sha256, privacy: .public) was not deleted: \(failure.reason, privacy: .public)")
                }
            } catch {
                log.error("local copies were not cleaned up: \(String(describing: error), privacy: .public)")
            }
        }
    }

    private static let log = Logger(subsystem: "campuslife.ipados", category: "LocalCleanup")

    /// The chunk files wait in upload-chunks, in the store's directory and with its protection (decision 13); the
    /// sender takes each ended task back from the system's tasks.
    static func sender(
        _ transports: Transports, directory: URL, largeBlobBytes: Int64,
        largeOnAnyNetwork: @escaping @Sendable () -> Bool, requestPass: @escaping @Sendable () -> Void
    ) throws -> any ChunkSender {
        guard let chunks = transports.chunks else { return ForegroundChunkSender() }
        let files = directory.appending(path: "upload-chunks", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: files, withIntermediateDirectories: true)
        try protect(files)
        let made = Made<BackgroundChunkSender>()
        let sender = BackgroundChunkSender(
            tasks: chunks { task, answer in made.part?.finished(task, answer: answer) }, directory: files,
            largeBlobBytes: largeBlobBytes, largeOnAnyNetwork: largeOnAnyNetwork, requestPass: requestPass
        )
        made.part = sender
        return sender
    }

    /// A part, for what is made before it and needs it later.
    private final class Made<Part: Sendable>: @unchecked Sendable {
        private let lock = NSLock()
        private var made: Part?

        var part: Part? {
            get {
                lock.lock()
                defer { lock.unlock() }
                return made
            }
            set {
                lock.lock()
                made = newValue
                lock.unlock()
            }
        }
    }

    /// Runs read between passes on a queue of its own: a pass holds the store for as long as the Hub takes, and the
    /// wait must not hold a thread of the concurrency pool.
    static func betweenPasses<T: Sendable>(
        _ link: DeviceLink, _ read: @escaping @Sendable () throws -> T
    ) async throws -> T {
        try await withCheckedThrowingContinuation { done in
            DispatchQueue.global(qos: .utility).async {
                done.resume(with: Result { try link.betweenPasses(read) })
            }
        }
    }

    /// The store lives in Application Support, left out of backups (decision 13): a restored iPad pairs again and pulls.
    /// Documents/Inbox, where the system puts a copy of a file another app opens in this one (#16 PR6 P10).
    static func inboxDirectory() -> URL {
        URL.documentsDirectory.appending(path: "Inbox", directoryHint: .isDirectory)
    }

    static func dataDirectory() throws -> URL {
        var directory = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true
        ).appending(path: "CampusLife", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        return directory
    }

    /// The copies fetched from the Hub sit apart from the store, left out of backups as it is: the Hub keeps the Blobs.
    static func copiesDirectory(in directory: URL) throws -> URL {
        var copies = directory.appending(path: "hub-copies", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: copies, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try copies.setResourceValues(values)
        return copies
    }

    /// Decision 13: the store opens from the first unlock after a start, so a locked iPad syncs in the background. Files
    /// made later in the directory take its protection.
    static func protect(_ directory: URL) throws {
        let protection = [FileAttributeKey.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
        try FileManager.default.setAttributes(protection, ofItemAtPath: directory.path)
        for file in try FileManager.default.contentsOfDirectory(atPath: directory.path) {
            try FileManager.default.setAttributes(protection, ofItemAtPath: directory.appending(path: file).path)
        }
    }
}

extension Instant {
    /// Now, which is always within the years an Instant holds.
    static func current() -> Instant {
        let milliseconds = Int64((Date().timeIntervalSince1970 * 1000).rounded(.down))
        guard let now = try? Instant(millisecondsSinceEpoch: milliseconds) else {
            preconditionFailure("the clock reads \(milliseconds) ms")
        }
        return now
    }
}

/// The queue sync passes run on, one at a time.
struct QueueTimer: PassTimer {
    let queue = DispatchQueue(label: "campuslife.sync")

    func soon(_ work: @escaping @Sendable () -> Void) {
        queue.async(execute: work)
    }

    func after(milliseconds: Int64, _ work: @escaping @Sendable () -> Void) {
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(milliseconds)), execute: work)
    }
}
