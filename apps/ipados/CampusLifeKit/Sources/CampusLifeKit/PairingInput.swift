import Foundation
import Wire

/// What the pairing screen takes from a scanned QR code or from what the user typed (device/pairing_offer), as
/// Android's link/PairingInput.kt.
public enum PairingInput {
    /// The offer text holds, or nil when it is not a device/pairing_offer, as any other QR code is not.
    public static func offer(_ text: String) -> PairingOffer? {
        nil
    }

    /// The secret a manual code carries: spaces and '-' dropped, lowercased; nil unless 32 hex digits remain.
    public static func secret(_ code: String) -> String? {
        nil
    }

    /// A typed Hub address, with https:// added when left out and a trailing '/' dropped; nil unless it is a hub_url.
    public static func hubURL(_ text: String) -> URL? {
        nil
    }

    /// The device_name the Hub lists: name in NFC as one line of at most 64 characters, or "iPad" when nothing is left.
    /// NFC again after the line is kept, as a character dropped between a letter and its mark leaves them apart.
    public static func deviceName(_ name: String?) -> String {
        ""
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
