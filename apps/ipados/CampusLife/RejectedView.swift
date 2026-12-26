import CampusLifeKit
import SwiftUI
import Wire

/// "확인 필요": what the Hub did not take, latest answer first, with why; each can be read, dropped, or followed to the
/// note or the conflict it was about. Nothing here sends it again (#16 PR8 decision 5) but refused handwriting, which no
/// other screen can write anew (#17); what waits for its target says so.
struct RejectedView: View {
    @ObservedObject var screen: RejectedScreen
    let notes: Set<String>
    /// The open records, the only ones "충돌로 가기" leads to.
    let records: Set<String>
    let toConflict: (String) -> Void
    let toNote: (String) -> Void
    @State private var viewing: Rejected.Entry?
    /// To be asked about once the sheet that shows it has gone: a question asked while one closes may never show.
    @State private var next: Rejected.Entry?
    @State private var discarding: Rejected.Entry?

    var body: some View {
        ScrollViewReader { list in
            rows
                // Its row may be gone, or be the newest of the list now: the user is brought to where it is said, once it is drawn.
                .onChange(of: screen.notDropped) { _, left in
                    guard let left else { return }
                    Task { @MainActor in
                        if left.hasRow { list.scrollTo(left.seq) } else { list.scrollTo(Self.head) }
                    }
                }
        }
    }

    private static let head = "rejected.head"

    private var rows: some View {
        List {
            if let left = screen.notDropped, !left.hasRow {
                Text(left.text).font(.caption).foregroundStyle(.red).id(Self.head)
            }
            if let failure = screen.failure {
                Text(failure).font(.caption).foregroundStyle(.red)
            }
            if screen.unreadableInk > 0 {
                Text(Self.unreadable(screen.unreadableInk)).font(.caption).foregroundStyle(.red)
                    .accessibilityIdentifier("rejected.unreadable-ink")
            }
            if screen.entries.isEmpty && screen.unreadableInk == 0 {
                Text("확인할 것이 없습니다.")
                    .foregroundStyle(.secondary)
            }
            ForEach(screen.entries) { entry in
                Button {
                    viewing = entry
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(Self.what(entry))
                        Text(entry.why).font(.caption).foregroundStyle(.secondary)
                        if let milliseconds = entry.answeredAtMs {
                            Text(Self.when(answeredAtMs: milliseconds)).font(.caption2).foregroundStyle(.secondary)
                        }
                        if let left = screen.notDropped, left.hasRow, left.seq == entry.seq {
                            Text(left.text).font(.caption).foregroundStyle(.red)
                        }
                    }
                }
                .swipeActions {
                    if entry.discardable {
                        Button("버리기", role: .destructive) { discarding = entry }
                            .accessibilityIdentifier("rejected.discard")
                    }
                    if entry.ink?.isSavable == true {
                        Button("다시 저장") { screen.saveAgain(entry) }
                            .tint(.blue)
                            .accessibilityIdentifier("rejected.save-again")
                    }
                }
            }
        }
        .navigationTitle("확인 필요")
        .sheet(item: $viewing, onDismiss: {
            if let next { discarding = next }
            next = nil
        }) { entry in
            NavigationStack {
                ScrollView {
                    Text(Self.pretty(entry.body))
                        .font(.body.monospaced())
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding()
                }
                .navigationTitle(Self.what(entry))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("닫기") { viewing = nil }
                    }
                    ToolbarItemGroup(placement: .primaryAction) {
                        switch Self.way(entity: entry.entity, entityID: entry.entityID, notes: notes, records: records) {
                        case .conflict(let id):
                            Button("충돌로 가기") {
                                viewing = nil
                                toConflict(id)
                            }
                        case .note(let id):
                            Button("노트로 가기") {
                                viewing = nil
                                toNote(id)
                            }
                        case nil:
                            EmptyView()
                        }
                        if entry.ink?.isSavable == true {
                            Button("다시 저장") {
                                viewing = nil
                                screen.saveAgain(entry)
                            }
                            .accessibilityIdentifier("rejected.save-again")
                        }
                        if entry.discardable {
                            Button("버리기", role: .destructive) {
                                next = entry
                                viewing = nil
                            }
                            .accessibilityIdentifier("rejected.discard")
                        }
                    }
                }
            }
        }
        .confirmationDialog(
            discarding?.ink == nil ? "이 변경을 버릴까요? Hub에 다시 보내지 않습니다." : Self.discardsInk, isPresented: discardAsked, titleVisibility: .visible, presenting: discarding
        ) { entry in
            Button("버리기", role: .destructive) { screen.discard(entry) }
        } message: { entry in
            Text(Self.question(entry))
        }
        .onAppear { screen.reload() }
        .onDisappear { screen.seen() }
    }

    private var discardAsked: Binding<Bool> {
        Binding(get: { discarding != nil }, set: { if !$0 { discarding = nil } })
    }

    static let discardsInk = "이 필기를 버릴까요?"

    /// What the question says besides that it goes: which one, as its row names it, and that it would go again.
    static func question(_ entry: Rejected.Entry) -> String {
        let name = [what(entry), entry.answeredAtMs.map { when(answeredAtMs: $0) }].compactMap { $0 }.joined(separator: " · ")
        if let ink = entry.ink { return "\(name)\n\(ink.warning)" }
        return entry.waits ? "\(name)\n\(Rejection.unlessDropped)" : name
    }

    static func unreadable(_ count: Int) -> String {
        "이 iPad에 읽을 수 없는 필기가 \(count)개 있습니다. 저장된 파일이 손상되었을 수 있습니다. 보이거나 보낼 수 없고, 앱이 지우지 않습니다."
    }

    static func what(_ entry: Rejected.Entry) -> String {
        if let ink = entry.ink { return ["필기", entry.document, "\(ink.page.number)쪽"].compactMap { $0 }.joined(separator: " · ") }
        if entry.entity == "recall" { return ["카드 복습 기록", entry.card].compactMap { $0 }.joined(separator: " · ") }
        return switch (entry.op, entry.entity) {
        case ("create", "item"): "항목 만들기"
        case ("create", "relation"): "연결 만들기"
        case ("create", "tag"): "태그 만들기"
        case ("patch", _): "고치기"
        case ("delete", _): "휴지통으로 옮기기"
        case ("restore", _): "휴지통에서 되돌리기"
        case ("conflict.resolve", _): "충돌 해소"
        case ("suggestion.accept", _): "제안 수락"
        case ("suggestion.dismiss", _): "제안 넘기기"
        case ("capture.commit", _): "수집 올리기"
        case ("layer.save", _): "필기 저장"
        case ("layer.adopt", _): "필기 이어 쓰기"
        case ("layer.resolve", _): "필기 고르기"
        default: entry.op
        }
    }

    /// Where a refused write leads: its conflict record, or its note.
    enum Way: Equatable {
        case conflict(String)
        case note(String)
    }

    static func way(entity: String, entityID: String, notes: Set<String>, records: Set<String>) -> Way? {
        if entity == "conflict_record" { return records.contains(entityID) ? .conflict(entityID) : nil }
        if entity == "item", notes.contains(entityID) { return .note(entityID) }
        return nil
    }

    /// The answer time in the display zone (D11), whatever zone the device is in; the device's only if the display
    /// zone were unknown.
    static func when(answeredAtMs milliseconds: Int64, device: TimeZone = .current) -> String {
        let style = Date.FormatStyle(date: .abbreviated, time: .shortened, timeZone: TimeZone(identifier: displayZone) ?? device)
        return Date(timeIntervalSince1970: Double(milliseconds) / 1000).formatted(style)
    }

    /// The Mutation as sent, its JSON indented.
    static func pretty(_ body: String) -> String {
        guard let object = try? JSONSerialization.jsonObject(with: Data(body.utf8)),
              let data = try? JSONSerialization.data(withJSONObject: object, options: [.prettyPrinted, .sortedKeys]),
              let text = String(data: data, encoding: .utf8)
        else { return body }
        return text
    }
}
