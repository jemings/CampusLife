import Foundation
import Wire

/// The pre-class alarm, a setting of this device only and no contract field (#16 decision 11).
public struct ClassAlarms: Sendable, Hashable {
    public static let defaultLeadMinutes = 10
    public static let maxLeadMinutes = 120

    public let enabled: Bool
    public let leadMinutes: Int

    /// Off unless the user turns it on (16-Q9): an Android phone rings before class already, and an iPad cannot record.
    public init(enabled: Bool = false, leadMinutes: Int = ClassAlarms.defaultLeadMinutes) throws {
        guard (0...Self.maxLeadMinutes).contains(leadMinutes) else {
            throw StoreError.refused("a lead of \(leadMinutes) minutes, not 0 to \(Self.maxLeadMinutes)")
        }
        self.enabled = enabled
        self.leadMinutes = leadMinutes
    }

    /// enabled with leadMinutes, or with the default lead when leadMinutes is out of range.
    public static func kept(enabled: Bool, leadMinutes: Int) -> ClassAlarms {
        ClassAlarms(enabled: enabled, inRange: (0...maxLeadMinutes).contains(leadMinutes) ? leadMinutes : defaultLeadMinutes)
    }

    private init(enabled: Bool, inRange leadMinutes: Int) {
        self.enabled = enabled
        self.leadMinutes = leadMinutes
    }
}

public enum AlarmKind: Sendable, Hashable {
    case classStart
    case reminder
}

/// One local notification at at; key names it across plans, so a plan replaces the one before it.
public struct Alarm: Sendable, Hashable {
    public let key: String
    public let at: Instant
    public let kind: AlarmKind
    public let itemID: String
    public let title: String
    /// A class's start; nil for a reminder.
    public let startsAt: Instant?
    /// A class's room.
    public let detail: String?
}

/// Which alarms the Items shown ask for (#16 decision 11, D19), as Android's AlarmPlanner: the soonest maxAlarms within
/// horizonDays after now. iOS keeps 64 pending notifications at most (16-Q10).
public enum AlarmPlanner {
    public static let horizonDays: Int64 = 30
    public static let maxAlarms = 64

    public static func plan(items: [UserData.ItemView], classAlarms: ClassAlarms, now: Instant) -> [Alarm] {
        let until = now.millisecondsSinceEpoch + horizonDays * millisecondsPerDay
        let lead = Int64(classAlarms.leadMinutes) * 60_000
        let beforeClass = classAlarms.enabled ? items.flatMap { classes($0, lead: lead, now: now.millisecondsSinceEpoch, until: until) } : []
        var keys = Set<String>()
        let unique = (beforeClass + items.flatMap { reminders($0, now: now.millisecondsSinceEpoch, until: until) })
            .filter { keys.insert($0.key).inserted }
        return unique.enumerated()
            .sorted { ($0.element.at, $0.offset) < ($1.element.at, $1.offset) }
            .prefix(maxAlarms)
            .map(\.element)
    }

    /// The meetings of a course's slots whose alarm, lead before, falls after now and by until.
    private static func classes(_ item: UserData.ItemView, lead: Int64, now: Int64, until: Int64) -> [Alarm] {
        guard item.kind == .course, case .course(let fields)? = try? ItemFields.read(kind: item.kind, fields: item.fields) else {
            return []
        }
        let starts = (fields.scheduleSlots ?? []).flatMap { meetings($0, from: now, until: until + lead) }
            .map(\.start.millisecondsSinceEpoch)
            .filter { $0 - lead > now && $0 - lead <= until }
        return starts.compactMap { start in
            guard let at = try? Instant(millisecondsSinceEpoch: start - lead), let begins = try? Instant(millisecondsSinceEpoch: start) else {
                return nil
            }
            return Alarm(
                key: "class:\(item.id):\(start)", at: at, kind: .classStart, itemID: item.id, title: item.title ?? "", startsAt: begins,
                detail: fields.room
            )
        }
    }

    /// A slot's meetings from from to until, walking only the days of the slot's zone between them.
    private static func meetings(_ slot: LocalTimeRule, from: Int64, until: Int64) -> [Occurrence] {
        guard let zone = TimeZone(identifier: slot.tz) else { return [] }
        let first = CalendarDate(daysSinceEpoch: day(of: from, in: zone) - 1)
        let last = CalendarDate(daysSinceEpoch: day(of: until, in: zone) + 1)
        return (try? slot.occurrences(from: first, until: last)) ?? []
    }

    /// fields.reminders of any kind: each instant after now and by until; none of a done Item, whose reminders are kept
    /// for when it is not done again (#117 decision 1).
    private static func reminders(_ item: UserData.ItemView, now: Int64, until: Int64) -> [Alarm] {
        guard !Agenda.isDone(item.fields), case .array(let listed)? = item.fields["reminders"] else { return [] }
        return listed.compactMap { value -> Alarm? in
            guard case .string(let text) = value, let at = try? Instant(parsing: text),
                  at.millisecondsSinceEpoch > now, at.millisecondsSinceEpoch <= until
            else { return nil }
            return Alarm(
                key: "reminder:\(item.id):\(at.millisecondsSinceEpoch)", at: at, kind: .reminder, itemID: item.id, title: item.title ?? "",
                startsAt: nil, detail: nil
            )
        }
    }

    /// The day in zone of the instant milliseconds, as days since 1970-01-01.
    private static func day(of milliseconds: Int64, in zone: TimeZone) -> Int {
        let offset = Int64(zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(milliseconds) / 1000))) * 1000
        let local = milliseconds + offset
        return Int(local >= 0 ? local / millisecondsPerDay : (local - millisecondsPerDay + 1) / millisecondsPerDay)
    }

    private static let millisecondsPerDay: Int64 = 86_400_000
}
