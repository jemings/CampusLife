import Testing

@testable import CampusLifeKit

/// What marks the line of a transcript heard now (#239 decision 9).
struct PlayheadTests {
    @Test func theMarkDoesNotGoBackToThePlaceLeftWhileThePlayerMoves() {
        var playhead = Playhead()
        playhead.follow(400)
        #expect(playhead.ms == 400)

        let move = playhead.move(to: 90_000)
        #expect(playhead.ms == 90_000)
        playhead.follow(450)
        #expect(playhead.ms == 90_000)

        playhead.ended(move)
        playhead.follow(90_100)
        #expect(playhead.ms == 90_100)
    }

    /// A move that another cut off ends too, before the player is where the last one takes it.
    @Test func theEndOfAnEarlierMoveIsNotTheEndOfTheLast() {
        var playhead = Playhead()
        let first = playhead.move(to: 90_000)
        let last = playhead.move(to: 30_000)

        playhead.ended(first)
        playhead.follow(450)
        #expect(playhead.ms == 30_000)

        playhead.ended(last)
        playhead.follow(30_050)
        #expect(playhead.ms == 30_050)
    }
}
