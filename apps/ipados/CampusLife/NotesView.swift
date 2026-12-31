import CampusLifeKit
import SwiftUI
import Wire

/// "노트": the user's notes, newest first, and an editor of one or of a new one that saves only when told to (#16 PR8
/// decision 6). What the editor has open and what is typed there is the window's.
struct NotesView: View {
    @ObservedObject var screen: NotesScreen
    @ObservedObject var window: NotesWindowScreen
    @ObservedObject var conflicts: ConflictsScreen
    /// The note another screen asked to open.
    @Binding var focus: String?
    /// The notes forked from a lecture note, by note id.
    let forks: [String: Lectures.ForkOf]
    let toConflict: (String) -> Void
    let jump: (Locator) -> Void
    let toLecture: (String) -> Void

    var body: some View {
        // The editor takes the place of the list and is not pushed over it. The screens share the one stack of the column, and
        // SwiftUI empties its path as another screen comes: a page that stays over what was typed would be over that one.
        Group {
            if let editor = window.state.editor {
                NoteEditorView(
                    window: window, editor: editor, conflicted: editor.note.flatMap { conflicts.open(for: $0.id).first?.id },
                    forkOf: editor.note.flatMap { forks[$0.id] }, jump: jump, went: went
                )
                .pageOfTheScreen(title: .inline)
                .id(editor.id)
            } else {
                list.pageOfTheScreen()
            }
        }
        .onAppear {
            screen.reload()
            window.entered()
            take()
        }
        .onChange(of: focus) { take() }
        .onChange(of: screen.notes) { take() }
    }

    private var list: some View {
        ScrollViewReader { place in
            List {
                if screen.notes.isEmpty {
                    Text("노트가 아직 없습니다.")
                        .foregroundStyle(.secondary)
                }
                ForEach(screen.notes) { note in
                    Button {
                        window.open(note)
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(note.title)
                            if let body = note.body, !body.isEmpty {
                                Text(body).lineLimit(2).font(.caption).foregroundStyle(.secondary)
                            }
                            if note.pending {
                                Text("보내는 중").font(.caption).foregroundStyle(.orange)
                            }
                        }
                    }
                }
            }
            .onAppear {
                if let last = window.last { place.scrollTo(last, anchor: .center) }
            }
        }
        .navigationTitle("노트")
        .toolbar {
            Button("새 노트") { window.startNew() }
        }
    }

    private func went(_ exit: NotesWindow.Exit) {
        switch exit {
        case .close, .open, .new: break
        case .conflict(let id): toConflict(id)
        case .lecture(let session): toLecture(session)
        }
    }

    private func take() {
        guard let id = focus, let note = screen.notes.first(where: { $0.id == id }) else { return }
        focus = nil
        window.open(note)
    }
}

/// The editor of a window drawn: the note's title and body, and its evidence, which is shown and never edited.
struct NoteEditorView: View {
    @ObservedObject var window: NotesWindowScreen
    let editor: NotesWindow.Editor
    /// The open record of this note, if any: the editor says so and still edits.
    let conflicted: String?
    /// The lecture note this one was forked from, when it was (#16 PR8d decision 11).
    let forkOf: Lectures.ForkOf?
    /// Opens what the note cites beside the editor, which stays.
    let jump: (Locator) -> Void
    /// The editor was left by that way.
    let went: @MainActor (NotesWindow.Exit) -> Void

    var body: some View {
        form
            .keepsText(editor.isChanged)
            .navigationTitle(editor.note?.title ?? "새 노트")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("닫기") { leave(by: .close) }
                        .accessibilityIdentifier("note.close")
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("저장") { window.save(went: went) }
                        .disabled(!editor.canSave)
                        .accessibilityIdentifier("note.save")
                }
            }
            .confirmationDialog(
                "저장하지 않은 내용을 버릴까요?", isPresented: isAsked, titleVisibility: .visible, presenting: window.state.asking
            ) { exit in
                Button("저장 안 함", role: .destructive) {
                    window.discard(for: exit)
                    went(exit)
                }
                Button("취소", role: .cancel) { window.keepEditing() }
            }
    }

    /// Read as it is and not as it was drawn: a field that is typed in asks again before the next drawing, and would take what
    /// was typed meanwhile back.
    private var title: Binding<String> {
        Binding(get: { window.state.editor?.title ?? "" }, set: { window.type(title: $0) })
    }

    private var text: Binding<String> {
        Binding(get: { window.state.editor?.body ?? "" }, set: { window.type(body: $0) })
    }

    private var form: some View {
        Form {
            if let conflicted {
                Section {
                    Button("이 노트에 열린 충돌이 있습니다. 눌러서 비교하세요.") { leave(by: .conflict(conflicted)) }
                }
            }
            if let forkOf {
                Section {
                    if forkOf.newer {
                        Text("새 버전 있음: 이 노트를 가져온 AI 노트보다 새 노트가 있습니다.")
                            .accessibilityIdentifier("note.newer")
                    }
                    Button("강의 상세 열기") { leave(by: .lecture(forkOf.session)) }
                        .accessibilityIdentifier("note.lecture")
                }
            }
            Section("제목") {
                TextField("제목", text: title)
                    .accessibilityIdentifier("note.title")
                    .disabled(editor.isSaving)
            }
            Section("본문") {
                TextEditor(text: text)
                    .frame(minHeight: 280)
                    .accessibilityIdentifier("note.body")
                    .disabled(editor.isSaving)
                    .background { CaretInView() }
            }
            if let note = editor.note, window.offersEvidence { evidence(of: note) }
        }
    }

    private func evidence(of note: Notes.Note) -> some View {
        Section("근거") {
            ForEach(Array(note.refs.enumerated()), id: \.offset) { _, ref in
                ForEach(Array(ref.locators.enumerated()), id: \.offset) { index, locator in
                    Button("[^\(ref.key)] \(locator.text(.korean))") { jump(locator) }
                        .disabled(locator.blob == nil && !Self.isRecording(locator))
                        .accessibilityIdentifier("note.evidence.\(ref.key).\(index)")
                }
            }
        }
    }

    private func leave(by exit: NotesWindow.Exit) {
        if window.leave(by: exit) { went(exit) }
    }

    private var isAsked: Binding<Bool> {
        Binding(get: { window.state.asking != nil }, set: { if !$0 { window.keepEditing() } })
    }

    private static func isRecording(_ locator: Locator) -> Bool {
        if case .mediaTime(.capture, _, _) = locator { return true }
        return false
    }
}

/// Behind a TextEditor that grows with its text in a Form: keeps the line typed in view. SwiftUI brings it over the keyboard
/// as the typing begins, and not as it goes on.
private struct CaretInView: UIViewRepresentable {
    final class Follower: UIView {
        private weak var text: UITextView?

        init() {
            super.init(frame: .zero)
            isUserInteractionEnabled = false
            NotificationCenter.default.addObserver(
                self, selector: #selector(typed(_:)), name: UITextView.textDidChangeNotification, object: nil)
        }

        @available(*, unavailable) required init?(coder: NSCoder) { fatalError("not from a nib") }

        /// The editor grew by what was typed.
        override func layoutSubviews() {
            super.layoutSubviews()
            follow()
        }

        @objc private func typed(_ note: Notification) {
            guard let typed = note.object as? UITextView, let form = typed.form, form === self.form else { return }
            text = typed
            follow()
        }

        /// Not at once: the form has yet to take the new height of the editor.
        private func follow() {
            DispatchQueue.main.async { [weak self] in
                guard let text = self?.text, text.isFirstResponder, let form = text.form, let caret = text.selectedTextRange?.end else { return }
                form.layoutIfNeeded()
                form.scrollRectToVisible(form.convert(text.caretRect(for: caret).insetBy(dx: 0, dy: -8), from: text), animated: false)
            }
        }
    }

    func makeUIView(context: Context) -> Follower { Follower() }

    func updateUIView(_ view: Follower, context: Context) {}
}

private extension UIView {
    /// What scrolls the row this view is in.
    var form: UIScrollView? { sequence(first: self, next: \.superview).dropFirst().lazy.compactMap { $0 as? UIScrollView }.first }
}
