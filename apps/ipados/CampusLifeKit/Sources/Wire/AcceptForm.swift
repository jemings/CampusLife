import Foundation

/// A cell the user may change before accepting a Suggestion (#64 decision 2), named by its set key, as Android's
/// wire/Accept.kt names them. course_id, organization_id and reminders are not among them.
public enum Cell: String, Sendable, Hashable, CaseIterable {
    case title
    case body
    case startsAt = "starts_at"
    case dueAt = "due_at"
    case endsAt = "ends_at"
    case allDay = "all_day"
    case category = "fields.category"
    case placeText = "fields.place_text"
    case url = "fields.url"
    case dueText = "fields.due_text"
    case eligibilityText = "fields.eligibility_text"
    case documentsText = "fields.documents_text"
    case scopeText = "fields.scope_text"
    case submission = "fields.submission"
    case progress = "fields.progress"
    case priority = "fields.priority"

    public var key: String { rawValue }

    /// The field name of a fields.<name> key; nil for a column.
    var field: String? {
        rawValue.hasPrefix("fields.") ? String(rawValue.dropFirst("fields.".count)) : nil
    }

    var isDate: Bool { self == .startsAt || self == .dueAt || self == .endsAt }

    /// Whether value is of the type this cell holds; empty fits any.
    func takes(_ value: CellValue) -> Bool {
        switch (self, value) {
        case (_, .empty): true
        case (.allDay, .flag): true
        case (.progress, .progress): true
        case (.priority, .priority): true
        case (.startsAt, .when), (.dueAt, .when), (.endsAt, .when): true
        case (.allDay, _), (.progress, _), (.priority, _), (.startsAt, _), (.dueAt, _), (.endsAt, _): false
        case (_, .text): true
        default: false
        }
    }

    static let dates: [Cell] = [.startsAt, .dueAt, .endsAt]
}

/// What a cell holds.
public enum CellValue: Sendable, Hashable {
    /// Nothing: an emptied cell keeps what was proposed, as accepting never clears a column (D28).
    case empty
    case text(String)
    /// A day and a wall-clock time in the display zone; the time is not sent for an all-day Item (D11).
    case when(CalendarDate, WallTime)
    case flag(Bool)
    case progress(ItemProgress)
    case priority(Priority)
}

/// What AcceptForm.edits judged: the edits to send, or the first cell whose value the contract refuses.
public enum Edits: Sendable, Hashable {
    /// The edits of suggestion.accept; nil when nothing differs from the proposal, as edits is then left out.
    case ok([String: JSONValue]?)
    case invalid(Cell, ItemRule)
}

/// A cell or a value the form does not take: the caller's mistake, never the user's.
public struct AcceptFormMisuse: Error, CustomStringConvertible, Sendable {
    public let description: String
}

/// The cells accepting a Suggestion lets the user change, each holding what was proposed, and the edits of
/// suggestion.accept that the cells changed make (#64 decision 2), as Android's AcceptForm. A create_item offers the
/// columns and the text and choice fields its kind defines; a patch_item only the keys its set proposes, as the Hub
/// takes no other; an add_relation nothing. Times show in zone. While the Item is all-day every date goes out as a local
/// date. The row an accept writes is judged by ItemRules.violations (#16 PR8 decision 3).
///
/// outside holds the dates of the row the accept writes that no cell holds: none for a create, whose cells hold every
/// date; for a patch, those of the cached Item outside its set, or nil when the Item is not cached, and then a patch is
/// judged within its set alone.
public struct AcceptForm: Sendable {
    public let cells: [Cell]
    /// Whether the proposal is all-day: its dates, as proposed(_:) gives them, are days without a time of day.
    public let allDay: Bool
    private let proposals: [Cell: JSONValue]
    private let befores: [Cell: JSONValue]
    private let outside: [Cell: JSONValue]?
    private let zone: TimeZone
    /// The zone a create's local dates turn into instants in: that of the first of them, so its days stay in order.
    private let dayZone: TimeZone

    private init(cells: [Cell], proposals: [Cell: JSONValue], befores: [Cell: JSONValue], outside: [Cell: JSONValue]?, zone: TimeZone) {
        self.cells = cells
        self.proposals = proposals
        self.befores = befores
        self.outside = outside
        self.zone = zone
        if case .bool(let on)? = proposals[.allDay] {
            allDay = on
        } else {
            allDay = Cell.dates.contains { if case .object? = proposals[$0] { true } else { false } }
        }
        dayZone = Cell.dates.lazy.compactMap { cell -> TimeZone? in
            guard case .on(let day)? = proposals[cell].flatMap(Self.date) else { return nil }
            return TimeZone(identifier: day.tz)
        }.first ?? zone
    }

    /// The form of suggestion, or nil when it cannot be accepted and is only dismissed. item is the cached row of the
    /// Item a patch_item changes, or nil when it is not cached; other actions take none, and a row of another Item is
    /// not used.
    public static func of(_ suggestion: Suggestion, zone: TimeZone, item: [String: JSONValue]? = nil) -> AcceptForm? {
        guard suggestion.acceptable else { return nil }
        let proposed = suggestion.proposed
        switch suggestion.proposal() {
        case .newItem(let data):
            let names = ItemFields.names(of: data.kind)
            let cells = Cell.allCases.filter { cell in cell.field.map(names.contains) ?? true }
            var fields: [String: JSONValue] = [:]
            if case .object(let members)? = proposed["fields"] { fields = members }
            let proposals = present(cells) { cell in cell.field.map { fields[$0] } ?? proposed[cell.key] }
            return AcceptForm(cells: cells, proposals: proposals, befores: [:], outside: [:], zone: zone)
        case .itemPatch:
            guard case .object(let set)? = proposed["set"] else { return nil }
            let cells = Cell.allCases.filter { set[$0.key] != nil }
            func entry(_ cell: Cell, _ side: String) -> JSONValue? {
                guard case .object(let members)? = set[cell.key] else { return nil }
                return members[side]
            }
            let row = item.flatMap { $0["id"] == proposed["id"] ? $0 : nil }
            let outside = row.map { row in present(Cell.dates.filter { !cells.contains($0) }) { row[$0.key] } }
            return AcceptForm(
                cells: cells, proposals: present(cells) { entry($0, "to") }, befores: present(cells) { entry($0, "from") },
                outside: outside, zone: zone
            )
        case .newRelation, .inkCarry:
            return AcceptForm(cells: [], proposals: [:], befores: [:], outside: [:], zone: zone)
        case .unknown:
            return nil
        }
    }

    /// What cell holds before the user changes it.
    public func proposed(_ cell: Cell) throws -> CellValue {
        try own(cell)
        if cell == .allDay { return .flag(allDay) }
        return proposals[cell].map { value(of: cell, $0) } ?? .empty
    }

    /// What cell goes out as when the user leaves it, while the Item is all-day or not as allDay says: the proposal, a
    /// date of it in the form all-day takes, as edits(_:) sends it. A screen shows this, so what it shows is what goes out.
    public func held(_ cell: Cell, allDay: Bool) throws -> CellValue {
        try own(cell)
        if cell == .allDay { return .flag(allDay) }
        return kept(cell, allDay: allDay).map { value(of: cell, $0) } ?? .empty
    }

    /// The edits that changes make, judged by the contract's rules on the row the accept would write: each cell changed
    /// to a value other than the proposed one, a cell emptied or left blank keeping the proposal. Turning all-day on or
    /// off sends the dates not changed too, in the form all-day takes. A cell not among cells, or a value of another
    /// type than its cell holds, is the caller's mistake and throws.
    public func edits(_ changes: [Cell: CellValue]) throws -> Edits {
        for (cell, value) in changes {
            try own(cell)
            guard cell.takes(value) else { throw AcceptFormMisuse(description: "\(cell.key) does not take \(value)") }
        }
        var allDay = self.allDay
        if case .flag(let on)? = changes[.allDay] { allDay = on }
        var row: [Cell: JSONValue] = [:]
        var edits: [String: JSONValue] = [:]
        if allDay != self.allDay { edits[Cell.allDay.key] = .bool(allDay) }
        for cell in cells where cell != .allDay {
            let proposed = proposals[cell].map { normal(cell, $0) }
            guard let value = changes[cell].flatMap({ written(cell, $0, allDay: allDay) }) ?? kept(cell, allDay: allDay) else { continue }
            if value != proposed {
                if let rule = broken(cell, value) { return .invalid(cell, rule) }
                edits[cell.key] = value
            }
            row[cell] = value
        }
        row.merge(outside ?? [:]) { cell, _ in cell }
        if let invalid = judged(row, allDay: allDay, changes: changes) { return invalid }
        return .ok(edits.isEmpty ? nil : edits)
    }

    private func own(_ cell: Cell) throws {
        guard cells.contains(cell) else { throw AcceptFormMisuse(description: "\(cell.key) is not a cell of this Suggestion") }
    }

    private func value(of cell: Cell, _ json: JSONValue) -> CellValue {
        switch cell {
        case .startsAt, .dueAt, .endsAt:
            switch Self.date(json) {
            case .at(let instant)?:
                let local = Self.local(instant, in: zone)
                return .when(local.date, WallTime(minutesSinceMidnight: Int(local.milliseconds / 60_000)))
            case .on(let day)?: return .when(day.date, .midnight)
            case nil: return .empty
            }
        case .progress:
            guard case .string(let text) = json, let progress = ItemProgress(rawValue: text) else { return .empty }
            return .progress(progress)
        case .priority:
            guard case .string(let text) = json, let priority = Priority(rawValue: text) else { return .empty }
            return .priority(priority)
        case .allDay:
            guard case .bool(let on) = json else { return .empty }
            return .flag(on)
        default:
            guard case .string(let text) = json else { return .empty }
            return .text(text)
        }
    }

    /// The proposal of cell as it goes out unchanged while all-day is allDay; nil when nothing is proposed.
    private func kept(_ cell: Cell, allDay: Bool) -> JSONValue? {
        guard let proposal = proposals[cell].map({ normal(cell, $0) }) else { return nil }
        guard cell.isDate, let date = Self.date(proposal) else { return proposal }
        return Self.json(moved(cell, date, allDay: allDay))
    }

    /// What a changed cell goes out as; nil when it keeps the proposal. A date the user left as the cell shows it goes
    /// out as it was held, its seconds and zone with it.
    private func written(_ cell: Cell, _ value: CellValue, allDay: Bool) -> JSONValue? {
        switch value {
        case .empty:
            return nil
        case .text(let typed):
            let text = text(cell, cell == .url ? typed.trimmingCharacters(in: .whitespacesAndNewlines) : typed)
            return text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : .string(text)
        case .when(let date, let time):
            let held = kept(cell, allDay: allDay)
            if let held, self.value(of: cell, held) == value { return held }
            if allDay {
                var tz = zone.identifier
                if case .on(let day)? = proposals[cell].flatMap(Self.date) { tz = day.tz }
                return Self.json(.on(LocalDay(date: date, tz: tz)))
            }
            guard let instant = Self.instant(on: date, at: Int64(time.minutesSinceMidnight) * 60_000, in: zone) else { return held }
            return Self.json(.at(instant))
        case .flag(let on):
            return .bool(on)
        case .progress(let progress):
            return .string(progress.rawValue)
        case .priority(let priority):
            return .string(priority.rawValue)
        }
    }

    /// A proposed date in the form allDay takes. Turned on, an instant is its local date in the display zone. Turned off,
    /// a patch's date whose set had an instant before keeps the proposed day at that instant's time of day, both read in
    /// the proposal's zone, so a day not moved goes back to that instant. Any other local date becomes the instant its
    /// day starts in dayZone, and an end the instant that day ends, so a one-day span keeps its length.
    private func moved(_ cell: Cell, _ date: DateValue, allDay: Bool) -> DateValue {
        switch date {
        case .at(let instant) where allDay:
            return .on(LocalDay(date: Self.local(instant, in: zone).date, tz: zone.identifier))
        case .on(let day) where !allDay:
            if case .at(let before)? = befores[cell].flatMap(Self.date), let tz = TimeZone(identifier: day.tz),
               let instant = Self.instant(on: day.date, at: Self.local(before, in: tz).milliseconds, in: tz) {
                return .at(instant)
            }
            let start = CalendarDate(daysSinceEpoch: day.date.daysSinceEpoch + (cell == .endsAt ? 1 : 0))
            return Self.instant(on: start, at: 0, in: dayZone).map(DateValue.at) ?? date
        default:
            return date
        }
    }

    /// The rule a changed url or category breaks (ItemRules: capture/capture.json url, common/open_name.json).
    private func broken(_ cell: Cell, _ value: JSONValue) -> ItemRule? {
        guard let field = cell.field else { return nil }
        let rules = ItemRules.violations(["fields": .object([field: value])])
        switch cell {
        case .url: return rules.contains(.url) ? .url : nil
        case .category: return rules.contains(.openName) ? .openName : nil
        default: return nil
        }
    }

    /// item/item.json dates_follow_all_day, dependentRequired and x-range-order on the dates of row, as ItemRules reads
    /// them. dates_follow_all_day is judged once a cell turns all-day on or off. Of the start and end, the end is blamed
    /// when it is a cell that changed or the start did not; else the start. A pair neither of whose dates is a cell is
    /// the Item's own and not judged here, nor a start a patch of an uncached Item leaves unknown.
    private func judged(_ row: [Cell: JSONValue], allDay: Bool, changes: [Cell: CellValue]) -> Edits? {
        var json: [String: JSONValue] = ["all_day": .bool(allDay)]
        for (cell, value) in row {
            json[cell.key] = value
        }
        let rules = ItemRules.violations(json)
        if cells.contains(.allDay), rules.contains(.datesFollowAllDay) { return .invalid(.allDay, .datesFollowAllDay) }
        guard cells.contains(.startsAt) || cells.contains(.endsAt) else { return nil }
        let blamed: Cell = cells.contains(.endsAt) && (changes[.endsAt] != nil || changes[.startsAt] == nil) ? .endsAt : .startsAt
        if rules.contains(.endsNeedStart), cells.contains(.startsAt) || outside != nil { return .invalid(blamed, .endsNeedStart) }
        if rules.contains(.rangeOrder) { return .invalid(blamed, .rangeOrder) }
        return nil
    }

    private func normal(_ cell: Cell, _ proposed: JSONValue) -> JSONValue {
        if cell.isDate, let date = Self.date(proposed) { return Self.json(date) }
        if case .string(let text) = proposed, cell.field != nil || [.title, .body].contains(cell) { return .string(self.text(cell, text)) }
        return proposed
    }

    /// NFC, and an x-text column (item/item.json body) with LF line ends (E7).
    private func text(_ cell: Cell, _ text: String) -> String {
        let normal = text.precomposedStringWithCanonicalMapping
        guard textColumns[.item]?.contains(cell.key) == true else { return normal }
        return normal.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
    }

    private static func present(_ cells: [Cell], _ at: (Cell) -> JSONValue?) -> [Cell: JSONValue] {
        var found: [Cell: JSONValue] = [:]
        for cell in cells {
            if let value = at(cell), value != .null { found[cell] = value }
        }
        return found
    }

    static func date(_ json: JSONValue) -> DateValue? {
        try? json.decoded(as: DateValue.self)
    }

    static func json(_ date: DateValue) -> JSONValue {
        switch date {
        case .at(let instant): .string(instant.text)
        case .on(let day): .object(["date": .string(day.date.text), "tz": .string(day.tz)])
        }
    }

    /// The local date of instant in zone, and the milliseconds since that day began.
    static func local(_ instant: Instant, in zone: TimeZone) -> (date: CalendarDate, milliseconds: Int64) {
        let ms = instant.millisecondsSinceEpoch
        let seconds = ms >= 0 ? ms / 1000 : (ms - 999) / 1000
        let offset = Int64(zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(seconds)))) * 1000
        let local = ms + offset
        let day = local >= 0 ? local / 86_400_000 : (local - 86_399_999) / 86_400_000
        return (CalendarDate(daysSinceEpoch: Int(day)), local - day * 86_400_000)
    }

    /// The instant milliseconds into date in zone, as LocalTimeRule reads a wall time: a skipped time with the offset
    /// before the gap, a repeated one as its first occurrence; nil outside the years 0001 to 9999.
    static func instant(on date: CalendarDate, at milliseconds: Int64, in zone: TimeZone) -> Instant? {
        let local = Int64(date.daysSinceEpoch) * 86_400_000 + milliseconds
        func offset(_ ms: Int64) -> Int64 {
            Int64(zone.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(ms) / 1000))) * 1000
        }
        let offsets = Set([local - 86_400_000, local, local + 86_400_000].map(offset))
        let readings = offsets.map { local - $0 }.filter { local - $0 == offset($0) }
        let utc = readings.min() ?? local - offset(local - (offsets.max() ?? 0))
        return try? Instant(millisecondsSinceEpoch: utc)
    }
}
