import Foundation
import Wire

/// The way from a notification to its Item (#176 decision 2): the id of a reminder's notification names the Item, so one
/// planned by an earlier build leads there too.
public enum AlarmRoute {
    /// The id the notification of item's reminder at at has.
    static func reminderID(item: String, at: Instant) -> String {
        "reminder:\(item):\(at.millisecondsSinceEpoch)"
    }

    /// The Item a tap on the notification leads to; nil for one that only opens the app, as a class's, and for an id of
    /// no shape this build writes.
    public static func item(notificationID id: String) -> String? {
        let parts = id.split(separator: ":", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 3, isUUID(parts[1]), let milliseconds = Int64(parts[2]),
              let at = try? Instant(millisecondsSinceEpoch: milliseconds), reminderID(item: parts[1], at: at) == id
        else { return nil }
        return parts[1]
    }
}

/// The text typed in one window that is not saved and that leaving its screen would lose (#176 decision 3). Each editor
/// says whether it has some; the window has some while any does.
public struct UnsavedText: Sendable, Hashable {
    private var editors: Set<UUID> = []

    public init() {}

    public var isEmpty: Bool { editors.isEmpty }

    /// The user changed the text of editor.
    public mutating func changed(_ editor: UUID) {
        editors.insert(editor)
    }

    /// editor closed, its text saved or thrown away.
    public mutating func closed(_ editor: UUID) {
        editors.remove(editor)
    }
}

/// The one way to an Item that waits for a window (#176 decision 3): the first window in front with no unsaved text takes
/// it, and no other does. The app holds one; the last asked replaces one not taken yet.
public struct ItemRoute: Sendable, Hashable {
    public private(set) var waiting: String?
    /// How many were asked for: a way asked for again is another, though it leads to the same Item.
    private var asked = 0

    public init() {}

    public mutating func ask(_ itemID: String) {
        asked += 1
        waiting = itemID
    }

    /// The user does not want it, or went elsewhere on their own.
    public mutating func drop() {
        waiting = nil
    }

    /// The Item a window opens now; nil when none waits, or the window is not in front or would lose text by it.
    public mutating func take(inFront: Bool, over text: UnsavedText) -> String? {
        guard inFront, text.isEmpty, let itemID = waiting else { return nil }
        waiting = nil
        return itemID
    }
}
