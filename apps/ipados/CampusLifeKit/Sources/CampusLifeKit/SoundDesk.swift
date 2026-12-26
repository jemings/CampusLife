import Foundation

/// The sound of the device (#178 decision 5). One player at a time has it: the one the user pressed play on last, in
/// whatever window.
public final class SoundDesk: @unchecked Sendable {
    private let lock = NSLock()
    private var holder: (player: UUID, silence: () -> Void)?

    public init() {}

    /// player began to play: the one that had the sound is silenced. silence is called, once at most, as another begins.
    public func take(_ player: UUID, silence: @escaping () -> Void) {
        lock.lock()
        let before = holder
        holder = (player, silence)
        lock.unlock()
        if let before, before.player != player { before.silence() }
    }

    /// player is gone.
    public func release(_ player: UUID) {
        lock.lock()
        defer { lock.unlock() }
        if holder?.player == player { holder = nil }
    }
}
