import CampusLifeKit
import SwiftUI
import Wire

/// "할 일" (#117, D39): the list, and over it the Item this window has open.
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
                line: line, unread: screen.state.unread,
                onOpen: { window.open($0) }, onCheck: { window.check($0) }, onUncheck: { window.uncheck($0) }, onUndo: { window.undoCheck() }
            )
            .navigationTitle("할 일")
            .navigationDestination(for: String.self) { id in
                ItemDetailView(screen: screen, conflicts: conflicts, itemID: id, toConflict: toConflict)
            }
        }
        .onChange(of: voiceOver, initial: true) { _, isOn in window.screenReader(isOn: isOn) }
        // A line drawn while the app is behind is on no screen: nobody saw it, nor hears of it.
        .onChange(of: phase == .active ? line : nil, initial: true) { _, line in
            window.showed(line)
            if let line, let said = AgendaRows.announcement(line) { announcer.tell(said, once: line.answer) }
        }
    }

    /// The stack holds the one Item open; its back button closes it.
    private var path: Binding<[String]> {
        Binding(get: { window.state.openItem.map { [$0] } ?? [] }, set: { path in
            if let id = path.last { window.open(id) } else { window.close() }
        })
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
    let unread: String?
    let onOpen: (String) -> Void
    let onCheck: (AgendaList.Row) -> Void
    let onUncheck: (AgendaList.Row) -> Void
    let onUndo: () -> Void

    var body: some View {
        List {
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
    }

    /// line below the list: in it the line would move the rows as it comes and goes, and stay out of sight of a row further
    /// down.
    private func answer(_ line: AgendaWindow.Line) -> some View {
        HStack {
            if case .failed = line.answer {
                Text(Self.text(line)).foregroundStyle(.red).accessibilityIdentifier("agenda.failed")
            } else {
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
        }
    }

    /// What VoiceOver says as line comes; nil for one that only waits.
    static func announcement(_ line: AgendaWindow.Line) -> String? {
        switch line.answer {
        case .storing: nil
        case .stored: "\(text(line)) 목록 아래에 되돌리기 버튼이 있습니다."
        case .failed: text(line)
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

/// One Item, read only: its kind, progress, dates and reminders in the display zone, and its body (#117 decision 8).
struct ItemDetailView: View {
    @ObservedObject var screen: AgendaScreen
    @ObservedObject var conflicts: ConflictsScreen
    let itemID: String
    let toConflict: (String) -> Void

    var body: some View {
        Group {
            switch screen.state.shown(itemID) {
            case .reading:
                Text(screen.state.unread.map { "할 일을 읽지 못했습니다: \($0)" } ?? "불러오는 중…").foregroundStyle(.secondary)
            case .missing: ContentUnavailableView("이 iPad에 없음", systemImage: "questionmark.square.dashed")
            case .here(let view): details(view)
            }
        }
        .navigationTitle("항목")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func details(_ view: UserData.ItemView) -> some View {
        List {
            Section {
                Text(view.title ?? "").font(.title2).accessibilityIdentifier("item.title")
                Text(ItemText.name(view.kind))
                if screen.state.storing.contains(itemID) {
                    Text("저장하는 중").foregroundStyle(.secondary)
                } else if view.pending {
                    Text("보내는 중").foregroundStyle(.secondary)
                }
                ForEach(conflicts.open(for: itemID)) { record in
                    Button("다른 기기의 값과 충돌함: 고르기") { toConflict(record.id) }
                        .accessibilityIdentifier("item.conflict")
                }
            }
            if let item = view.item {
                Section { cells(item) }
                reminders(ItemReminders(item))
                if let body = item.body, !body.isEmpty {
                    Section("본문") { Text(body) }
                }
            } else {
                Text("이 앱이 읽지 못하는 값이 있습니다.").foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder private func cells(_ item: Item) -> some View {
        if case .string(let text)? = item.fields["progress"] {
            cell("진행", ItemProgress(rawValue: text).map(ItemText.name) ?? text).accessibilityIdentifier("item.progress")
        }
        if let start = item.startsAt { cell("시작", ItemText.when(start)) }
        if let end = item.endsAt { cell("끝", ItemText.when(end)) }
        if let due = item.dueAt { cell("마감", ItemText.when(due)).accessibilityIdentifier("item.due") }
    }

    @ViewBuilder private func reminders(_ reminders: ItemReminders) -> some View {
        if !reminders.shown.isEmpty || reminders.unread {
            Section("리마인더") {
                ForEach(Array(reminders.shown.enumerated()), id: \.offset) { _, at in Text(at.displayed) }
                if reminders.unread {
                    Text("이 iPad가 읽지 못하는 리마인더가 있습니다.").foregroundStyle(.secondary)
                }
                if !reminders.late.isEmpty {
                    Text("마감 뒤에 울리는 리마인더: \(reminders.late.map(\.displayed).joined(separator: ", "))")
                        .foregroundStyle(.red)
                }
            }
        }
    }

    private func cell(_ name: String, _ value: String) -> some View {
        LabeledContent(name, value: value).accessibilityElement(children: .combine)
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

    private static let kinds: [ItemKind: String] = [
        .term: "학기", .course: "과목", .lectureSession: "강의", .assignment: "과제", .exam: "시험", .task: "할 일", .note: "노트",
        .event: "행사", .announcement: "공지", .opportunity: "기회", .organization: "단체", .flashcard: "플래시카드",
    ]
}
