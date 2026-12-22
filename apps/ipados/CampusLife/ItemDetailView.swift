import CampusLifeKit
import SwiftUI
import Wire

/// One Item: its kind, progress, dates and reminders in the display zone, its body (#117 decision 8), and the edits of its
/// progress, reminders and due time (decisions 6 and 9, #176 PR2). What is being edited is the window's; the drawing an edit
/// is pressed on goes with it.
struct ItemDetailView: View {
    @ObservedObject var screen: AgendaScreen
    @ObservedObject var window: AgendaWindowScreen
    @ObservedObject var conflicts: ConflictsScreen
    let itemID: String
    let toConflict: (String) -> Void

    var body: some View {
        // A container, not a Group: the sheet is of the screen, and stays as the Item under it goes.
        ZStack {
            switch screen.state.shown(itemID) {
            case .reading:
                Text(screen.state.unread.map { "할 일을 읽지 못했습니다: \($0)" } ?? "불러오는 중…").foregroundStyle(.secondary)
            case .missing: ContentUnavailableView("이 iPad에 없음", systemImage: "questionmark.square.dashed")
            case .here(let drawn): details(drawn)
            }
        }
        .navigationTitle("항목")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: edit) { ItemEditSheet(screen: screen, window: window, edit: $0) }
    }

    /// The sheet over the Item is open while the window holds a draft; a pull that closes it ends the draft.
    private var edit: Binding<ItemEdit?> {
        Binding(get: { ItemEdit(window.state) }, set: { if $0 == nil { window.cancelEdit() } })
    }

    private func details(_ drawn: AgendaModel.ItemDrawn) -> some View {
        let view = drawn.view
        return List {
            Section {
                Text(view.title ?? "").font(.title2).accessibilityIdentifier("item.title")
                Text(ItemText.name(view.kind))
                if screen.state.storing.contains(itemID) {
                    Text("저장하는 중").foregroundStyle(.secondary)
                } else if view.pending {
                    Text("보내는 중").foregroundStyle(.secondary)
                }
                if window.state.itemLine(over: screen.state) != nil {
                    Text("고친 것을 저장하지 못했습니다. 다시 고치세요.").foregroundStyle(.red).accessibilityIdentifier("item.failed")
                }
                ForEach(conflicts.open(for: itemID)) { record in
                    Button("다른 기기의 값과 충돌함: 고르기") { toConflict(record.id) }
                        .accessibilityIdentifier("item.conflict")
                }
            }
            if let item = view.item {
                Section { cells(item, drawn) }
                reminders(ItemReminders(item), drawn)
                if let body = item.body, !body.isEmpty {
                    Section("본문") { Text(body) }
                }
            } else {
                Text("이 앱이 읽지 못하는 값이 있습니다.").foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder private func cells(_ item: Item, _ drawn: AgendaModel.ItemDrawn) -> some View {
        progress(item, drawn)
        if let start = item.startsAt { cell("시작", ItemText.when(start)) }
        if let end = item.endsAt { cell("끝", ItemText.when(end)) }
        if let due = item.dueAt { cell("마감", ItemText.when(due)).accessibilityIdentifier("item.due") }
        if ItemEdits.dated.contains(item.kind) {
            Button(item.dueAt == nil ? "마감 더하기" : "마감 바꾸기") { window.startDue(of: drawn) }
                .accessibilityIdentifier("item.due.edit")
        }
    }

    /// The choices of the kind, and the value shown where it is none of them, as one a later build wrote.
    @ViewBuilder private func progress(_ item: Item, _ drawn: AgendaModel.ItemDrawn) -> some View {
        let shown = Self.progress(of: item)
        let choices = ItemEdits.progressChoices(item.kind).map { $0?.rawValue }
        if !choices.isEmpty {
            Picker("진행", selection: Binding(
                get: { shown }, set: { if choices.contains($0) { window.setProgress($0.flatMap(ItemProgress.init(rawValue:)), of: drawn) } }
            )) {
                ForEach(choices.contains(shown) ? choices : choices + [shown], id: \.self) { Text(Self.name(progress: $0)).tag($0) }
            }
            .accessibilityIdentifier("item.progress")
        } else if let shown {
            cell("진행", Self.name(progress: shown)).accessibilityIdentifier("item.progress")
        }
    }

    private static func progress(of item: Item) -> String? {
        if case .string(let text)? = item.fields["progress"] { text } else { nil }
    }

    static func name(progress: String?) -> String {
        guard let progress else { return "없음" }
        return ItemProgress(rawValue: progress).map(ItemText.name) ?? progress
    }

    @ViewBuilder private func reminders(_ reminders: ItemReminders, _ drawn: AgendaModel.ItemDrawn) -> some View {
        let edits = ItemEdits.dated.contains(drawn.view.kind) && !reminders.unread
        if edits || reminders.unread || !reminders.shown.isEmpty {
            Section("리마인더") {
                ForEach(Array(reminders.shown.enumerated()), id: \.offset) { _, at in
                    HStack {
                        Text(at.displayed)
                        Spacer()
                        if edits {
                            Button("지우기", role: .destructive) { window.removeReminder(at, of: drawn) }
                                .buttonStyle(.borderless)
                                .accessibilityLabel("\(at.displayed) 리마인더 지우기")
                                .accessibilityIdentifier("item.reminder.remove")
                        }
                    }
                }
                if edits {
                    Button("리마인더 더하기") { window.startReminder(of: drawn) }
                        .accessibilityIdentifier("item.reminder.add")
                }
                if reminders.unread {
                    Text("이 iPad가 읽지 못하는 리마인더가 있어 리마인더는 Hub의 Item 화면에서 고칩니다.").foregroundStyle(.secondary)
                }
                if !reminders.late.isEmpty {
                    Text("마감 뒤에 울리는 리마인더: \(ItemText.times(reminders.late))").foregroundStyle(.red)
                }
            }
        }
    }

    private func cell(_ name: String, _ value: String) -> some View {
        LabeledContent(name, value: value).accessibilityElement(children: .combine)
    }
}

/// What is being edited over the Item, as the window holds it.
enum ItemEdit: Identifiable {
    case due(AgendaWindow.DueDraft)
    case reminder(AgendaWindow.ReminderDraft)

    init?(_ state: AgendaWindow.State) {
        if let due = state.due { self = .due(due) } else if let reminder = state.reminder { self = .reminder(reminder) } else { return nil }
    }

    var id: String {
        switch self {
        case .due(let draft): "due:\(draft.itemID)"
        case .reminder(let draft): "reminder:\(draft.itemID)"
        }
    }

    var itemID: String {
        switch self {
        case .due(let draft): draft.itemID
        case .reminder(let draft): draft.itemID
        }
    }

    var isChanged: Bool {
        switch self {
        case .due(let draft): draft.isChanged
        case .reminder(let draft): draft.isChanged
        }
    }

    var saving: AgendaWindow.Saving {
        switch self {
        case .due(let draft): draft.saving
        case .reminder(let draft): draft.saving
        }
    }
}

/// The edit open over the Item: its due time, or a reminder to add. The sheet covers the window, so nothing else there
/// takes the draft; closing one with a change asks, and a way that comes waits for it (#176 decision 3).
struct ItemEditSheet: View {
    @ObservedObject var screen: AgendaScreen
    @ObservedObject var window: AgendaWindowScreen
    /// The draft drawn, which stays as the sheet closes over it.
    let edit: ItemEdit
    @State private var asking = false

    var body: some View {
        NavigationStack {
            Form {
                switch edit {
                case .due(let draft): DueForm(window: window, draft: draft, change: window.dueChange)
                case .reminder(let draft): ReminderForm(window: window, draft: draft)
                }
                answer
            }
            .keepsText(edit.isChanged)
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    // What is being stored is asked for already, and a failure of it is said where the user is then.
                    Button("닫기") { if edit.isChanged, edit.saving != .storing { asking = true } else { window.cancelEdit() } }
                        .accessibilityIdentifier("edit.close")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("저장", action: save)
                        .disabled(edit.saving == .storing || item == nil)
                        .accessibilityIdentifier("edit.save")
                }
            }
            .confirmationDialog("고친 내용을 버릴까요?", isPresented: $asking, titleVisibility: .visible) {
                Button("버리기", role: .destructive) { window.cancelEdit() }
                Button("취소", role: .cancel) {}
            }
        }
        // Held on the sheet's root, around its NavigationStack.
        .interactiveDismissDisabled(edit.isChanged)
    }

    private var title: String {
        switch edit {
        case .due: "마감"
        case .reminder: "리마인더 더하기"
        }
    }

    /// How the last save went, and why one was not asked for.
    @ViewBuilder private var answer: some View {
        if edit.saving == .storing {
            Text("저장하는 중").foregroundStyle(.secondary).accessibilityIdentifier("edit.saving")
        } else if item == nil {
            Text("이 항목이 이제 이 iPad에 없습니다.").foregroundStyle(.red).accessibilityIdentifier("edit.gone")
        } else if let refusal = window.state.refusal {
            Text(ItemText.why(refusal)).foregroundStyle(.red).accessibilityIdentifier("edit.refused")
        } else if edit.saving == .failed {
            Text("저장하지 못했습니다. 다시 저장하세요.").foregroundStyle(.red).accessibilityIdentifier("edit.failed")
        }
    }

    /// The Item edited, as the list has it now.
    private var item: AgendaModel.ItemDrawn? {
        if case .here(let item) = screen.state.shown(edit.itemID) { item } else { nil }
    }

    private func save() {
        switch edit {
        case .due: window.saveDue()
        case .reminder: if let item { window.addReminder(to: item) }
        }
    }
}

/// The due time and what saving it does to the reminders (#117 decision 6).
private struct DueForm: View {
    let window: AgendaWindowScreen
    let draft: AgendaWindow.DueDraft
    /// What saving does now. It follows this device's other windows too, so whoever observes the list works it out.
    let change: ItemEdits.DueChange?

    var body: some View {
        Section {
            MinutePicker(name: "마감", allDay: draft.allDay, picked: draft.picked) { window.pickDue($0) }
                .disabled(draft.saving == .storing)
            if draft.isMove, draft.hasReminders {
                Toggle("리마인더도 함께 옮기기", isOn: Binding(get: { draft.movesReminders }, set: { window.moveReminders($0) }))
                    .disabled(draft.saving == .storing)
                    .accessibilityIdentifier("edit.moves")
            }
        } footer: {
            Text("종일 마감과 시각 마감 사이는 Hub의 Item 화면에서 바꿉니다.")
        }
        if case .saves(let move)? = change {
            if let moved = move.reminders {
                Text("옮긴 리마인더: \(ItemText.times(moved))").accessibilityIdentifier("edit.moved")
            }
            if move.notMoved { Text("리마인더는 옮기지 않습니다. 옮기면 적을 수 있는 해를 벗어납니다.") }
            if move.merged { Text("옮기면 같은 시각이 되는 리마인더 둘은 하나로 둡니다.") }
            if !move.late.isEmpty {
                Text("저장하면 마감 뒤에 울릴 리마인더: \(ItemText.times(move.late))").foregroundStyle(.red)
                    .accessibilityIdentifier("edit.late")
            }
        }
    }
}

private struct ReminderForm: View {
    @ObservedObject var window: AgendaWindowScreen
    let draft: AgendaWindow.ReminderDraft

    var body: some View {
        MinutePicker(name: "리마인더", allDay: false, picked: draft.picked) { window.pickReminder($0) }
            .disabled(draft.saving == .storing)
    }
}

/// A day, and a time unless it is all of it, on Seoul's clock whatever the iPad's is (D11).
private struct MinutePicker: View {
    let name: String
    let allDay: Bool
    let picked: DisplayedMinute
    let pick: (DisplayedMinute) -> Void

    var body: some View {
        DatePicker(
            name, selection: Binding(
                get: { AcceptSheet.moment(picked.date, picked.time) },
                set: { moment in
                    let milliseconds = Int64((moment.timeIntervalSince1970 * 1000).rounded(.down))
                    if let minute = try? DisplayedMinute(millisecondsSinceEpoch: milliseconds) { pick(minute) }
                }
            ),
            displayedComponents: allDay ? [.date] : [.date, .hourAndMinute]
        )
        .datePickerStyle(.graphical)
        .environment(\.timeZone, AcceptSheet.zone)
        .accessibilityIdentifier("edit.picker")
    }
}
