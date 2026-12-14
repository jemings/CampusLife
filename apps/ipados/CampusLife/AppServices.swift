import CampusLifeKit
import Foundation
import UIKit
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

    private init(pairing: PairingScreen, status: SyncStatus, schedule: ForegroundSchedule, materials: MaterialsScreen) {
        self.pairing = pairing
        self.status = status
        self.schedule = schedule
        self.materials = materials
    }

    static func open() -> Result<AppServices, OpenFailure> {
        do {
            let parts = try Parts(at: try Parts.dataDirectory(), deviceName: UIDevice.current.name)
            let status = SyncStatus(schedule: parts.schedule)
            let link = parts.link
            let materials = MaterialsScreen(link: link, files: parts.materials, exports: parts.exports)
            parts.schedule.use(pass: { try link.sync(allowLarge: false) }) { outcome in
                Task { @MainActor in
                    status.ended(outcome)
                    materials.reload()
                }
            }
            return .success(AppServices(
                pairing: PairingScreen(model: parts.pairing), status: status, schedule: parts.schedule, materials: materials
            ))
        } catch {
            return .failure(OpenFailure(description: "\(error)"))
        }
    }
}

/// What the app is made of below its screens, built off the main actor's isolation as none of it is tied to a screen.
struct Parts {
    static let keychainService = "campuslife.link"

    let schedule = ForegroundSchedule(timer: QueueTimer())
    let link: DeviceLink
    let pairing: PairingModel
    let materials: MaterialFiles
    let cost = NetworkCost()
    /// Where the save sheet's copies are linked, on the volume of the copies; what a sheet left at a quit goes here.
    let exports = FileManager.default.temporaryDirectory.appending(path: "hub-exports", directoryHint: .isDirectory)

    init(at directory: URL, deviceName: String) throws {
        let now = { Instant.current() }
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        try Self.protect(directory)
        let files = BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory))
        let copiesDirectory = try Self.copiesDirectory(in: directory)
        try Self.protect(copiesDirectory)
        let copies = HubCopies(directory: copiesDirectory, now: { Instant.current().millisecondsSinceEpoch })
        let store = SyncStore(db: db, files: files, copies: copies, now: now)
        try? FileManager.default.removeItem(at: exports)
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        link = DeviceLink(
            vault: PairingVault(store: KeychainItem(service: Self.keychainService, account: "link")),
            store: store, schedule: schedule, pairing: Pairing(),
            client: { HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: URLSessionTransport()) },
            engine: { SyncEngine(store: store, hub: $0, appVersion: version, now: now) },
            appVersion: version
        )
        let paired = link
        let network = cost
        materials = MaterialFiles(
            originals: files, copies: copies,
            hub: { paired.current().map { HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: URLSessionTransport()) } },
            metered: { network.isExpensive }
        )
        pairing = PairingModel(
            link: link,
            run: { work in DispatchQueue.global(qos: .userInitiated).async(execute: work) },
            deviceName: PairingInput.deviceName(deviceName),
            sent: SentSecrets(file: directory.appending(path: "sent-secrets"))
        )
    }

    /// The store lives in Application Support, left out of backups (decision 13): a restored iPad pairs again and pulls.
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
