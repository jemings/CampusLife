import Foundation

/// The IANA zone a screen shows instants in (D11); the Hub keeps them in UTC.
public let displayZone = "Asia/Seoul"

extension Instant {
    /// The instant as every screen shows it to the minute: in the display zone, with the calendar's year (D11).
    public var displayed: String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: displayZone)
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: Double(millisecondsSinceEpoch) / 1000))
    }
}

/// A minute as the clock of the display zone shows it, and as a screen's date input gives it back (D11).
public struct DisplayedMinute: Sendable, Hashable, Codable {
    public var date: CalendarDate
    public var time: WallTime

    public init(date: CalendarDate, time: WallTime) {
        self.date = date
        self.time = time
    }

    /// The minute that clock shows at milliseconds from 1970-01-01T00:00Z; an instant's seconds are left out.
    public init(millisecondsSinceEpoch milliseconds: Int64) throws {
        let wall = milliseconds + (try TimeZone.display()).offsetMilliseconds(at: milliseconds)
        let intoDay = (wall % millisecondsPerDay + millisecondsPerDay) % millisecondsPerDay
        date = CalendarDate(daysSinceEpoch: Int((wall - intoDay) / millisecondsPerDay))
        time = WallTime(minutesSinceMidnight: Int(intoDay / 60_000))
    }

    /// The instant it begins at, a repeated one its first; nil outside the years an instant holds.
    public var instant: Instant? {
        let wall = Int64(date.daysSinceEpoch) * millisecondsPerDay + Int64(time.minutesSinceMidnight) * 60_000
        return try? TimeZone.display().instant(atWallMilliseconds: wall)
    }
}
