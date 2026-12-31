import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// The editor of one window of "노트" (#178 decision 9): what is typed in it stays until the user saves it or says that it
/// goes, whatever way they leave by.
final class NotesWindowTests {
    let rig: NotesTests

    init() throws { rig = try NotesTests() }

    private func note(_ title: String, body: String? = "본문") throws -> Notes.Note {
        try rig.note(rig.cached(title: title, body: body))
    }

    private func window(on note: Notes.Note, typing body: String? = nil) -> NotesWindow {
        var window = NotesWindow()
        window.open(note)
        if let body { window.type(body: body) }
        return window
    }

    // MARK: the ways out

    @Test func anEditorWithNothingChangedIsLeftByEveryWayAtOnce() throws {
        let (tree, graph) = (try note("트리"), try note("그래프"))
        for exit in [NotesWindow.Exit.close, .conflict("record"), .lecture("session")] {
            var window = window(on: tree)
            let way = window.leave(by: exit)
            #expect(way == exit)
            #expect(window.editor == nil && window.asking == nil)
        }
        var window = window(on: tree)
        window.open(graph)
        #expect(window.editor?.title == "그래프" && window.asking == nil)
        window.startNew()
        #expect(window.editor?.title == "" && window.editor?.note == nil)
    }

    @Test func whatWasTypedIsAskedForBeforeAnyWayOutTakesIt() throws {
        let (tree, graph) = (try note("트리"), try note("그래프"))
        for exit in [NotesWindow.Exit.close, .conflict("record"), .lecture("session"), .open(graph), .new] {
            var window = window(on: tree, typing: "고친 본문")
            let way = window.leave(by: exit)
            #expect(way == nil)
            #expect(window.asking == exit)
            window.keepEditing()
            #expect(window.asking == nil && window.editor?.body == "고친 본문" && window.editor?.note == tree)

            _ = window.leave(by: exit)
            let left = window.discard(for: exit)
            #expect(left == exit)
            #expect(window.asking == nil && window.editor?.body != "고친 본문")
            #expect(window.editor?.note == (exit == .open(graph) ? graph : nil))
            #expect((window.editor != nil) == [.open(graph), .new].contains(exit))
        }
    }

    @Test func aTitleTakenAwayIsAChangeThatCannotBeSaved() throws {
        var window = window(on: try note("트리"))
        window.type(title: " ")

        let saving = window.save(), way = window.leave(by: .close)
        #expect(window.editor?.canSave == false && saving == nil)
        #expect(way == nil && window.asking == .close)
    }

    @Test func aTextTypedAndTakenBackIsLeftAtOnce() throws {
        var window = window(on: try note("트리"), typing: "고친 본문")
        window.type(body: "본문")

        #expect(window.editor?.isChanged == false)
        let way = window.leave(by: .close)
        #expect(way == .close && window.editor == nil)
    }

    @Test func theNoteOpenAskedForAgainKeepsItsText() throws {
        let tree = try note("트리")
        var window = window(on: tree, typing: "고친 본문")
        let open = window.editor

        window.open(tree)

        #expect(window.editor == open && window.asking == nil)
    }

    @Test func aNewNoteTypedIsAskedFor() {
        var window = NotesWindow()
        window.startNew()
        #expect(window.editor?.canSave == false)
        window.type(body: "본문")
        #expect(window.editor?.canSave == false)
        window.type(title: "트리")
        #expect(window.editor?.canSave == true)

        let way = window.leave(by: .close)
        #expect(way == nil && window.asking == .close)
    }

    @Test func aBodyTypedInANewNoteIsAskedFor() {
        var window = NotesWindow()
        window.startNew()
        window.type(body: "본문")

        let way = window.leave(by: .close)

        #expect(way == nil && window.asking == .close)
    }

    // MARK: the save

    @Test func aSaveTakesTheTextAsItIsAndClosesTheEditorOnceItIsStored() throws {
        var window = window(on: try note("트리"), typing: "고친 본문")
        let saving = window.save(), asked = try #require(saving)
        #expect(asked.body == "고친 본문")

        window.type(body: "늦은 글")
        window.type(title: "늦은 제목")
        let again = window.save()
        #expect(window.editor?.body == "고친 본문" && window.editor?.title == "트리", "what is typed while it is stored would go with the editor")
        #expect(again == nil)
        window.ended(asked, stored: true)

        #expect(window.editor == nil)
    }

    @Test func aSaveThatFailedKeepsTheTextToBeSavedAgain() throws {
        var window = window(on: try note("트리"), typing: "고친 본문")
        let saving = window.save()
        window.ended(try #require(saving), stored: false)

        #expect(window.editor?.body == "고친 본문" && window.editor?.canSave == true)
        let way = window.leave(by: .close)
        #expect(way == nil)
        window.type(body: "더 고친 본문")
        let again = window.save()
        #expect(again?.body == "더 고친 본문")
    }

    @Test func aSaveThatEndsAfterItsEditorWasLeftClosesNoOther() throws {
        let tree = try note("트리")
        var window = window(on: tree, typing: "고친 본문")
        let saving = window.save(), asked = try #require(saving)
        _ = window.discard(for: .close)
        window.open(tree)
        window.type(body: "다른 글")

        window.ended(asked, stored: true)

        #expect(window.editor?.body == "다른 글" && window.editor?.canSave == true)
    }

    /// The text is stored, so nothing is left to ask.
    @Test func theWayAskedForDuringASaveIsTakenOnceItIsStored() throws {
        let (tree, graph) = (try note("트리"), try note("그래프"))
        var window = window(on: tree, typing: "고친 본문")
        let saving = window.save(), asked = try #require(saving)
        window.open(graph)

        let way = window.ended(asked, stored: true)

        #expect(way == .open(graph) && window.editor?.note == graph && window.asking == nil)
    }

    @Test func theWayAskedForDuringASaveThatFailedIsStillAskedAbout() throws {
        var window = window(on: try note("트리"), typing: "고친 본문")
        let saving = window.save(), asked = try #require(saving)
        window.leave(by: .conflict("record"))

        let way = window.ended(asked, stored: false)

        #expect(way == nil && window.asking == .conflict("record") && window.editor?.body == "고친 본문")
    }

    /// Asked for from another screen meanwhile, it is not closed: it is there as it was stored, for the next edit to go on from.
    @Test func theNoteBeingSavedAskedForAgainIsOpenAsItWasStored() throws {
        let tree = try note("트리")
        var window = window(on: tree, typing: "고친\r\n본문")
        let saving = window.save(), asked = try #require(saving)
        window.open(tree)
        #expect(window.asking == nil && window.editor?.id == asked.id)

        window.ended(asked, stored: true)

        let editor = try #require(window.editor)
        #expect(editor.note?.id == tree.id && editor.title == "트리" && !editor.isSaving && !editor.isChanged)
        #expect(editor.note?.body == "고친\n본문", "a save of the next edit would conflict with this one")
    }

    @Test func theNoteAskedForAgainStaysAsItsSaveFailsAndTheNextSaveClosesIt() throws {
        let tree = try note("트리")
        var window = window(on: tree, typing: "고친 본문")
        let first = window.save(), failed = try #require(first)
        window.open(tree)
        window.ended(failed, stored: false)
        #expect(window.editor?.body == "고친 본문" && window.editor?.canSave == true)

        let second = window.save(), stored = try #require(second)
        window.ended(stored, stored: true)

        #expect(window.editor == nil)
    }

    // MARK: another device's edit

    /// The save goes out over what the editor opened with (D18), however long the window was elsewhere.
    @Test func whatWasTypedIsSavedOverTheNoteAsItWasOpenedThoughTheListHasItAnew() throws {
        let tree = try note("트리")
        var window = window(on: tree, typing: "내 본문")
        try rig.pull(rig.row(tree.id, kind: "note", title: "트리", body: "다른 기기 본문"))

        window.entered(among: try rig.notes.list())
        #expect(window.editor?.body == "내 본문")
        try window.save()?.store(in: rig.notes)

        guard case .patch(let patch)? = try rig.sent().last else {
            Issue.record("no patch went")
            return
        }
        #expect(patch.set == ["body": SetEntry(seen: .textHash(textHash("본문")), to: .string("내 본문"))])
    }

    @Test func anEditorWithNothingChangedShowsTheNoteAsItIsOnceTheUserIsBack() throws {
        let tree = try note("트리")
        var window = window(on: tree), other = window
        let id = window.editor?.id
        try rig.pull(rig.row(tree.id, kind: "note", title: "트리", body: "다른 기기 본문"))

        window.entered(among: try rig.notes.list())
        #expect(window.editor?.body == "다른 기기 본문" && window.editor?.id == id)
        other.entered(among: [])
        #expect(other.editor == nil)
    }

    @Test func aNoteDeletedWhileItsTextIsTypedKeepsTheText() throws {
        var window = window(on: try note("트리"), typing: "고친 본문")
        window.entered(among: [])
        #expect(window.editor?.body == "고친 본문")
    }

    @Test func aNewNoteIsMadeOnce() throws {
        var window = NotesWindow()
        window.startNew()
        window.type(title: "트리")
        window.entered(among: [])
        let saving = window.save(), asked = try #require(saving)
        try asked.store(in: rig.notes)
        try asked.store(in: rig.notes)
        #expect(try rig.notes.list().map(\.title) == ["트리"])
    }
}
