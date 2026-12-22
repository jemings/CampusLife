import Foundation

/// How long this device keeps the originals the Hub holds in a backup, kept on this device only (D14), under Android's
/// name.
public final class StorageSettings: Sendable {
    public static let retentionDaysKey = "retention_days"
    public static let defaultRetentionDays = 7
    public static let retentionDaysAllowed = 1...365
    private let store: any SettingsStore

    public init(store: any SettingsStore) {
        self.store = store
    }

    /// The days counted from an original's Hub backup, always within retentionDaysAllowed.
    public func retentionDays() -> Int {
        Self.allowed(store.integer(forKey: Self.retentionDaysKey) ?? Self.defaultRetentionDays)
    }

    public func setRetentionDays(_ days: Int) {
        store.set(Self.allowed(days), forKey: Self.retentionDaysKey)
    }

    private static func allowed(_ days: Int) -> Int {
        min(max(days, retentionDaysAllowed.lowerBound), retentionDaysAllowed.upperBound)
    }
}
