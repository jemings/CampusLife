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
        var broken: Set<ItemRule> = []
        var fields: [String: JSONValue] = [:]
        switch row["fields"] {
        case .object(let members)?: fields = members
        case nil: break
        default: broken.insert(.fieldsOfKind)
        }
        if case .string(let kind)? = row["kind"], (try? ItemFields.read(kind: ItemKind(rawValue: kind), fields: fields)) == nil {
            broken.insert(.fieldsOfKind)
        }
        if case .string(let url)? = fields["url"], !isURL(url) {
            broken.insert(.url)
        }
        if case .string(let category)? = fields["category"], !isOpenName(category) {
            broken.insert(.openName)
        }
        let allDay = row["all_day"] == .bool(true)
        for key in dateKeys {
            switch row[key] {
            case nil, .null?: continue
            case .object?: if !allDay { broken.insert(.datesFollowAllDay) }
            case .string?: if allDay { broken.insert(.datesFollowAllDay) }
            default: broken.insert(.datesFollowAllDay)
            }
        }
        let start = present(row["starts_at"])
        if let end = present(row["ends_at"]) {
            if let start {
                if let start = try? start.decoded(as: DateValue.self), let end = try? end.decoded(as: DateValue.self),
                   isBefore(end, start) {
                    broken.insert(.rangeOrder)
                }
            } else {
                broken.insert(.endsNeedStart)
            }
        }
        return ItemRule.allCases.filter(broken.contains)
    }

    /// The url pattern of capture/capture.json, its \s read as ECMA-262 reads it (isECMASpace), scalar by scalar.
    public static func isURL(_ text: String) -> Bool {
        let scalars = Array(text.unicodeScalars)
        for scheme in ["http://", "https://"] {
            let prefix = Array(scheme.unicodeScalars)
            guard scalars.starts(with: prefix) else { continue }
            let rest = scalars.dropFirst(prefix.count)
            return !rest.isEmpty && rest.allSatisfy { scalar in
                !isECMASpace(scalar) && !(0x00...0x1F).contains(scalar.value) && !(0x7F...0x9F).contains(scalar.value)
            }
        }
        return false
    }

    /// common/open_name.json: ^[a-z][a-z_]*$.
    public static func isOpenName(_ text: String) -> Bool {
        let scalars = Array(text.unicodeScalars)
        guard let first = scalars.first, lowercase.contains(first.value) else { return false }
        return scalars.dropFirst().allSatisfy { lowercase.contains($0.value) || $0 == "_" }
    }

    /// What the contract's \s matches: ECMA-262's WhiteSpace (U+0009, U+000B, U+000C, the Zs spaces, U+FEFF) and
    /// LineTerminator (U+000A, U+000D, U+2028, U+2029), as Android's ECMA_SPACE writes them out.
    public static func isECMASpace(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar.value {
        case 0x09...0x0D, 0x20, 0xA0, 0x1680, 0x2000...0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000, 0xFEFF:
            return true
        default:
            return false
        }
    }

    private static let dateKeys = ["starts_at", "due_at", "ends_at"]
    private static let lowercase: ClosedRange<UInt32> = 0x61...0x7A

    private static func present(_ value: JSONValue?) -> JSONValue? {
        value == .null ? nil : value
    }

    private static func isBefore(_ end: DateValue, _ start: DateValue) -> Bool {
        switch (start, end) {
        case (.at(let start), .at(let end)): return end < start
        case (.on(let start), .on(let end)): return end.date < start.date
        default: return false
        }
    }
}
