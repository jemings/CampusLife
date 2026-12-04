import Foundation

/// One meeting of a LocalTimeRule, as instants.
public struct Occurrence: Sendable, Hashable, Codable {
    public var start: Instant
    public var end: Instant
}

extension LocalTimeRule {
    /// The occurrences of this rule on its days from `from` to `until`, both included, in start order (D11; HARNESS
    /// "local_time_rule 전개 vector"). Left to the rule's own range, a window bounds the days a caller walks.
    public func occurrences(from: CalendarDate? = nil, until: CalendarDate? = nil) throws -> [Occurrence] {
        guard let zone = TimeZone(identifier: tz) else {
            throw WireFormatError("\(tz) is not a time zone this system knows")
        }
        let first = max(from ?? fromDate, fromDate)
        let last = min(until ?? untilDate, untilDate)
        var found = Set<Occurrence>()
        var day = first.daysSinceEpoch
        while day <= last.daysSinceEpoch {
            if weekdays.contains(CalendarDate(daysSinceEpoch: day).isoWeekday),
               let opens = Self.instant(on: day, at: start, in: zone),
               let closes = Self.instant(on: day, at: end, in: zone) {
                found.insert(Occurrence(start: opens, end: max(opens, closes)))
            }
            day += 1
        }
        return found.sorted { ($0.start, $0.end) < ($1.start, $1.end) }
    }

    /// The instant of a wall time on a day in a zone, nil outside the years 0001 to 9999. A skipped wall time is read
    /// with the offset before the gap and a repeated one as its first occurrence (HARNESS).
    static func instant(on day: Int, at time: WallTime, in zone: TimeZone) -> Instant? {
        let local = Int64(day) * 86_400 + Int64(time.minutesSinceMidnight) * 60
        let offsets = Set([local - 86_400, local, local + 86_400].map { offset(of: zone, at: $0) })
        let readings = offsets.map { local - $0 }.filter { local - $0 == offset(of: zone, at: $0) }
        let seconds: Int64
        if let earliest = readings.min() {
            seconds = earliest
        } else {
            // In a gap, the reading with the largest offset falls before the transition, where the offset before it holds.
            seconds = local - offset(of: zone, at: local - offsets.max()!)
        }
        return try? Instant(millisecondsSinceEpoch: seconds * 1000)
    }

    private static func offset(of zone: TimeZone, at seconds: Int64) -> Int64 {
        Int64(zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(seconds))))
    }
}
