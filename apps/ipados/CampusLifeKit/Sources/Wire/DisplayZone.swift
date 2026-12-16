import Foundation

/// The IANA zone a screen shows instants in (D11); the Hub keeps them in UTC.
public let displayZone = "Asia/Seoul"

extension Instant {
    /// The instant as every screen shows it to the minute: in the display zone, with the calendar's year (D11).
    public var displayed: String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: displayZone)
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: Double(millisecondsSinceEpoch) / 1000))
    }
}
