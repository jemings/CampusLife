import Foundation
import Testing
import Wire

/// The cells accepting a Suggestion lets the user change and the edits they make (#64 decision 2), case for case with
/// Android's wire/AcceptFormTest; the rules come from ItemRules (#16 PR8 decision 3).
struct AcceptFormTests {
    static let seoul = TimeZone(identifier: "Asia/Seoul")!
    static let suggestionID = "3f1e2d3c-4b5a-4697-8a8b-9c0d1e2f3a4b"
    static let artifact = "7a6b5c4d-3e2f-4a1b-9c8d-7e6f5a4b3c2d"
    static let item = "16fd2706-8baf-433b-82eb-8c7fada847da"
    static let otherItem = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
    static let capture = "0f8fad5b-d9cb-469f-a165-70867728950e"
    static let sha = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"
    static let event =
        #"{"kind":"event","title":"동아리 박람회","body":"학생회관 앞","starts_at":"2026-03-09T01:00:00.000Z","fields":{"place_text":"학생회관"}}"#
    static let assignment = """
        {"kind":"assignment","title":"과제 2","starts_at":"2026-03-09T00:00:00.000Z","due_at":"2026-03-16T14:59:00.000Z",
        "fields":{"course_id":"6ba7b810-9dad-41d1-80b4-00c04fd430c8","due_text":"3월 16일 23:59까지"}}
        """
    /// The cached Item a patch of item changes: an event from 10:00 to 12:00 Seoul time.
    static let fair = """
        {"id":"\(item)","kind":"event","schema_version":1,"title":"동아리 박람회","starts_at":"2026-03-09T01:00:00.000Z",
        "ends_at":"2026-03-09T03:00:00.000Z","fields":{},"rev":1}
        """
    static let memo = #"{"id":"16fd2706-8baf-433b-82eb-8c7fada847da","kind":"note","schema_version":1,"title":"메모","fields":{},"rev":1}"#
    static let eventWithEnd =
        #"{"kind":"event","title":"동아리 박람회","starts_at":"2026-03-09T01:00:00.000Z","ends_at":"2026-03-09T03:00:00.000Z","fields":{}}"#
    static let opportunity = #"{"kind":"opportunity","title":"교환학생 모집","fields":{"category":"exchange"}}"#
    static let exam = #"{"kind":"exam","title":"중간고사","fields":{"course_id":"6ba7b810-9dad-41d1-80b4-00c04fd430c8"}}"#
    static let note = #"{"kind":"note","title":"메모","fields":{}}"#
    static let memorial =
        #"{"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}"#
    static let oneDay = """
        {"kind":"event","title":"개교기념일","starts_at":{"date":"2026-05-15","tz":"Asia/Seoul"},
        "ends_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}
        """

    static func json(_ text: String) throws -> [String: JSONValue] {
        try WireJSON.decode([String: JSONValue].self, from: Data(text.utf8))
    }

    static func suggestion(_ action: String, _ proposed: String, evidence: String = "[]") throws -> Suggestion {
        try Suggestion.read(json("""
            {"id":"\(suggestionID)","source_artifact_id":"\(artifact)","action":"\(action)","proposed":\(proposed),
            "evidence":\(evidence),"fingerprint":"\(sha)","state":"open"}
            """))
    }

    static func create(_ item: String, evidence: String = "[]") throws -> Suggestion {
        try suggestion("create_item", item, evidence: evidence)
    }

    static func patch(_ set: String) throws -> Suggestion {
        try suggestion("patch_item", #"{"entity":"item","id":"\#(item)","set":\#(set)}"#)
    }

    static func form(_ suggestion: Suggestion, _ item: String? = nil) throws -> AcceptForm {
        try #require(AcceptForm.of(suggestion, zone: seoul, item: try item.map(json)))
    }

    static func okEdits(_ form: AcceptForm, _ changes: [Cell: CellValue]) throws -> [String: JSONValue]? {
        let judged = try form.edits(changes)
        guard case .ok(let edits) = judged else {
            Issue.record("expected edits, got \(judged)")
            throw WireFormatError("\(judged)")
        }
        return edits
    }

    static func when(_ date: String, _ time: String = "00:00") throws -> CellValue {
        .when(try CalendarDate(parsing: date), try WallTime(parsing: time))
    }

    static func on(_ date: String, _ tz: String = "Asia/Seoul") -> JSONValue {
        .object(["date": .string(date), "tz": .string(tz)])
    }

    @Test func anAcceptWithNothingChangedHasNoEditsAndNeitherHasOneGivenBackWhatWasProposed() throws {
        let form = try Self.form(Self.create(Self.event))
        var given: [Cell: CellValue] = [:]
        for cell in form.cells {
            given[cell] = try form.proposed(cell)
        }

        #expect(try Self.okEdits(form, [:]) == nil)
        #expect(try Self.okEdits(form, given) == nil)
    }

    @Test func onlyTheCellsChangedGoInTheEditsAndAnEmptiedCellIsLeftOutRatherThanCleared() throws {
        let form = try Self.form(Self.create(Self.event))

        let edits = try Self.okEdits(form, [
            .title: .text("동아리 박람회 2부"), .body: .empty, .placeText: .text(""), .startsAt: .empty,
        ])

        #expect(edits == ["title": .string("동아리 박람회 2부")])
    }

    @Test func changedTextGoesOutNFC() throws {
        let edits = try Self.okEdits(Self.form(Self.create(Self.event)), [.placeText: .text("Cafe\u{301} 2층")])

        #expect(edits == ["fields.place_text": .string("Caf\u{E9} 2층")])
    }

    @Test func aCreateOffersTheColumnsAndTheTextAndChoiceFieldsItsKindDefines() throws {
        let columns: [Cell] = [.title, .body, .startsAt, .dueAt, .endsAt, .allDay]

        #expect(try Self.form(Self.create(Self.event)).cells == columns + [.category, .placeText, .url])
        #expect(try Self.form(Self.create(Self.assignment)).cells == columns + [.dueText, .submission, .progress, .priority])
        #expect(
            try Self.form(Self.create(Self.opportunity)).cells
                == columns + [.category, .url, .dueText, .eligibilityText, .documentsText, .progress, .priority]
        )
        #expect(try Self.form(Self.create(Self.exam)).cells == columns + [.scopeText, .priority])
        #expect(try Self.form(Self.create(Self.note)).cells == columns)
    }

    /// ItemFields.names is the table a create's cells come from: each known kind's names are its schema's properties.
    @Test func theFieldsOfEachKindAreThoseItsSchemaDefines() throws {
        let fields = ItemRulesTests.schemas.appending(path: "item/fields", directoryHint: .isDirectory)
        let files = try FileManager.default.contentsOfDirectory(atPath: fields.path).filter { $0.hasSuffix(".json") }
        #expect(files.count == ItemFields.knownKinds.count)
        for file in files {
            let schema = try WireJSON.decode([String: JSONValue].self, from: Data(contentsOf: fields.appending(path: file)))
            guard case .object(let properties)? = schema["properties"] else {
                Issue.record("\(file) has no properties")
                continue
            }
            let kind = ItemKind(rawValue: String(file.dropLast(".json".count)))
            #expect(ItemFields.names(of: kind) == Set(properties.keys), "\(file)")
        }
    }

    @Test func aChoiceFieldGoesOutAsItsContractName() throws {
        let edits = try Self.okEdits(Self.form(Self.create(Self.assignment)), [.progress: .progress(.inProgress), .priority: .priority(.high)])

        #expect(edits == ["fields.progress": .string("in_progress"), "fields.priority": .string("high")])
    }

    @Test func aPatchOffersOnlyTheEditableKeysItsSetProposesAndTakesNoOther() throws {
        let form = try Self.form(Self.patch("""
            {"due_at":{"from":"2026-03-16T14:59:00.000Z","to":"2026-03-23T14:59:00.000Z"},
            "fields.course_id":{"from":"\(Self.item)","to":"\(Self.otherItem)"}}
            """))

        #expect(form.cells == [.dueAt])
        #expect(try form.proposed(.dueAt) == Self.when("2026-03-23", "23:59"))
        #expect(try Self.okEdits(form, [.dueAt: Self.when("2026-03-30", "23:59")]) == ["due_at": .string("2026-03-30T14:59:00.000Z")])
        #expect(throws: AcceptFormMisuse.self) { try form.edits([.title: .text("과제 2")]) }
    }

    @Test func anAddRelationHasNothingToEdit() throws {
        let form = try Self.form(Self.suggestion(
            "add_relation",
            #"{"id":"item:\#(Self.item)|about|capture:\#(Self.capture)","from":"item:\#(Self.item)","type":"about","to":"capture:\#(Self.capture)"}"#
        ))

        #expect(form.cells == [])
        #expect(try Self.okEdits(form, [:]) == nil)
    }

    @Test func aSuggestionOfAnActionOrWithALocatorKindThisBuildDoesNotKnowCannotBeAccepted() throws {
        let unknownAction = try Self.suggestion("merge_items", #"{"ids":["\#(Self.item)","\#(Self.otherItem)"]}"#)
        let unknownLocator = try Self.create(Self.note, evidence: #"[{"v":1,"kind":"hologram_frame","blob":"\#(Self.sha)","frame":3}]"#)
        let knownLocator = try Self.create(Self.note, evidence: #"[{"v":1,"kind":"pdf_page","blob":"\#(Self.sha)","page":2}]"#)

        #expect(!unknownAction.acceptable)
        #expect(!unknownLocator.acceptable)
        #expect(knownLocator.acceptable)
        #expect(AcceptForm.of(unknownAction, zone: Self.seoul) == nil)
        #expect(AcceptForm.of(unknownLocator, zone: Self.seoul) == nil)
    }

    @Test func timesShowAndGoOutInTheDisplayZone() throws {
        let form = try Self.form(Self.create(Self.assignment))

        #expect(try form.proposed(.dueAt) == Self.when("2026-03-16", "23:59"))
        #expect(try Self.okEdits(form, [.dueAt: Self.when("2026-03-17", "09:30")]) == ["due_at": .string("2026-03-17T00:30:00.000Z")])
    }

    @Test func turningAllDayOnSendsEveryDateAsALocalDateTheOnesNotChangedToo() throws {
        let form = try Self.form(Self.create(Self.assignment))

        let edits = try Self.okEdits(form, [.allDay: .flag(true), .dueAt: Self.when("2026-03-18", "23:59")])

        #expect(edits == ["all_day": .bool(true), "starts_at": Self.on("2026-03-09"), "due_at": Self.on("2026-03-18")])
    }

    @Test func anAllDayProposalShowsItsDatesAsDaysAndKeepsThemLocalDates() throws {
        let form = try Self.form(Self.create(Self.memorial))

        #expect(try form.proposed(.allDay) == .flag(true))
        #expect(try form.proposed(.startsAt) == Self.when("2026-05-15"))
        #expect(try Self.okEdits(form, [.allDay: .flag(true)]) == nil)
        #expect(try Self.okEdits(form, [.startsAt: Self.when("2026-05-16", "10:00")]) == ["starts_at": Self.on("2026-05-16")])
    }

    @Test func turningAllDayOffSendsEveryDateAsAnInstant() throws {
        let form = try Self.form(Self.create(Self.memorial))

        #expect(try Self.okEdits(form, [.allDay: .flag(false)]) == ["all_day": .bool(false), "starts_at": .string("2026-05-14T15:00:00.000Z")])
    }

    @Test func aPatchOfAllDayDatesKeepsAnEditedDateALocalDate() throws {
        let form = try Self.form(Self.patch(
            #"{"due_at":{"from":{"date":"2026-03-16","tz":"Asia/Seoul"},"to":{"date":"2026-03-23","tz":"Asia/Seoul"}}}"#
        ))

        #expect(try Self.okEdits(form, [.dueAt: Self.when("2026-03-30")]) == ["due_at": Self.on("2026-03-30")])
    }

    @Test func anEditedAllDayDateKeepsTheZoneItsProposalNamed() throws {
        let form = try Self.form(Self.create(
            #"{"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},"all_day":true,"fields":{}}"#
        ))

        #expect(try Self.okEdits(form, [.startsAt: Self.when("2026-05-16")]) == ["starts_at": Self.on("2026-05-16", "America/New_York")])
    }

    @Test func turningAllDayOffInAPatchGoesBackToTheInstantItsSetHadBefore() throws {
        let form = try Self.form(Self.patch(
            #"{"all_day":{"from":null,"to":true},"due_at":{"from":"2026-03-09T14:59:00.000Z","to":{"date":"2026-03-09","tz":"Asia/Seoul"}}}"#
        ))

        #expect(try Self.okEdits(form, [.allDay: .flag(false)]) == ["all_day": .bool(false), "due_at": .string("2026-03-09T14:59:00.000Z")])
    }

    @Test func turningAllDayOffInACreatePutsEveryDateInTheZoneOfItsFirstAndTheEndAtTheEndOfItsDay() throws {
        let form = try Self.form(Self.create("""
            {"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},
            "ends_at":{"date":"2026-05-15","tz":"Asia/Seoul"},"all_day":true,"fields":{}}
            """))

        #expect(try Self.okEdits(form, [.allDay: .flag(false)]) == [
            "all_day": .bool(false), "starts_at": .string("2026-05-15T04:00:00.000Z"), "ends_at": .string("2026-05-16T04:00:00.000Z"),
        ])
    }

    @Test func aOneDayAllDayEventTurnedOffLastsThatWholeDay() throws {
        let form = try Self.form(Self.create(Self.oneDay))

        #expect(try Self.okEdits(form, [.allDay: .flag(false)]) == [
            "all_day": .bool(false), "starts_at": .string("2026-05-14T15:00:00.000Z"), "ends_at": .string("2026-05-15T15:00:00.000Z"),
        ])
    }

    @Test func whatACellHoldsUnchangedIsWhatGoesOutOfItAllDayOnOrOff() throws {
        let form = try Self.form(Self.create(Self.oneDay))

        #expect(try form.held(.endsAt, allDay: true) == Self.when("2026-05-15"))
        #expect(try form.held(.endsAt, allDay: false) == Self.when("2026-05-16"))
        #expect(try form.held(.allDay, allDay: false) == .flag(false))
        #expect(try form.held(.title, allDay: false) == form.proposed(.title))
        #expect(
            try Self.okEdits(form, [.allDay: .flag(false)])
                == Self.okEdits(form, [.allDay: .flag(false), .endsAt: form.held(.endsAt, allDay: false)])
        )
    }

    /// item.json: body is x-text, kept with LF line ends (E7).
    @Test func aBodyGoesOutWithLFLineEnds() throws {
        let edits = try Self.okEdits(Self.form(Self.create(Self.event)), [.body: .text("첫 줄\r\n둘째 줄\r셋째 줄")])

        #expect(edits == ["body": .string("첫 줄\n둘째 줄\n셋째 줄")])
    }

    @Test func aURLHoldingAZeroWidthNoBreakSpaceIsInvalidAsECMA262ReadsItAsASpace() throws {
        let form = try Self.form(Self.create(Self.event))

        #expect(try form.edits([.url: .text("https://club.example.invalid/a\u{FEFF}b")]) == .invalid(.url, .url))
    }

    @Test func turningAllDayOffInAPatchThatMovedTheDayKeepsTheDayItProposedAtTheTimeItHad() throws {
        let form = try Self.form(Self.patch(
            #"{"all_day":{"from":null,"to":true},"due_at":{"from":"2026-03-16T14:59:00.000Z","to":{"date":"2026-03-23","tz":"Asia/Seoul"}}}"#
        ))

        #expect(try Self.okEdits(form, [.allDay: .flag(false)]) == ["all_day": .bool(false), "due_at": .string("2026-03-23T14:59:00.000Z")])
    }

    /// item/item.json x-range-order on the patched row: the date outside set is the cached Item's.
    @Test func aPatchIsJudgedOnItsItemsRowAndWithinItsSetWhenTheItemIsNotCached() throws {
        let starts = try Self.patch(#"{"starts_at":{"from":"2026-03-09T01:00:00.000Z","to":"2026-03-09T01:30:00.000Z"}}"#)
        let past: [Cell: CellValue] = [.startsAt: try Self.when("2026-03-09", "13:00")]

        #expect(try Self.form(starts, Self.fair).edits(past) == .invalid(.startsAt, .rangeOrder))
        #expect(try Self.form(starts).edits(past) == .ok(["starts_at": .string("2026-03-09T04:00:00.000Z")]))

        let ends = try Self.patch(#"{"ends_at":{"from":"2026-03-09T03:00:00.000Z","to":"2026-03-09T04:00:00.000Z"}}"#)
        let noon: [Cell: CellValue] = [.endsAt: try Self.when("2026-03-09", "12:00")]
        let before: [Cell: CellValue] = [.endsAt: try Self.when("2026-03-09", "09:00")]
        #expect(try Self.form(ends, Self.fair).edits(noon) == .ok(["ends_at": .string("2026-03-09T03:00:00.000Z")]))
        #expect(try Self.form(ends, Self.fair).edits(before) == .invalid(.endsAt, .rangeOrder))
        #expect(try Self.form(ends).edits(before) == .ok(["ends_at": .string("2026-03-09T00:00:00.000Z")]))
    }

    /// item/item.json dependentRequired on the patched row.
    @Test func aPatchGivingAnEndToAnItemWithNoStartIsInvalid() throws {
        let ends = try Self.patch(#"{"ends_at":{"from":null,"to":"2026-03-09T04:00:00.000Z"}}"#)

        #expect(try Self.form(ends, Self.memo).edits([:]) == .invalid(.endsAt, .endsNeedStart))
    }

    /// item/item.json dates_follow_all_day on the patched row: a date outside set keeps its shape.
    @Test func aPatchTurningAllDayOnWhileItsItemHasADateOutsideSetIsInvalid() throws {
        let form = try Self.form(Self.patch(
            #"{"all_day":{"from":null,"to":true},"ends_at":{"from":"2026-03-09T03:00:00.000Z","to":{"date":"2026-03-09","tz":"Asia/Seoul"}}}"#
        ), Self.fair)

        #expect(try form.edits([:]) == .invalid(.allDay, .datesFollowAllDay))
    }

    /// item/item.json x-range-order: of two dates changed together, the end is the one blamed.
    @Test func anEndAndAStartChangedIntoTheWrongOrderBlameTheEnd() throws {
        let edits = try Self.form(Self.create(Self.eventWithEnd)).edits([
            .startsAt: Self.when("2026-03-16", "10:00"), .endsAt: Self.when("2026-03-16", "09:00"),
        ])

        #expect(edits == .invalid(.endsAt, .rangeOrder))
    }

    /// capture/capture.json#/properties/url, which item/fields/<kind>.json url refers to: http(s), no whitespace.
    @Test func aURLTheContractRefusesIsInvalidAndOneWithSpacesAroundItGoesOutTrimmed() throws {
        let form = try Self.form(Self.create(Self.event))

        #expect(try form.edits([.url: .text("example.com")]) == .invalid(.url, .url))
        #expect(try form.edits([.url: .text("https://club.example.invalid/a b")]) == .invalid(.url, .url))
        #expect(try form.edits([.url: .text("https://club.example.invalid/가\u{3000}나")]) == .invalid(.url, .url))
        #expect(try form.edits([.url: .text(" https://club.example.invalid/fair ")]) == .ok(["fields.url": .string("https://club.example.invalid/fair")]))
    }

    /// item/item.json dependentRequired: ends_at needs starts_at.
    @Test func anEndWithoutAStartIsInvalid() throws {
        let edits = try Self.form(Self.create(Self.note)).edits([.endsAt: Self.when("2026-03-10", "18:00")])

        #expect(edits == .invalid(.endsAt, .endsNeedStart))
    }

    /// item/item.json x-range-order: ends_at is not before starts_at; two local dates compare by their dates.
    @Test func anEndBeforeItsStartIsInvalidWhicheverOfTheTwoMoved() throws {
        let event = try Self.form(Self.create(Self.eventWithEnd))

        #expect(try event.edits([.startsAt: Self.when("2026-03-16", "10:00")]) == .invalid(.startsAt, .rangeOrder))
        #expect(try event.edits([.endsAt: Self.when("2026-03-09", "09:00")]) == .invalid(.endsAt, .rangeOrder))
        #expect(try event.edits([.endsAt: Self.when("2026-03-09", "10:00")]) == .ok(["ends_at": .string("2026-03-09T01:00:00.000Z")]))
        let allDay = try Self.form(Self.create("""
            {"kind":"event","title":"학회","starts_at":{"date":"2026-05-15","tz":"America/New_York"},
            "ends_at":{"date":"2026-05-16","tz":"Asia/Seoul"},"all_day":true,"fields":{}}
            """))
        #expect(try allDay.edits([.endsAt: Self.when("2026-05-15")]) == .ok(["ends_at": Self.on("2026-05-15")]))
        #expect(try allDay.edits([.endsAt: Self.when("2026-05-14")]) == .invalid(.endsAt, .rangeOrder))
    }

    /// common/open_name.json, which item/fields/<kind>.json category refers to (#64 decision 10).
    @Test func aCategoryIsASlugAndOneOutsideTheExamplesIsKeptAsItIs() throws {
        let form = try Self.form(Self.create(#"{"kind":"event","title":"로봇 동아리 모임","fields":{"category":"robotics_club"}}"#))

        #expect(try form.proposed(.category) == .text("robotics_club"))
        #expect(try form.edits([.category: .text("robotics_club")]) == .ok(nil))
        #expect(try form.edits([.category: .text("세미나")]) == .invalid(.category, .openName))
        #expect(try form.edits([.category: .text("Seminar")]) == .invalid(.category, .openName))
        #expect(try form.edits([.category: .text("seminar")]) == .ok(["fields.category": .string("seminar")]))
    }

    @Test func aValueOfTheWrongTypeForItsCellIsRefused() throws {
        let form = try Self.form(Self.create(Self.event))

        #expect(throws: AcceptFormMisuse.self) { try form.edits([.title: .flag(true)]) }
        #expect(throws: AcceptFormMisuse.self) { try form.edits([.startsAt: .text("2026-03-09")]) }
    }

    /// A time the user leaves where the cell showed it keeps what was proposed, its seconds too (Android's
    /// InboxScreenTest "confirming the time picker on the proposed time keeps its seconds").
    @Test func confirmingTheProposedTimeKeepsItsSeconds() throws {
        let form = try Self.form(Self.create(
            #"{"kind":"event","title":"박람회","starts_at":"2026-03-09T01:00:30.000Z","fields":{}}"#
        ))

        #expect(try form.proposed(.startsAt) == Self.when("2026-03-09", "10:00"))
        #expect(try Self.okEdits(form, [.startsAt: Self.when("2026-03-09", "10:00")]) == nil)
    }
}
