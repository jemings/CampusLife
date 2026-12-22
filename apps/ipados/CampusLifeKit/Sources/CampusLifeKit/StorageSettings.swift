import Foundation

public final class StorageSettings: Sendable {
    public init(store: any SettingsStore) {}

    public func retentionDays() -> Int { 0 }

    public func setRetentionDays(_ days: Int) {}
}
