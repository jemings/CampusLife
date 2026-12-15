import CampusLifeKit
import SwiftUI
import Wire

/// "Inbox": the cards that wait on the user, then the captures to classify, then what this device decided, each part
/// drawn up to Inbox.shownRows with how many more there are.
struct InboxView: View {
    @ObservedObject var screen: InboxScreen
    /// Opens a pdf_page in "Hub의 자료".
    let jump: (Locator) -> Void
    @State private var editing: Review.Card?

    var body: some View {
        List {
            if screen.cards.isEmpty && screen.captures.isEmpty {
                Text("검토할 것이 없습니다.").foregroundStyle(.secondary)
            }
            if !screen.cards.isEmpty {
                Section("검토할 제안") {
                    ForEach(screen.cards.prefix(Inbox.shownRows)) { card in
                        CardRow(screen: screen, card: card, edit: { editing = card }, jump: jump)
                    }
                    more(screen.cards.count)
                }
            }
            if !screen.captures.isEmpty {
                Section("분류할 기록") {
                    ForEach(screen.captures.prefix(Inbox.shownRows), id: \.id) { capture in
                        CaptureRow(screen: screen, capture: capture)
                    }
                    more(screen.captures.count)
                }
            }
            if !screen.decided.isEmpty {
                Section("이 기기에서 결정한 것") {
                    ForEach(screen.decided) { card in
                        CardRow(screen: screen, card: card, edit: {}, jump: jump)
                    }
                }
            }
        }
        .navigationTitle("Inbox")
        .onAppear { screen.reload() }
        .sheet(item: $editing) { card in
            if let editor = AcceptEditor(card: card, leave: { editing = nil }) {
                AcceptSheet(screen: screen, editor: editor)
            }
        }
        .alert(notice ?? "", isPresented: noticed) {
            Button("확인") { screen.notice = nil }
        }
    }

    @ViewBuilder private func more(_ count: Int) -> some View {
        if count > Inbox.shownRows {
            Text("외 \(count - Inbox.shownRows)개").foregroundStyle(.secondary)
        }
    }

    private var notice: String? {
        switch screen.notice {
        case nil: nil
        case .notTaken?: "그 사이 결정됐거나 사라진 제안이라 보내지 않았습니다."
        case .failed(let text)?: "보내지 못했습니다: \(text)"
        }
    }

    private var noticed: Binding<Bool> {
        Binding(get: { screen.notice != nil }, set: { if !$0 { screen.notice = nil } })
    }
}

/// One Suggestion: what it proposes, where it stands, its evidence, and the decisions it takes now.
struct CardRow: View {
    @ObservedObject var screen: InboxScreen
    let card: Review.Card
    let edit: () -> Void
    let jump: (Locator) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(Self.title(card)).font(.headline)
            if let line = Self.line(card.decision) {
                Text(line).font(.caption).foregroundStyle(.orange)
            }
            if let pair = Self.pairLine(card) {
                Text(pair).font(.caption).foregroundStyle(.secondary)
                    .accessibilityIdentifier("inbox.pairAccepted")
            }
            ForEach(Array(card.suggestion.locators().enumerated()), id: \.offset) { _, locator in
                Evidence(screen: screen, card: card, locator: locator, jump: jump)
            }
            if screen.decides(card) {
                HStack {
                    if screen.acceptsAsProposed(card) {
                        Button("수락") { screen.accept(card) }
                            .accessibilityIdentifier("inbox.accept")
                    }
                    if let form = card.form, !form.cells.isEmpty {
                        Button("고쳐서 수락", action: edit)
                            .accessibilityIdentifier("inbox.edit")
                    }
                    Button("거절", role: .destructive) { screen.dismiss(card) }
                        .accessibilityIdentifier("inbox.dismiss")
                }
                .buttonStyle(.bordered)
            }
        }
        .padding(.vertical, 4)
    }

    static func title(_ card: Review.Card) -> String {
        switch card.suggestion.proposal() {
        case .newItem(let item): "새 항목: \(item.title)"
        case .itemPatch: "고치기: \(card.patchedTitle ?? "이 기기에 없는 항목")"
        case .newRelation(let relation): "연결: \(relation.from) → \(relation.to)"
        case .unknown: "이 앱이 볼 수 없는 종류의 제안입니다"
        }
    }

    /// What a card whose conflicting pair was accepted says (#16 PR8 decision 12); it is still decided on its own.
    static func pairLine(_ card: Review.Card) -> String? {
        card.pairAccepted ? "짝을 수락함" : nil
    }

    static func line(_ decision: Review.Decision) -> String? {
        switch decision {
        case .open: nil
        case .sending: "보내는 중"
        case .refused(let rejection): "Hub가 받지 않았습니다: \(rejection.text)"
        case .accepted(let item?): "수락함: \(item.title)"
        case .accepted(nil): "수락함"
        case .dismissed: "거절함"
        case .superseded: "새 제안으로 바뀜"
        }
    }
}

/// One piece of evidence: where it is, what the snapshot says of its fetch and text, and for a pdf_page a way to it.
struct Evidence: View {
    @ObservedObject var screen: InboxScreen
    let card: Review.Card
    let locator: Locator
    let jump: (Locator) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if InboxScreen.opens(locator) {
                Button(locator.text(.korean)) { jump(locator) }
                    .buttonStyle(.borderless)
                    .accessibilityIdentifier("inbox.evidence")
            } else {
                Text(locator.text(.korean)).font(.caption)
            }
            if let blob = Excerpts.pageOf(locator), let snapshot = card.snapshots[blob] {
                Text("\(snapshot.finalURL) · \(snapshot.fetchedAt.text)").font(.caption2).foregroundStyle(.secondary)
            }
            if let ask = Excerpts.ask(locator, snapshots: card.snapshots, extractions: card.extractions) {
                excerpt(ask)
                    .onAppear { if screen.excerpts[ask] == nil { screen.excerpt(ask) } }
            }
        }
    }

    @ViewBuilder private func excerpt(_ ask: Excerpts.Ask) -> some View {
        switch screen.excerpts[ask] {
        case .shown(let text, let cut, let missed)?:
            if missed { Text("인용한 곳을 찾지 못해 앞부분을 보입니다.").font(.caption2).foregroundStyle(.secondary) }
            Text(text + (cut ? "…" : "")).font(.caption)
        case .large(let bytes)?:
            Button("데이터 요금 연결에서 \(bytes / 1024)KB 더 받기") { screen.excerpt(ask, large: true) }.font(.caption)
        case .unavailable(let reason)?:
            Text("본문을 받지 못했습니다 (\(reason.rawValue))").font(.caption2).foregroundStyle(.secondary)
        case .coming?, nil:
            ProgressView().controlSize(.small)
        case .nothing?:
            EmptyView()
        }
    }
}

/// An unclassified Capture, made into an Item of a kind the user picks.
struct CaptureRow: View {
    @ObservedObject var screen: InboxScreen
    let capture: Wire.Capture
    @State private var title = ""
    @State private var kind = ItemKind.note

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(capture.userNote ?? capture.url ?? "기록 \(capture.createdAt.text)")
            HStack {
                Picker("종류", selection: $kind) {
                    ForEach(Review.madeKinds, id: \.self) { kind in
                        Text(Self.name(kind)).tag(kind)
                    }
                }
                TextField("제목", text: $title)
                    .textFieldStyle(.roundedBorder)
                Button("항목 만들기") { screen.make(capture, title: title, kind: kind) }
                    .buttonStyle(.bordered)
                    .disabled(title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
    }

    static func name(_ kind: ItemKind) -> String {
        switch kind {
        case .announcement: "공지"
        case .course: "과목"
        case .event: "행사"
        case .note: "노트"
        case .opportunity: "기회"
        case .organization: "단체"
        default: kind.rawValue
        }
    }
}

/// The accept form: each cell the Suggestion lets the user change, what the contract would refuse, and closing that
/// asks before unsaved changes go.
struct AcceptSheet: View {
    @ObservedObject var screen: InboxScreen
    @StateObject var editor: AcceptEditor
    @State private var sending = false

    init(screen: InboxScreen, editor: AcceptEditor) {
        self.screen = screen
        _editor = StateObject(wrappedValue: editor)
    }

    var body: some View {
        NavigationStack {
            Form {
                ForEach(editor.form.cells, id: \.self) { cell in
                    row(cell)
                }
                if case .invalid(let cell, let rule) = editor.judged {
                    Text("\(Self.name(cell)): \(rule.text)").foregroundStyle(.red)
                        .accessibilityIdentifier("accept.invalid")
                }
            }
            .navigationTitle(CardRow.title(editor.card))
            .navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(editor.isChanged)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { editor.requestClose() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("수락", action: accept)
                        .disabled(sending || !Self.isOK(editor.judged))
                        .accessibilityIdentifier("accept.send")
                }
            }
            .confirmationDialog("고친 내용을 버릴까요?", isPresented: asking, titleVisibility: .visible) {
                Button("버리기", role: .destructive) { editor.discard() }
                Button("취소", role: .cancel) { editor.keepEditing() }
            }
        }
    }

    private var asking: Binding<Bool> {
        Binding(get: { editor.asking }, set: { if !$0 { editor.keepEditing() } })
    }

    private func accept() {
        sending = true
        screen.accept(editor.card, changes: editor.changes) { queued in
            sending = false
            if queued { editor.discard() }
        }
    }

    static func isOK(_ edits: Edits) -> Bool {
        if case .ok = edits { return true }
        return false
    }

    @ViewBuilder private func row(_ cell: Cell) -> some View {
        switch editor.value(cell) {
        case .flag(let on):
            Toggle(Self.name(cell), isOn: Binding(get: { on }, set: { editor.changes[cell] = .flag($0) }))
        case .when(let date, let time):
            DatePicker(
                Self.name(cell), selection: Binding(
                    get: { Self.moment(date, time) },
                    set: { editor.changes[cell] = Self.cellValue($0) }
                ),
                displayedComponents: editor.allDay ? [.date] : [.date, .hourAndMinute]
            )
            .environment(\.timeZone, Self.zone)
        case .progress(let progress):
            Picker(Self.name(cell), selection: Binding(get: { progress }, set: { editor.changes[cell] = .progress($0) })) {
                ForEach(ItemProgress.allCases, id: \.self) { Text($0.rawValue).tag($0) }
            }
        case .priority(let priority):
            Picker(Self.name(cell), selection: Binding(get: { priority }, set: { editor.changes[cell] = .priority($0) })) {
                ForEach(Priority.allCases, id: \.self) { Text($0.rawValue).tag($0) }
            }
        case .text, .empty:
            TextField(Self.name(cell), text: Binding(
                get: { if case .text(let text) = editor.value(cell) { text } else { "" } },
                set: { editor.changes[cell] = .text($0) }
            ), axis: cell == .body ? .vertical : .horizontal)
            .accessibilityIdentifier("accept.\(cell.key)")
        }
    }

    static let zone = TimeZone(identifier: displayZone) ?? .current

    private static var calendar: Calendar {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        return calendar
    }

    static func moment(_ date: CalendarDate, _ time: WallTime) -> Date {
        let parts = date.text.split(separator: "-").compactMap { Int($0) }
        let components = DateComponents(
            year: parts.first, month: parts.dropFirst().first, day: parts.last,
            hour: time.minutesSinceMidnight / 60, minute: time.minutesSinceMidnight % 60
        )
        return calendar.date(from: components) ?? Date()
    }

    static func cellValue(_ moment: Date) -> CellValue {
        let parts = calendar.dateComponents([.year, .month, .day, .hour, .minute], from: moment)
        guard let date = CalendarDate(year: parts.year ?? 1, month: parts.month ?? 1, day: parts.day ?? 1) else { return .empty }
        return .when(date, WallTime(minutesSinceMidnight: (parts.hour ?? 0) * 60 + (parts.minute ?? 0)))
    }

    static func name(_ cell: Cell) -> String {
        switch cell {
        case .title: "제목"
        case .body: "본문"
        case .startsAt: "시작"
        case .dueAt: "마감"
        case .endsAt: "끝"
        case .allDay: "하루 종일"
        case .category: "분류"
        case .placeText: "장소"
        case .url: "주소"
        case .dueText: "마감 안내"
        case .eligibilityText: "자격"
        case .documentsText: "서류"
        case .scopeText: "범위"
        case .submission: "제출"
        case .progress: "진행"
        case .priority: "중요도"
        }
    }
}
