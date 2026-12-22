import CampusLifeKit
import SwiftUI
import Wire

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
            case .here(let drawn): details(drawn.view)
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
