import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// Recording.place is the Hub's evidence._on_segment (#8 decision 22, #16 PR8d decision 4). The expected places are
/// the Hub's own, computed by packages/api-contracts timeline.segment_at on this timeline (three segments, opened at 0,
/// 300 000 and 600 000 ms) with some segments purged: 20 cases, of which the rule before PR8d placed 15 elsewhere.
struct RecordingPlaceTests {
    static let timeline = try! WireJSON.decode(Timeline.self, from: Data("""
        {"boot_id": "b", "anchors": [{"wall_ms": 1772411400000, "mono_ns": 1000000000000}], "events": [
          {"type": "start", "mono_ns": 1000000000000, "media_pos_ms": 0},
          {"type": "segment_close", "mono_ns": 1300000000000, "media_pos_ms": 300000},
          {"type": "segment_open", "mono_ns": 1300000000000, "media_pos_ms": 300000},
          {"type": "segment_close", "mono_ns": 1600000000000, "media_pos_ms": 600000},
          {"type": "segment_open", "mono_ns": 1600000000000, "media_pos_ms": 600000},
          {"type": "stop", "mono_ns": 1700000000000, "media_pos_ms": 700000},
          {"type": "segment_close", "mono_ns": 1700000000000, "media_pos_ms": 700000}
        ]}
        """.utf8))

    /// The Blob of segment seq.
    static func blob(_ seq: Int64) -> String {
        String(repeating: String(seq), count: 64)
    }

    struct Case: Sendable, CustomTestStringConvertible {
        let name: String
        let timeline: Timeline?
        let held: [Int64]
        let ms: Int64
        /// The Hub's place: the segment's seq and the offset in it; nil when it cannot place the time.
        let expected: (seq: Int64, offsetMs: Int64)?

        var testDescription: String { "\(name) ms=\(ms)" }
    }

    static let hub: [Case] = {
        let t = timeline
        let rows: [(String, Timeline?, [Int64], [(Int64, Int64)?])] = [
            ("all held", t, [0, 1, 2], [(0, 100_000), (1, 0), (1, 150_000), (2, 50_000)]),
            ("seq1 purged", t, [0, 2], [(0, 100_000), nil, nil, (2, 50_000)]),
            ("seq0 purged", t, [1, 2], [nil, (1, 0), (1, 150_000), (2, 50_000)]),
            ("only seq2", t, [2], [nil, nil, nil, (2, 50_000)]),
            ("no timeline", nil, [0, 1], [nil, nil, nil, nil]),
        ]
        return rows.flatMap { name, timeline, held, places in
            zip([100_000, 300_000, 450_000, 650_000] as [Int64], places).map { ms, place in
                Case(name: name, timeline: timeline, held: held, ms: ms, expected: place.map { (seq: $0.0, offsetMs: $0.1) })
            }
        }
    }()

    @Test(arguments: hub)
    func placesAsTheHubDoes(_ place: Case) {
        let recording = Recording(
            timeline: place.timeline, segments: Dictionary(uniqueKeysWithValues: place.held.map { ($0, Self.blob($0)) })
        )

        #expect(recording.place(place.ms) == place.expected.map { .media(blob: Self.blob($0.seq), offsetMs: $0.offsetMs) })
    }

    @Test func theTwentyHubCasesAreAllHere() {
        #expect(Self.hub.count == 20)
    }

    @Test func aRecordingCountsAsManySegmentsAsItsLastSeqHeldMakes() {
        // Four segments held, the timeline opens three: the Hub cannot place any time on it.
        let four = Recording(timeline: Self.timeline, segments: [0: Self.blob(0), 1: Self.blob(1), 2: Self.blob(2), 3: Self.blob(3)])
        #expect(four.place(100_000) == nil)
        // Only the first held: one segment, the timeline opens three, so no place either.
        let first = Recording(timeline: Self.timeline, segments: [0: Self.blob(0)])
        #expect(first.place(100_000) == nil)
    }

    @Test func aTimeBeforeTheRecordingOrWithoutASegmentHasNoPlace() {
        let all = Recording(timeline: Self.timeline, segments: [0: Self.blob(0), 1: Self.blob(1), 2: Self.blob(2)])
        #expect(all.place(-1) == nil)
        #expect(all.place(0) == .media(blob: Self.blob(0), offsetMs: 0))
        #expect(Recording(timeline: Self.timeline, segments: [:]).place(100_000) == nil)
    }
}
