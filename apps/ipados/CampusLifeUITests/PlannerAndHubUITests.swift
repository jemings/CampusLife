import XCTest

/// "할 일" and its Items with their reminders, and the Hub: pairing and its address, sync settings, "확인 필요",
/// "저장 공간" and alarms.
final class PlannerAndHubUITests: UITestCase {
    func testPairingWithTheAddressAndTheTypedCode() {
        let app = launch("pairing")
        open(app, section: "link")
        XCTAssertTrue(showing(app, "아직 연결된 Hub가 없습니다.").waitForExistence(timeout: Self.wait))

        let address = element(app, "pairing.url")
        address.tap()
        address.typeText("fake-hub.invalid")
        let code = element(app, "pairing.code")
        code.tap()
        code.typeText("0000-0000-0000-0000-0000-0000-0000-0000")
        element(app, "pairing.connect").tap()

        XCTAssertTrue(showing(app, "https://fake-hub.invalid").waitForExistence(timeout: Self.wait))
        XCTAssertTrue(gone(showing(app, "아직 연결된 Hub가 없습니다.")))
        // Used, they are typed no more: a reminder tapped from here on has nothing to wait for.
        XCTAssertTrue(eventually { (address.value as? String) != "fake-hub.invalid" }, "the address used is still typed")
    }

    /// #16 PR6 P8: "비싼 망에서도 큰 파일 보내기" is the user's and stays as set across launches.
    func testTheLargeFileSettingStaysAsSetAcrossLaunches() {
        var app = launch("seeded")
        open(app, section: "sync")
        var toggle = app.switches["sync.large"]
        XCTAssertTrue(toggle.waitForExistence(timeout: Self.wait), "no large-file setting")
        let before = toggle.value as? String
        toggle.switches.firstMatch.tap()
        XCTAssertNotEqual(toggle.value as? String, before, "the setting did not change")

        app.terminate()
        app = launch("seeded")
        open(app, section: "sync")
        toggle = app.switches["sync.large"]
        XCTAssertTrue(toggle.waitForExistence(timeout: Self.wait))
        if toggle.value as? String == before {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the setting went back across a launch")
        }
        toggle.switches.firstMatch.tap()
        XCTAssertEqual(toggle.value as? String, before)
    }

    /// #176 PR1: a check on the list, the Item opened from its row, and an accepted card's way to the Item it made.
    func testACheckedTaskOpensItsItemAndAnAcceptedCardLeadsToItsItem() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
        app.launch()
        open(app, section: "agenda")
        XCTAssertTrue(showing(app, "마감 · 2026-03-05 10:00").waitForExistence(timeout: Self.wait), "the task is not on the list")

        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        check.tap()
        XCTAssertTrue(eventually { check.isSelected }, "the task does not show checked")
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch.tap()
        expect(app, button(app, "item.progress"), "the Item does not open")
        expectProgress(app, "끝냄")

        open(app, section: "inbox")
        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))
        accept.tap()
        let made = element(app, "inbox.item")
        XCTAssertTrue(made.waitForExistence(timeout: Self.wait), "the accepted card leads nowhere")
        made.tap()
        let title = element(app, "item.title")
        XCTAssertTrue(title.waitForExistence(timeout: Self.wait), "the made Item does not open")
        XCTAssertTrue(eventually { title.label.contains("트리 순회 정리") }, title.label)
    }

    /// #176 PR2: a task checked on the list, opened, and its due time moved with its reminder.
    func testACheckedTasksDueTimeIsMovedWithItsReminder() {
        let app = launch()
        open(app, section: "agenda")
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        expect(app, check, "the task is not on the list")
        check.tap()
        XCTAssertTrue(eventually { check.isSelected }, "the task does not show checked")

        editDue(app)
        pick(app, day: 6)
        let moved = moved(app)
        XCTAssertTrue(eventually { moved.label.contains("옮긴 리마인더: 2026-03-06 08:00") }, moved.label)
        element(app, "edit.save").tap()

        XCTAssertTrue(gone(element(app, "edit.save")), "the edit does not close")
        let due = element(app, "item.due")
        XCTAssertTrue(eventually { "\(due.label) \(due.value ?? "")".contains("2026-03-06 10:00") }, due.debugDescription)
        expect(app, showing(app, "2026-03-06 08:00"), "the reminder did not move")
    }

    /// #176 decision 3: a due time picked goes only as the user says so. The sheet is not pulled down, nothing beside it
    /// takes the window, and it asks as it is closed.
    func testADueTimeBeingPickedIsNotSwipedAwayAndItsCloseAsksFirst() {
        let app = launch()
        let inbox = app.staticTexts.matching(identifier: "sidebar.inbox").firstMatch
        expect(app, inbox, "no sidebar")
        // Where it is on the screen: with the sheet over it, it may not be asked for.
        let beside = app.coordinate(withNormalizedOffset: .zero).withOffset(CGVector(dx: inbox.frame.midX, dy: inbox.frame.midY))
        editDue(app)
        pick(app, day: 6)
        let moved = moved(app)

        pullDown(app, sheet: "마감")
        XCTAssertFalse(eventually(within: 5) { !moved.exists }, "the edit was swiped away")
        beside.tap()
        XCTAssertFalse(eventually(within: 5) { !moved.exists }, "a section beside the sheet took the window")
        element(app, "edit.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the edit closes without asking")
        XCTAssertTrue(moved.exists, "the edit is gone")
        discard.tap()

        XCTAssertTrue(gone(moved), "the edit does not close")
        let due = element(app, "item.due")
        XCTAssertTrue(eventually { "\(due.label) \(due.value ?? "")".contains("2026-03-05 10:00") }, due.debugDescription)
    }

    /// #176 decision 3: a reminder of another Item, tapped while a due time is picked, waits until the edit is closed, and
    /// then its Item opens.
    func testAReminderTappedWhileADueTimeIsPickedWaitsForTheEdit() {
        let app = launch(later: "tap-note")
        editDue(app)
        let title = element(app, "item.title")
        XCTAssertTrue(title.label.contains("트리 복습"), title.label)
        pick(app, day: 6)
        _ = moved(app)

        comes()

        let waiting = element(app, "window.waiting")
        expect(app, waiting, "the window does not say an Item waits")
        element(app, "edit.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the edit closes without asking")
        discard.tap()
        XCTAssertTrue(gone(waiting), "the window still says an Item waits")
        expect(app, title, "no Item shows")
        XCTAssertTrue(eventually { title.label.contains("트리 정리") }, "the way was lost: \(title.label)")
    }

    /// #178 decision 4: with room for one pane, a screen chosen in the sidebar while the document is before the one left takes
    /// the touches.
    func testAScreenChosenOverTheDocumentTakesTouches() {
        let app = launchCards(textSize: "UICTContentSizeCategoryAccessibilityXXXL")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트")
        expect(app, note, "the note is not on the list")
        note.tap()
        let evidence = reveal(app, element(app, "note.evidence.1.0"))
        expect(app, evidence, "the note shows no evidence")
        evidence.tap()
        expect(app, element(app, "pdf-page"), "the document did not come to the front")

        openTask(app)

        button(app, "panes.document").tap()
        open(app, section: "lectures")
        let session = showing(app, "3주차 트리 순회")
        expect(app, session, "no lecture")
        session.tap()
        XCTAssertTrue(gone(app.navigationBars["강의"]), "the lectures take no touch")
    }

    /// #178: in a compact window the bar leads back to the sidebar, and a row there, the one just left too, to its screen.
    func testARowOfACompactWindowLeadsToItsScreenAlsoOnceLeft() {
        let app = launch(later: "compact")
        open(app, section: "notes")
        let note = showing(app, "가져온 트리 노트"), back = button(app, "BackButton")
        expect(app, note, "the note is not on the list")

        comes()

        for step in ["as the window becomes narrow", "from the row left"] {
            expect(app, back, "\(step): nothing leads back")
            back.tap()
            open(app, section: "notes")
            expect(app, app.navigationBars["노트"], "\(step): the notes do not come back")
            expect(app, note, "\(step): the notes are empty")
        }
        back.tap()
        open(app, section: "inbox")
        expect(app, element(app, "inbox.accept"), "another row leads nowhere")
        XCTAssertTrue(app.navigationBars["Inbox"].exists)
    }

    /// #176 PR3: a task due today and a weekly event, each made from the list and shown there.
    func testATaskAndAWeeklyEventAreMadeFromTheList() {
        let app = launch()
        open(app, section: "agenda")
        let title = typeNew(app, "report")
        turnOn(app, "new.dated")
        expect(app, element(app, "new.start"), "a task with a due time shows none to pick")
        button(app, "new.save").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        expect(app, row(app, "report", "마감 · 2026-03-05 10:00"), "no task due at the next hour is on the list")

        _ = typeNew(app, "club")
        app.buttons["행사"].tap()
        turnOn(app, "new.repeats")
        button(app, "new.save").tap()
        let trouble = element(app, "new.trouble")
        expect(app, trouble, "the form does not say that a weekday is missing")
        XCTAssertTrue(trouble.label.contains("요일"), trouble.label)
        // Thursday, the day it is.
        element(app, "new.weekday.4").tap()
        let count = reveal(app, element(app, "new.count"))
        expect(app, count, "the form does not say how many it makes")
        XCTAssertTrue(count.label.contains("1개"), count.label)
        XCTAssertTrue(gone(trouble), "the form still says that a weekday is missing")
        button(app, "new.save").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        expect(app, row(app, "club", "2026-03-05 09:00 ~ 2026-03-05 10:00"), "no event from its start to its end is on the list")
    }

    /// #176 decision 3: what is typed goes only as the user says so.
    func testANewItemBeingTypedIsNotSwipedAwayAndItsCloseAsksFirst() {
        let app = launch()
        open(app, section: "agenda")
        let title = typeNew(app, "report")

        pullDown(app, sheet: "새 항목")
        XCTAssertFalse(eventually(within: 5) { !title.exists }, "the form was swiped away")
        element(app, "new.close").tap()
        let discard = showing(app, "버리기")
        expect(app, discard, "the form closes without asking")
        discard.tap()
        XCTAssertTrue(gone(title), "the form does not close")
        XCTAssertFalse(showing(app, "report").exists, "what was thrown away was made")
    }

    /// #205: a save that fails after its form was closed is said over the list, which opens the form again as it was typed.
    func testANewItemThatFailsAfterItsFormWasClosedIsOpenedAgainFromTheList() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "agenda")
        let title = typeNew(app, "report")
        comes()
        button(app, "new.save").tap()
        expect(app, element(app, "new.saving"), "the save does not wait for the pass")
        XCTAssertFalse(button(app, "new.save").isEnabled, "it can be saved again while it is being stored")
        element(app, "new.close").tap()
        XCTAssertTrue(gone(title), "the form does not close")
        comes()

        let lost = element(app, "agenda.lost")
        expect(app, lost, "the new Item that failed was never said")
        XCTAssertTrue(lost.label.contains("report"), lost.label)
        button(app, "agenda.lost.open").tap()
        expect(app, title, "the form does not open again")
        XCTAssertEqual(title.value as? String, "report")
        XCTAssertTrue(gone(lost), "it is still said to be lost")
        let trouble = element(app, "new.trouble")
        expect(app, trouble, "the form opened again does not say that it is not stored")
        comes()
        button(app, "new.save").tap()
        XCTAssertTrue(gone(trouble), "the failure before is still said while it is being stored")
        comes()
        expect(app, trouble, "the form does not say that it failed again")
        XCTAssertEqual(title.value as? String, "report")
    }

    /// The form is the window's, kept as the system ends the app in the background.
    func testANewItemBeingTypedComesBackAsTheSystemMakesTheWindowAgain() {
        let app = launch()
        let title = element(app, "new.title")
        let back = relaunched(app, showing: title) {
            open(app, section: "agenda")
            _ = typeNew(app, "report")
        }
        XCTAssertTrue(back, "the form did not come back")
        XCTAssertEqual(title.value as? String, "report")

        // The state kept last is what the next test's window opens with.
        let closed = relaunched(app, showing: showing(app, "https://fake-hub.invalid")) {
            if title.exists {
                element(app, "new.close").tap()
                let discard = showing(app, "버리기")
                expect(app, discard, "the form closes without asking")
                discard.tap()
            }
            XCTAssertTrue(gone(title), "the form does not close")
            open(app, section: "link")
        }
        XCTAssertTrue(closed, "the window does not come back")
        open(app, section: "agenda")
        expect(app, element(app, "agenda.new"), "the list does not come back")
        XCTAssertFalse(eventually(within: 5) { title.exists }, "the form thrown away is still kept")
        open(app, section: "link")
    }

    /// #205: a due time being stored takes no second save, and the edit closes once it is.
    func testADueTimeBeingStoredCannotBeSavedAgain() {
        let app = launch(later: "pass")
        editDue(app)
        pick(app, day: 6)
        _ = moved(app)
        let save = button(app, "edit.save")
        XCTAssertTrue(save.isEnabled, "the due time picked cannot be saved")

        comes()
        save.tap()
        XCTAssertTrue(eventually { save.exists && !save.isEnabled }, "it can be saved again while it is being stored")
        XCTAssertFalse(eventually(within: 3) { !save.exists }, "the edit closed before it was stored")
        comes()

        XCTAssertTrue(gone(save), "the edit does not close")
    }

    /// #176 PR2: the progress and the reminders, each edited where it shows.
    func testATasksProgressAndRemindersAreEditedOnItsScreen() {
        let app = launch()
        openTask(app)
        let progress = button(app, "item.progress")
        expect(app, progress, "no progress to choose")
        progress.tap()
        let blocked = app.buttons["막힘"]
        expect(app, blocked, "the choices do not open")
        blocked.tap()
        XCTAssertTrue(gone(app.buttons["끝냄"]), "the choices do not close")
        expectProgress(app, "막힘")

        let remove = app.buttons.matching(NSPredicate(format: "label == %@", "2026-03-05 08:00 리마인더 지우기")).firstMatch
        expect(app, remove, "the reminder cannot be removed")
        remove.tap()
        XCTAssertTrue(gone(remove), "the reminder stays")

        element(app, "item.reminder.add").tap()
        expect(app, app.datePickers.firstMatch, "no reminder can be added")
        element(app, "edit.save").tap()
        let added = app.buttons.matching(NSPredicate(format: "label == %@", "2026-03-05 10:00 리마인더 지우기")).firstMatch
        expect(app, added, "the reminder is not added")
    }

    /// #219 re-review 1: a check that fails while the user is elsewhere is told as they come back, whichever sections they
    /// went through, and no more once they saw it and left.
    func testACheckThatFailsWhileTheUserIsElsewhereIsSaidOnReturnAndNoMoreOnceSeen() {
        let app = launch(later: "pass", trouble: "full-disk")
        open(app, section: "agenda")
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        expect(app, check, "the task is not on the list")
        comes()
        check.tap()
        expect(app, element(app, "agenda.answer"), "the check does not wait for the pass")

        open(app, section: "notes")
        comes()
        // Its detail is read from the store as it opens, so it shows only once the pass that held the store ended.
        openLecture(app)
        open(app, section: "inbox")
        expect(app, element(app, "inbox.accept"), "the Inbox does not open")
        open(app, section: "agenda")
        let failed = element(app, "agenda.failed")
        expect(app, failed, "the check that failed was never said")

        open(app, section: "notes")
        open(app, section: "agenda")
        expect(app, check, "the list does not come back")
        XCTAssertTrue(gone(failed), "a failure seen and left is said again")
    }

    /// #219 review 9: so is what is typed to reach the Hub.
    func testAnAddressTypedForTheHubHoldsAWayAndIsThereAgainAfterGoingElsewhere() {
        let app = launch(later: "tap")
        open(app, section: "link")
        let address = element(app, "pairing.url")
        expect(app, address, "no address to type")
        address.tap()
        address.typeText("other-hub.invalid")

        comes()

        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        XCTAssertEqual(address.value as? String, "other-hub.invalid")
        // A row the keyboard does not cover.
        open(app, section: "capture")
        XCTAssertTrue(gone(address), "\"Hub 연결\" does not go")
        open(app, section: "link")
        expect(app, address, "\"Hub 연결\" does not come back")
        XCTAssertEqual(address.value as? String, "other-hub.invalid")

        // Cleared to be typed again, it holds the window for as long as it is being typed.
        address.tap()
        address.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "other-hub.invalid".count))
        XCTAssertTrue(eventually { !((address.value as? String) ?? "").contains("other") }, "the address is not cleared")
        expect(app, app.keyboards.firstMatch, "the address is no longer being typed")
        comes()
        expect(app, element(app, "window.waiting"), "the window does not say an Item waits")
        XCTAssertFalse(element(app, "item.title").waitForExistence(timeout: 5), "the way took the window from the address")

        // Left empty, it holds it no more, though the next field is entered.
        element(app, "pairing.code").tap()
        expect(app, element(app, "item.title"), "the empty address still holds the window")
    }

    /// Left cleared, with the focus still in it, the address holds no window as the user comes back and only taps it.
    func testAnAddressClearedBeforeGoingElsewhereHoldsNoWindowAsItIsTappedAgain() {
        let app = launch(later: "tap")
        open(app, section: "link")
        let address = element(app, "pairing.url")
        expect(app, address, "no address to type")
        address.tap()
        address.typeText("hub")
        address.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 3))
        open(app, section: "capture")
        XCTAssertTrue(gone(address), "\"Hub 연결\" does not go")
        open(app, section: "link")
        expect(app, address, "\"Hub 연결\" does not come back")
        address.tap()
        expect(app, app.keyboards.firstMatch, "the address is not focused")

        comes()

        expect(app, element(app, "item.title"), "an empty address nobody types in holds the window")
    }

    /// The system makes a window again on "할 일" itself: it is a window that shows the list, so it answers a check.
    func testACheckIsAnsweredInAWindowMadeAgainOnTheList() {
        let app = launch()
        let check = app.buttons.matching(NSPredicate(format: "label == %@", "트리 복습 끝냄")).firstMatch
        XCTAssertTrue(relaunched(app, showing: check) { open(app, section: "agenda") }, "the list did not come back")
        check.tap()
        expect(app, element(app, "agenda.answer"), "the window made again answers no check")

        // The state kept last is what the next test's window opens with.
        XCTAssertTrue(
            relaunched(app, showing: showing(app, "https://fake-hub.invalid")) { open(app, section: "link") }, "the list is still kept"
        )
    }

    /// #176 decision 9: the Item open is the window's, kept as the system ends the app in the background.
    func testTheItemOpenComesBackAsTheSystemMakesTheWindowAgain() {
        let app = launch()
        let title = element(app, "item.title")
        let back = relaunched(app, showing: title) {
            open(app, section: "agenda")
            let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch
            expect(app, row, "the task is not on the list")
            row.tap()
            expect(app, title, "the Item does not open")
        }
        XCTAssertTrue(back, "the Item open did not come back")

        // The state kept last is what the next test's window opens with.
        let closed = relaunched(app, showing: showing(app, "https://fake-hub.invalid")) {
            if title.exists { app.buttons["BackButton"].firstMatch.tap() }
            XCTAssertTrue(gone(title), "the Item does not close")
            open(app, section: "link")
        }
        XCTAssertTrue(closed, "the Item closed is still kept")
    }

    func testAnItemWithAnOpenConflictLeadsToItsRecord() {
        let app = launch(trouble: "conflicts-on-task")
        open(app, section: "agenda")
        expect(app, showing(app, "다른 기기의 값과 충돌함"), "the row says nothing of the conflict")
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch.tap()
        let conflict = element(app, "item.conflict")
        expect(app, conflict, "the Item says nothing of the conflict")
        conflict.tap()
        expect(app, element(app, "conflict.resolve"), "the conflict does not open")
    }

    /// The UI test runner never answers the permission dialog, so this simulator has not been asked.
    func testTheAlarmScreenSaysAlarmsCannotRingBeforePermissionIsAsked() {
        let app = launch("pairing")
        open(app, section: "alarms")

        XCTAssertTrue(showing(app, "알림을 아직 허용하지 않아").waitForExistence(timeout: Self.wait))
    }

    /// "버리기" on the sheet that shows a link asks once the sheet has gone, and drops the link alone (#253).
    func testALinkIsDroppedFromItsSheetOnceTheUserSaysYes() {
        let app = launch("seeded", trouble: "misses-items")
        let row = refusedLink(app)
        row.tap()
        let sheet = app.navigationBars["연결 만들기"]
        expect(app, sheet, "the link does not open")
        button(app, "rejected.discard").tap()
        XCTAssertTrue(gone(sheet), "the sheet does not go")

        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 on the sheet asks nothing")
        discard.tap()

        XCTAssertTrue(gone(row), "the link dropped stays")
        XCTAssertTrue(showing(app, "항목 만들기").exists, "the Item goes with it")
    }

    /// The Item comes back while the drop of its link is asked: the question says that the link goes again by itself, and
    /// once it did, a yes does not drop it, and the list says so (#253).
    func testALinkWhoseItemComesBackWhileItsDropIsAskedIsSaidToStay() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "misses-items", "-UITestHubLater", "items"]
        app.launch()
        let row = refusedLink(app)
        row.swipeLeft()
        let drop = button(app, "rejected.discard")
        expect(app, drop, "a swipe shows no 버리기")
        drop.tap()
        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 asks nothing")
        XCTAssertTrue(showing(app, "연결 만들기 · ").exists, "the question does not name the link")
        XCTAssertTrue(showing(app, Self.unlessDropped).exists, "the question does not say that it goes again unless it is dropped")
        comes()
        // The pass the Item comes with; the list under the question may not be read meanwhile.
        _ = eventually(within: 8) { false }
        discard.tap()

        let said = showing(app, "그 사이 Hub로 다시 보낸 변경이라 버리지 않았습니다.")
        XCTAssertTrue(said.waitForExistence(timeout: Self.wait), "nothing says that the link stays")
        XCTAssertFalse(row.exists, "the link is still refused")
        open(app, section: "notes")
        open(app, section: "rejected")
        expect(app, showing(app, "항목 만들기"), "확인 필요 does not come back")
        XCTAssertFalse(said.exists, "what was seen and left is said again")
    }

    /// The Hub refuses the link anew while its drop is asked: a yes does not drop it, and its row says so (#253).
    func testALinkRefusedAnewWhileItsDropIsAskedStaysAndItsRowSaysSo() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "misses-items", "-UITestHubLater", "items-no-links"]
        app.launch()
        let row = refusedLink(app)
        row.swipeLeft()
        button(app, "rejected.discard").tap()
        let discard = dropping(app, besides: "rejected.discard")
        expect(app, discard, "버리기 asks nothing")
        // The pass the Item comes with, and the one that sends the link again.
        for _ in 0..<2 {
            comes()
            _ = eventually(within: 5) { false }
        }
        discard.tap()

        XCTAssertTrue(
            eventually { row.exists && row.label.contains("그 사이 이 변경이 달라져 버리지 않았습니다.") }, "the row does not say that the link stays"
        )
        XCTAssertFalse(row.label.contains(Self.waiting), "the link still waits: \(row.label)")
    }

    // MARK: 저장 공간 (#168)

    /// "공간 확보" warns that the original of a file just sent is only on the laptop, as UITestHub makes no backup, and
    /// drops it once the user agrees; its Capture leaves "수집" with it.
    func testFreeingUpSpaceWarnsOfWhatIsOnlyOnTheLaptopAndDropsIt() {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubPicks", "pdf"]
        app.launch()
        open(app, section: "capture")
        let importing = element(app, "capture.import")
        XCTAssertTrue(importing.waitForExistence(timeout: Self.wait), "no 가져오기 on 수집")
        importing.tap()
        let pick = element(app, "capture.pick")
        XCTAssertTrue(pick.waitForExistence(timeout: Self.wait))
        pick.tap()
        let row = newestCapture(app)
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no row for the import")
        XCTAssertTrue(eventually { row.label.contains("보냄") }, "the import is not sent: \(row.label)")

        open(app, section: "storage")
        XCTAssertTrue(showing(app, "Hub 백업에 들지 않은 원본 1개").waitForExistence(timeout: Self.wait), "no line on what no backup holds")
        let free = element(app, "storage.free")
        XCTAssertTrue(free.waitForExistence(timeout: Self.wait), "no 공간 확보")
        free.tap()
        let alert = app.alerts.firstMatch
        XCTAssertTrue(alert.waitForExistence(timeout: Self.wait), "공간 확보 asked nothing")
        let warning = alert.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "그중 1개는 아직 Hub 백업에 들지 않아 노트북에만")).firstMatch
        if !warning.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the question does not say the original is only on the laptop")
        }
        alert.buttons["지우기"].tap()

        XCTAssertTrue(showing(app, "원본 1개를 지웠습니다.").waitForExistence(timeout: Self.wait), "nothing says the original went")
        XCTAssertTrue(gone(showing(app, "Hub 백업에 들지 않은 원본")), "the original is still planned")
        open(app, section: "capture")
        XCTAssertTrue(showing(app, "아직 담은 것이 없습니다").waitForExistence(timeout: Self.wait), "the Capture whose original went stays")
    }
}
