/// The IANA zone a screen shows instants in (D11); the Hub keeps them in UTC.
public let displayZone = "Asia/Seoul"

extension Instant {
    /// Stub: to be shown in the display zone.
    public var displayed: String { description }
}
