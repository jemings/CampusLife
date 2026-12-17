import CampusLifeKit
import SwiftUI
import UniformTypeIdentifiers
import Wire

/// "수집" (#16 PR6 P13): "가져오기" and "붙여넣기", then the latest Captures, each with where it came from, when, and its
/// transfer; one the Hub refused offers "버리기" (P12). Words as Android's capture screen.
struct CaptureView: View {
    @ObservedObject var screen: CaptureScreen
    @State private var importing = false

    var body: some View {
        List {
            Section {
                Button {
                    importing = true
                } label: {
                    Label("파일 가져오기", systemImage: "doc.badge.plus")
                }
                .accessibilityIdentifier("capture.import")
                PasteButton(payloadType: String.self) { texts in
                    Task { @MainActor in screen.paste(texts) }
                }
                .accessibilityIdentifier("capture.paste")
                if let notice = screen.notice {
                    Text(Self.text(notice)).font(.caption).foregroundStyle(.secondary)
                }
            }
            Section("최근에 담은 것") {
                if screen.rows.isEmpty {
                    Text("아직 담은 것이 없습니다.").foregroundStyle(.secondary)
                }
                ForEach(screen.rows) { row in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(row.name ?? Self.unnamed(row))
                            Text("\(Self.origin(row.origin)) · \(RejectedView.when(answeredAtMs: row.createdAt.millisecondsSinceEpoch))")
                                .font(.caption).foregroundStyle(.secondary)
                            Text(Self.transfer(row.transfer)).font(.caption)
                        }
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("capture.row")
                        Spacer()
                        if row.transfer == .needsAttention {
                            Button("버리기", role: .destructive) { screen.discard(row.id) }
                                .buttonStyle(.borderless)
                                .accessibilityIdentifier("capture.discard")
                        }
                    }
                }
            }
        }
        .navigationTitle("수집")
        .sheet(isPresented: $importing) {
            ImportSheet(screen: screen)
        }
    }

    static func origin(_ origin: Origin) -> String {
        switch origin.type {
        case .record: "녹음"
        case .camera: "사진"
        case .share: "공유"
        case .import: "가져오기"
        case .manual: "붙여넣기"
        default: "기타"
        }
    }

    static func transfer(_ transfer: CaptureOutbox.CaptureTransfer) -> String {
        switch transfer {
        case .pending: "보낼 차례"
        case .uploading: "올리는 중"
        case .retryWait: "다시 시도 대기"
        case .committed: "보냄"
        case .needsAttention: "확인 필요"
        case .previousHub: "이전 Hub에 보냄"
        }
    }

    static func text(_ notice: CaptureScreen.Notice) -> String {
        switch notice {
        case .kept: "담았습니다."
        case .nothing: "담을 것이 없습니다."
        case .folder: "폴더는 가져올 수 없습니다. 파일을 고르세요."
        case .failed(let why): "담지 못했습니다. \(why)"
        }
    }

    private static func unnamed(_ row: CaptureOutbox.Listed) -> String {
        row.files == 0 ? "내용 없음" : "이름 없는 파일 \(row.files)개"
    }
}

/// "가져오기" (#16 PR6 P11): where the files go, the Inbox only or a course's lecture on a day (today in Asia/Seoul by
/// default), then the system's file picker, many files at once, any type.
struct ImportSheet: View {
    @ObservedObject var screen: CaptureScreen
    @Environment(\.dismiss) private var dismiss
    /// The course chosen; empty for the Inbox only.
    @State private var course = ""
    @State private var day: Date
    @State private var picking = false

    init(screen: CaptureScreen) {
        _screen = ObservedObject(wrappedValue: screen)
        _day = State(initialValue: screen.firstDay ?? Date())
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("넣을 곳") {
                    Picker("넣을 곳", selection: $course) {
                        Text("Inbox에만").tag("").accessibilityIdentifier("capture.course.inbox")
                        ForEach(screen.courses) { course in
                            Text(course.title).tag(course.id).accessibilityIdentifier("capture.course.\(course.title)")
                        }
                    }
                    .pickerStyle(.inline)
                    .labelsHidden()
                    if !course.isEmpty {
                        DatePicker("날짜", selection: $day, displayedComponents: .date)
                            .environment(\.timeZone, TimeZone(identifier: displayZone) ?? .current)
                    }
                }
                Section {
                    Button("파일 고르기") { pick() }
                        .accessibilityIdentifier("capture.pick")
                }
            }
            .navigationTitle("가져오기")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { dismiss() }
                }
            }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.data], allowsMultipleSelection: true) { result in
            if case .success(let urls) = result, !urls.isEmpty { finish(urls) }
        }
    }

    /// The system's picker; a UI test's launch hands its files to the same import instead.
    private func pick() {
        if let picks = screen.picks {
            finish(picks)
        } else {
            picking = true
        }
    }

    private func finish(_ urls: [URL]) {
        screen.importFiles(urls, into: CaptureScreen.lecture(course: course, on: Date()))
        dismiss()
    }
}
