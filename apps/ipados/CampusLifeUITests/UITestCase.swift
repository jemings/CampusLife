import UIKit
import XCTest

/// What the UI tests share: the app launched against UITestHub, the Debug build's Hub inside the app (#16 PR8 decision 8),
/// and the ways to find, open and wait. It holds no test.
class UITestCase: XCTestCase {
    static let wait: TimeInterval = 30

    override func setUp() {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .landscapeLeft
    }

    /// The app against UITestHub's scenario, with the trouble its Hub makes if any.
    func launch(_ scenario: String, trouble: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", scenario] + (trouble.map { ["-UITestHubTrouble", $0] } ?? [])
        app.launch()
        return app
    }

    /// The count the sidebar row of section shows as its badge; a row without one shows 0.
    func badge(_ app: XCUIApplication, _ section: String) -> Int {
        let row = app.staticTexts.matching(identifier: "sidebar.\(section)").firstMatch
        return (row.value as? String).flatMap { Int($0) } ?? 0
    }

    /// Asks check until it holds or timeout passes.
    func eventually(within timeout: TimeInterval = UITestCase.wait, _ check: () -> Bool) -> Bool {
        let end = Date().addingTimeInterval(timeout)
        while Date() < end {
            if check() { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.25))
        }
        return check()
    }

    func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// The button itself: one in a bar sits in an element of the same identifier, which counts as enabled whatever it is.
    func button(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.buttons.matching(identifier: identifier).firstMatch
    }

    /// The "버리기" that answers a question, not the one of the row that asked it.
    func dropping(_ app: XCUIApplication, besides asked: String) -> XCUIElement {
        answering(app, "버리기", besides: [asked])
    }

    /// The button that answers a question, not those of the same label that ask it.
    func answering(_ app: XCUIApplication, _ label: String, besides asked: [String]) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label == %@ AND NOT identifier IN %@", label, asked)).firstMatch
    }

    /// Whatever shows text: a row's button carries the texts of its label, so a text is looked for in labels.
    func showing(_ app: XCUIApplication, _ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    /// Whether element is gone, or goes in time: what closes, as a sheet does, is still there for a moment.
    func gone(_ element: XCUIElement) -> Bool {
        eventually { !element.exists }
    }

    /// Whether element is not before the user, or goes in time. XCUITest lists what is behind the document too, though it is
    /// hidden from VoiceOver.
    func behind(_ element: XCUIElement) -> Bool {
        eventually { !element.exists || !element.isHittable }
    }

    /// element of the screen beside the document, scrolled to: a swipe of the app is on the document.
    func revealBeside(_ app: XCUIApplication, _ element: XCUIElement) -> XCUIElement {
        func place(_ y: CGFloat) -> XCUICoordinate { app.coordinate(withNormalizedOffset: CGVector(dx: 0.86, dy: y)) }
        for _ in 0..<4 where !(element.exists && element.isHittable) {
            place(0.7).press(forDuration: 0.05, thenDragTo: place(0.35))
        }
        return element
    }

    /// A sidebar row: its label's text, as the identifier reaches the label's icon too and the icon takes no tap.
    func open(_ app: XCUIApplication, section: String) {
        let row = app.staticTexts.matching(identifier: "sidebar.\(section)").firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no sidebar row \(section)")
        row.tap()
    }

    /// One stroke of a finger between two places of the page on the screen, counted from its top left. PDFKit tells only of
    /// its own pages, so the canvas is known to be there by its tools, and its place by the page's frame.
    func draw(_ app: XCUIApplication, from: CGVector, to: CGVector) {
        expect(app, element(app, "Drawing-Palette"), "the writing tools did not come up")
        place(app, from).press(forDuration: 0.1, thenDragTo: place(app, to))
    }

    /// A tap of a finger on the page, which draws nothing while the tools are down.
    func touch(_ app: XCUIApplication, _ at: CGVector) { place(app, at).tap() }

    private func place(_ app: XCUIApplication, _ at: CGVector) -> XCUICoordinate {
        let page = element(app, "pdf-pane").descendants(matching: .textView).firstMatch.children(matching: .other).firstMatch
        expect(app, page, "no page is on the screen")
        let frame = page.frame
        return app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: frame.minX + at.dx * frame.width, dy: frame.minY + at.dy * frame.height))
    }

    /// Opens 강의, its session, and waits for the session's AI note.
    func openLecture(_ app: XCUIApplication) {
        open(app, section: "lectures")
        let session = showing(app, "3주차 트리 순회")
        XCTAssertTrue(session.waitForExistence(timeout: Self.wait))
        session.tap()
        XCTAssertTrue(showing(app, "전위 순회는 **뿌리**를 먼저 방문한다.").waitForExistence(timeout: Self.wait), "the session's note did not open")
    }

    /// element once it is on screen, scrolling the list up for it at most four times.
    func reveal(_ app: XCUIApplication, _ element: XCUIElement) -> XCUIElement {
        for _ in 0..<4 where !(element.exists && element.isHittable) {
            app.swipeUp()
        }
        return element
    }

    /// The picker of the progress shows name, on the button itself or on a text in it.
    func expectProgress(_ app: XCUIApplication, _ name: String) {
        let picker = app.descendants(matching: .any).matching(identifier: "item.progress")
        let inside = picker.containing(NSPredicate(format: "label CONTAINS %@", name)).firstMatch
        let shows = eventually {
            inside.exists || picker.allElementsBoundByIndex.contains { "\($0.label) \($0.value ?? "")".contains(name) }
        }
        if !shows {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the progress does not show \(name)")
        }
    }

    /// The seeded task open from its row, on the day it is due.
    func openTask(_ app: XCUIApplication) {
        open(app, section: "agenda")
        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "agenda.row.")).firstMatch
        expect(app, row, "the task is not on the list")
        row.tap()
        expect(app, element(app, "item.title"), "the Item does not open")
    }

    /// The due time of the seeded task open in its edit, where it is 2026-03-05 10:00.
    func editDue(_ app: XCUIApplication) {
        openTask(app)
        element(app, "item.due.edit").tap()
        expect(app, app.datePickers.firstMatch, "the due time does not open")
    }

    /// Picks day of the month the calendar shows, below 10 as the time shown has the numbers from there on. Its days are
    /// named in full, as "Friday, March 6" or "3월 6일 금요일".
    func pick(_ app: XCUIApplication, day: Int) {
        let named = NSPredicate(format: "label MATCHES %@", "(.*\\D)?\(day)(\\D.*)?")
        let shown = app.datePickers.firstMatch.descendants(matching: .any).matching(named).firstMatch
        expect(app, shown, "the calendar shows no day \(day)")
        shown.tap()
    }

    /// What the due time picked does to the reminders. It is under the calendar, and a row out of sight may not be there.
    func moved(_ app: XCUIApplication) -> XCUIElement {
        let moved = reveal(app, element(app, "edit.moved"))
        expect(app, moved, "the day is not picked")
        return moved
    }

    // MARK: a new Item

    /// The form of a new Item open over the list, with title typed.
    func typeNew(_ app: XCUIApplication, _ title: String) -> XCUIElement {
        let add = button(app, "agenda.new")
        expect(app, add, "nothing makes a new Item")
        add.tap()
        let field = element(app, "new.title")
        expect(app, field, "the form does not open")
        field.tap()
        field.typeText(title)
        return field
    }

    /// The row of the list with both texts.
    func row(_ app: XCUIApplication, _ title: String, _ when: String) -> XCUIElement {
        app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND label CONTAINS %@ AND label CONTAINS %@", "agenda.row.", title, when
        )).firstMatch
    }

    /// The switch itself: a tap in the middle of its row is on the label.
    func turnOn(_ app: XCUIApplication, _ identifier: String) {
        let toggle = app.switches[identifier]
        expect(app, toggle, "no switch \(identifier)")
        // tap() lets go after some 66 ms. A busy app may handle that before the switch's own recognizer has begun, and the
        // switch then stays off (#303). Pressed once only: a switch that still stays off may be the app's defect.
        toggle.switches.firstMatch.press(forDuration: 0.2)
        if !eventually({ toggle.value as? String == "1" }) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the switch does not turn on: \(identifier)")
        }
    }

    /// The app against the seeded Hub, on the day the task is due, doing later each time comes(_:) says.
    func launch(later: String? = nil, trouble: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
            + (later.map { ["-UITestHubLater", $0] } ?? []) + (trouble.map { ["-UITestHubTrouble", $0] } ?? [])
        app.launch()
        return app
    }

    /// What the launch's -UITestHubLater names happens now.
    func comes() {
        CFNotificationCenterPostNotification(
            CFNotificationCenterGetDarwinNotifyCenter(), CFNotificationName("campuslife.uitest.later" as CFString), nil, nil, true
        )
    }

    func expect(_ app: XCUIApplication, _ element: XCUIElement, _ message: String) {
        if !element.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail(message)
        }
    }

    /// The seeded note open in its editor.
    func openNote(_ app: XCUIApplication) -> XCUIElement {
        open(app, section: "notes")
        let note = showing(app, "트리는 비선형 구조다.")
        expect(app, note, "the note is not on the list")
        note.tap()
        let title = element(app, "note.title")
        expect(app, title, "the note does not open")
        return title
    }

    /// The seeded record open, with text written anew in it.
    func writeAnew(_ app: XCUIApplication, _ typed: String) -> XCUIElement {
        open(app, section: "conflicts")
        let record = showing(app, "트리 정리")
        expect(app, record, "the record is not on the list")
        record.tap()
        let anew = app.buttons["새로 쓰기"]
        expect(app, anew, "the record does not open")
        anew.tap()
        let text = app.textViews.firstMatch
        expect(app, text, "there is nothing to write in")
        text.tap()
        text.typeText(typed)
        return text
    }

    /// Pulls the sheet titled title down from its bar, as a hand pulls a sheet away: a swipe that starts on a button there
    /// is a tap on it, and a short one within the title does not reach the sheet's dismissal.
    func pullDown(_ app: XCUIApplication, sheet title: String) {
        let bar = app.navigationBars[title]
        expect(app, bar, "no sheet \(title)")
        let from = bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        from.press(forDuration: 0.1, thenDragTo: from.withOffset(CGVector(dx: 0, dy: 700)), withVelocity: .fast, thenHoldForDuration: 0)
    }

    /// Takes steps, ends the app in the background, where the system keeps its windows' state, and launches it again;
    /// false when shown never shows. The system does not say when it has kept the state, and it suspends no app under
    /// test, so a launch that came too early is made up for by one that leaves it more time.
    func relaunched(_ app: XCUIApplication, showing shown: XCUIElement, after steps: () -> Void) -> Bool {
        for seconds: TimeInterval in [3, 10, 30] {
            steps()
            XCUIDevice.shared.press(.home)
            XCTAssertTrue(app.wait(for: .runningBackground, timeout: Self.wait))
            RunLoop.current.run(until: Date().addingTimeInterval(seconds))
            app.terminate()
            app.launch()
            if shown.waitForExistence(timeout: Self.wait) { return true }
        }
        return false
    }

    // MARK: 수집 (#16 PR6 6b)

    /// Today in Asia/Seoul, as the import sheet dates a lecture.
    static func today() -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "Asia/Seoul")!
        let parts = calendar.dateComponents([.year, .month, .day], from: Date())
        return String(format: "%04d-%02d-%02d", parts.year!, parts.month!, parts.day!)
    }

    /// The newest row of the "수집" list.
    func newestCapture(_ app: XCUIApplication) -> XCUIElement {
        element(app, "capture.row")
    }

    /// The text of question that contains words.
    func saying(_ question: XCUIElement, _ words: String) -> XCUIElement {
        question.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", words)).firstMatch
    }

    static let waiting = "이어 줄 대상이 아직 Hub에 없습니다. 돌아오면 저절로 다시 보냅니다."
    static let unlessDropped = "버리지 않으면, 이어 줄 대상이 Hub에 돌아올 때 저절로 다시 보냅니다."

    /// "확인 필요" with the link from an Item to the record it was made of, both refused: the Item, and so the link that
    /// waits for it. Its row says so.
    func refusedLink(_ app: XCUIApplication) -> XCUIElement {
        open(app, section: "inbox")
        let title = element(app, "inbox.making.title")
        expect(app, title, "the memo is not in the Inbox")
        title.tap()
        title.typeText("room")
        element(app, "inbox.making.make").tap()
        // A row the keyboard does not cover.
        open(app, section: "capture")
        open(app, section: "rejected")
        let row = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "연결 만들기")).firstMatch
        expect(app, row, "the link is not in 확인 필요")
        XCTAssertTrue(row.label.contains(Self.waiting), "the row does not say that it waits: \(row.label)")
        return row
    }

    /// The cards of has-cards on the day of the seeded task, with the size of text the system is set to, if any.
    func launchCards(textSize: String? = nil) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", "seeded", "-UITestHubTrouble", "has-cards", "-UITestHubNow", "2026-03-05T00:00:00.000Z"]
            + (textSize.map { ["-UIPreferredContentSizeCategoryName", $0] } ?? [])
        app.launch()
        return app
    }

    /// The card front asked about, its answer asked for.
    func turn(_ app: XCUIApplication, _ front: String, showing answer: String) {
        XCTAssertTrue(eventually { element(app, "cards.front").label == front }, "\(front) is not asked about")
        reveal(app, button(app, "cards.reveal")).tap()
        expect(app, element(app, "cards.answer"), "the answer does not show")
        XCTAssertEqual(element(app, "cards.answer").label, answer)
    }
}
