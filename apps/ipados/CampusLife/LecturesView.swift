import CampusLifeKit
import SwiftUI
import Wire

/// "강의": the lecture sessions by course, the latest first, each opening "강의 상세" (#16 PR8d decision 6).
struct LecturesView: View {
    @ObservedObject var screen: LecturesScreen
    /// The session another screen asked to open.
    @Binding var focus: String?
    /// Opens what a citation names, as every evidence card does.
    let jump: (Locator) -> Void
    let toNote: (String) -> Void
    let toMaterial: (MaterialShelf.Entry) -> Void
    let play: (Lectures.Segment) -> Void
    @State private var path: [String] = []

    var body: some View {
        NavigationStack(path: $path) {
            List {
                if screen.courses.isEmpty {
                    Text("Hub에서 온 강의가 아직 없습니다.")
                        .foregroundStyle(.secondary)
                }
                ForEach(screen.courses) { course in
                    Section(course.title ?? "과목 없음") {
                        ForEach(course.sessions) { session in
                            NavigationLink(value: session.id) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(session.title)
                                    if let date = session.date {
                                        Text(date).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            .accessibilityIdentifier("lecture.session.\(session.id)")
                        }
                    }
                }
            }
            .navigationTitle("강의")
            .navigationDestination(for: String.self) { session in
                LectureDetailView(
                    screen: screen, session: session, jump: jump, toNote: toNote, toMaterial: toMaterial, play: play
                )
            }
        }
        .onAppear(perform: take)
        .onChange(of: focus) { take() }
    }

    private func take() {
        guard let session = focus else { return }
        focus = nil
        path = [session]
    }
}

/// "강의 상세": the session's AI note and how the Hub's jobs stand, the notes before it, the user's notes forked from
/// them, its files and its recordings (#16 PR8d decisions 6, 9 and 11). Each reads its own session, so another
/// window's 강의 상세 never changes it.
struct LectureDetailView: View {
    @ObservedObject var screen: LecturesScreen
    let session: String
    let jump: (Locator) -> Void
    let toNote: (String) -> Void
    let toMaterial: (MaterialShelf.Entry) -> Void
    let play: (Lectures.Segment) -> Void
    @StateObject private var reading: LectureDetailScreen

    init(
        screen: LecturesScreen, session: String, jump: @escaping (Locator) -> Void, toNote: @escaping (String) -> Void,
        toMaterial: @escaping (MaterialShelf.Entry) -> Void, play: @escaping (Lectures.Segment) -> Void
    ) {
        self.screen = screen
        self.session = session
        self.jump = jump
        self.toNote = toNote
        self.toMaterial = toMaterial
        self.play = play
        _reading = StateObject(wrappedValue: screen.detailScreen())
    }

    var body: some View {
        List {
            if let detail = reading.detail, detail.session.id == session {
                if let course = detail.course {
                    Text(course + (detail.session.date.map { " · " + $0 } ?? "")).foregroundStyle(.secondary)
                }
                Section("AI 노트") { note(detail) }
                if !detail.previous.isEmpty {
                    Section("이전 노트") {
                        ForEach(detail.previous) { version in
                            Button(version.createdAt.map { "\(NoteWords.made($0)) 노트" } ?? version.id) {
                                reading.open(session: session, note: version.id)
                            }
                        }
                        if case .read(let shown)? = reading.note, shown.previous {
                            Button("최신 노트로") { reading.open(session: session) }
                        }
                    }
                }
                if !detail.forks.isEmpty {
                    Section("이 노트에서 가져온 내 노트") {
                        ForEach(detail.forks) { fork in
                            Button(fork.title) { toNote(fork.id) }
                        }
                    }
                }
                if !detail.materials.isEmpty {
                    Section("자료") {
                        ForEach(detail.materials) { entry in
                            Button(entry.attachment.originalFilename ?? "이름 없는 파일") { toMaterial(entry) }
                        }
                    }
                }
                if !detail.recordings.isEmpty {
                    Section("녹음") {
                        ForEach(Array(detail.recordings.enumerated()), id: \.element.id) { index, segment in
                            Button("녹음 \(index + 1)") { play(segment) }
                                .accessibilityIdentifier("lecture.recording.\(index)")
                        }
                    }
                }
            } else if reading.note == .gone {
                Text("이 강의가 이 iPad에 더 이상 없습니다.")
            } else {
                ProgressView()
            }
        }
        .navigationTitle(reading.detail?.session.title ?? "강의 상세")
        .onAppear { reading.open(session: session) }
        .onDisappear { reading.close() }
        .onChange(of: screen.passes) { reading.reload() }
    }

    @ViewBuilder private func note(_ detail: Lectures.Detail) -> some View {
        switch reading.note {
        case .reading?, nil:
            ProgressView("노트를 여는 중…")
        case .read(let shown)?:
            if shown.previous {
                Text("이전 노트: 지금 노트가 아닙니다. 읽기만 합니다.")
                    .foregroundStyle(.orange)
                    .accessibilityIdentifier("lecture.previous")
            } else if detail.status == .making && false {
                Text("새 노트를 만드는 중").foregroundStyle(.secondary).accessibilityIdentifier("lecture.making")
            }
            ForEach(Array(shown.blocks.enumerated()), id: \.element.id) { index, block in
                NoteBlockView(block: block, index: index, jump: jump)
            }
            ForEach(shown.warnings, id: \.self) { warning in
                Label { Text(verbatim: warning) } icon: { Image(systemName: "exclamationmark.triangle") }
                    .foregroundStyle(.orange)
            }
        case .missing(let status)?:
            Text(NoteWords.missing(status)).accessibilityIdentifier("lecture.missing")
            Text(NoteWords.whereToAct).font(.caption).foregroundStyle(.secondary)
        case .unreadable(let reason)?:
            Text(reason.map { "노트를 받지 못했습니다: \(MaterialViewer.why($0))" } ?? "이 기기가 읽지 못하는 노트입니다.")
        case .gone?:
            Text("이 노트가 이 iPad에 더 이상 없습니다.")
        }
    }
}

/// One block of an AI note: the model's text as it wrote it, never read as Markdown or links (#16 PR8d decision 3),
/// and its evidence, each opening where it cites.
struct NoteBlockView: View {
    let block: NoteShown.Block
    let index: Int
    let jump: (Locator) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            shape
            if block.refs.isEmpty {
                Text("근거 없음").font(.caption).foregroundStyle(.secondary)
            } else {
                ForEach(Array(block.refs.enumerated()), id: \.offset) { refIndex, locator in
                    Button(locator.text(.korean)) { jump(locator) }
                        .font(.caption)
                        .buttonStyle(.borderless)
                        .accessibilityIdentifier("lecture.evidence.\(index).\(refIndex)")
                }
            }
        }
    }

    @ViewBuilder private var shape: some View {
        switch block.shape {
        case .heading(let text):
            Text(verbatim: text).font(.title3.bold())
        case .paragraph(let text):
            Text(verbatim: text)
        case .question(let text):
            Text(verbatim: "Q. " + text)
        case .quiz(let question, let choices, let answer, let explanation):
            Text(verbatim: question)
            ForEach(Array(choices.enumerated()), id: \.offset) { number, choice in
                Text(verbatim: "\(number + 1). " + choice)
            }
            if answer != nil || explanation != nil {
                DisclosureGroup("정답 보기") {
                    if let answer {
                        Text(verbatim: "정답: \(answer + 1). " + choices[answer])
                    }
                    if let explanation {
                        Text(verbatim: explanation)
                    }
                }
            }
        case .other(let type, let text):
            Text(verbatim: type).font(.caption.monospaced()).foregroundStyle(.secondary)
            Text(verbatim: text)
        }
    }
}
