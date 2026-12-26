import Foundation

let millisecondsPerDay: Int64 = 86_400_000

/// common/instant: a moment, written YYYY-MM-DDTHH:MM:SS.sssZ in UTC with a four-digit year (D11).
public struct Instant: Sendable, Hashable, Comparable, CustomStringConvertible {
    public static let earliestMilliseconds = Int64(daysFromCivil(year: 1, month: 1, day: 1)) * millisecondsPerDay
    public static let latestMilliseconds = Int64(daysFromCivil(year: 10000, month: 1, day: 1)) * millisecondsPerDay - 1

    public let millisecondsSinceEpoch: Int64

    public init(millisecondsSinceEpoch: Int64) throws {
        guard (Self.earliestMilliseconds...Self.latestMilliseconds).contains(millisecondsSinceEpoch) else {
            throw WireFormatError("\(millisecondsSinceEpoch) ms is outside the years 0001 to 9999")
        }
        self.millisecondsSinceEpoch = millisecondsSinceEpoch
    }

    public init(parsing text: String) throws {
        guard let runs = digitRuns(of: text, shaped: "dddd-dd-ddTdd:dd:dd.dddZ"),
              let date = CalendarDate(year: runs[0], month: runs[1], day: runs[2]),
              runs[3] < 24, runs[4] < 60, runs[5] < 60
        else {
            throw WireFormatError("\(text) is not an instant YYYY-MM-DDTHH:MM:SS.sssZ")
        }
        let timeOfDay = Int64(((runs[3] * 60 + runs[4]) * 60 + runs[5]) * 1000 + runs[6])
        try self.init(millisecondsSinceEpoch: Int64(date.daysSinceEpoch) * millisecondsPerDay + timeOfDay)
    }

    public var text: String {
        var days = millisecondsSinceEpoch / millisecondsPerDay
        var rest = millisecondsSinceEpoch % millisecondsPerDay
        if rest < 0 {
            days -= 1
            rest += millisecondsPerDay
        }
        let date = CalendarDate(daysSinceEpoch: Int(days))
        let milliseconds = Int(rest)
        let seconds = milliseconds / 1000
        let hour = zeroPadded(seconds / 3600, width: 2)
        let minute = zeroPadded(seconds / 60 % 60, width: 2)
        let second = zeroPadded(seconds % 60, width: 2)
        return "\(date.text)T\(hour):\(minute):\(second).\(zeroPadded(milliseconds % 1000, width: 3))Z"
    }

    public var description: String { text }

    public static func < (lhs: Instant, rhs: Instant) -> Bool {
        lhs.millisecondsSinceEpoch < rhs.millisecondsSinceEpoch
    }
}

/// A calendar date YYYY-MM-DD from 0001-01-01 to 9999-12-31.
public struct CalendarDate: Sendable, Hashable, Comparable, CustomStringConvertible {
    public let daysSinceEpoch: Int

    public init(daysSinceEpoch: Int) {
        self.daysSinceEpoch = daysSinceEpoch
    }

    public init?(year: Int, month: Int, day: Int) {
        guard (1...9999).contains(year), (1...12).contains(month), (1...daysInMonth(year: year, month: month)).contains(day) else {
            return nil
        }
        daysSinceEpoch = daysFromCivil(year: year, month: month, day: day)
    }

    public init(parsing text: String) throws {
        guard let runs = digitRuns(of: text, shaped: "dddd-dd-dd"), let date = CalendarDate(year: runs[0], month: runs[1], day: runs[2]) else {
            throw WireFormatError("\(text) is not a date YYYY-MM-DD")
        }
        self = date
    }

    public var year: Int { civilFromDays(daysSinceEpoch).year }
    public var month: Int { civilFromDays(daysSinceEpoch).month }
    public var day: Int { civilFromDays(daysSinceEpoch).day }

    /// ISO 8601: Monday is 1 and Sunday is 7.
    public var isoWeekday: Int {
        ((daysSinceEpoch % 7 + 7 + 3) % 7) + 1
    }

    public var text: String {
        let civil = civilFromDays(daysSinceEpoch)
        return "\(zeroPadded(civil.year, width: 4))-\(zeroPadded(civil.month, width: 2))-\(zeroPadded(civil.day, width: 2))"
    }

    public var description: String { text }

    public static func < (lhs: CalendarDate, rhs: CalendarDate) -> Bool {
        lhs.daysSinceEpoch < rhs.daysSinceEpoch
    }
}

/// A wall-clock time HH:MM.
public struct WallTime: Sendable, Hashable, Comparable, CustomStringConvertible {
    public let minutesSinceMidnight: Int

    public static let midnight = WallTime(minutesSinceMidnight: 0)

    /// The time minutes after midnight, taken within a day.
    public init(minutesSinceMidnight minutes: Int) {
        minutesSinceMidnight = (minutes % 1440 + 1440) % 1440
    }

    public init(parsing text: String) throws {
        guard let runs = digitRuns(of: text, shaped: "dd:dd"), runs[0] < 24, runs[1] < 60 else {
            throw WireFormatError("\(text) is not a wall time HH:MM")
        }
        minutesSinceMidnight = runs[0] * 60 + runs[1]
    }

    public var text: String {
        "\(zeroPadded(minutesSinceMidnight / 60, width: 2)):\(zeroPadded(minutesSinceMidnight % 60, width: 2))"
    }

    public var description: String { text }

    public static func < (lhs: WallTime, rhs: WallTime) -> Bool {
        lhs.minutesSinceMidnight < rhs.minutesSinceMidnight
    }
}

extension Instant: Codable {
    public init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        let text = try container.decode(String.self)
        do {
            try self.init(parsing: text)
        } catch {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "\(error)")
        }
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(text)
    }
}

extension CalendarDate: Codable {
    public init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        let text = try container.decode(String.self)
        do {
            try self.init(parsing: text)
        } catch {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "\(error)")
        }
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(text)
    }
}

extension WallTime: Codable {
    public init(from decoder: any Decoder) throws {
        let container = try decoder.singleValueContainer()
        let text = try container.decode(String.self)
        do {
            try self.init(parsing: text)
        } catch {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "\(error)")
        }
    }

    public func encode(to encoder: any Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(text)
    }
}

/// common/local_date: an all-day date in an IANA zone (D11).
public struct LocalDay: Sendable, Hashable, Codable {
    public var date: CalendarDate
    public var tz: String

    public init(date: CalendarDate, tz: String) {
        self.date = date
        self.tz = tz
    }
}

/// common/local_time_rule: a weekly meeting on ISO weekdays between two dates, in an IANA zone (D11).
public struct LocalTimeRule: Sendable, Hashable, Codable {
    public var weekdays: [Int]
    public var start: WallTime
    public var end: WallTime
    public var tz: String
    public var fromDate: CalendarDate
    public var untilDate: CalendarDate

    public init(weekdays: [Int], start: WallTime, end: WallTime, tz: String, fromDate: CalendarDate, untilDate: CalendarDate) {
        self.weekdays = weekdays
        self.start = start
        self.end = end
        self.tz = tz
        self.fromDate = fromDate
        self.untilDate = untilDate
    }

    enum CodingKeys: String, CodingKey {
        case weekdays, start, end, tz
        case fromDate = "from_date"
        case untilDate = "until_date"
    }
}

/// An Item date column: an instant, or an all-day date.
public enum DateValue: Sendable, Hashable, Codable {
    case at(Instant)
    case on(LocalDay)

    public init(from decoder: any Decoder) throws {
        if let text = try? decoder.singleValueContainer().decode(String.self) {
            do {
                self = .at(try Instant(parsing: text))
            } catch {
                throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "\(error)"))
            }
        } else {
            self = .on(try LocalDay(from: decoder))
        }
    }

    public func encode(to encoder: any Encoder) throws {
        switch self {
        case .at(let instant): try instant.encode(to: encoder)
        case .on(let day): try day.encode(to: encoder)
        }
    }
}

/// common/uuid: a lowercase UUIDv4 and nothing around it.
public func isUUID(_ text: String) -> Bool {
    let bytes = Array(text.utf8)
    guard bytes.count == 36 else { return false }
    let hex = Array("0123456789abcdef".utf8)
    for (index, byte) in bytes.enumerated() {
        switch index {
        case 8, 13, 18, 23:
            if byte != UInt8(ascii: "-") { return false }
        case 14:
            if byte != UInt8(ascii: "4") { return false }
        case 19:
            if !Array("89ab".utf8).contains(byte) { return false }
        default:
            if !hex.contains(byte) { return false }
        }
    }
    return true
}
