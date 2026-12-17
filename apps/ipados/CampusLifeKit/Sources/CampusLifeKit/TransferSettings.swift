import Foundation

/// How this device sends its Blobs, kept on this device only (#16 PR6 P8), as Android's largeBlobsOnMetered.
public final class TransferSettings: Sendable {
    public static let largeOnAnyNetworkKey = "large_blobs_on_metered"
    private let store: any SettingsStore

    public init(store: any SettingsStore) {
        self.store = store
    }

    /// Whether the chunks of a Blob over SyncEngine.largeBlobBytes may go over an expensive network; off until the user
    /// turns it on.
    public func largeOnAnyNetwork() -> Bool {
        store.bool(forKey: Self.largeOnAnyNetworkKey) ?? false
    }

    public func setLargeOnAnyNetwork(_ on: Bool) {
        store.set(on, forKey: Self.largeOnAnyNetworkKey)
    }
}
