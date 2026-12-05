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

    private init(pairing: PairingScreen, status: SyncStatus) {
        self.pairing = pairing
        self.status = status
    }

    static func open() -> Result<AppServices, OpenFailure> {
        do {
            let parts = try Parts(at: try Parts.dataDirectory(), deviceName: UIDevice.current.name)
            let status = SyncStatus(schedule: parts.schedule)
            let link = parts.link
            parts.schedule.pass = {
                let outcome = Result { try link.sync(allowLarge: false) }
                Task { @MainActor in status.ended(outcome) }
            }
            return .success(AppServices(pairing: PairingScreen(model: parts.pairing), status: status))
        } catch {
            return .failure(OpenFailure(description: "\(error)"))
        }
    }
}

/// What the app is made of below its screens, built off the main actor's isolation as none of it is tied to a screen.
struct Parts {
    static let keychainService = "campuslife.link"

    let schedule = ForegroundSchedule()
    let link: DeviceLink
    let pairing: PairingModel

    init(at directory: URL, deviceName: String) throws {
        let now = { Instant.current() }
        let db = try StoreDatabase(path: directory.appending(path: "store.db").path)
        let files = BlobFiles(directory: directory.appending(path: "blobs", directoryHint: .isDirectory))
        let store = SyncStore(db: db, files: files, now: now)
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0"
        link = DeviceLink(
            vault: PairingVault(store: KeychainItem(service: Self.keychainService, account: "link")),
            store: store, schedule: schedule, pairing: Pairing(),
            client: { HubClient(base: $0.url, hubID: $0.hubID, token: $0.token, transport: URLSessionTransport()) },
            engine: { SyncEngine(store: store, hub: $0, appVersion: version, now: now) },
            appVersion: version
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

/// Runs a sync pass on a queue of its own when one is asked for, while the app is open. Passes that run by themselves
/// in the background come with the background uploader (#16 PR6).
final class ForegroundSchedule: SyncSchedule, @unchecked Sendable {
    var pass: (@Sendable () -> Void)?
    private let queue = DispatchQueue(label: "campuslife.sync")
    private let lock = NSLock()
    private var asked = false

    /// A pass that waits already sends this change too, so asking again adds nothing.
    func requestSync() {
        lock.lock()
        defer { lock.unlock() }
        if asked { return }
        asked = true
        queue.async { [self] in
            lock.lock()
            asked = false
            let pass = self.pass
            lock.unlock()
            pass?()
        }
    }

    func keepPeriodic() {}

    func requestLarge() {}

    func stopUntilUserActs() {}
}
