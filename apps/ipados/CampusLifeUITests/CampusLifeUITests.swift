import XCTest

/// Walks through the app against UITestHub, the Debug build's Hub inside the app (#16 PR8 decision 8): pairing with a
/// typed code, a course's PDF opened at its page, a conflict resolved by taking the value it kept, the alarm screen
/// saying alarms cannot ring before permission is asked, a Suggestion accepted from the Inbox, and the accept editor
/// and evidence of one.
final class CampusLifeUITests: XCTestCase {
    static let wait: TimeInterval = 30

    override func setUp() {
        continueAfterFailure = false
        XCUIDevice.shared.orientation = .landscapeLeft
    }

    func launch(_ scenario: String) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["-UITestHub", scenario]
        app.launch()
        return app
    }

    func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    /// Whatever shows text: a row's button carries the texts of its label, so a text is looked for in labels.
    func showing(_ app: XCUIApplication, _ text: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    /// A sidebar row: its label's text, as the identifier reaches the label's icon too and the icon takes no tap.
    func open(_ app: XCUIApplication, section: String) {
        let row = app.staticTexts.matching(identifier: "sidebar.\(section)").firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: Self.wait), "no sidebar row \(section)")
        row.tap()
    }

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
        XCTAssertFalse(showing(app, "아직 연결된 Hub가 없습니다.").exists)
    }

    func testACoursesPDFOpensAtItsFirstPage() {
        let app = launch("seeded")
        open(app, section: "materials")
        XCTAssertTrue(showing(app, "자료구조").waitForExistence(timeout: Self.wait))

        let file = showing(app, "트리.pdf")
        XCTAssertTrue(file.waitForExistence(timeout: Self.wait))
        file.tap()

        let page = element(app, "pdf-page")
        XCTAssertTrue(page.waitForExistence(timeout: Self.wait))
        XCTAssertEqual(page.label, "1 / 3쪽")
    }

    func testTakingTheKeptValueResolvesTheConflict() {
        let app = launch("seeded")
        open(app, section: "conflicts")
        let record = showing(app, "트리 정리")
        XCTAssertTrue(record.waitForExistence(timeout: Self.wait))
        record.tap()

        let take = app.buttons["채택"]
        XCTAssertTrue(take.waitForExistence(timeout: Self.wait))
        take.tap()
        element(app, "conflict.resolve").tap()

        XCTAssertTrue(showing(app, "열린 충돌이 없습니다.").waitForExistence(timeout: Self.wait))
        XCTAssertFalse(showing(app, "트리 정리").exists)
        open(app, section: "notes")
        let body = showing(app, "트리는 계층을 이루는 비선형 구조다.")
        XCTAssertTrue(body.waitForExistence(timeout: Self.wait))
    }

    func testAcceptingASuggestionFromTheInboxMakesItsItem() {
        let app = launch("seeded")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "새 항목: 트리 순회 정리").waitForExistence(timeout: Self.wait))

        let accept = element(app, "inbox.accept")
        XCTAssertTrue(accept.waitForExistence(timeout: Self.wait))
        accept.tap()

        XCTAssertTrue(showing(app, "수락함: 트리 순회 정리").waitForExistence(timeout: Self.wait))
        XCTAssertFalse(element(app, "inbox.accept").exists)
    }

    /// #16 PR8c review: the accept editor with a change is not swiped away, its close asks first, and a pdf_page
    /// evidence opens that page in "Hub의 자료".
    func testAnEditedSuggestionIsNotSwipedAwayAndItsEvidenceOpensItsPage() {
        let app = launch("seeded")
        open(app, section: "inbox")
        XCTAssertTrue(showing(app, "새 항목: 트리 순회 정리").waitForExistence(timeout: Self.wait))

        let edit = element(app, "inbox.edit")
        XCTAssertTrue(edit.waitForExistence(timeout: Self.wait))
        edit.tap()
        let title = element(app, "accept.title")
        XCTAssertTrue(title.waitForExistence(timeout: Self.wait))
        title.tap()
        title.typeText(" 2")

        // A long drag down from the sheet's title, as a hand pulls a sheet away: a swipe that starts on its "수락" button
        // is a tap on it, and a short one within the title does not reach the sheet's dismissal.
        let bar = app.navigationBars["새 항목: 트리 순회 정리"]
        XCTAssertTrue(bar.waitForExistence(timeout: Self.wait))
        let from = bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        from.press(forDuration: 0.1, thenDragTo: from.withOffset(CGVector(dx: 0, dy: 700)), withVelocity: .fast, thenHoldForDuration: 0)
        if !title.waitForExistence(timeout: Self.wait) {
            print("UITREE-BEGIN\n\(app.debugDescription)\nUITREE-END")
            XCTFail("the editor with a change was swiped away")
        }
        let close = element(app, "accept.close")
        XCTAssertTrue(close.waitForExistence(timeout: Self.wait))
        close.tap()
        let discard = showing(app, "버리기")
        XCTAssertTrue(discard.waitForExistence(timeout: Self.wait))
        discard.tap()
        XCTAssertFalse(element(app, "accept.send").waitForExistence(timeout: 2))

        let evidence = element(app, "inbox.evidence")
        XCTAssertTrue(evidence.waitForExistence(timeout: Self.wait))
        evidence.tap()
        let page = element(app, "pdf-page")
        XCTAssertTrue(page.waitForExistence(timeout: Self.wait))
        XCTAssertEqual(page.label, "2 / 3쪽")
    }

    /// The UI test runner never answers the permission dialog, so this simulator has not been asked.
    func testTheAlarmScreenSaysAlarmsCannotRingBeforePermissionIsAsked() {
        let app = launch("pairing")
        open(app, section: "alarms")

        XCTAssertTrue(showing(app, "알림을 아직 허용하지 않아").waitForExistence(timeout: Self.wait))
    }
}
