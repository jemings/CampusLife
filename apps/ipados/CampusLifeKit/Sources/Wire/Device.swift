/// device/platform; a pairing device is android or ipados, windows_hub is the Hub's own row.
public enum Platform: String, Sendable, Hashable, Codable, CaseIterable {
    case android, ipados
    case windowsHub = "windows_hub"
}

/// device/pairing_offer: what the Hub's QR code holds.
public struct PairingOffer: Sendable, Hashable, Codable {
    public var hubURL: String
    public var hubID: String
    public var secret: String

    enum CodingKeys: String, CodingKey {
        case secret
        case hubURL = "hub_url"
        case hubID = "hub_id"
    }
}

/// device/pair_request: body of POST /v1/pair.
public struct PairRequest: Sendable, Hashable, Codable {
    public var secret: String
    public var platform: Platform
    public var deviceName: String
    public var appVersion: String

    enum CodingKeys: String, CodingKey {
        case secret, platform
        case deviceName = "device_name"
        case appVersion = "app_version"
    }
}

/// device/pair_response: the answer to a pair and to a token reissue.
public struct PairResponse: Sendable, Hashable, Codable {
    public var deviceID: String
    public var token: String

    enum CodingKeys: String, CodingKey {
        case token
        case deviceID = "device_id"
    }
}

/// device/status: the heartbeat a client sends.
public struct DeviceStatus: Sendable, Hashable, Codable {
    public var appVersion: String
    public var pendingUploadCount: Int64
    public var pendingMutationCount: Int64
    public var rejectedMutationCount: Int64
    public var lastSuccessfulSyncAt: Instant?
    public var lastError: String?
    public var retryAfter: Instant?
    public var cacheBytes: Int64?
    public var outboxBytes: Int64?

    enum CodingKeys: String, CodingKey {
        case appVersion = "app_version"
        case pendingUploadCount = "pending_upload_count"
        case pendingMutationCount = "pending_mutation_count"
        case rejectedMutationCount = "rejected_mutation_count"
        case lastSuccessfulSyncAt = "last_successful_sync_at"
        case lastError = "last_error"
        case retryAfter = "retry_after"
        case cacheBytes = "cache_bytes"
        case outboxBytes = "outbox_bytes"
    }
}
