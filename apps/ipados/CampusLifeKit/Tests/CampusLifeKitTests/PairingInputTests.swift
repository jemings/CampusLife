import Foundation
import Testing
import Wire

@testable import CampusLifeKit

/// What the pairing screen takes from a QR code or a typed code, case for case with Android's PairingInputTest.
struct PairingInputTests {
    static let secret = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    /// One scalar that UTF-16 writes as two units.
    static let phone = "\u{1F4F1}"

    @Test func aHubURLOfAtMost267CharactersIsAnOfferAndALongerOneIsNot() {
        let host = [String](repeating: String(repeating: "a", count: 63), count: 3).joined(separator: ".")
            + "." + String(repeating: "a", count: 61)
        let id = "6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b"
        func offer(_ url: String) -> String { #"{"hub_url":"\#(url)","hub_id":"\#(id)","secret":"\#(Self.secret)"}"# }
        let longest = "https://\(host):65535"

        #expect(longest.utf8.count == 267)
        #expect(PairingInput.offer(offer(longest)) == PairingOffer(hubURL: longest, hubID: id, secret: Self.secret))
        #expect(PairingInput.offer(offer("https://\(host)a:65535")) == nil)
    }

    @Test func everyValidAndForwardOfferFixtureIsAnOffer() throws {
        let offers = try Self.offers("valid") + Self.offers("forward")
        #expect(offers.count >= 4)

        for file in offers {
            let text = String(decoding: try Data(contentsOf: file), as: UTF8.self)
            guard case .object(let members) = try WireJSON.decode(JSONValue.self, from: Data(text.utf8)),
                case .string(let hubURL)? = members["hub_url"], case .string(let hubID)? = members["hub_id"],
                case .string(let secret)? = members["secret"]
            else {
                Issue.record("\(file.lastPathComponent) is not an offer object")
                continue
            }
            #expect(PairingInput.offer(text) == PairingOffer(hubURL: hubURL, hubID: hubID, secret: secret), "\(file.lastPathComponent)")
        }
    }

    @Test func noInvalidOfferFixtureIsAnOffer() throws {
        let offers = try Self.offers("invalid")
        #expect(offers.count >= 13)

        for file in offers {
            #expect(PairingInput.offer(String(decoding: try Data(contentsOf: file), as: UTF8.self)) == nil, "\(file.lastPathComponent)")
        }
    }

    @Test func aQRCodeOfAnythingElseIsNoOffer() {
        let texts = [
            "https://example.invalid/menu",
            "[]",
            "\"text\"",
            "",
            #"{"hub_url":"https://hub.example.invalid","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b"}"#,
            #"{"hub_url":"https://hub.example.invalid","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b","secret":7}"#,
            #"{"hub_url":"https://\#(String(repeating: "a", count: 260)).invalid","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b","secret":"\#(Self.secret)"}"#,
            #"{"hub_url":"https://hub.example.invalid\n","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b","secret":"\#(Self.secret)"}"#,
            #"{"hub_url":"https://hub.example.invalid","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b","secret":"\#(Self.secret)\n"}"#,
        ]

        for text in texts {
            #expect(PairingInput.offer(text) == nil, "\(text)")
        }
    }

    @Test func anOfferKeepsItsMembersAsWritten() {
        let text = #"{"hub_url":"https://hub.example.invalid:8443","hub_id":"6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b","secret":"\#(Self.secret)","x":1}"#

        #expect(PairingInput.offer(text) == PairingOffer(
            hubURL: "https://hub.example.invalid:8443", hubID: "6f1c2b3a-4d5e-4f60-8a7b-9c0d1e2f3a4b", secret: Self.secret
        ))
    }

    @Test func aTypedCodeDropsSpacesAndHyphensAndIsLowercased() {
        #expect(PairingInput.secret("aaaa-AAAA-aaaa-AAAA aaaa-aaaa-AAAA-aaaa") == Self.secret)
        #expect(PairingInput.secret("  \(Self.secret)\n") == Self.secret)
        #expect(PairingInput.secret("0123 4567 89ab cdef 0123 4567 89AB CDEF") == "0123456789abcdef0123456789abcdef")
    }

    @Test func aTypedCodeThatIsNotThirtyTwoHexDigitsIsNoSecret() {
        let codes = [
            "", "0123-4567", Self.secret + "0", String(Self.secret.dropLast()) + "g",
            "aaaa_aaaa_aaaa_aaaa_aaaa_aaaa_aaaa_aaaa", String(Self.secret.dropLast()) + "\u{FF41}",
        ]

        for code in codes {
            #expect(PairingInput.secret(code) == nil, "\(code)")
        }
    }

    @Test func aTypedAddressIsTheHubsOriginOverHTTPS() {
        #expect(PairingInput.hubURL("laptop.tailnet.ts.net") == URL(string: "https://laptop.tailnet.ts.net"))
        #expect(PairingInput.hubURL(" https://Laptop.Tailnet.ts.net:8443/ ") == URL(string: "https://laptop.tailnet.ts.net:8443"))
    }

    @Test func aTypedAddressThatIsNotAHubsOriginIsRefused() {
        let typed = [
            "",
            "http://laptop.tailnet.ts.net",
            "https://laptop.tailnet.ts.net/v1",
            "https://laptop.tailnet.ts.net?x=1",
            "https://user@laptop.tailnet.ts.net",
            "https://laptop.tailnet.ts.net:0",
            "https://laptop.tailnet.ts.net:65536",
            "https://lap_top.tailnet.ts.net",
            "https://laptop.tailnet.ts.net//",
        ]

        for text in typed {
            #expect(PairingInput.hubURL(text) == nil, "\(text)")
        }
    }

    @Test func aDeviceNameIsOneLineOfAtMostSixtyFourCharacters() {
        #expect(PairingInput.deviceName("iPad Pro 13") == "iPad Pro 13")
        #expect(PairingInput.deviceName("iPad\n\u{202E}Pro\u{7} 13") == "iPadPro 13")
        #expect(PairingInput.deviceName(String(repeating: "가", count: 70)) == String(repeating: "가", count: 64))
        #expect(PairingInput.deviceName(String(repeating: Self.phone, count: 65)) == String(repeating: Self.phone, count: 64))
        #expect(PairingInput.deviceName("\u{1}\u{2028}") == "iPad")
        #expect(PairingInput.deviceName(nil) == "iPad")
        #expect(PairingInput.deviceName("  \u{2066}지민의 iPad\u{2069}  ") == "지민의 iPad")
    }

    @Test func aDeviceNameGoesInNFCAsTheHubRefusesAnyOtherForm() {
        let decomposed = "지민의 아이패드".decomposedStringWithCanonicalMapping
        #expect(Array(PairingInput.deviceName(decomposed).unicodeScalars) == Array("지민의 아이패드".unicodeScalars))
        let long = String(repeating: "가", count: 70).decomposedStringWithCanonicalMapping
        #expect(Array(PairingInput.deviceName(long).unicodeScalars) == Array(String(repeating: "가", count: 64).unicodeScalars))
        #expect(Array(PairingInput.deviceName("cafe\u{202E}\u{301}").unicodeScalars) == Array("caf\u{E9}".unicodeScalars))
    }

    /// #176: a reminder took the window from the address cleared to be typed again. The view that shows the draft is made
    /// again each time the window comes back to it, and a text may go in one change, so the draft knows that it was typed.
    @Test(arguments: [\PairingDraft.hubURL, \PairingDraft.code] as [WritableKeyPath<PairingDraft, String> & Sendable])
    func aDraftClearedAtOnceIsTypedWhileItsFieldIsFocused(_ field: WritableKeyPath<PairingDraft, String> & Sendable) {
        var draft = PairingDraft()
        draft[keyPath: field] = "other-hub.invalid"
        #expect(draft.isTyped(focused: false))

        draft[keyPath: field] = ""
        #expect(draft.isTyped(focused: true))
        #expect(!draft.isTyped(focused: false))
    }

    /// A field entered is not one typed in, though it writes back what it shows.
    @Test func aDraftNobodyTypedInHoldsNoWindow() {
        var draft = PairingDraft()
        draft.hubURL = ""
        draft.code = ""
        draft.sent = true
        #expect(!draft.isTyped(focused: true))
    }

    /// The field left empty, nothing is being typed there: entered again, it holds no window until something is.
    @Test func aFieldLeftEmptyHoldsNoWindowAsItIsEnteredAgain() {
        var draft = PairingDraft()
        draft.hubURL = "hub"
        draft.left()
        draft.hubURL = ""
        #expect(draft.isTyped(focused: true))

        draft.left()
        #expect(!draft.isTyped(focused: true))
        draft.code = "a"
        draft.code = ""
        #expect(draft.isTyped(focused: true))
    }

    /// What is typed after "연결" was not sent, so it stays as that one pairs.
    @Test(arguments: [\PairingDraft.hubURL, \PairingDraft.code] as [WritableKeyPath<PairingDraft, String> & Sendable])
    func aDraftChangedAfterItWasSentIsNotTheOneSent(_ field: WritableKeyPath<PairingDraft, String> & Sendable) {
        var draft = PairingDraft()
        draft[keyPath: field] = "a"
        draft.sent = true
        draft[keyPath: field] = "a"
        #expect(draft.sent)

        draft[keyPath: field] = "ab"
        #expect(!draft.sent)
    }

    static func offers(_ kind: String) throws -> [URL] {
        let directory = ContractFixturesTests.fixturesRoot.appending(path: "\(kind)/device/pairing_offer", directoryHint: .isDirectory)
        return try FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "json" && !$0.lastPathComponent.hasSuffix(".expect.json") }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
    }
}
