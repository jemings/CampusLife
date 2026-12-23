import Foundation

/// Where a recording is, as its transcript marks it. A player goes on telling the place it left until a move has ended,
/// so what it tells meanwhile is not read (#239 decision 9).
public struct Playhead: Sendable {
    public private(set) var ms: Int64 = 0
    /// The last move, until it ends.
    private var moving: Int?
    private var moves = 0

    public init() {}

    /// The player was asked to go to ms, which is marked at once. Returns the move, for ended(_:).
    public mutating func move(to ms: Int64) -> Int {
        self.ms = ms
        moves += 1
        moving = moves
        return moves
    }

    /// move ended, there or cut off by another.
    public mutating func ended(_ move: Int) {
        if moving == move { moving = nil }
    }

    /// The player tells that it is at ms.
    public mutating func follow(_ ms: Int64) {
        if moving == nil { self.ms = ms }
    }
}
