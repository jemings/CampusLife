import Accessibility
import Foundation

/// What VoiceOver is told of what comes on its own, as a write that ends or a way that waits (#176).
@MainActor
final class Announcer {
    private let post: @MainActor (String) -> Void

    init(post: @escaping @MainActor (String) -> Void = { AccessibilityNotification.Announcement($0).post() }) {
        self.post = post
    }

    func tell(_ text: String, once thing: AnyHashable) {
        post(text)
    }
}
