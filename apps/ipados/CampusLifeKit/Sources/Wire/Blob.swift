/// blob/upload_request: opens an upload session for one Blob (D7).
public struct UploadRequest: Sendable, Hashable, Codable {
    public var sha256: String
    public var size: Int64

    public init(sha256: String, size: Int64) {
        self.sha256 = sha256
        self.size = size
    }
}

/// blob/upload_session: the chunks the Hub already has; chunk i is bytes [i*chunk_size, min((i+1)*chunk_size, size)).
public struct UploadSession: Sendable, Hashable, Codable {
    public var sha256: String
    public var size: Int64
    public var chunkSize: Int64
    public var received: [Int64]

    public init(sha256: String, size: Int64, chunkSize: Int64, received: [Int64]) {
        self.sha256 = sha256
        self.size = size
        self.chunkSize = chunkSize
        self.received = received
    }

    enum CodingKeys: String, CodingKey {
        case sha256, size, received
        case chunkSize = "chunk_size"
    }
}

/// blob/stored: a finalized Blob.
public struct StoredBlob: Sendable, Hashable, Codable {
    public var sha256: String
    public var size: Int64
}
