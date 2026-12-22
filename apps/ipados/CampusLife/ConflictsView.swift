import CampusLifeKit
import SwiftUI
import Wire

/// "충돌": each open record beside what the Hub holds; tapping one compares them key by key.
struct ConflictsView: View {
    @ObservedObject var screen: ConflictsScreen
    /// The record another screen asked to open.
    @Binding var focus: String?
    @State private var opened: Conflicts.Record?

    var body: some View {
        List {
            if screen.records.isEmpty {
                Text("열린 충돌이 없습니다.")
                    .foregroundStyle(.secondary)
            }
            ForEach(screen.records) { record in
                Button {
                    opened = record
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(Self.name(record))
                        Text(record.units.flatMap(\.unit.keys).joined(separator: ", "))
                            .font(.caption).foregroundStyle(.secondary)
                        if let line = Self.line(record.state) {
                            Text(line).font(.caption).foregroundStyle(.orange)
                        }
                    }
                }
                .disabled(record.state == .sending)
            }
        }
        .navigationTitle("충돌")
        .sheet(item: $opened) { record in
            ConflictSheet(screen: screen, record: record, close: { opened = nil })
        }
        .onAppear {
            screen.reload()
            take()
        }
        .onChange(of: focus) { take() }
        .onChange(of: screen.records) {
            take()
            focus = nil
        }
    }

    /// Opens the record asked for; once the records are read anew, one not among them is not asked for any more.
    private func take() {
        guard let id = focus, let record = screen.records.first(where: { $0.id == id }) else { return }
        focus = nil
        opened = record
    }

    static func name(_ record: Conflicts.Record) -> String {
        switch record.target {
        case .gone: "사라진 항목"
        case .shown(let name, let inTrash): (name ?? "이름 없는 항목") + (inTrash ? " (휴지통)" : "")
        }
    }

    static func line(_ state: Conflicts.State) -> String? {
        switch state {
        case .open: nil
        case .sending: "보내는 중"
        case .refused(_, let restored): restored ? "휴지통에서 되돌렸지만 값은 쓰지 못했습니다" : "Hub가 지난 해소를 받지 않았습니다"
        }
    }
}

/// One record: for each unit the Hub's value and the one submitted, and the choice of keeping, taking or writing anew.
struct ConflictSheet: View {
    enum Pick: Hashable {
        case hub, submitted, written
    }

    @ObservedObject var screen: ConflictsScreen
    let record: Conflicts.Record
    let close: () -> Void
    @State private var picks: [Conflicts.Unit: Pick] = [:]
    @State private var written: [Conflicts.Unit: String] = [:]
    @State private var sending = false
    /// The user closes the sheet over a text written anew.
    @State private var asking = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("보낸 곳: \(ConflictsView.name(record))")
                    if case .shown(_, true) = record.target {
                        Text("휴지통에 있는 항목입니다. 값을 채택하면 먼저 휴지통에서 되돌립니다. 모두 유지하면 그대로 둡니다.")
                    }
                }
                if case .refused(let refusal, let restored) = record.state {
                    Section {
                        Text(restored ? "휴지통에서 되돌렸지만 값은 쓰지 못했습니다. 기록은 열려 있습니다." : "Hub가 지난 해소를 받지 않았습니다.")
                        Text(refusal.text).foregroundStyle(.secondary)
                    }
                }
                if record.target == .gone {
                    Section {
                        Text("이 값들을 받을 대상이 사라졌습니다. 기록을 닫으면 값은 남지 않습니다.")
                    }
                } else {
                    ForEach(record.units, id: \.unit) { unit in
                        Section(unit.unit.keys.joined(separator: ", ")) {
                            ForEach(unit.unit.keys, id: \.self) { key in
                                LabeledContent("\(key) · Hub", value: Conflicts.shownValue(unit.hub[key] ?? .null))
                                LabeledContent("\(key) · 보낸 값", value: Conflicts.shownValue(unit.submitted[key] ?? .null))
                            }
                            Picker("선택", selection: pick(unit.unit)) {
                                Text("유지").tag(Pick.hub)
                                Text("채택").tag(Pick.submitted)
                                if unit.writable {
                                    Text("새로 쓰기").tag(Pick.written)
                                }
                            }
                            .pickerStyle(.segmented)
                            if picks[unit.unit] == .written {
                                TextEditor(text: text(unit))
                                    .frame(minHeight: 160)
                            }
                        }
                    }
                }
            }
            .keepsText(isTyped)
            .navigationTitle("충돌 비교")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { if isTyped { asking = true } else { close() } }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(record.target == .gone ? "기록 닫기" : "해소", action: resolve)
                        .disabled(sending)
                        .accessibilityIdentifier("conflict.resolve")
                }
            }
            .confirmationDialog("새로 쓴 내용을 버릴까요?", isPresented: $asking, titleVisibility: .visible) {
                Button("버리기", role: .destructive, action: close)
                Button("취소", role: .cancel) {}
            }
            .alert(notice ?? "", isPresented: noticed) {
                Button("확인") { screen.notice = nil }
            }
        }
        // Held on the sheet's root, around its NavigationStack.
        .interactiveDismissDisabled(isTyped)
    }

    private var isTyped: Bool { Self.typed(written, over: record) }

    private var notice: String? {
        switch screen.notice {
        case nil: nil
        case .wouldBreak(let rules)?: "값을 채택하면 휴지통의 항목이 규칙을 어기게 되어 아무것도 보내지 않았습니다. " + rules.map(\.text).joined(separator: " ")
        case .notOpen?: "이 기록은 이미 해소했거나 해소를 보내는 중입니다."
        case .gone?: "그 사이 대상이 사라져 아무것도 보내지 않았습니다. 닫고 다시 열면 기록 닫기만 할 수 있습니다."
        case .failed(let text)?: "보내지 못했습니다: \(text)"
        }
    }

    private var noticed: Binding<Bool> {
        Binding(get: { screen.notice != nil }, set: { if !$0 { screen.notice = nil } })
    }

    private func pick(_ unit: Conflicts.Unit) -> Binding<Pick> {
        Binding(get: { picks[unit] ?? .hub }, set: { picks[unit] = $0 })
    }

    private func text(_ unit: Conflicts.UnitView) -> Binding<String> {
        Binding(
            get: { written[unit.unit] ?? Self.submittedText(unit) },
            set: { written[unit.unit] = $0 }
        )
    }

    /// Whether "새로 쓰기" holds text other than what it starts with, chosen just now or not.
    static func typed(_ written: [Conflicts.Unit: String], over record: Conflicts.Record) -> Bool {
        record.units.contains { unit in written[unit.unit].map { $0 != submittedText(unit) } ?? false }
    }

    private static func submittedText(_ unit: Conflicts.UnitView) -> String {
        guard let key = unit.unit.keys.first, case .string(let text)? = unit.submitted[key] else { return "" }
        return text
    }

    private func resolve() {
        var choices: [Conflicts.Unit: Conflicts.Choice] = [:]
        for unit in record.units {
            switch picks[unit.unit] ?? .hub {
            case .hub: choices[unit.unit] = .hub
            case .submitted: choices[unit.unit] = .submitted
            case .written: choices[unit.unit] = .written(written[unit.unit] ?? Self.submittedText(unit))
            }
        }
        sending = true
        screen.resolve(record, choices: choices) { queued in
            sending = false
            if queued { close() }
        }
    }
}

extension ItemRule {
    /// The rule as the conflict screen says it.
    var text: String {
        switch self {
        case .url: "주소는 http:// 또는 https://로 시작하고 공백이 없어야 합니다."
        case .openName: "분류는 영문 소문자와 _만 씁니다."
        case .endsNeedStart: "끝 시각에는 시작 시각이 있어야 합니다."
        case .rangeOrder: "끝이 시작보다 앞설 수 없습니다."
        case .datesFollowAllDay: "하루 종일인 항목의 날짜는 날짜로, 아닌 항목은 시각으로 적습니다."
        case .fieldsOfKind: "이 종류의 항목이 갖는 값의 형식이 맞지 않습니다."
        }
    }
}
