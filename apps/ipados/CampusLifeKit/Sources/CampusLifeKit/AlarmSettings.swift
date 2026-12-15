import Foundation

/// Where this device keeps its settings.
public protocol SettingsStore: Sendable {
    func integer(forKey key: String) -> Int?
    func bool(forKey key: String) -> Bool?
    func set(_ value: Int, forKey key: String)
    func set(_ value: Bool, forKey key: String)
}

/// The pre-class alarm setting, kept on this device only.
public final class AlarmSettings: Sendable {
    public static let enabledKey = "class_alarm_enabled"
    public static let leadMinutesKey = "class_alarm_lead_minutes"

    private let store: any SettingsStore

    public init(store: any SettingsStore) {
        self.store = store
    }

    /// The setting kept; one never set is off, and a lead out of range reads as the default.
    public func classAlarms() -> ClassAlarms {
        ClassAlarms.kept(
            enabled: store.bool(forKey: Self.enabledKey) ?? false,
            leadMinutes: store.integer(forKey: Self.leadMinutesKey) ?? ClassAlarms.defaultLeadMinutes
        )
    }

    public func setClassAlarms(_ value: ClassAlarms) {
        store.set(value.enabled, forKey: Self.enabledKey)
        store.set(value.leadMinutes, forKey: Self.leadMinutesKey)
    }
}
