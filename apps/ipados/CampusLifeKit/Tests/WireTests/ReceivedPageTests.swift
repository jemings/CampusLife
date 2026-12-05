import Foundation
import Testing
import Wire

struct ReceivedPageTests {
    static let hub = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
    static let epoch = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"

    func page(_ changes: String, extra: String = "") -> Data {
        Data(#"{"hub_id":"\#(Self.hub)","epoch":"\#(Self.epoch)",\#(extra)"changes":[\#(changes)],"next_since":9,"has_more":true}"#.utf8)
    }

    @Test func eachRowKeepsTheTextItCameInWithItsOrderEscapesSpacesAndNumbers() throws {
        let first = #"{ "z" : "é\n\"" , "a":[1.50, -0.0, 1e+16, 12345678901234567890], "id":{} }"#
        let second = #"{"title":"가","nested":{"data":{"x":"]}"}}}"#
        let received = try ReceivedPage(page(
            #"{"entity":"item","id":"a","rev":1,"deleted":false,"data":\#(first)},"#
                + #"{"data":\#(second),"entity":"note","id":"b","rev":2,"deleted":false}"#
        ))

        #expect(received.rowTexts.map { $0.map { Array($0.utf8) } } == [Array(first.utf8), Array(second.utf8)])
        #expect(received.page.changes.map(\.id) == ["a", "b"])
        #expect(received.page.nextSince == 9)
        #expect(received.page.hasMore)
    }

    @Test func aTombstoneAndANullDataHaveNoText() throws {
        let received = try ReceivedPage(page(
            #"{"entity":"item","id":"a","rev":1,"deleted":true},{"entity":"item","id":"b","rev":2,"deleted":true,"data":null}"#
        ))

        #expect(received.rowTexts == [nil, nil])
    }

    @Test func aMemberNamedChangesInsideAnotherMemberIsNotTheFeed() throws {
        let received = try ReceivedPage(page(
            #"{"entity":"item","id":"a","rev":1,"deleted":false,"data":{"changes":[1]}}"#,
            extra: #""later":{"changes":[{"data":{}}]},"#
        ))

        #expect(received.rowTexts == [#"{"changes":[1]}"#])
    }

    @Test func aMemberNameWrittenWithEscapesIsReadAsTheDecoderReadsIt() throws {
        let received = try ReceivedPage(page(#"{"entity":"item","id":"a","rev":1,"deleted":false,"\u0064ata":{"x":1}}"#))

        #expect(received.rowTexts == [#"{"x":1}"#])
    }

    @Test func aPageWhoseTextDoesNotMatchItsDecodingIsRefused() {
        let twice = Data(#"{"hub_id":"\#(Self.hub)","epoch":"\#(Self.epoch)","changes":[],"changes":[],"next_since":0,"has_more":false}"#.utf8)
        #expect(throws: (any Error).self) { try ReceivedPage(twice) }
        #expect(throws: (any Error).self) {
            try ReceivedPage(self.page(#"{"entity":"item","id":"a","rev":1,"deleted":false,"data":{},"data":{}}"#))
        }
        #expect(throws: (any Error).self) { try ReceivedPage(Data("{}".utf8)) }
    }
}

struct UUIDTests {
    @Test func isUUIDTakesALowercaseUUIDv4AndNothingAroundIt() {
        #expect(isUUID("0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"))
        #expect(!isUUID("0D9C8B7A-6F5E-4D3C-8B2A-1F0E9D8C7B6A"))
        #expect(!isUUID("0d9c8b7a-6f5e-1d3c-8b2a-1f0e9d8c7b6a"))
        #expect(!isUUID("0d9c8b7a-6f5e-4d3c-7b2a-1f0e9d8c7b6a"))
        #expect(!isUUID("0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a\n"))
        #expect(!isUUID("0d9c8b7a+6f5e-4d3c-8b2a-1f0e9d8c7b6a"))
        #expect(!isUUID("0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6g"))
        #expect(!isUUID("not-a-uuid"))
    }
}
