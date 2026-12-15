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

    public func classAlarms() -> ClassAlarms {
        (try? ClassAlarms(
            enabled: store.bool(forKey: Self.enabledKey) ?? true,
            leadMinutes: store.integer(forKey: Self.leadMinutesKey) ?? ClassAlarms.defaultLeadMinutes
        )) ?? (try! ClassAlarms())
    }

    public func setClassAlarms(_ value: ClassAlarms) {}
}
