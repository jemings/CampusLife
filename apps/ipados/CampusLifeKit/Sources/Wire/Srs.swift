import Foundation

/// When a flashcard is next reviewed, computed from its recalls and stored nowhere (#66 decision 4): SM-2 over integers,
/// the ease in thousandths. The contract's srs vectors hold the rule.
public enum Srs {
    /// Where a card's recalls leave it; nextOn is nil when that date is past 9999-12-31.
    public struct Schedule: Sendable, Hashable {
        public let ease: Int64
        public let reps: Int64
        public let lapses: Int64
        public let interval: Int64
        public let nextOn: CalendarDate?
    }

    /// The schedule of the one card recalls are of, in whatever order they come; nil for a card never recalled, which is
    /// due at once. again always counts. A pass counts from the day the card is due and is ignored before it.
    public static func schedule(_ recalls: [Recall]) throws -> Schedule? {
        let zone = try TimeZone.display()
        var ease = newEase
        var reps: Int64 = 0
        var lapses: Int64 = 0
        var interval: Int64 = 0
        var due: Int64?
        for recall in recalls.sorted(by: { ($0.at, $0.id) < ($1.at, $1.id) }) {
            let day = dayCount(of: recall, in: zone)
            if recall.rating == .again {
                reps = 0
                lapses += 1
                interval = 1
            } else {
                if let due, day < due { continue }
                interval = passInterval(reps: reps, interval: interval, ease: ease)
                reps += 1
                ease = max(ease + easeChange(recall.rating), leastEase)
            }
            due = day + interval
        }
        return due.map { due in
            Schedule(
                ease: ease, reps: reps, lapses: lapses, interval: interval,
                nextOn: due > lastDay ? nil : CalendarDate(daysSinceEpoch: Int(due))
            )
        }
    }

    /// The days since 1970-01-01 of the recall's date in zone: a count, which goes on past lastDay.
    private static func dayCount(of recall: Recall, in zone: TimeZone) -> Int64 {
        let wall = recall.at.wallMilliseconds(in: zone)
        return wall >= 0 ? wall / millisecondsPerDay : (wall + 1) / millisecondsPerDay - 1
    }

    /// ease is the one before this pass.
    private static func passInterval(reps: Int64, interval: Int64, ease: Int64) -> Int64 {
        switch reps {
        case 0: 1
        case 1: 6
        default: min((interval * ease + 500) / 1000, longestInterval)
        }
    }

    private static func easeChange(_ rating: Rating) -> Int64 {
        switch rating {
        case .hard: -140
        case .again, .good: 0
        case .easy: 100
        }
    }

    private static let lastDay = Int64(daysFromCivil(year: 9999, month: 12, day: 31))
    private static let newEase: Int64 = 2500
    private static let leastEase: Int64 = 1300
    private static let longestInterval: Int64 = 36_500
}
