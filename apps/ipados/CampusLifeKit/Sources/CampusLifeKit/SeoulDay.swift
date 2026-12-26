import Foundation
import Wire

extension Instant {
    /// The day it falls on in the display zone.
    var seoulDay: CalendarDate {
        CalendarDate(daysSinceEpoch: Int(wall / millisecondsPerDay))
    }

    /// How long until the day turns there: 1 to a whole day.
    var millisecondsToMidnight: Int64 {
        millisecondsPerDay - wall % millisecondsPerDay
    }

    /// The display zone's clock, in milliseconds from 1970-01-01T00:00 there.
    private var wall: Int64 {
        let date = Date(timeIntervalSince1970: TimeInterval(millisecondsSinceEpoch) / 1000)
        let zone = TimeZone(identifier: displayZone) ?? .current
        return millisecondsSinceEpoch + Int64(zone.secondsFromGMT(for: date)) * 1000
    }
}

private let millisecondsPerDay: Int64 = 86_400_000
