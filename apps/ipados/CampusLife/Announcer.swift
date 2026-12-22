import Accessibility
import Foundation

/// What VoiceOver is told of what comes on its own, as a write that ends or a way that waits (#176): each thing once on
/// this device, however many windows show it.
@MainActor
final class Announcer {
    private let post: @MainActor (String) -> Void
    private var told: Set<AnyHashable> = []

    init(post: @escaping @MainActor (String) -> Void = { AccessibilityNotification.Announcement(Announcer.urgent($0)).post() }) {
        self.post = post
    }

    /// Tells text unless thing, which it is about, was told before.
    func tell(_ text: String, once thing: AnyHashable) {
        if told.insert(thing).inserted { post(text) }
    }

    /// Of high priority: a tapped notification brings the app to the front, and what VoiceOver then reads of the screen
    /// would cut off an announcement of the default one.
    private static func urgent(_ text: String) -> AttributedString {
        var text = AttributedString(text)
        text.accessibilitySpeechAnnouncementPriority = .high
        return text
    }
}
