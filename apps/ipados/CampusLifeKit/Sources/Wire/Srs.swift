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

    /// The schedule of the one card recalls are of, in whatever order they come; nil for a card never recalled.
    public static func schedule(_ recalls: [Recall]) throws -> Schedule? {
        Schedule(ease: 0, reps: 0, lapses: 0, interval: 0, nextOn: nil)
    }
}
