import CampusLifeKit
import SwiftUI
import Wire

/// The form of a new task or event over the list (#117 decision 7), as the window holds it. The sheet covers the window, so
/// nothing else there takes what is typed; closing one with something typed asks, and a way that comes waits for it (#176
/// decision 3).
struct NewItemSheet: View {
    @ObservedObject var window: AgendaWindowScreen
    /// The form drawn, which stays as the sheet closes over it.
    let new: NewItem
    let announcer: Announcer
    @State private var asking = false

    private var draft: ItemCreate.Draft { new.draft }

    var body: some View {
        NavigationStack {
            Form {
                Group {
                    Section {
                        Picker("종류", selection: cell(\.kind)) {
                            ForEach(ItemCreate.Kind.allCases, id: \.self) { Text(ItemText.name($0.item)).tag($0) }
                        }
                        .pickerStyle(.segmented)
                        .accessibilityIdentifier("new.kind")
                        TextField("제목", text: cell(\.title))
                            .accessibilityIdentifier("new.title")
                        Toggle("매주 반복", isOn: cell(\.repeats))
                            .accessibilityIdentifier("new.repeats")
                    }
                    if draft.repeats { weekly } else { once }
                }
                .disabled(new.saving == .storing)
            }
            .safeAreaInset(edge: .bottom) { answer }
            .keepsText(new.isTyped)
            .navigationTitle("새 항목")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    // What is being stored is asked for already, and the list says so if it fails.
                    Button("닫기") { if new.isTyped, new.saving != .storing { asking = true } else { window.closeNew() } }
                        .accessibilityIdentifier("new.close")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("만들기") { window.saveNew() }
                        .disabled(new.saving == .storing)
                        .accessibilityIdentifier("new.save")
                }
            }
            .confirmationDialog("적은 내용을 버릴까요?", isPresented: $asking, titleVisibility: .visible) {
                Button("버리기", role: .destructive) { window.closeNew() }
                Button("취소", role: .cancel) {}
            }
        }
        // Held on the sheet's root, around its NavigationStack.
        .interactiveDismissDisabled(new.isTyped)
        // Not of the trouble: a save may fail again before the form was drawn as storing.
        .onChange(of: new.misses) {
            if let trouble = Self.trouble(new) { announcer.tell(trouble, once: UUID()) }
        }
    }

    // MARK: one Item

    @ViewBuilder private var once: some View {
        Section {
            if draft.kind == .task {
                Toggle("마감", isOn: cell(\.isDated)).accessibilityIdentifier("new.dated")
            }
            if draft.kind == .event || draft.isDated {
                Toggle("종일", isOn: Binding(get: { !draft.isTimed }, set: { isAllDay in window.fill { $0.isTimed = !isAllDay } }))
                    .accessibilityIdentifier("new.allday")
                minute(draft.kind == .task ? "마감" : "시작", draft.start) { $0.start = $1 }
                    .accessibilityIdentifier("new.start")
            }
            if draft.kind == .event {
                Toggle("끝", isOn: cell(\.hasEnd)).accessibilityIdentifier("new.ends")
                if draft.hasEnd {
                    minute(draft.isTimed ? "끝" : "마지막 날", draft.end) { $0.end = $1 }
                        .accessibilityIdentifier("new.end")
                }
            }
        } footer: {
            Text(Self.shows)
        }
        Section("리마인더") {
            ForEach(Array(draft.reminders.enumerated()), id: \.offset) { index, at in
                HStack {
                    MinutePicker(name: "\(index + 1)번째", shows: [.date, .hourAndMinute], picked: at) { picked in
                        window.fill { if $0.reminders.indices.contains(index) { $0.reminders[index] = picked } }
                    }
                    Button("지우기", role: .destructive) {
                        window.fill { if $0.reminders.indices.contains(index) { $0.reminders.remove(at: index) } }
                    }
                    .buttonStyle(.borderless)
                    .accessibilityLabel("\(index + 1)번째 리마인더 지우기")
                }
            }
            Button("리마인더 더하기") { window.addNewReminder() }
                .accessibilityIdentifier("new.reminder.add")
        }
    }

    private func minute(
        _ name: String, _ picked: DisplayedMinute, _ pick: @escaping (inout ItemCreate.Draft, DisplayedMinute) -> Void
    ) -> some View {
        MinutePicker(name: name, shows: draft.isTimed ? [.date, .hourAndMinute] : [.date], picked: picked) { picked in
            window.fill { pick(&$0, picked) }
        }
    }

    // MARK: a weekly repeat

    @ViewBuilder private var weekly: some View {
        Section {
            HStack {
                ForEach(1...7, id: \.self) { weekday in
                    Toggle(Self.weekdays[weekday - 1], isOn: Binding(
                        get: { draft.weekdays.contains(weekday) },
                        set: { isOn in window.fill { if isOn { $0.weekdays.insert(weekday) } else { $0.weekdays.remove(weekday) } } }
                    ))
                    .toggleStyle(.button)
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("\(Self.weekdays[weekday - 1])요일")
                    .accessibilityIdentifier("new.weekday.\(weekday)")
                }
            }
            time("시작 시각", draft.opens) { $0.opens = $1 }
            time("끝 시각", draft.closes) { $0.closes = $1 }
            day("첫 날", draft.from) { $0.from = $1 }
            day("마지막 날", draft.until) { $0.until = $1 }
            if let count = new.count {
                Text("모두 \(count)개를 만듭니다.").accessibilityIdentifier("new.count")
            }
        } footer: {
            Text("요일마다 한 항목씩, 두 날짜를 넣어 Asia/Seoul 시각으로 만듭니다. 한 번에 \(ItemCreate.repeatLimit)개까지, 리마인더 없이. \(Self.shows)")
        }
    }

    private func time(_ name: String, _ picked: WallTime, _ pick: @escaping (inout ItemCreate.Draft, WallTime) -> Void) -> some View {
        MinutePicker(name: name, shows: [.hourAndMinute], picked: DisplayedMinute(date: draft.from, time: picked)) { picked in
            window.fill { pick(&$0, picked.time) }
        }
    }

    private func day(_ name: String, _ picked: CalendarDate, _ pick: @escaping (inout ItemCreate.Draft, CalendarDate) -> Void) -> some View {
        MinutePicker(name: name, shows: [.date], picked: DisplayedMinute(date: picked, time: .midnight)) { picked in
            window.fill { pick(&$0, picked.date) }
        }
    }

    // MARK: -

    private func cell<Value: Sendable>(_ part: WritableKeyPath<ItemCreate.Draft, Value> & Sendable) -> Binding<Value> {
        Binding(get: { draft[keyPath: part] }, set: { value in window.fill { $0[keyPath: part] = value } })
    }

    /// Below the form, in sight wherever it is scrolled to: how the last save went, or why there was none.
    @ViewBuilder private var answer: some View {
        if new.saving == .storing {
            line(Text("저장하는 중").foregroundStyle(.secondary)).accessibilityIdentifier("new.saving")
        } else if let trouble = Self.trouble(new) {
            line(Text(trouble).foregroundStyle(.red)).accessibilityIdentifier("new.trouble")
        }
    }

    private func line(_ text: Text) -> some View {
        text.padding().frame(maxWidth: .infinity, alignment: .leading).background(.bar)
    }

    /// Why the form is still open after "만들기"; nil when there is nothing to say.
    static func trouble(_ new: NewItem) -> String? {
        if let refusal = new.refusal { return why(refusal) }
        return new.saving == .failed ? "저장하지 못했습니다. 입력은 그대로 있으니 다시 누르세요." : nil
    }

    static func why(_ refusal: ItemCreate.Refusal) -> String {
        switch refusal {
        case .noTitle: "제목을 적으세요."
        case .endsBeforeStart: "끝이 시작보다 앞섭니다."
        case .outOfYears: "이 시각은 적을 수 없습니다."
        case .reminderTwice: "같은 시각의 리마인더가 둘 있습니다."
        case .noWeekday: "요일을 하나 이상 고르세요."
        case .untilBeforeFrom: "마지막 날이 첫 날보다 앞섭니다."
        case .tooMany: "반복이 \(ItemCreate.repeatLimit)개를 넘습니다. 기간을 줄이세요."
        case .noDay: "두 날짜 사이에 고른 요일이 없습니다."
        case .made: "이미 저장한 항목입니다. 고친 내용은 저장하지 않았습니다. 목록이나 \"확인 필요\"에서 고치세요."
        }
    }

    /// One made further ahead is stored, and shows once its day comes near.
    private static let shows = "목록에는 앞으로 \(AgendaList.daysAfter)일까지의 것이 보입니다."

    /// From Monday, as the contract counts them.
    private static let weekdays = ["월", "화", "수", "목", "금", "토", "일"]
}
