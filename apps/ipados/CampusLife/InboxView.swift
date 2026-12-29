import CampusLifeKit
import SwiftUI
import Wire

/// "Inbox": what was typed here and did not go out, then the cards that wait on the user, the captures to classify, and
/// what this device decided, each part drawn up to Inbox.shownRows with how many more there are.
struct InboxView: View {
    @ObservedObject var screen: InboxScreen
    @ObservedObject var window: InboxWindowScreen
    let announcer: Announcer
    /// Opens a pdf_page in "Hub의 자료".
    let jump: (Locator) -> Void
    /// Opens the Item an accepted card made or changed.
    let toItem: (String) -> Void
    /// The capture whose title is being typed.
    @FocusState private var titled: String?
    /// What is being thrown away, while that is asked.
    @State private var dropping: LostAccept?
    @State private var droppingTitle: InboxWindow.Stray?
    /// The editor's sheet is on screen, for a moment longer than the editor is open.
    @State private var isSheetUp = false
    /// The question "버릴까요?" is on screen, or was a moment ago.
    @State private var isQuestionUp = false
    @Environment(\.scenePhase) private var phase
    @Environment(\.isScreenSeen) private var isSeen

    var body: some View {
        List {
            ForEach(screen.state.lost) { lost in
                LostRow(
                    text: Self.text(lost, takes: screen.state.takesAccept(lost.card.id)), name: "inbox.lost",
                    onOpen: { window.reopen(lost) }, onDrop: { dropping = lost }
                )
            }
            ForEach(window.strays) { stray in
                LostRow(text: Self.text(stray), name: "inbox.stray", onDrop: { droppingTitle = stray })
            }
            if screen.state.cards.isEmpty && screen.state.captures.isEmpty {
                Text("검토할 것이 없습니다.").foregroundStyle(.secondary)
            }
            if !screen.state.cards.isEmpty {
                Section("검토할 제안") {
                    ForEach(screen.state.cards.prefix(Inbox.shownRows)) { card in
                        CardRow(screen: screen, card: card, edit: { window.edit(card) }, jump: jump, toItem: toItem)
                    }
                    more(screen.state.cards.count)
                }
            }
            if !screen.state.captures.isEmpty {
                Section("분류할 기록") {
                    ForEach(screen.state.captures.prefix(Inbox.shownRows), id: \.id) { capture in
                        CaptureRow(
                            window: window, capture: capture, isMaking: screen.state.pressed.contains(capture.id), titled: $titled
                        )
                    }
                    more(screen.state.captures.count)
                }
            }
            if !screen.state.decided.isEmpty {
                Section("이 기기에서 결정한 것") {
                    ForEach(screen.state.decided) { card in
                        CardRow(screen: screen, card: card, edit: { window.edit(card) }, jump: jump, toItem: toItem)
                    }
                }
            }
        }
        .keepsText(while: window.isTitling(focused: titled))
        .navigationTitle("Inbox")
        .onAppear { screen.reload() }
        .sheet(isPresented: editorOpen, onDismiss: {
            isSheetUp = false
            window.dismissed()
        }) {
            if let open = window.open {
                AcceptSheet(window: window, editor: open.editor, card: open.card, decided: open.decided)
                    .onAppear { isSheetUp = true }
            }
        }
        .alert(notice ?? "", isPresented: noticed) {
            Button("확인") { screen.noticeSeen() }
        }
        .asksToDrop("고친 내용을 버릴까요?", $dropping) { window.drop($0) }
        .asksToDrop("적은 제목을 버릴까요?", $droppingTitle) { window.dropTitle(of: $0.id) }
        .task(id: isAsking) {
            if isAsking {
                isQuestionUp = true
            } else if isQuestionUp {
                // Nothing tells that a confirmation dialog has gone: it is by then.
                try? await Task.sleep(for: .seconds(1))
                if !Task.isCancelled { isQuestionUp = false }
            }
        }
        // Not in front, as in the app switcher too, where the window may be closed.
        .onChange(of: phase) { _, phase in if phase != .active { window.wentBehind() } }
        // A line under the editor, or drawn while the app or this screen is behind, is told once it can be seen.
        .onChange(of: isListSeen ? lines : [], initial: true) { _, lines in
            for line in lines { announcer.tell(line.text, once: line.about) }
        }
        .onChange(of: phase == .active ? miss : nil, initial: true) { _, miss in
            if let miss { announcer.tell(AcceptSheet.notSent, once: miss) }
        }
    }

    /// Whether the list is what the user has before him.
    private var isListSeen: Bool { isSeen && !isCovered }

    private var isCovered: Bool { window.open != nil || isSheetUp || isAsking || isQuestionUp }

    private var isAsking: Bool { dropping != nil || droppingTitle != nil }

    /// A line over the list, by what it is about.
    private struct Line: Equatable {
        let about: AnyHashable
        let text: String
    }

    private var lines: [Line] {
        screen.state.lost.map { Line(about: $0.id, text: Self.text($0, takes: screen.state.takesAccept($0.card.id))) }
            + window.strays.map { Line(about: $0, text: Self.text($0)) }
    }

    /// One failure of the accept in the editor open.
    private struct Miss: Hashable {
        let editor: String
        let count: Int
    }

    private var miss: Miss? {
        guard let editor = window.open?.editor, editor.misses > 0 else { return nil }
        return Miss(editor: editor.id, count: editor.misses)
    }

    /// A changed accept that was not taken once its editor had closed; takes when its card takes an accept now.
    static func text(_ lost: LostAccept, takes: Bool) -> String {
        let title = CardRow.title(lost.card)
        if takes { return "'\(title)'에 고친 수락을 보내지 못했습니다. 다시 열면 고친 것이 그대로 있습니다. 앱이 끝나면 사라집니다." }
        return "'\(title)' 제안은 이미 결정되었거나 이 iPad에 없어 고친 수락을 보낼 수 없습니다. 다시 열면 고친 것을 볼 수 있습니다. 앱이 끝나면 사라집니다."
    }

    /// A title whose capture left. This device does not know whether it was classified, was deleted or did not come yet.
    static func text(_ stray: InboxWindow.Stray) -> String {
        "제목을 적던 기록이 이미 분류되었거나 이 iPad에 없어 '\(stray.title)' 항목을 만들지 않았습니다. 창을 닫거나 앱이 끝나면 사라지고, 그 전에 기록이 다시 보이면 제목도 돌아옵니다."
    }

    @ViewBuilder private func more(_ count: Int) -> some View {
        if count > Inbox.shownRows {
            Text("외 \(count - Inbox.shownRows)개").foregroundStyle(.secondary)
        }
    }

    private var notice: String? {
        Self.text(screen.state.notice)
    }

    static func text(_ notice: InboxModel.Notice?) -> String? {
        switch notice {
        case nil: nil
        case .notTaken?: "그 사이 결정됐거나 사라진 제안이라 보내지 않았습니다."
        case .notMade?: "그 사이 분류됐거나 이 iPad에 없는 기록이라 항목을 만들지 않았습니다."
        case .failed(let text)?: "보내지 못했습니다: \(text)"
        case .unread(let text)?: "Inbox를 읽지 못했습니다: \(text)"
        }
    }

    /// A swipe that closes the editor is the editor's own close.
    private var editorOpen: Binding<Bool> {
        Binding(get: { window.open != nil }, set: { if !$0 { window.close() } })
    }

    /// Over the list alone: UIKit drops an alert asked for while the sheet or a question is still there, closing too, and
    /// does not show it later.
    private var noticed: Binding<Bool> {
        Binding(get: { screen.state.notice != nil && !isCovered }, set: { if !$0 { screen.noticeSeen() } })
    }
}

/// One Suggestion: what it proposes, where it stands, its evidence, and the decisions it takes now.
struct CardRow: View {
    @ObservedObject var screen: InboxScreen
    let card: Review.Card
    /// Opens the accept editor on card.
    let edit: () -> Void
    let jump: (Locator) -> Void
    let toItem: (String) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(Self.title(card)).font(.headline)
            if let line = Self.line(card.decision) {
                if let itemID = card.acceptedItemID {
                    Button(line) { toItem(itemID) }
                        .font(.caption)
                        .buttonStyle(.borderless)
                        .accessibilityIdentifier("inbox.item")
                } else {
                    Text(line).font(.caption).foregroundStyle(.orange)
                }
            }
            ForEach(Self.carryLines(card), id: \.self) { said in
                Text(said).font(.caption).foregroundStyle(.secondary)
            }
            if let pair = Self.pairLine(card) {
                Text(pair).font(.caption).foregroundStyle(.secondary)
                    .accessibilityIdentifier("inbox.pair")
            }
            ForEach(Array(card.suggestion.locators().enumerated()), id: \.offset) { _, locator in
                Evidence(screen: screen, card: card, locator: locator, jump: jump)
            }
            if screen.state.offersAgain(card) {
                Button("다시 결정") { screen.decideAgain(card) }
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("inbox.again")
            }
            if screen.state.offersDecisions(card) {
                HStack {
                    if card.acceptsAsProposed {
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
        case .inkCarry: "필기 이월: 옛 판 \(card.carry?.from ?? unnamed) → 새 판 \(card.carry?.to ?? unnamed)"
        case .unknown: "이 앱이 볼 수 없는 종류의 제안입니다"
        }
    }

    private static let unnamed = "이름 없는 파일"

    /// What accepting a carry_ink does, as the Hub's Inbox says it, while the card is to be decided, and what an accept
    /// that is not sent yet waits for (HARNESS "필기 이월").
    static func carryLines(_ card: Review.Card) -> [String] {
        guard let carry = card.carry else { return [] }
        if carry.isWaiting { return ["옛 판의 필기를 먼저 보내는 중입니다. 그다음에 수락을 보냅니다. 그동안 두 판에 쓰는 필기는 이 iPad에 두었다가 수락 다음에 보냅니다."] }
        return card.decision.isOpen ? lines(of: carry) : []
    }

    static func lines(of carry: InkCarry) -> [String] {
        let unsent = carry.isUnsent
            ? ["이 iPad에서 옛 판에 쓴 필기 가운데 아직 Hub에 가지 않은 것이 있습니다. 수락하면 그 필기를 먼저 보내고, Hub가 받은 것은 함께 복사합니다."] : []
        let refused = carry.isRefused
            ? ["이 iPad에서 옛 판에 쓴 필기 가운데 Hub가 받지 않은 것이 있습니다. 옛 판의 \"이 쪽의 필기\"나 \"확인 필요\"에서 다시 저장한 뒤에 수락해야 함께 복사됩니다."] : []
        let policy = carry.pages > 0 || carry.isUnsent
            ? ["수락하면 새 판의 필기는 전부터 있던 것까지 옛 판의 정책도 따릅니다. 옛 판을 완전히 지워도 그때의 정책이 남고, 나중에 느슨하게 할 수 없습니다."] : []
        let ways = unsent + refused + policy
        guard carry.pages > 0 else {
            let none = "Hub에서 받은 옛 판의 필기가 없습니다. 이대로 수락하면 옮기는 것이 없을 수 있고, 이 제안은 다시 나오지 않습니다."
            return (carry.isUnsent ? [] : [none]) + ways
        }
        let met = carry.met > 0
            ? ["그 가운데 \(carry.met)쪽은 새 판에 이미 필기가 있습니다. 그 필기는 바뀌지 않고, 두 필기가 함께 보입니다."] : []
        return ["옛 판의 필기 \(carry.pages)쪽을 새 판의 같은 쪽에 복사합니다. 옛 판의 필기는 그대로 남습니다."] + met + ways + [
            "쪽 번호만 맞춥니다. 쪽 안에서 내용이 밀린 것은 알아차리지 못하므로, 수락한 뒤 새 판에서 자리가 맞는지 보세요. 수락한 뒤 옛 판에 쓰는 필기는 새 판으로 가지 않습니다.",
        ]
    }

    /// What a card with a conflicting pair says (#16 PR8 decision 12, Android's SuggestionCard): that the pair was
    /// accepted, else that the pair is there to decide one by one. Either way the card is decided on its own.
    static func pairLine(_ card: Review.Card) -> String? {
        if card.pairAccepted { return "짝을 수락함" }
        if !card.suggestion.conflictsWith.isEmpty { return "이 제안과 맞지 않는 제안이 함께 있습니다. 하나씩 결정하세요." }
        return nil
    }

    static func line(_ decision: Review.Decision) -> String? {
        switch decision {
        case .open: nil
        case .sending: "보내는 중"
        case .refused(let rejection): "Hub가 받지 않았습니다: \(rejection.text)"
        case .accepted(let item?): "수락함: \(item.title)"
        case .accepted(nil): "수락함"
        case .dismissed: "거절함"
        case .superseded: "더는 맞지 않는 제안"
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
                    .onAppear { screen.appeared(ask) }
            }
        }
    }

    @ViewBuilder private func excerpt(_ ask: Excerpts.Ask) -> some View {
        switch screen.excerpt(of: ask) {
        case .shown(let text, let cut, let missed)?:
            if missed { Text("인용한 곳을 찾지 못해 앞부분을 보입니다.").font(.caption2).foregroundStyle(.secondary) }
            Text(text + (cut ? "…" : "")).font(.caption)
        case .large(let bytes)?:
            Button("데이터 요금 연결에서 \(bytes / 1024)KB 더 받기") { screen.excerpt(ask, large: true) }.font(.caption)
        case .unavailable(let reason)?:
            Text("본문을 받지 못했습니다 (\(reason.rawValue))").font(.caption2).foregroundStyle(.secondary)
            if InboxScreen.retries(reason) {
                Button("다시 시도") { screen.excerpt(ask) }.font(.caption).buttonStyle(.borderless)
                    .accessibilityIdentifier("inbox.retry")
            }
        case .coming?, nil:
            ProgressView().controlSize(.small)
        case .nothing?:
            EmptyView()
        }
    }
}

/// An unclassified Capture, made into an Item of a kind the user picks.
struct CaptureRow: View {
    @ObservedObject var window: InboxWindowScreen
    let capture: Wire.Capture
    /// Its Item is being stored, as this window or another asked.
    let isMaking: Bool
    let titled: FocusState<String?>.Binding

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(capture.userNote ?? capture.url ?? "기록 \(capture.createdAt.text)")
            HStack {
                Picker("종류", selection: Binding(get: { making.kind }, set: { window.choose($0, for: capture.id) })) {
                    ForEach(Review.madeKinds, id: \.self) { kind in
                        Text(Self.name(kind)).tag(kind)
                    }
                }
                TextField("제목", text: Binding(get: { making.title }, set: { window.type($0, for: capture.id) }))
                    .textFieldStyle(.roundedBorder)
                    .focused(titled, equals: capture.id)
                    .accessibilityIdentifier("inbox.making.title")
                Button("항목 만들기") { window.make(capture.id) }
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("inbox.making.make")
                    .disabled(making.title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .disabled(isMaking)
        }
    }

    private var making: InboxWindow.Making { window.making(of: capture.id) }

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
    @ObservedObject var window: InboxWindowScreen
    let editor: AcceptEditor
    /// The card as the Inbox shows it now.
    let card: Review.Card
    /// It was decided elsewhere meanwhile.
    let decided: Bool

    var body: some View {
        NavigationStack {
            Form {
                ForEach(editor.form.cells, id: \.self) { cell in
                    row(cell)
                }
                .disabled(editor.saving == .storing)
                switch editor.judged {
                case .invalid(let cell, let rule)?:
                    Text("\(Self.name(cell)): \(rule.text)").foregroundStyle(.red)
                        .accessibilityIdentifier("accept.invalid")
                case nil:
                    Text("이 칸이 받지 않는 값입니다. 되돌린 뒤 다시 고르세요.").foregroundStyle(.red)
                        .accessibilityIdentifier("accept.invalid")
                case .ok?:
                    EmptyView()
                }
                if editor.saving == .storing {
                    Text("저장하는 중").foregroundStyle(.secondary)
                        .accessibilityIdentifier("accept.storing")
                } else if editor.saving == .failed {
                    Text(Self.notSent).foregroundStyle(.red)
                        .accessibilityIdentifier("accept.notSent")
                } else if decided {
                    Text("그 사이 이 제안이 결정됐거나 없어졌습니다. 고친 내용은 보낼 수 없습니다.").foregroundStyle(.red)
                        .accessibilityIdentifier("accept.decided")
                }
            }
            .keepsText(editor.isChanged)
            .navigationTitle(CardRow.title(card))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { window.requestClose() }
                        .accessibilityIdentifier("accept.close")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("수락") { window.accept() }
                        .disabled(window.busy || decided || !editor.sends)
                        .accessibilityIdentifier("accept.send")
                }
            }
            .confirmationDialog("고친 내용을 버릴까요?", isPresented: asking, titleVisibility: .visible) {
                Button("버리기", role: .destructive) { window.discard() }
                Button("취소", role: .cancel) { window.keepEditing() }
            }
        }
        // Held on the sheet's root, around its NavigationStack.
        .interactiveDismissDisabled(editor.isChanged && editor.saving != .storing)
    }

    static let notSent = "고친 수락을 보내지 못했습니다. 카드를 다시 확인하세요."

    private var asking: Binding<Bool> {
        Binding(get: { editor.asking }, set: { if !$0 { window.keepEditing() } })
    }

    /// Each cell by what it is, as Android's CellInput: a date cell with none says "없음" and offers a day to pick, a
    /// choice cell offers its choices with none chosen, so a field the proposal left out can be given.
    @ViewBuilder private func row(_ cell: Cell) -> some View {
        switch AcceptEditor.input(cell) {
        case .flag:
            Toggle(Self.name(cell), isOn: Binding(
                get: { if case .flag(let on) = editor.value(cell) { on } else { false } },
                set: { window.change(cell, .flag($0)) }
            ))
            .accessibilityIdentifier("accept.\(cell.key)")
        case .when:
            when(cell)
        case .progress:
            Picker(Self.name(cell), selection: Binding<ItemProgress?>(
                get: { if case .progress(let progress) = editor.value(cell) { progress } else { nil } },
                set: { chosen in if let chosen { window.change(cell, .progress(chosen)) } else { window.undo(cell) } }
            )) {
                if editor.offersNone(cell) { Text("고르지 않음").tag(ItemProgress?.none) }
                ForEach(ItemProgress.allCases, id: \.self) { Text($0.rawValue).tag(ItemProgress?.some($0)) }
            }
            .accessibilityIdentifier("accept.\(cell.key)")
        case .priority:
            Picker(Self.name(cell), selection: Binding<Priority?>(
                get: { if case .priority(let priority) = editor.value(cell) { priority } else { nil } },
                set: { chosen in if let chosen { window.change(cell, .priority(chosen)) } else { window.undo(cell) } }
            )) {
                if editor.offersNone(cell) { Text("고르지 않음").tag(Priority?.none) }
                ForEach(Priority.allCases, id: \.self) { Text($0.rawValue).tag(Priority?.some($0)) }
            }
            .accessibilityIdentifier("accept.\(cell.key)")
        case .text, .longText:
            TextField(Self.name(cell), text: Binding(
                get: { if case .text(let text) = editor.value(cell) { text } else { "" } },
                set: { window.change(cell, .text($0)) }
            ), axis: AcceptEditor.input(cell) == .longText ? .vertical : .horizontal)
            .accessibilityIdentifier("accept.\(cell.key)")
        }
    }

    @ViewBuilder private func when(_ cell: Cell) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            if case .when(let date, let time) = editor.value(cell) {
                DatePicker(
                    Self.name(cell), selection: Binding(
                        get: { Self.moment(date, time) },
                        set: { window.change(cell, Self.cellValue($0)) }
                    ),
                    displayedComponents: editor.allDay ? [.date] : [.date, .hourAndMinute]
                )
                .environment(\.timeZone, Self.zone)
                .accessibilityIdentifier("accept.\(cell.key)")
            } else {
                HStack {
                    Text(Self.name(cell))
                    Spacer()
                    Text("없음").foregroundStyle(.secondary)
                    Button("날짜 고르기") { window.pick(cell, on: Self.today()) }
                        .buttonStyle(.borderless)
                        .accessibilityIdentifier("accept.\(cell.key).pick")
                }
            }
            if editor.changes[cell] != nil {
                Button("되돌리기") { window.undo(cell) }.font(.caption).buttonStyle(.borderless)
            }
        }
    }

    /// Today in the display zone.
    static func today() -> CalendarDate {
        let parts = calendar.dateComponents([.year, .month, .day], from: Date())
        return CalendarDate(year: parts.year ?? 1970, month: parts.month ?? 1, day: parts.day ?? 1)
            ?? CalendarDate(year: 1970, month: 1, day: 1)!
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
