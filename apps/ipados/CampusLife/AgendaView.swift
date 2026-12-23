import CampusLifeKit
import SwiftUI
import Wire

/// "할 일" (#117, D39): the list, and over it the Item this window has open or the form of a new one.
struct AgendaView: View {
    @ObservedObject var screen: AgendaScreen
    @ObservedObject var window: AgendaWindowScreen
    @ObservedObject var conflicts: ConflictsScreen
    let announcer: Announcer
    let toConflict: (String) -> Void
    @Environment(\.accessibilityVoiceOverEnabled) private var voiceOver
    @Environment(\.scenePhase) private var phase

    var body: some View {
        let line = window.state.line(over: screen.state)
        NavigationStack(path: path) {
            AgendaRows(
                list: screen.state.list, storing: screen.state.storing, conflicted: Set(conflicts.records.map(\.entityID)),
                line: line, lost: screen.state.lost, isFormUnreadable: window.state.unreadable != nil, unread: screen.state.unread,
                onOpen: { window.open($0) }, onCheck: { window.check($0) }, onUncheck: { window.uncheck($0) }, onUndo: { window.undoCheck() },
                onReopen: { window.reopen($0) }, onDrop: { window.drop($0) }
            )
            .navigationTitle("할 일")
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button("새 항목", systemImage: "plus") { window.startNew() }
                        .accessibilityIdentifier("agenda.new")
                }
            }
            .navigationDestination(for: String.self) { id in
                ItemDetailView(screen: screen, window: window, conflicts: conflicts, itemID: id, toConflict: toConflict)
            }
        }
        // On the stack, not on the Item's screen: it stays as the Item under it goes.
        .sheet(item: sheet) { sheet in
            switch sheet {
            case .edit(let edit): ItemEditSheet(screen: screen, window: window, edit: edit)
            case .new(let new): NewItemSheet(window: window, new: new, announcer: announcer)
            }
        }
        .onChange(of: voiceOver, initial: true) { _, isOn in window.screenReader(isOn: isOn) }
        // A line drawn while the app is behind is on no screen: nobody saw it, nor hears of it.
        .onChange(of: phase == .active ? line ?? window.state.itemLine(over: screen.state) : nil, initial: true) { _, line in
            window.showed(line)
            if let line, let said = AgendaRows.announcement(line) { announcer.tell(said, once: line.answer) }
        }
        .onChange(of: phase == .active ? screen.state.lost : [], initial: true) { _, lost in
            for new in lost { announcer.tell(AgendaRows.text(new), once: new.id) }
        }
        .onChange(of: phase == .active ? window.state.unreadableLine : nil, initial: true) { _, text in
            guard let text else { return }
            window.showedUnreadable()
            announcer.tell(AgendaRows.unreadable, once: text)
        }
    }

    /// The sheet is open while the window holds a draft or a form; a pull that closes it ends that one.
    private var sheet: Binding<AgendaSheet?> {
        Binding(
            get: { ItemEdit(window.state).map(AgendaSheet.edit) ?? window.state.new.map(AgendaSheet.new) },
            set: { if $0 == nil { window.closeSheet() } }
        )
    }

    /// The stack holds the one Item open; its back button closes it.
    private var path: Binding<[String]> {
        Binding(get: { window.state.openItem.map { [$0] } ?? [] }, set: { path in
            if let id = path.last { window.open(id) } else { window.close() }
        })
    }
}

/// What is open over "할 일": one sheet, so one waits for the other.
private enum AgendaSheet: Identifiable {
    case edit(ItemEdit)
    case new(NewItem)

    var id: String {
        switch self {
        case .edit(let edit): edit.id
        case .new(let new): "new:\(new.id)"
        }
    }
}

/// The list, bucket by bucket; a check on each row that takes one. A row pressed is reported through onOpen: the list
/// opens nothing, so #178 can lay it out in another column.
struct AgendaRows: View {
    let list: AgendaList?
    /// The Items whose check waits for a pass to let the store go.
    let storing: Set<String>
    /// The Items with an open conflict.
    let conflicted: Set<String>
    /// How the last check went, and how many failures it leaves out.
    let line: AgendaWindow.Line?
    /// The new Items not stored whose form has closed.
    let lost: [NewItem]
    /// The form this window kept cannot be read.
    let isFormUnreadable: Bool
    let unread: String?
    let onOpen: (String) -> Void
    let onCheck: (AgendaList.Row) -> Void
    let onUncheck: (AgendaList.Row) -> Void
    let onUndo: () -> Void
    let onReopen: (NewItem) -> Void
    let onDrop: (NewItem) -> Void
    /// The lost one being thrown away, while that is asked.
    @State private var dropping: NewItem?

    var body: some View {
        List {
            if isFormUnreadable {
                Text(Self.unreadable).foregroundStyle(.red).accessibilityIdentifier("agenda.unreadable")
            }
            ForEach(lost) { new in
                VStack(alignment: .leading) {
                    Text(Self.text(new)).foregroundStyle(.red).accessibilityIdentifier("agenda.lost")
                    HStack {
                        Button("다시 열기") { onReopen(new) }.accessibilityIdentifier("agenda.lost.open")
                        Button("버리기", role: .destructive) { dropping = new }.accessibilityIdentifier("agenda.lost.drop")
                    }
                    .buttonStyle(.borderless)
                }
            }
            if let unread {
                Text("할 일을 읽지 못했습니다: \(unread)").foregroundStyle(.red)
            }
            if let list {
                if list.rows.isEmpty {
                    Text("보일 항목이 없습니다.").foregroundStyle(.secondary)
                }
                ForEach(AgendaList.Bucket.allCases, id: \.self) { bucket in
                    if let rows = list.buckets[bucket] {
                        Section(Self.name(bucket)) {
                            ForEach(rows) { row($0) }
                        }
                    }
                }
            } else if unread == nil {
                Text("불러오는 중…").foregroundStyle(.secondary)
            }
        }
        .safeAreaInset(edge: .bottom) {
            if let line { answer(line) }
        }
        .confirmationDialog(
            "적은 내용을 버릴까요?", isPresented: Binding(get: { dropping != nil }, set: { if !$0 { dropping = nil } }),
            titleVisibility: .visible, presenting: dropping
        ) { new in
            Button("버리기", role: .destructive) { onDrop(new) }
            Button("취소", role: .cancel) {}
        }
    }

    /// line below the list: in it the line would move the rows as it comes and goes, and stay out of sight of a row further
    /// down.
    private func answer(_ line: AgendaWindow.Line) -> some View {
        HStack {
            switch line.answer {
            case .failed, .unsaved:
                Text(Self.text(line)).foregroundStyle(.red).accessibilityIdentifier("agenda.failed")
            case .storing, .stored:
                Text(Self.text(line)).accessibilityIdentifier("agenda.answer")
                Spacer()
                Button("되돌리기", action: onUndo)
                    .accessibilityIdentifier("agenda.undo")
            }
        }
        .padding()
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.bar)
    }

    private func row(_ row: AgendaList.Row) -> some View {
        HStack {
            if row.checkable {
                Button {
                    if row.checked { onUncheck(row) } else { onCheck(row) }
                } label: {
                    Image(systemName: row.checked ? "checkmark.circle.fill" : "circle").imageScale(.large)
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("\(row.title) 끝냄")
                .accessibilityAddTraits(row.checked ? .isSelected : [])
                .accessibilityIdentifier("agenda.check.\(row.itemID)")
            }
            Button { onOpen(row.itemID) } label: {
                VStack(alignment: .leading, spacing: 2) {
                    Text(row.title)
                    if let line = Self.line(row) {
                        Text(line).font(.caption).foregroundStyle(.secondary)
                    }
                    if storing.contains(row.itemID) {
                        Text("저장하는 중").font(.caption).foregroundStyle(.secondary)
                    } else if row.pending {
                        Text("보내는 중").font(.caption).foregroundStyle(.secondary)
                    }
                    if conflicted.contains(row.itemID) {
                        Text("다른 기기의 값과 충돌함").font(.caption).foregroundStyle(.orange)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("agenda.row.\(row.itemID)")
        }
    }

    static func text(_ line: AgendaWindow.Line) -> String {
        let more = line.others > 0
        let others = more ? " 저장하지 못한 것이 \(line.others)개 있습니다." : ""
        return switch line.answer {
        case .storing(let press): "'\(press.title)' 저장하는 중" + (more ? "." : "") + others
        case .stored(let press): "'\(press.title)' 끝냄으로 표시했습니다." + others
        case .failed(let press): "'\(press.title)'" + (more ? " 외 \(line.others)개" : "") + " 저장하지 못했습니다. 다시 누르세요."
        case .unsaved(let press): "'\(press.title)'" + (more ? " 외 \(line.others)개" : "") + " 고친 것을 저장하지 못했습니다. 다시 고치세요."
        }
    }

    /// Of a form kept as the system closed its window, by another build as a rule.
    static let unreadable = "적던 새 항목을 읽지 못했습니다."

    /// A new Item not stored, whose form has closed: by its title, and how many a repeat was to make.
    static func text(_ lost: NewItem) -> String {
        let many = lost.draft.repeats ? lost.count.map { " \($0)개를" } ?? "" : ""
        if let refusal = lost.refusal { return "새 항목 '\(lost.draft.title)': \(NewItemSheet.why(refusal)) 앱이 끝나면 사라집니다." }
        return "새 항목 '\(lost.draft.title)'\(many) 저장하지 못했습니다. 앱이 끝나면 사라지니 다시 열어 만드세요."
    }

    /// What VoiceOver says as line comes; nil for one that only waits.
    static func announcement(_ line: AgendaWindow.Line) -> String? {
        switch line.answer {
        case .storing: nil
        case .stored: "\(text(line)) 목록 아래에 되돌리기 버튼이 있습니다."
        case .failed, .unsaved: text(line)
        }
    }

    static func name(_ bucket: AgendaList.Bucket) -> String {
        switch bucket {
        case .past: "지난 것"
        case .today: "오늘"
        case .thisWeek: "이번 주"
        case .later: "그 뒤"
        case .undated: "날짜 없음"
        }
    }

    /// What the row is there for, when, and that it is cancelled.
    static func line(_ row: AgendaList.Row) -> String? {
        let when = [row.start, row.end].compactMap { $0.map(ItemText.when) }.joined(separator: " ~ ")
        let parts = [row.role.map(ItemText.name), when.isEmpty ? nil : when, row.cancelled ? ItemText.name(.cancelled) : nil]
        let line = parts.compactMap { $0 }.joined(separator: " · ")
        return line.isEmpty ? nil : line
    }
}

/// The names and the times of an Item as "할 일" shows them.
enum ItemText {
    /// A time in the display zone (D11), an all-day date as it is.
    static func when(_ value: DateValue) -> String {
        switch value {
        case .at(let instant): instant.displayed
        case .on(let day): day.date.text
        }
    }

    static func name(_ role: Agenda.Role) -> String {
        switch role {
        case .due: "마감"
        case .happens: "일정"
        case .opens: "접수 시작"
        case .session: "강의"
        }
    }

    static func name(_ progress: ItemProgress) -> String {
        switch progress {
        case .inbox: "받음"
        case .planned: "계획"
        case .inProgress: "진행 중"
        case .blocked: "막힘"
        case .completed: "끝냄"
        case .cancelled: "취소됨"
        }
    }

    /// A kind this build does not know goes by the name the Hub gives it.
    static func name(_ kind: ItemKind) -> String {
        kinds[kind] ?? kind.rawValue
    }

    static func times(_ instants: [Instant]) -> String { instants.sorted().map(\.displayed).joined(separator: ", ") }

    static func why(_ refusal: ItemEdits.Refusal) -> String {
        switch refusal {
        case .alreadyThere: "이미 있는 리마인더입니다."
        case .outOfYears: "이 시각은 적을 수 없습니다."
        case .dueOpen: "마감을 저장하거나 취소한 뒤 리마인더를 고치세요."
        }
    }

    private static let kinds: [ItemKind: String] = [
        .term: "학기", .course: "과목", .lectureSession: "강의", .assignment: "과제", .exam: "시험", .task: "할 일", .note: "노트",
        .event: "행사", .announcement: "공지", .opportunity: "기회", .organization: "단체", .flashcard: "플래시카드",
    ]
}
