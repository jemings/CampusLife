import Foundation
import Wire

/// What the pairing screen takes from a scanned QR code or from what the user typed (device/pairing_offer), as
/// Android's link/PairingInput.kt.
public enum PairingInput {
    /// The offer text holds, or nil when it is not a device/pairing_offer, as any other QR code is not.
    public static func offer(_ text: String) -> PairingOffer? {
        guard case .object(let members)? = try? WireJSON.decode(JSONValue.self, from: Data(text.utf8)),
            case .string(let hubURL)? = members["hub_url"], isHubURL(hubURL),
            case .string(let hubID)? = members["hub_id"], isUUID(hubID),
            case .string(let secret)? = members["secret"], isSecret(secret)
        else {
            return nil
        }
        return PairingOffer(hubURL: hubURL, hubID: hubID, secret: secret)
    }

    /// The secret a manual code carries: spaces and '-' dropped, lowercased; nil unless 32 hex digits remain.
    public static func secret(_ code: String) -> String? {
        let kept = String(code.filter { !$0.isWhitespace && $0 != "-" }).lowercased()
        return isSecret(kept) ? kept : nil
    }

    /// A typed Hub address, with https:// added when left out and a trailing '/' dropped; nil unless it is a hub_url.
    public static func hubURL(_ text: String) -> URL? {
        var typed = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if typed.hasSuffix("/") {
            typed.removeLast()
        }
        let url = typed.contains("://") ? typed : "https://\(typed)"
        return isHubURL(url) ? URL(string: url) : nil
    }

    /// The device_name the Hub lists: name in NFC as one line of at most 64 characters, or "iPad" when nothing is left.
    /// NFC again after the line is kept, as a character dropped between a letter and its mark leaves them apart.
    public static func deviceName(_ name: String?) -> String {
        var line = String.UnicodeScalarView()
        line.append(contentsOf: nfc(name ?? "").unicodeScalars.filter { scalar in
            !offLine.contains { $0.contains(scalar.value) }
        })
        let trimmed = nfc(String(line)).trimmingCharacters(in: .whitespacesAndNewlines)
        var kept = String.UnicodeScalarView()
        kept.append(contentsOf: trimmed.unicodeScalars.prefix(nameLength))
        let name = String(kept).trimmingCharacters(in: .whitespacesAndNewlines)
        return name.isEmpty ? "iPad" : name
    }

    private static func isHubURL(_ text: String) -> Bool {
        text.utf8.count <= hubURLLength && matches(text, hubURLPattern)
    }

    private static func isSecret(_ text: String) -> Bool {
        matches(text, "^[0-9a-f]{32}$")
    }

    /// The whole text, compared as Unicode scalars: a letter with a combining mark is two, and matches no ASCII class.
    private static func matches(_ text: String, _ pattern: String) -> Bool {
        guard let regex = try? Regex(pattern).matchingSemantics(.unicodeScalar) else { return false }
        return (try? regex.wholeMatch(in: text)) != nil
    }

    /// device/pairing_offer hub_url.
    private static let hubURLPattern =
        "^https://[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*"
        + "(:(6553[0-5]|655[0-2][0-9]|65[0-4][0-9]{2}|6[0-4][0-9]{3}|[1-5][0-9]{4}|[1-9][0-9]{0,3}))?$"
    private static let hubURLLength = 267

    /// What device/pair_request one_line leaves out.
    private static let offLine: [ClosedRange<UInt32>] = [0x00...0x1f, 0x7f...0x9f, 0x2028...0x202e, 0x2066...0x2069]
    private static let nameLength = 64
}

/// The address and the code typed in one window, kept there while it shows another section and gone once they paired.
public struct PairingDraft: Sendable, Equatable {
    public var hubURL = "" { didSet { if hubURL != oldValue { changed() } } }
    public var code = "" { didSet { if code != oldValue { changed() } } }
    /// "연결" was pressed on them as they are.
    public var sent = false
    /// Something was typed, cleared again or not, since the focus left them empty. Kept here, not in the view, which is made again as the window comes back
    /// to it.
    private var wasTyped = false

    public init() {}

    public var isEmpty: Bool { hubURL.isEmpty && code.isEmpty }

    /// Whether the window stays with it, given whether one of its fields is focused: cleared, it is being typed again there.
    public func isTyped(focused: Bool) -> Bool { !isEmpty || wasTyped && focused }

    /// The focus left one of its fields: left empty, nothing is being typed there.
    public mutating func left() {
        if isEmpty { wasTyped = false }
    }

    private mutating func changed() {
        sent = false
        wasTyped = true
    }
}
