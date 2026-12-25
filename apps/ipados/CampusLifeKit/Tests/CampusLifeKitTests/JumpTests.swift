import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Where evidence opens (#16 decision 12): pdf_page and annotation the cited Blob at its page, slide its rendition's page only when the
/// rendition has as many pages as the deck has slides, media_time the segment of the recording as the Hub places it
/// (#16 PR8d decision 4), image_region the photo, the rest the document.
struct JumpTests {
    static let blob = String(repeating: "1", count: 64)
    static let segment0 = String(repeating: "a", count: 64)
    static let segment1 = String(repeating: "b", count: 64)
    static let capture = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"

    static let timeline = try! WireJSON.decode(Timeline.self, from: Data("""
        {"boot_id": "b-1", "anchors": [], "events": [
          {"type": "start", "mono_ns": 0, "media_pos_ms": 0},
          {"type": "segment_close", "mono_ns": 600000000000, "media_pos_ms": 600000},
          {"type": "segment_open", "mono_ns": 600000000000, "media_pos_ms": 600000},
          {"type": "stop", "mono_ns": 1200000000000, "media_pos_ms": 1200000}
        ]}
        """.utf8))

    static func recording(_ recording: Recording?) -> (String) -> Recording? {
        { $0 == capture ? recording : nil }
    }

    static let none: @Sendable (String) -> Recording? = { _ in nil }

    @Test func aPdfPageOpensTheCitedBlobItselfAtThatPageCountedFromZero() {
        #expect(Jump.of(.pdfPage(blob: Self.blob, page: 3, box: nil), recording: Self.none) == .page(blob: Self.blob, page: 2))
        #expect(Jump.of(.pdfPage(blob: Self.blob, page: 1, box: nil), recording: Self.none) == .page(blob: Self.blob, page: 0))
    }

    @Test func handwritingOpensThePdfItIsOnAtItsPage() {
        func jump(_ page: Int64) -> Jump? {
            Jump.of(.annotation(blob: Self.blob, page: page, layer: "l", strokes: Self.segment0, box: nil), recording: Self.none)
        }
        #expect(jump(2) == .page(blob: Self.blob, page: 1))
        #expect(jump(0) == .page(blob: Self.blob, page: 0))
    }

    @Test func aSlideIsTheSlideOfItsDeck() {
        #expect(Jump.of(.slide(blob: Self.blob, slide: 4, shape: 2), recording: Self.none) == .slide(blob: Self.blob, slide: 4))
    }

    @Test func aSlideOpensAtItsPageOnlyWhenTheRenditionHasAsManyPagesAsTheDeckHasSlides() {
        #expect(Jump.slidePage(slide: 4, slides: 12, pages: 12) == 3)
        #expect(Jump.slidePage(slide: 1, slides: 12, pages: 12) == 0)
        #expect(Jump.slidePage(slide: 4, slides: 12, pages: 13) == nil)
        #expect(Jump.slidePage(slide: 4, slides: 13, pages: 12) == nil)
        #expect(Jump.slidePage(slide: 4, slides: nil, pages: 12) == nil)
        #expect(Jump.slidePage(slide: 13, slides: 12, pages: 12) == nil)
        #expect(Jump.slidePage(slide: 0, slides: 12, pages: 12) == nil)
    }

    @Test func aMediaTimeOnACaptureGoesToTheSegmentOfItsTimelineAndThePlaceInIt() {
        let recording = Self.recording(Recording(timeline: Self.timeline, segments: [0: Self.segment0, 1: Self.segment1]))

        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 700_000, endMs: 710_000), recording: recording)
            == .media(blob: Self.segment1, offsetMs: 100_000))
        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 1_500, endMs: 1_500), recording: recording)
            == .media(blob: Self.segment0, offsetMs: 1_500))
        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 600_000, endMs: 600_000), recording: recording)
            == .media(blob: Self.segment1, offsetMs: 0))
    }

    @Test func aRecordingOfOneSegmentWithoutATimelineHasNoPlace() {
        let recording = Self.recording(Recording(timeline: nil, segments: [0: Self.segment0]))

        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 1_500, endMs: 2_000), recording: recording) == nil)
    }

    @Test func aRecordingItsTimelineCannotPlaceOpensNothing() {
        let recording = Self.recording(Recording(timeline: nil, segments: [0: Self.segment0, 1: Self.segment1]))

        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 700_000, endMs: 700_000), recording: recording) == nil)
        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 0, endMs: 0), recording: Self.none) == nil)
    }

    @Test func aPurgedSegmentHasNoPlaceAndTheOthersKeepTheirs() {
        let recording = Self.recording(Recording(timeline: Self.timeline, segments: [1: Self.segment1]))

        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 1_500, endMs: 1_500), recording: recording) == nil)
        #expect(Jump.of(.mediaTime(anchor: .capture(Self.capture), startMs: 700_000, endMs: 700_000), recording: recording)
            == .media(blob: Self.segment1, offsetMs: 100_000))
    }

    @Test func anImageRegionOpensItsPhotoWhole() {
        #expect(Jump.of(.imageRegion(blob: Self.blob, box: [.number(0.1), .number(0.2), .number(0.5), .number(0.5)]), recording: Self.none)
            == .picture(blob: Self.blob))
    }

    @Test func aMediaTimeOnABlobIsThatBlobAtTheCitedTime() {
        #expect(Jump.of(.mediaTime(anchor: .blob(Self.segment1), startMs: 42_000, endMs: 43_000), recording: Self.none)
            == .media(blob: Self.segment1, offsetMs: 42_000))
    }

    @Test func everyOtherKindOpensItsDocument() {
        let others: [Locator] = [
            .docPath(blob: Self.blob, headingPath: ["1장"], blockIndex: 0),
            .sheetRange(blob: Self.blob, sheet: "Sheet1", a1: "A1:B2"),
            .webSnapshot(blob: Self.blob, url: "https://example.invalid/", anchor: nil),
            .lineRange(blob: Self.blob, startLine: 1, endLine: 2),
            .archiveMember(blob: Self.blob, member: ["a.txt"]),
            .document(blob: Self.blob),
            .unknown(kind: "hologram", members: ["kind": .string("hologram"), "blob": .string(Self.blob)]),
        ]

        for locator in others {
            #expect(Jump.of(locator, recording: Self.none) == .document(blob: Self.blob))
        }
        #expect(Jump.of(.unknown(kind: "somewhere", members: ["kind": .string("somewhere")]), recording: Self.none) == nil)
    }
}
