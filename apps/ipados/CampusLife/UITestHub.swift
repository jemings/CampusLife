#if DEBUG
import AVFoundation
import CampusLifeKit
import Foundation
import PencilKit
import UIKit
import Wire

/// The Hub the UI tests talk to (#16 PR8 decision 8): a transport inside the app, on only when a Debug build is
/// launched with -UITestHub <scenario>. Pairing, the client and the material fetches all go through it, at
/// https://fake-hub.invalid, with a data folder and a Keychain service of the launch's own. "pairing" starts unpaired;
/// "seeded" pairs as it starts and serves a course with a three-page PDF, a note, an open conflict on that note's body,
/// and an open Suggestion of a note citing the PDF's second page; a lecture session of that course with a recording of
/// one segment and its transcript, an earlier and a current AI note citing the recording and the PDF, and a note forked
/// from the earlier one, citing the PDF's second page (#16 PR8d); and a pasted memo that waits to be classified. A
/// conflict.resolve it takes resolves the record in its feed, and a suggestion.accept or dismiss decides the
/// Suggestion, an accept of a create_item making its Item, as the Hub does; the app shows the edits of the last accept
/// it took (uitest.took), or what the pages written on hold (#17). It takes a Blob's upload (open, chunks, finalize) and applies a capture.commit whose Blobs it
/// holds, feeding back the Capture, its Attachments and the Relations of its links (#16 PR6 6b). With -UITestHubTrouble
/// it makes one trouble: "refuses-decisions" rejects every suggestion.accept and dismiss; "drops-first-excerpt" adds to
/// the Suggestion's evidence a web page whose extraction it has, and answers the first fetch of that extraction's body
/// 503; "refuses-captures" rejects every capture.commit; "misses-items" rejects the create of each Item, and with
/// link_target_missing what names an Item it does not hold, as after a restore; "takes-no-uploads" answers every upload
/// request 404, as before it took any; "conflicts-on-task" adds an open conflict on the task's progress; "full-disk" is this device's: once
/// paired, nothing more goes into its Outbox; "two-inks" puts another device's handwriting on the PDF's first page and
/// this one's beside it, each drawn; "carries-ink" puts this device's handwriting on that page, a second edition of the PDF
/// with another device's on its first page, and an open Suggestion that carries the one over to the other, which an accept
/// does as the Hub does; "carries-onto-own" the same, with this device's own on that first page too; "has-cards" adds two flashcards of the course,
/// the first resting on the PDF's second page, and one of no course. With -UITestHubPicks pdf the import takes a synthetic two-page PDF in
/// place of the system's file picker. With -UITestHubLater the app does one thing each time the test posts the Darwin
/// notification laterName: "tap" is a tap on the notification of the task's reminder, "tap-note" on one of the note's,
/// "open" another app's synthetic PDF opened in this one, "pass" the start of a pass that holds the store and, the next time,
/// its end, "decide" another device's dismissal of the Suggestion and "classify" its Item of the memo, pulled at once, and
/// "items" the Items of "misses-items", back as from another device, and a pass; "items-no-links" too, and from then on
/// each Relation is rejected for another reason, and "compact" gives the windows the size class of a narrow one, and the next
/// time their own again.
final class UITestHub: HubTransport, @unchecked Sendable {
    enum Scenario: String {
        case pairing
        case seeded
    }

    enum Trouble: String {
        case refusesDecisions = "refuses-decisions"
        case dropsFirstExcerpt = "drops-first-excerpt"
        case refusesCaptures = "refuses-captures"
        case missesItems = "misses-items"
        case takesNoUploads = "takes-no-uploads"
        case conflictsOnTask = "conflicts-on-task"
        case fullDisk = "full-disk"
        case twoInks = "two-inks"
        case carriesInk = "carries-ink"
        case carriesOntoOwn = "carries-onto-own"
        case hasCards = "has-cards"
    }

    enum Later: String {
        case tap
        case tapNote = "tap-note"
        case open
        case pass
        case decide
        case classify
        case items
        case itemsNoLinks = "items-no-links"
        case compact
    }

    /// A pass that lasts as long as the test says: from one toggle to the next it holds the store. Used on the main thread
    /// alone.
    private final class LongPass: @unchecked Sendable {
        var link: DeviceLink?
        var schedule: (any SyncSchedule)?
        private let end = DispatchSemaphore(value: 0)
        private var holds = false

        func toggle() {
            holds.toggle()
            guard holds else {
                end.signal()
                return
            }
            guard let link else { return }
            DispatchQueue.global().async { [end] in try? link.betweenPasses { end.wait() } }
        }
    }

    /// The UI test runs in a process of its own: a Darwin notification is what reaches this one when the test says.
    static let laterName = "campuslife.uitest.later"
    /// Posted with the URL the system would have handed onOpenURL.
    static let fileOpened = Notification.Name("campuslife.uitest.file-opened")

    static let url = URL(string: "https://fake-hub.invalid")!
    static let hubID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
    static let epoch = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
    static let secret = "00000000000000000000000000000000"
    static let deviceID = "5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d"
    static let token = "ui-test-token"
    static let course = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    static let capture = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let attachment = "7d444840-9dc0-41c2-8a1b-5f0b6e8f3a21"
    static let note = "9b2f6c1e-4a3d-4e8b-9c7a-2d1e0f3a4b5c"
    static let record = "3e5a7c9d-1b2f-4d6e-8a0c-4f6b8d0e2a1c"
    static let suggestion = "5c7e9a1b-3d5f-4a7c-9e1b-3d5f7a9c1e3b"
    static let artifact = "8e0a2c4d-6f8b-4d0e-a2c4-6e8a0c2e4a6c"
    static let session = "2c4e6a8b-0d1f-4a3c-8e5a-7b9d1f3a5c7e"
    static let recording = "4e6a8c0d-2f4b-4c6e-9a8c-0e2a4c6e8a0c"
    static let segment = "6a8c0e2f-4b6d-4e8a-8c0e-2a4c6e8a0c2e"
    static let earlierNote = "a1c3e5f7-9b1d-4f3a-8c5e-7a9b1c3d5e7f"
    static let currentNote = "b2d4f6a8-0c2e-4a4c-9e6a-8c0e2a4c6e8a"
    static let transcript = "c3e5a7c9-1d3f-4b5d-8f7b-9d1f3b5d7f9b"
    static let fork = "d4f6b8d0-2e4a-4c6e-a8c0-e2a4c6e8a0c2"
    static let currentFork = "e5a7c9e1-3f5b-4d7f-9b1d-3f5b7d9f1b3d"
    static let photo = "f6b8d0f2-4a6c-4e8a-8c2e-4a6c8e0a2c4e"
    static let taskRecord = "18d0f2b4-6c8e-4a0c-9e4a-6c8e0a2c4e6a"
    static let task = "07c9e1a3-5b7d-4f9b-8d3f-5b7d9f1b3d5f"
    static let memo = "29e1a3c5-7d9f-4b1d-8f5b-7d9f1b3d5f7b"

    static let inkOfAnother = "3a03b4d6-8eb0-4c2f-9a6c-8e0a2c4e6a8c"
    static let inkBesideIt = "4b14c5e7-9fc1-4d3a-8b7d-9f1b3d5f7b9d"
    static let inkToCarry = "5c25d6f8-a0d2-4e4b-9c8e-a0c2e4f6b8d0"
    static let carriedInk = "6d36e7a9-b1e3-4f5c-8d9f-b1d3f5a7c9e1"
    static let secondEdition = "7e47f8ba-c2f4-4a6d-9eaa-c2e4a6b8d0f2"
    static let carrySuggestion = "8f58a9cb-d3a5-4b7e-8fbb-d3f5b7c9e1a3"

    static let cards = [
        "906b0adc-e4b6-4c8f-8acc-e4a6c8d0f2b4", "a17c1bed-f5c7-4d9a-9bdd-f5b7d9e1a3c5", "b28d2cfe-06d8-4eab-8cee-06c8eaf2b4d6",
    ]

    private struct Row {
        let entity: String
        let id: String
        let rev: Int64
        let data: [String: JSONValue]
        var isDeleted = false
    }

    private let lock = NSLock()
    private var rows: [String: Row] = [:]
    private var seq: Int64 = 0
    private var results: [String: JSONValue] = [:]
    private var hubID = UITestHub.hubID
    /// The Items "misses-items" rejected, by id.
    private var missed: [String: [String: JSONValue]] = [:]
    private var takesNoLinks = false
    private var blobs: [String: Data] = [:]
    /// The upload sessions open, by sha256: the size and the chunks received.
    private var uploads: [String: (size: Int64, chunks: [Int64: Data])] = [:]
    static let chunkSize: Int64 = 8 * 1024 * 1024
    private let trouble: Trouble?
    /// The edits of the last suggestion.accept taken, as JSON; empty before one.
    private var took = ""
    /// What the last save of each page held.
    private var written: [Int64: String] = [:]
    /// The extraction body whose first fetch is dropped, until it is.
    private var dropping: String?

    init(_ scenario: Scenario, trouble: Trouble? = nil) {
        self.trouble = trouble
        if scenario == .seeded { seed() }
    }

    /// The edits of the last suggestion.accept taken, as JSON; empty before one.
    func tookEdits() -> String {
        lock.lock()
        defer { lock.unlock() }
        return took
    }

    /// The launch a scenario makes: a fresh folder, a Keychain service no other launch uses, this Hub behind every
    /// transport, and for "seeded" a pairing as soon as the passes can run.
    /// day (-UITestHubDay, YYYY-MM-DD): the day the import sheet starts on, noon of it in Asia/Seoul.
    /// now (-UITestHubNow, an instant): what the clock of "할 일" reads at the launch; it goes on from there.
    static func launch(
        _ name: String, trouble named: String?, picks: String? = nil, day: String? = nil, now: String? = nil, later: String? = nil
    ) throws -> Launch {
        guard let scenario = Scenario(rawValue: name) else { throw OpenFailure(description: "no UI test scenario \(name)") }
        let trouble = try named.map { named in
            guard let trouble = Trouble(rawValue: named) else { throw OpenFailure(description: "no UI test trouble \(named)") }
            return trouble
        }
        let directory = FileManager.default.temporaryDirectory.appending(path: "uitest-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let hub = UITestHub(scenario, trouble: trouble)
        var picked: [URL]?
        if let picks {
            guard picks == "pdf" else { throw OpenFailure(description: "no UI test picks \(picks)") }
            let file = directory.appending(path: "합성 강의자료.pdf", directoryHint: .notDirectory)
            try pages(2).write(to: file)
            picked = [file]
        }
        let firstDay = try day.map { day in
            guard let noon = Self.noon(day) else { throw OpenFailure(description: "no UI test day \(day)") }
            return noon
        }
        var clock: @Sendable () -> Instant = { Instant.current() }
        if let now {
            let ahead = try Instant(parsing: now).millisecondsSinceEpoch - Instant.current().millisecondsSinceEpoch
            clock = { (try? Instant(millisecondsSinceEpoch: Instant.current().millisecondsSinceEpoch + ahead)) ?? .current() }
        }
        let inbox = directory.appending(path: "Inbox", directoryHint: .isDirectory)
        let pass = LongPass()
        if let later {
            guard let later = Later(rawValue: later) else { throw OpenFailure(description: "no UI test later \(later)") }
            listen(for: later, hub: hub, inbox: inbox, pass: pass)
        }
        return Launch(
            directory: directory,
            keychainService: "\(Parts.keychainService).uitest.\(UUID().uuidString)",
            transports: Transports(pairing: hub, hub: { hub }),
            started: { parts in
                pass.link = parts.link
                pass.schedule = parts.schedule
                guard scenario == .seeded else { return }
                do {
                    _ = try parts.link.pair(hubURL: url, secret: secret, expectedHubID: nil, deviceName: "UI test iPad")
                } catch {
                    fatalError("the UI test Hub was not paired with: \(error)")
                }
                if trouble == .fullDisk { try? parts.link.betweenPasses { try fillTheDisk(in: directory) } }
            },
            took: { hub.tookEdits() },
            inbox: inbox,
            picks: picked,
            firstDay: firstDay,
            now: clock
        )
    }

    /// Each write to the Outbox of the store in directory fails from now on, as on a full disk; what the Hub sends is kept.
    static func fillTheDisk(in directory: URL) throws {
        try SQLiteConnection(path: directory.appending(path: "store.db").path).execute(script: """
            PRAGMA busy_timeout = 5000;
            CREATE TRIGGER full BEFORE INSERT ON mutation_outbox BEGIN SELECT RAISE(ABORT, 'database or disk is full'); END;
            """)
    }

    private static func listen(for later: Later, hub: UITestHub, inbox: URL, pass: LongPass) {
        NotificationCenter.default.addObserver(forName: Notification.Name(laterName), object: nil, queue: .main) { _ in
            MainActor.assumeIsolated {
                switch later {
                case .tap: AlarmPresenter.shared.tapped("reminder:\(task):1772665200000")
                case .tapNote: AlarmPresenter.shared.tapped("reminder:\(note):1772665200000")
                case .pass: pass.toggle()
                case .decide:
                    hub.lock.withLock { hub.decide(suggestion, accepting: false, edits: nil) }
                    pass.schedule?.requestSync()
                case .classify:
                    let evidence = "item:\(task)|evidence|capture:\(memo)"
                    hub.lock.withLock {
                        hub.write("relation", evidence, [
                            "id": .string(evidence), "from": .string("item:\(task)"), "type": .string("evidence"), "to": .string("capture:\(memo)"),
                        ])
                    }
                    pass.schedule?.requestSync()
                case .items, .itemsNoLinks:
                    hub.lock.withLock {
                        hub.takesNoLinks = later == .itemsNoLinks
                        for (id, item) in hub.missed { hub.write("item", id, item) }
                        hub.missed = [:]
                    }
                    pass.schedule?.requestSync()
                case .compact:
                    for case let scene as UIWindowScene in UIApplication.shared.connectedScenes {
                        for window in scene.windows {
                            if window.traitOverrides.contains(UITraitHorizontalSizeClass.self) {
                                window.traitOverrides.remove(UITraitHorizontalSizeClass.self)
                            } else {
                                window.traitOverrides.horizontalSizeClass = .compact
                            }
                        }
                    }
                case .open:
                    let file = inbox.appending(path: "합성 공유자료.pdf", directoryHint: .notDirectory)
                    try? FileManager.default.createDirectory(at: inbox, withIntermediateDirectories: true)
                    try? pages(2).write(to: file)
                    NotificationCenter.default.post(name: fileOpened, object: file)
                }
            }
        }
        CFNotificationCenterAddObserver(
            CFNotificationCenterGetDarwinNotifyCenter(), nil,
            { _, _, _, _, _ in NotificationCenter.default.post(name: Notification.Name(UITestHub.laterName), object: nil) },
            laterName as CFString, nil, .deliverImmediately
        )
    }

    /// Noon of day (YYYY-MM-DD) in Asia/Seoul.
    static func noon(_ day: String) -> Date? {
        let parts = day.split(separator: "-").compactMap { Int($0) }
        guard parts.count == 3, let zone = TimeZone(identifier: displayZone) else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2], hour: 12))
    }

    func send(_ request: HubRequest) throws -> HubResponse {
        lock.lock()
        defer { lock.unlock() }
        return answer(request)
    }

    private func answer(_ request: HubRequest) -> HubResponse {
        let parts = URLComponents(url: request.url, resolvingAgainstBaseURL: false)
        var query: [String: String] = [:]
        for item in parts?.queryItems ?? [] {
            query[item.name] = item.value ?? ""
        }
        let path = request.url.path
        switch (request.method, path) {
        case ("POST", "/v1/pair"):
            guard let body = json(request.body), body["secret"] == .string(Self.secret) else { return refusal(401, "unauthorized") }
            return ok(200, ["device_id": .string(Self.deviceID), "token": .string(Self.token)])
        case ("GET", "/v1/hub"):
            return ok(200, [
                "hub_id": .string(hubID), "epoch": .string(Self.epoch), "contract_version": .integer(1),
                "min_contract_version": .integer(1),
                "applied_ops": .array(["layer.save", "layer.adopt", "layer.resolve"].map { .string($0) }),
            ])
        case ("POST", "/v1/devices/me/status"):
            return response(204, Data())
        case ("POST", "/v1/mutations"):
            guard let body = json(request.body), case .array(let batch)? = body["mutations"] else { return refusal(400, "invalid_request") }
            return ok(200, ["results": .array(batch.map(judge))])
        case ("GET", "/v1/changes"):
            guard let since = query["since"].flatMap({ Int64($0) }) else { return refusal(400, "invalid_request") }
            return changes(since: since, limit: query["limit"].flatMap { Int($0) } ?? 500)
        case ("POST", "/v1/blobs/uploads") where trouble != .takesNoUploads:
            return openUpload(json(request.body))
        case ("PUT", _) where trouble != .takesNoUploads && path.hasPrefix("/v1/blobs/uploads/"):
            let parts = path.split(separator: "/").map(String.init)
            guard parts.count == 6, parts[4] == "chunks", let index = Int64(parts[5]) else { return refusal(400, "invalid_request") }
            return chunk(parts[3], index, request.body ?? Data())
        case ("POST", _) where trouble != .takesNoUploads && path.hasPrefix("/v1/blobs/uploads/") && path.hasSuffix("/finalize"):
            let parts = path.split(separator: "/").map(String.init)
            guard parts.count == 5 else { return refusal(400, "invalid_request") }
            return finalize(parts[3])
        case ("GET", _) where path.hasPrefix("/v1/blobs/"):
            return blob(String(path.dropFirst("/v1/blobs/".count)), range: request.headers.first { $0.key.lowercased() == "range" }?.value)
        default:
            return refusal(404, "not_found")
        }
    }

    /// What the Hub's applier does with each Mutation the app sends, enough for the flows: a create writes its row, a
    /// patch or a resolve writes its set, and a resolve resolves its record.
    private func judge(_ element: JSONValue) -> JSONValue {
        guard case .object(let mutation) = element, case .string(let id)? = mutation["mutation_id"] else {
            return .object(["mutation_id": .string(""), "result": .string("rejected"), "reason": .string("schema")])
        }
        if let first = results[id] {
            return .object(["mutation_id": .string(id), "result": .string("duplicate"), "original": first])
        }
        switch mutation["op"] {
        case .string("create")?:
            if case .string(let entity)? = mutation["entity"], case .string(let rowID)? = mutation["id"], case .object(var data)? = mutation["data"] {
                data["id"] = .string(rowID)
                if entity == "item" { data["schema_version"] = .integer(1) }
                if trouble == .missesItems {
                    if entity == "item" {
                        missed[rowID] = data
                        return refused(id, "schema")
                    }
                    if entity == "relation", lacks(data["from"]) || lacks(data["to"]) { return refused(id, "link_target_missing") }
                    if entity == "relation", takesNoLinks { return refused(id, "deleted") }
                }
                write(entity, rowID, data)
            }
        case .string("patch")?:
            if case .string(let entity)? = mutation["entity"], case .string(let rowID)? = mutation["id"], case .object(let set)? = mutation["set"] {
                written(entity, rowID, set)
            }
        case .string("suggestion.accept")?, .string("suggestion.dismiss")?:
            if trouble == .refusesDecisions { return refused(id, "schema") }
            if mutation["op"] == .string("suggestion.accept") {
                took = mutation["edits"].flatMap { try? WireJSON.encode($0) }.map { String(decoding: $0, as: UTF8.self) } ?? ""
            }
            if case .string(let suggestionID)? = mutation["suggestion_id"] {
                decide(suggestionID, accepting: mutation["op"] == .string("suggestion.accept"), edits: mutation["edits"])
            }
        case .string("capture.commit")?:
            guard case .object(let capture)? = mutation["capture"] else { break }
            if trouble == .refusesCaptures { return refused(id, "schema") }
            if trouble == .missesItems, case .array(let links)? = capture["links"],
               links.contains(where: { if case .object(let link) = $0 { lacks(link["to"]) } else { false } }) {
                return refused(id, "link_target_missing")
            }
            let missing = Self.attachments(of: capture).compactMap { attachment -> JSONValue? in
                guard case .string(let sha)? = attachment["blob_sha256"], blobs[sha] == nil else { return nil }
                return .string(sha)
            }
            if !missing.isEmpty {
                return .object(["mutation_id": .string(id), "result": .string("retry"), "missing_blobs": .array(missing)])
            }
            commit(capture)
        case .string("layer.save")?:
            guard case .object(let layer)? = mutation["layer"] else { return refused(id, "schema") }
            let blobs = ["drawing_blob", "strokes_blob", "target_blob_sha256"].compactMap { name -> String? in
                if case .string(let sha)? = layer[name] { sha } else { nil }
            }
            let missing = blobs.filter { self.blobs[$0] == nil }
            if !missing.isEmpty {
                return .object(["mutation_id": .string(id), "result": .string("retry"), "missing_blobs": .array(missing.map { .string($0) })])
            }
            guard blobs.count == 3, let strokes = try? WireJSON.decode(Strokes.self, from: self.blobs[blobs[1]] ?? Data()) else {
                return refused(id, "schema")
            }
            save(layer, strokes)
        case .string("layer.adopt")?:
            guard case .string(let source)? = mutation["source_id"], case .string(let copy)? = mutation["id"],
                  var row = rows["annotation_layer/\(source)"]?.data
            else { return refused(id, "link_target_missing") }
            row["adopted_by"] = .string(copy)
            write("annotation_layer", source, row)
            row["adopted_by"] = nil
            row["id"] = .string(copy)
            row["author_device_id"] = .string(Self.deviceID)
            write("annotation_layer", copy, row)
        case .string("layer.resolve")?:
            guard case .string(let sibling)? = mutation["sibling_id"], case .string(let original)? = mutation["original_id"],
                  case .string(let keep)? = mutation["keep"], var row = rows["annotation_layer/\(sibling)"]?.data
            else { return refused(id, "schema") }
            row["conflict_of"] = nil
            if keep != "original" { write("annotation_layer", sibling, row) }
            if keep != "both" { remove("annotation_layer", keep == "original" ? sibling : original) }
        case .string("conflict.resolve")?:
            if case .string(let recordID)? = mutation["conflict_record_id"], let record = rows["conflict_record/\(recordID)"],
               case .string(let target)? = record.data["entity_ref"], let colon = target.firstIndex(of: ":") {
                if case .object(let set)? = mutation["set"] {
                    written(String(target[..<colon]), String(target[target.index(after: colon)...]), set)
                }
                var resolved = record.data
                resolved["set"] = nil
                resolved["resolved"] = .object(["at": .string(Instant.current().text), "mutation_id": .string(id)])
                write("conflict_record", recordID, resolved)
            }
        default:
            break
        }
        let result: JSONValue = .object(["mutation_id": .string(id), "result": .string("applied")])
        results[id] = result
        return result
    }

    /// A layer as its last save left it, and what the app shows of all of them: each page with its number of strokes and the
    /// two ends of the last one.
    private func save(_ layer: [String: JSONValue], _ strokes: Strokes) {
        guard case .string(let id)? = layer["id"], case .integer(let page)? = layer["page_number"] else { return }
        var row = layer
        row["author_device_id"] = .string(Self.deviceID)
        row["rev"] = .integer(seq + 1)
        row["has_ink"] = .bool(!strokes.strokes.isEmpty)
        write("annotation_layer", id, row)
        var said = "\(strokes.strokes.count)"
        if let last = strokes.strokes.last?.points, let from = last.first, let to = last.last {
            said += [from.x, from.y, to.x, to.y].map { String(format: " %.3f", $0) }.joined()
        }
        written[page] = said
        took = written.keys.sorted().map { "p\($0) \(written[$0] ?? "")" }.joined(separator: ";")
    }

    private func refused(_ id: String, _ reason: String) -> JSONValue {
        let result: JSONValue = .object(["mutation_id": .string(id), "result": .string("rejected"), "reason": .string(reason)])
        results[id] = result
        return result
    }

    /// Whether ref names an Item that is not here.
    private func lacks(_ ref: JSONValue?) -> Bool {
        guard case .string(let ref)? = ref, ref.hasPrefix("item:") else { return false }
        return rows["item/\(ref.dropFirst("item:".count))"] == nil
    }

    /// As the Hub's suggestions.py: an open Suggestion moves once, and accepting a create_item makes the Item with the
    /// edits over the proposal, recorded as created_item_id.
    private func decide(_ id: String, accepting: Bool, edits: JSONValue?) {
        guard var row = rows["suggestion/\(id)"]?.data, row["state"] == .string("open") else { return }
        row["state"] = .string(accepting ? "accepted" : "dismissed")
        if accepting, row["action"] == .string("create_item"), case .object(var item)? = row["proposed"] {
            if case .object(let changed)? = edits {
                for (key, value) in changed {
                    if key.hasPrefix("fields.") {
                        var fields: [String: JSONValue] = [:]
                        if case .object(let members)? = item["fields"] { fields = members }
                        fields[String(key.dropFirst("fields.".count))] = value
                        item["fields"] = .object(fields)
                    } else {
                        item[key] = value
                    }
                }
            }
            let made = UUID().uuidString.lowercased()
            item["id"] = .string(made)
            item["schema_version"] = .integer(1)
            write("item", made, item)
            row["created_item_id"] = .string(made)
        }
        if accepting, row["action"] == .string("carry_ink"), case .object(let carried)? = row["proposed"],
           var layer = rows["annotation_layer/\(Self.inkToCarry)"]?.data {
            layer["id"] = .string(Self.carriedInk)
            layer["target_blob_sha256"] = carried["to"]
            write("annotation_layer", Self.carriedInk, layer)
        }
        write("suggestion", id, row)
    }

    private func written(_ entity: String, _ id: String, _ set: [String: JSONValue]) {
        guard var data = rows["\(entity)/\(id)"]?.data else { return }
        for (key, change) in set {
            guard case .object(let entry) = change, let to = entry["to"] else { continue }
            if key.hasPrefix("fields.") {
                var fields: [String: JSONValue] = [:]
                if case .object(let members)? = data["fields"] { fields = members }
                fields[String(key.dropFirst("fields.".count))] = to == .null ? nil : to
                data["fields"] = .object(fields)
            } else {
                data[key] = to == .null ? nil : to
            }
        }
        write(entity, id, data)
    }

    private func write(_ entity: String, _ id: String, _ data: [String: JSONValue]) {
        seq += 1
        var row = data
        if entity == "item" { row["rev"] = .integer(seq) }
        rows["\(entity)/\(id)"] = Row(entity: entity, id: id, rev: seq, data: row)
    }

    /// Another device's file came to the Hub since the last pull, as the Attachment id. Returns its sha256.
    func attach(_ data: Data, as id: String, role: String, mime: String) -> String {
        let sha = Self.digest(data)
        lock.withLock {
            blobs[sha] = data
            write("attachment", id, [
                "id": .string(id), "capture_id": .string(Self.capture), "blob_sha256": .string(sha), "role": .string(role),
                "original_filename": .null, "detected_mime": .string(mime), "cloud_policy": .string("local_only"),
            ])
        }
        return sha
    }

    /// The Hub purged the row id of entity since the last pull.
    func purge(_ entity: String, _ id: String) { lock.withLock { remove(entity, id) } }

    /// Another Hub, which has nothing yet, answers at the same address from now on.
    func replace(by id: String) {
        lock.withLock {
            hubID = id
            rows = [:]
            results = [:]
            blobs = [:]
            uploads = [:]
        }
    }

    func has(_ entity: String) -> Bool { lock.withLock { rows.values.contains { $0.entity == entity && !$0.isDeleted } } }

    private func remove(_ entity: String, _ id: String) {
        seq += 1
        rows["\(entity)/\(id)"] = Row(entity: entity, id: id, rev: seq, data: [:], isDeleted: true)
    }

    private func changes(since: Int64, limit: Int) -> HubResponse {
        let after = rows.values.filter { $0.rev > since }.sorted { $0.rev < $1.rev }
        let page = after.prefix(limit)
        let changes: [JSONValue] = page.map { row in
            .object([
                "entity": .string(row.entity), "id": .string(row.id), "rev": .integer(row.rev), "deleted": .bool(row.isDeleted),
            ].merging(row.isDeleted ? [:] : ["data": .object(row.data)]) { $1 })
        }
        return ok(200, [
            "hub_id": .string(hubID), "epoch": .string(Self.epoch), "changes": .array(changes),
            "next_since": .integer(page.last?.rev ?? since), "has_more": .bool(after.count > page.count),
        ])
    }

    /// POST /v1/blobs/uploads as blobs.py answers it: the Blob held already, or its session with the chunks received.
    private func openUpload(_ body: [String: JSONValue]?) -> HubResponse {
        guard case .string(let sha256)? = body?["sha256"], case .integer(let size)? = body?["size"], size >= 0 else {
            return refusal(400, "invalid_request")
        }
        if let bytes = blobs[sha256] {
            return ok(200, ["sha256": .string(sha256), "size": .integer(Int64(bytes.count))])
        }
        let session = uploads[sha256] ?? (size: size, chunks: [:])
        guard session.size == size else { return refusal(400, "invalid_request") }
        uploads[sha256] = session
        return ok(201, [
            "sha256": .string(sha256), "size": .integer(size), "chunk_size": .integer(Self.chunkSize),
            "received": .array(session.chunks.keys.sorted().map { .integer($0) }),
        ])
    }

    private func chunk(_ sha256: String, _ index: Int64, _ bytes: Data) -> HubResponse {
        guard var session = uploads[sha256] else { return refusal(404, "not_found") }
        let count = max(1, (session.size + Self.chunkSize - 1) / Self.chunkSize)
        guard index >= 0, index < count, Int64(bytes.count) == min(Self.chunkSize, session.size - index * Self.chunkSize) else {
            return refusal(400, "invalid_request")
        }
        session.chunks[index] = bytes
        uploads[sha256] = session
        return response(204, Data())
    }

    private func finalize(_ sha256: String) -> HubResponse {
        if let bytes = blobs[sha256] { return ok(200, ["sha256": .string(sha256), "size": .integer(Int64(bytes.count))]) }
        guard let session = uploads[sha256] else { return refusal(404, "not_found") }
        let count = max(1, (session.size + Self.chunkSize - 1) / Self.chunkSize)
        guard (0..<count).allSatisfy({ session.chunks[$0] != nil || session.size == 0 }) else { return refusal(409, "incomplete") }
        let bytes = (0..<count).reduce(into: Data()) { all, index in all += session.chunks[index] ?? Data() }
        uploads[sha256] = nil
        guard Self.digest(bytes) == sha256 else { return refusal(409, "hash_mismatch") }
        blobs[sha256] = bytes
        return ok(200, ["sha256": .string(sha256), "size": .integer(Int64(bytes.count))])
    }

    /// As capture_commit.py: the Capture, its Attachments, and a Relation from each Attachment (or from the Capture
    /// when it has none) to each link.
    private func commit(_ capture: [String: JSONValue]) {
        guard case .string(let captureID)? = capture["id"] else { return }
        var row: [String: JSONValue] = ["id": .string(captureID), "device_id": .string(Self.deviceID)]
        for key in ["created_at", "origin", "category_hint", "user_note", "url", "timeline"] {
            row[key] = capture[key]
        }
        write("capture", captureID, row)
        var sources: [String] = []
        for attachment in Self.attachments(of: capture) {
            guard case .string(let attachmentID)? = attachment["id"] else { continue }
            var kept = attachment
            kept["capture_id"] = .string(captureID)
            write("attachment", attachmentID, kept)
            sources.append("attachment:\(attachmentID)")
        }
        if sources.isEmpty { sources = ["capture:\(captureID)"] }
        guard case .array(let links)? = capture["links"] else { return }
        for case .object(let link) in links {
            guard case .string(let type)? = link["type"], case .string(let to)? = link["to"] else { continue }
            for source in sources {
                let relation = "\(source)|\(type)|\(to)"
                write("relation", relation, ["id": .string(relation), "from": .string(source), "type": .string(type), "to": .string(to)])
            }
        }
    }

    private static func attachments(of capture: [String: JSONValue]) -> [[String: JSONValue]] {
        guard case .array(let attachments)? = capture["attachments"] else { return [] }
        return attachments.compactMap { attachment in
            if case .object(let members) = attachment { return members }
            return nil
        }
    }

    /// GET /v1/blobs/{sha256} as sync_blobs.py answers it: the whole Blob, or with Range bytes=N- the rest from N.
    private func blob(_ sha256: String, range: String?) -> HubResponse {
        guard let bytes = blobs[sha256] else { return refusal(404, "not_found") }
        if sha256 == dropping {
            dropping = nil
            return refusal(503, "unavailable")
        }
        let size = bytes.count
        var headers = ["Content-Type": "application/octet-stream", "ETag": "\"\(sha256)\""]
        guard let range, range.hasPrefix("bytes="), range.hasSuffix("-"), let from = Int(range.dropFirst("bytes=".count).dropLast()) else {
            headers["Content-Length"] = String(size)
            return response(200, bytes, headers)
        }
        guard from < size else {
            headers["Content-Range"] = "bytes */\(size)"
            return response(416, Data(), headers)
        }
        headers["Content-Range"] = "bytes \(from)-\(size - 1)/\(size)"
        headers["Content-Length"] = String(size - from)
        return response(206, bytes.subdata(in: from..<size), headers)
    }

    private func seed() {
        let pdf = Self.pages(3)
        var digest = SHA256()
        digest.update(pdf)
        let sha = digest.hex()
        blobs[sha] = pdf
        write("item", Self.course, [
            "id": .string(Self.course), "kind": .string("course"), "schema_version": .integer(1), "title": .string("자료구조"),
            "fields": .object([:]),
        ])
        write("capture", Self.capture, [
            "id": .string(Self.capture), "device_id": .string(Self.deviceID), "created_at": .string("2026-03-02T00:30:00.000Z"),
            "origin": .object(["type": .string("import")]),
        ])
        write("attachment", Self.attachment, [
            "id": .string(Self.attachment), "capture_id": .string(Self.capture), "blob_sha256": .string(sha),
            "role": .string("file"), "original_filename": .string("트리.pdf"), "detected_mime": .string("application/pdf"),
            "cloud_policy": .string("local_only"),
        ])
        let relation = "attachment:\(Self.attachment)|about|item:\(Self.course)"
        write("relation", relation, [
            "id": .string(relation), "from": .string("attachment:\(Self.attachment)"), "type": .string("about"),
            "to": .string("item:\(Self.course)"),
        ])
        write("item", Self.note, [
            "id": .string(Self.note), "kind": .string("note"), "schema_version": .integer(1), "title": .string("트리 정리"),
            "body": .string("트리는 비선형 구조다."), "fields": .object([:]),
        ])
        write("item", Self.task, [
            "id": .string(Self.task), "kind": .string("task"), "schema_version": .integer(1), "title": .string("트리 복습"),
            "due_at": .string("2026-03-05T01:00:00.000Z"),
            "fields": .object(["progress": .string("in_progress"), "reminders": .array([.string("2026-03-04T23:00:00.000Z")])]),
        ])
        write("capture", Self.memo, [
            "id": .string(Self.memo), "device_id": .string(Self.deviceID), "created_at": .string("2026-03-02T00:35:00.000Z"),
            "origin": .object(["type": .string("manual")]), "user_note": .string("스터디룸 예약 안내"),
        ])
        write("conflict_record", Self.record, [
            "id": .string(Self.record), "entity_ref": .string("item:\(Self.note)"),
            "set": .object(["body": .object([
                "from_hash": .string(textHash("트리는 계층 구조다.")), "to": .string("트리는 계층을 이루는 비선형 구조다."),
            ])]),
        ])
        if trouble == .conflictsOnTask {
            write("conflict_record", Self.taskRecord, [
                "id": .string(Self.taskRecord), "entity_ref": .string("item:\(Self.task)"),
                "set": .object(["fields.progress": .object(["from": .string("planned"), "to": .string("blocked")])]),
            ])
        }
        var evidence: [JSONValue] = [.object(["v": .integer(1), "kind": .string("pdf_page"), "blob": .string(sha), "page": .integer(2)])]
        if trouble == .dropsFirstExcerpt { evidence.append(page()) }
        suggest(citing: sha, evidence: evidence)
        lecture(pdf: sha)
        if trouble == .twoInks {
            handwriting(Self.inkOfAnother, by: Self.recording, on: sha, from: CGPoint(x: 0.2, y: 0.2), at: "2026-03-03T01:00:00.000Z")
            handwriting(Self.inkBesideIt, by: Self.deviceID, on: sha, from: CGPoint(x: 0.2, y: 0.4), at: "2026-03-03T02:00:00.000Z", beside: Self.inkOfAnother)
        }
        if trouble == .hasCards {
            flashcard(Self.cards[0], "트리의 뿌리는 몇 개인가?", answer: "하나", citing: sha)
            flashcard(Self.cards[1], "잎이란?", answer: "자식이 없는 노드")
            flashcard(Self.cards[2], "과목 없는 카드", answer: "답", course: false)
        }
        if trouble == .carriesInk || trouble == .carriesOntoOwn { carry(from: sha) }
    }

    /// A card never reviewed, citing the second page of the PDF sha when one is given.
    private func flashcard(_ id: String, _ front: String, answer: String, course: Bool = true, citing sha: String? = nil) {
        var fields: [String: JSONValue] = [:]
        if course { fields["course_id"] = .string(Self.course) }
        if let sha {
            let page = JSONValue.object(["v": .integer(1), "kind": .string("pdf_page"), "blob": .string(sha), "page": .integer(2)])
            fields["refs"] = .array([.object(["key": .string("1"), "locators": .array([page])])])
        }
        write("item", id, [
            "id": .string(id), "kind": .string("flashcard"), "schema_version": .integer(1), "title": .string(front), "body": .string(answer),
            "fields": .object(fields),
        ])
    }

    /// Another edition of the PDF old, of as many pages, in the same course, ink on the first page of each, and the
    /// Suggestion between them.
    private func carry(from old: String) {
        let pdf = Self.pages(3, named: "2판 ")
        let new = Self.digest(pdf)
        blobs[new] = pdf
        write("attachment", Self.secondEdition, [
            "id": .string(Self.secondEdition), "capture_id": .string(Self.capture), "blob_sha256": .string(new),
            "role": .string("file"), "original_filename": .string("트리 2판.pdf"), "detected_mime": .string("application/pdf"),
            "cloud_policy": .string("local_only"),
        ])
        let relation = "attachment:\(Self.secondEdition)|about|item:\(Self.course)"
        write("relation", relation, [
            "id": .string(relation), "from": .string("attachment:\(Self.secondEdition)"), "type": .string("about"),
            "to": .string("item:\(Self.course)"),
        ])
        handwriting(Self.inkToCarry, by: Self.deviceID, on: old, from: CGPoint(x: 0.2, y: 0.2), at: "2026-03-03T01:00:00.000Z")
        let writer = trouble == .carriesOntoOwn ? Self.deviceID : Self.recording
        handwriting(Self.inkOfAnother, by: writer, on: new, from: CGPoint(x: 0.2, y: 0.4), at: "2026-03-03T02:00:00.000Z")
        write("suggestion", Self.carrySuggestion, [
            "id": .string(Self.carrySuggestion), "source_artifact_id": .string(Self.artifact), "action": .string("carry_ink"),
            "proposed": .object(["from": .string(old), "to": .string(new)]),
            "evidence": .array([old, new].map { .object(["v": .integer(1), "kind": .string("document"), "blob": .string($0)]) }),
            "fingerprint": .string(new), "state": .string("open"),
        ])
    }

    /// A layer of one level stroke on the first page of the PDF sha, with the overlay the Hub drew of it.
    private func handwriting(_ id: String, by device: String, on sha: String, from: CGPoint, at created: String, beside: String? = nil) {
        let size = CGSize(width: 600, height: 800)
        let places = [0, 0.2, 0.4].map { CGPoint(x: (from.x + $0) * size.width, y: from.y * size.height) }
        let points = places.map {
            PKStrokePoint(location: $0, timeOffset: 0, size: CGSize(width: 4, height: 4), opacity: 1, force: 1, azimuth: 0, altitude: .pi / 2)
        }
        let path = PKStrokePath(controlPoints: points, creationDate: Date(timeIntervalSince1970: 0))
        let drawing = PKDrawing(strokes: [PKStroke(ink: PKInk(.pen, color: .black), path: path)])
        let box = PageBox(w: size.width, h: size.height, rotation: 0)
        let overlay = UIGraphicsPDFRenderer(bounds: CGRect(origin: .zero, size: size)).pdfData { context in
            context.beginPage()
            UIColor.black.setFill()
            context.fill(CGRect(x: places[0].x, y: places[0].y, width: places[2].x - places[0].x, height: 4))
        }
        let files = [drawing.dataRepresentation(), (try? WireJSON.encode(PencilInk.strokes(of: drawing, on: box))) ?? Data(), overlay]
        let names = files.map(Self.digest)
        for (name, file) in zip(names, files) { blobs[name] = file }
        var row: [String: JSONValue] = [
            "id": .string(id), "target_blob_sha256": .string(sha), "page_number": .integer(1), "author_device_id": .string(device),
            "drawing_blob": .string(names[0]), "strokes_blob": .string(names[1]), "has_ink": .bool(true), "rev": .integer(1),
        ]
        row["conflict_of"] = beside.map { .string($0) }
        write("annotation_layer", id, row)
        let artifact = UUID().uuidString.lowercased()
        write("artifact", artifact, [
            "id": .string(artifact), "artifact_type": .string("overlay"), "subject_ref": .string("blob:\(names[1])"),
            "job_key": .string("overlay:\(id)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(names[2]), "created_at": .string(created),
        ])
    }

    /// The lecture session, whose next note the Hub is making, its recording of one three-second segment and that
    /// segment's transcript, a photo of the board, an earlier and a current AI note, a note forked from the earlier one
    /// citing the PDF's second page, and one forked from the current one.
    private func lecture(pdf sha: String) {
        var summary: [String: JSONValue] = ["blocked_reasons": .object([:])]
        for state in ["pending", "retry_wait", "succeeded", "failed", "blocked", "cancelled"] {
            summary[state] = .integer(0)
        }
        summary["running"] = .integer(1)
        write("item", Self.session, [
            "id": .string(Self.session), "kind": .string("lecture_session"), "schema_version": .integer(1), "title": .string("3주차 트리 순회"),
            "fields": .object([
                "course_id": .string(Self.course),
                "date": .object(["date": .string("2026-03-16"), "tz": .string("Asia/Seoul")]),
            ]),
            "processing_summary": .object(summary),
        ])
        let start: Int64 = 1_000_000_000_000
        func event(_ type: String, _ ms: Int64) -> JSONValue {
            .object(["type": .string(type), "mono_ns": .integer(start + ms * 1_000_000), "media_pos_ms": .integer(ms)])
        }
        write("capture", Self.recording, [
            "id": .string(Self.recording), "device_id": .string(Self.deviceID), "created_at": .string("2026-03-16T00:30:00.000Z"),
            "origin": .object(["type": .string("record")]),
            "timeline": .object([
                "boot_id": .string("b"), "anchors": .array([.object(["wall_ms": .integer(1_773_621_000_000), "mono_ns": .integer(start)])]),
                "events": .array([event("start", 0), event("segment_close", 3000), event("stop", 3000)]),
            ]),
        ])
        let audio = Self.recordingData(seconds: 3)
        let segment = Self.digest(audio)
        blobs[segment] = audio
        write("attachment", Self.segment, [
            "id": .string(Self.segment), "capture_id": .string(Self.recording), "blob_sha256": .string(segment),
            "role": .string("audio_segment"), "seq": .integer(0), "detected_mime": .string("audio/mp4"),
            "cloud_policy": .string("local_only"),
        ])
        let board = Self.photoData()
        let picture = Self.digest(board)
        blobs[picture] = board
        write("attachment", Self.photo, [
            "id": .string(Self.photo), "capture_id": .string(Self.recording), "blob_sha256": .string(picture),
            "role": .string("photo"), "detected_mime": .string("image/jpeg"), "cloud_policy": .string("local_only"),
        ])
        let about = "capture:\(Self.recording)|about|item:\(Self.session)"
        write("relation", about, [
            "id": .string(about), "from": .string("capture:\(Self.recording)"), "type": .string("about"), "to": .string("item:\(Self.session)"),
        ])
        let heard = #"{"blob":"\#(segment)","blocks":["#
            + #"{"block_type":"paragraph","id":"t1","refs":[{"blob":"\#(segment)","end_ms":800,"kind":"media_time","start_ms":0,"v":1}],"text":"오늘은 트리 순회를 봅니다."},"#
            + #"{"block_type":"paragraph","id":"t2","refs":[{"blob":"\#(segment)","end_ms":2000,"kind":"media_time","start_ms":800,"v":1}],"text":"전위 순회부터 시작합니다."},"#
            + #"{"block_type":"paragraph","id":"t3","refs":[{"blob":"\#(segment)","end_ms":3000,"kind":"media_time","start_ms":2000,"v":1}],"text":"뿌리를 먼저 방문합니다."}"#
            + #"],"v":1}"#
        artifact(Self.transcript, type: "transcript", subject: "blob:\(segment)", body: heard, at: "2026-03-16T01:00:00.000Z")
        let recorded = #"{"capture":"\#(Self.recording)","end_ms":2500,"kind":"media_time","start_ms":1000,"v":1}"#
        let page2 = #"{"blob":"\#(sha)","kind":"pdf_page","page":2,"v":1}"#
        let drawn = #"{"blob":"\#(picture)","box":[0,0,1,1],"kind":"image_region","v":1}"#
        let earlier = #"{"blocks":[{"block_type":"paragraph","id":"e1","refs":[\#(page2)],"text":"트리는 계층 구조다."}],"v":1,"warnings":[]}"#
        artifact(Self.earlierNote, type: "lecture_note", subject: "item:\(Self.session)", body: earlier, at: "2026-03-16T01:10:00.000Z")
        let current = #"{"blocks":["#
            + #"{"block_type":"heading","id":"n1","refs":[],"text":"트리 순회"},"#
            + #"{"block_type":"paragraph","id":"n2","refs":[\#(recorded)],"text":"전위 순회는 **뿌리**를 먼저 방문한다."},"#
            + #"{"block_type":"quiz","id":"n3","payload":{"answer":1,"choices":["처음","마지막"],"explanation":"자식을 모두 방문한 뒤입니다."},"refs":[\#(page2)],"text":"후위 순회에서 뿌리는 언제 방문하나?"},"#
            + #"{"block_type":"paragraph","id":"n4","refs":[\#(drawn)],"text":"칠판의 트리 그림을 보세요."}"#
            + #"],"v":1,"warnings":[{"code":"inputs_excluded","payload":{"count":1}}]}"#
        artifact(Self.currentNote, type: "lecture_note", subject: "item:\(Self.session)", body: current, at: "2026-03-16T01:20:00.000Z")
        write("item", Self.fork, [
            "id": .string(Self.fork), "kind": .string("note"), "schema_version": .integer(1), "title": .string("가져온 트리 노트"),
            "body": .string("트리는 계층 구조다.[^1]"),
            "fields": .object([
                "forked_from_artifact": .string(Self.earlierNote),
                "refs": .array([.object(["key": .string("1"), "locators": .array([
                    .object(["v": .integer(1), "kind": .string("pdf_page"), "blob": .string(sha), "page": .integer(2)]),
                ])])]),
            ]),
        ])
        write("item", Self.currentFork, [
            "id": .string(Self.currentFork), "kind": .string("note"), "schema_version": .integer(1), "title": .string("현재 노트 정리"),
            "body": .string("전위 순회는 뿌리를 먼저 방문한다."),
            "fields": .object(["forked_from_artifact": .string(Self.currentNote)]),
        ])
    }

    /// A JPEG of a drawn tree, made as it runs: no image file is committed.
    static func photoData() -> Data {
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 320, height: 240))
        return renderer.jpegData(withCompressionQuality: 0.8) { context in
            UIColor.white.setFill()
            context.fill(CGRect(x: 0, y: 0, width: 320, height: 240))
            UIColor.black.setStroke()
            let path = UIBezierPath()
            path.move(to: CGPoint(x: 160, y: 40))
            path.addLine(to: CGPoint(x: 80, y: 200))
            path.move(to: CGPoint(x: 160, y: 40))
            path.addLine(to: CGPoint(x: 240, y: 200))
            path.lineWidth = 6
            path.stroke()
        }
    }

    /// An Artifact of type about subject, its body JSON a Blob of its own.
    private func artifact(_ id: String, type: String, subject: String, body: String, at created: String) {
        let data = Data(body.utf8)
        let content = Self.digest(data)
        blobs[content] = data
        write("artifact", id, [
            "id": .string(id), "artifact_type": .string(type), "subject_ref": .string(subject), "job_key": .string("\(type):\(id)"),
            "pipeline_version": .string("1"), "input_hashes": .array([]), "content_blob": .string(content), "created_at": .string(created),
        ])
    }

    /// An AAC recording in an MPEG-4 file of a 440 Hz tone, seconds long, made as it runs: no media file is committed.
    static func recordingData(seconds: Int) -> Data {
        let url = FileManager.default.temporaryDirectory.appending(path: "tone-\(UUID().uuidString).m4a")
        defer { try? FileManager.default.removeItem(at: url) }
        let rate = 44_100.0
        do {
            let settings: [String: Any] = [AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: rate, AVNumberOfChannelsKey: 1]
            let file = try AVAudioFile(forWriting: url, settings: settings, commonFormat: .pcmFormatFloat32, interleaved: false)
            let frames = AVAudioFrameCount(rate * Double(seconds))
            guard let buffer = AVAudioPCMBuffer(pcmFormat: file.processingFormat, frameCapacity: frames),
                  let samples = buffer.floatChannelData?[0]
            else { return Data() }
            buffer.frameLength = frames
            for frame in 0..<Int(frames) {
                samples[frame] = Float(sin(2 * Double.pi * 440 * Double(frame) / rate) * 0.2)
            }
            try file.write(from: buffer)
            file.close()
        } catch {
            return Data()
        }
        return (try? Data(contentsOf: url)) ?? Data()
    }

    /// An open Suggestion of a note, citing evidence, the second page of the course's PDF first.
    private func suggest(citing sha: String, evidence: [JSONValue]) {
        write("suggestion", Self.suggestion, [
            "id": .string(Self.suggestion), "source_artifact_id": .string(Self.artifact), "action": .string("create_item"),
            "proposed": .object(["kind": .string("note"), "title": .string("트리 순회 정리"), "fields": .object([:])]),
            "evidence": .array(evidence), "fingerprint": .string(sha), "state": .string("open"),
        ])
    }

    static let snapshotArtifact = "4b6d8f0a-2c4e-4a6b-8d0f-2a4c6e8a0b2d"
    static let extractionArtifact = "6d8f0a2c-4e6a-4b8d-9f2a-4c6e8a0b2d4f"

    /// A web page the Hub fetched, its extraction and the body of that extraction, whose first fetch is dropped: the
    /// web_snapshot evidence citing it.
    private func page() -> JSONValue {
        let html = Data("<html><body><p>순회 과제는 3월 16일까지입니다.</p></body></html>".utf8)
        let snapshot = Self.digest(html)
        blobs[snapshot] = html
        let ref = #"{"block_index":0,"blob":"\#(snapshot)","heading_path":[],"kind":"doc_path","v":1}"#
        let block = #"{"block_type":"paragraph","id":"\#(String(repeating: "0", count: 63))1","refs":[\#(ref)],"text":"순회 과제는 3월 16일까지입니다."}"#
        let extracted = Data(#"{"blob":"\#(snapshot)","blocks":[\#(block)],"extractor":{"id":"html","params":{},"version":"1"},"v":1}"#.utf8)
        let body = Self.digest(extracted)
        blobs[body] = extracted
        dropping = body
        let url = "https://dept.example.invalid/notice"
        write("artifact", Self.snapshotArtifact, [
            "id": .string(Self.snapshotArtifact), "artifact_type": .string("web_snapshot"), "subject_ref": .string("capture:\(Self.capture)"),
            "job_key": .string("web_snapshot:\(snapshot)"), "pipeline_version": .string("1"), "input_hashes": .array([]),
            "content_blob": .string(snapshot), "created_at": .string("2026-03-02T00:40:00.000Z"),
            "fetched": .object(["final_url": .string(url), "media_type": .string("text/html")]),
        ])
        write("artifact", Self.extractionArtifact, [
            "id": .string(Self.extractionArtifact), "artifact_type": .string("extraction"), "subject_ref": .string("blob:\(snapshot)"),
            "job_key": .string("extraction:\(snapshot)"), "pipeline_version": .string("1"), "input_hashes": .array([.string(snapshot)]),
            "content_blob": .string(body), "created_at": .string("2026-03-02T00:41:00.000Z"),
        ])
        return .object(["v": .integer(1), "kind": .string("web_snapshot"), "blob": .string(snapshot), "url": .string(url)])
    }

    private static func digest(_ data: Data) -> String {
        var digest = SHA256()
        digest.update(data)
        return digest.hex()
    }

    /// A PDF of count pages, each saying its number after name.
    static func pages(_ count: Int, named name: String = "") -> Data {
        let renderer = UIGraphicsPDFRenderer(bounds: CGRect(x: 0, y: 0, width: 612, height: 792))
        return renderer.pdfData { context in
            for page in 1...count {
                context.beginPage()
                ("\(name)\(page)쪽" as NSString).draw(at: CGPoint(x: 72, y: 72), withAttributes: [.font: UIFont.systemFont(ofSize: 48)])
            }
        }
    }

    private func json(_ body: Data?) -> [String: JSONValue]? {
        try? WireJSON.decode([String: JSONValue].self, from: body ?? Data())
    }

    private func ok(_ status: Int, _ body: [String: JSONValue]) -> HubResponse {
        response(status, (try? WireJSON.encode(body)) ?? Data(), ["Content-Type": "application/json"])
    }

    private func refusal(_ status: Int, _ code: String) -> HubResponse {
        ok(status, ["code": .string(code), "message": .string("refused: \(code)")])
    }

    private func response(_ status: Int, _ body: Data, _ headers: [String: String] = [:]) -> HubResponse {
        var stamped = headers
        stamped["CampusLife-Hub-Id"] = hubID
        stamped["CampusLife-Epoch"] = Self.epoch
        return HubResponse(status: status, headers: stamped, body: body)
    }
}
#endif
