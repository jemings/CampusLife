/// A contract rule an Item row breaks; each is named by where the contract states it. These are the rules Android's
/// EditRule names (wire/Accept.kt) and the field types of the Item's kind: what the Hub's schema check of a create item
/// would refuse in the values a user picks (#16 PR8 decision 3). The Hub's check may refuse more.
public enum ItemRule: String, Sendable, Hashable, CaseIterable {
    /// capture/capture.json#/properties/url, which a url field refers to: http(s) and no space or control character.
    case url
    /// common/open_name.json, which a category field refers to: ^[a-z][a-z_]*$.
    case openName
    /// item/item.json dependentRequired: ends_at needs starts_at.
    case endsNeedStart
    /// item/item.json x-range-order: ends_at is not before starts_at; two local dates compare by their dates.
    case rangeOrder
    /// item/item.json dates_follow_all_day: every date of an all-day Item is a local date, and of another an instant.
    case datesFollowAllDay
    /// item/fields/<kind>.json: each field of a known kind has the type the kind defines (ItemFields.read).
    case fieldsOfKind
}

public enum ItemRules {
    /// The rules row, an Item as the changes feed carries it, breaks, in ItemRule's order; empty when it keeps them all.
    public static func violations(_ row: [String: JSONValue]) -> [ItemRule] {
        []
    }

    public static func isURL(_ text: String) -> Bool {
        false
    }

    public static func isOpenName(_ text: String) -> Bool {
        false
    }

    public static func isECMASpace(_ scalar: Unicode.Scalar) -> Bool {
        false
    }
}
