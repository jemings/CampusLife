/// device/platform; a pairing device is android or ipados, windows_hub is the Hub's own row.
public enum Platform: String, Sendable, Hashable, Codable, CaseIterable {
    case android, ipados
    case windowsHub = "windows_hub"
}

/// device/pairing_offer: what the Hub's QR code holds.
public struct PairingOffer: Sendable, Hashable, Codable, CustomStringConvertible {
    public var hubURL: String
    public var hubID: String
    public var secret: String

    public init(hubURL: String, hubID: String, secret: String) {
        self.hubURL = hubURL
        self.hubID = hubID
        self.secret = secret
    }

    public var description: String { "PairingOffer(hubURL: \(hubURL), hubID: \(hubID))" }

    enum CodingKeys: String, CodingKey {
        case secret
        case hubURL = "hub_url"
        case hubID = "hub_id"
    }
}

/// device/pair_request: body of POST /v1/pair.
public struct PairRequest: Sendable, Hashable, Codable, CustomStringConvertible {
    public var secret: String
    public var platform: Platform
    public var deviceName: String
    public var appVersion: String

    public init(secret: String, platform: Platform, deviceName: String, appVersion: String) {
        self.secret = secret
        self.platform = platform
        self.deviceName = deviceName
        self.appVersion = appVersion
    }

    public var description: String {
        "PairRequest(platform: \(platform), deviceName: \(deviceName), appVersion: \(appVersion))"
    }

    enum CodingKeys: String, CodingKey {
        case secret, platform
        case deviceName = "device_name"
        case appVersion = "app_version"
    }
}

/// device/pair_response: the answer to a pair and to a token reissue.
public struct PairResponse: Sendable, Hashable, Codable, CustomStringConvertible {
    public var deviceID: String
    public var token: String

    public var description: String { "PairResponse(deviceID: \(deviceID))" }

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

    public init(
        appVersion: String, pendingUploadCount: Int64, pendingMutationCount: Int64, rejectedMutationCount: Int64,
        lastSuccessfulSyncAt: Instant? = nil, lastError: String? = nil, retryAfter: Instant? = nil,
        cacheBytes: Int64? = nil, outboxBytes: Int64? = nil
    ) {
        self.appVersion = appVersion
        self.pendingUploadCount = pendingUploadCount
        self.pendingMutationCount = pendingMutationCount
        self.rejectedMutationCount = rejectedMutationCount
        self.lastSuccessfulSyncAt = lastSuccessfulSyncAt
        self.lastError = lastError
        self.retryAfter = retryAfter
        self.cacheBytes = cacheBytes
        self.outboxBytes = outboxBytes
    }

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
