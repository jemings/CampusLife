import Foundation

/// The editor of one window of "노트" (#178 decision 9): the note open in it, or a new one, and what is typed there. It is
/// the window's and no view's, so the text is there whatever the window shows, until it is saved or the user says that it
/// goes. It ends with the app (D37).
public struct NotesWindow: Sendable, Hashable {
    /// A way out of the editor.
    public enum Exit: Sendable, Hashable {
        case close
        /// To the editor of another note, or of a new one.
        case open(Notes.Note)
        case new
        /// To the open conflict of the note.
        case conflict(String)
        /// To "강의 상세" of the session whose note this one was forked from.
        case lecture(String)
    }

    public struct Editor: Sendable, Hashable, Identifiable {
        private enum Draft: Sendable, Hashable {
            case new(NewNote)
            /// Its title and body as they were when it opened are what a save compares against, so a change another device
            /// made since is kept as a conflict, not overwritten.
            case edit(NoteDraft)
        }

        /// Of this opening: the same note opened again is another.
        public let id: UUID
        /// The note as it was when the editor opened; nil for a new one.
        public let note: Notes.Note?
        private var draft: Draft
        /// The text is on its way to the store: until that ends it takes no typing and no second save.
        public fileprivate(set) var isSaving = false
        /// Its note was asked for again during the save.
        fileprivate var isWanted = false

        fileprivate init(_ note: Notes.Note?, id: UUID = UUID()) {
            self.id = id
            self.note = note
            draft = note.map { .edit(NoteDraft($0)) } ?? .new(NewNote())
        }

        public fileprivate(set) var title: String {
            get {
                switch draft {
                case .new(let new): new.title
                case .edit(let edit): edit.title
                }
            }
            set { change({ $0.title = newValue }, { $0.title = newValue }) }
        }

        public fileprivate(set) var body: String {
            get {
                switch draft {
                case .new(let new): new.body
                case .edit(let edit): edit.body
                }
            }
            set { change({ $0.body = newValue }, { $0.body = newValue }) }
        }

        public var isChanged: Bool {
            switch draft {
            case .new(let new): !new.title.isEmpty || !new.body.isEmpty
            case .edit(let edit): edit.isChanged
            }
        }

        /// A note keeps a title.
        public var canSave: Bool { !isSaving && isChanged && !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

        /// The note as a save of what is typed leaves it, for the next edit to go on from.
        fileprivate var stored: Notes.Note? {
            guard let note, case .edit(let edit) = draft else { return nil }
            func text(_ key: String, _ old: String?) -> String? {
                if case .string(let new)? = edit.changes[key] { new } else { old }
            }
            return Notes.Note(
                id: note.id, title: text("title", note.title) ?? note.title, body: text("body", note.body), rev: note.rev, refs: note.refs,
                pending: true
            )
        }

        private mutating func change(_ new: (inout NewNote) -> Void, _ edit: (inout NoteDraft) -> Void) {
            switch draft {
            case .new(var draft):
                new(&draft)
                self.draft = .new(draft)
            case .edit(var draft):
                edit(&draft)
                self.draft = .edit(draft)
            }
        }

        /// Makes the note, or sends what was changed of it. The same new note stored again makes nothing more.
        public func store(in notes: Notes) throws {
            switch draft {
            case .new(let new): _ = try notes.create(new)
            case .edit(let edit): try notes.save(edit)
            }
        }
    }

    public private(set) var editor: Editor?
    /// The way out that waits for the user to say whether what was typed goes.
    public private(set) var asking: Exit?

    public init() {}

    /// Opens the editor on note, over another as its other ways out. The note open already stays with its text, also once a
    /// save of it that is on its way ends.
    public mutating func open(_ note: Notes.Note) {
        guard let editor, editor.note?.id == note.id, editor.isChanged else {
            leave(by: .open(note))
            return
        }
        self.editor?.isWanted = editor.isSaving
    }

    public mutating func startNew() { leave(by: .new) }

    /// Leaves the editor by exit at once when nothing is changed, and otherwise asks first; nil when it does not leave.
    @discardableResult public mutating func leave(by exit: Exit) -> Exit? {
        if editor?.isChanged == true {
            asking = exit
            return nil
        }
        return go(exit)
    }

    /// The answer "저장 안 함" to the question about exit.
    @discardableResult public mutating func discard(for exit: Exit) -> Exit { go(exit) }

    /// The answer "취소": the editor stays with the text as it is.
    public mutating func keepEditing() { asking = nil }

    private mutating func go(_ exit: Exit) -> Exit {
        asking = nil
        editor = switch exit {
        case .open(let note): Editor(note)
        case .new: Editor(nil)
        case .close, .conflict, .lecture: nil
        }
        return exit
    }

    public mutating func type(title: String) {
        if editor?.isSaving == false { editor?.title = title }
    }

    public mutating func type(body: String) {
        if editor?.isSaving == false { editor?.body = body }
    }

    /// The editor whose text is to be stored now, for ended to say how that went; nil when there is nothing to save.
    public mutating func save() -> Editor? {
        guard let editor, editor.canSave else { return nil }
        self.editor?.isSaving = true
        return editor
    }

    /// The save of asked ended. It closes the editor it was asked in, and no other the user opened since: by the way out
    /// that waited for the user, as nothing is left to lose. Which way it left; nil when it stays.
    @discardableResult public mutating func ended(_ asked: Editor, stored: Bool) -> Exit? {
        guard let editor, editor.id == asked.id else { return nil }
        if stored { return go(asking ?? (editor.isWanted ? editor.stored.map(Exit.open) : nil) ?? .close) }
        self.editor?.isSaving = false
        self.editor?.isWanted = false
        return nil
    }

    /// The user is back at "노트", which lists notes. An editor in which nothing is changed shows its note as it is now, or
    /// closes with it; what was typed stays over the note as it was.
    public mutating func entered(among notes: [Notes.Note]) {
        guard let editor, !editor.isChanged, let note = editor.note else { return }
        self.editor = notes.first { $0.id == note.id }.map { Editor($0, id: editor.id) }
    }
}
