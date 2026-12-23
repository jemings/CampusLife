/// annotation_layer/annotation_layer: what one Device wrote by hand on one page of a PDF Blob (D12, #17). Its revision is
/// the pair drawingBlob and strokesBlob, named by the strokes. Pages count from 1.
public struct AnnotationLayer: Sendable, Hashable, Codable {
    public var id: String
    public var targetBlobSHA256: String
    public var pageNumber: Int64
    public var authorDeviceID: String
    public var rev: Int64
    public var drawingBlob: String
    public var strokesBlob: String
    /// False once everything was erased: such a layer does not hold its rendition open (Material.of).
    public var hasInk: Bool
    /// The layer this one is a sibling of, until the user resolves the two: a drawn one that is no sibling itself.
    public var conflictOf: String?
    /// The copy that goes on in this layer's place; this one is no longer drawn.
    public var adoptedBy: String?

    enum CodingKeys: String, CodingKey {
        case id, rev
        case targetBlobSHA256 = "target_blob_sha256"
        case pageNumber = "page_number"
        case authorDeviceID = "author_device_id"
        case drawingBlob = "drawing_blob"
        case strokesBlob = "strokes_blob"
        case hasInk = "has_ink"
        case conflictOf = "conflict_of"
        case adoptedBy = "adopted_by"
    }
}

/// The columns of a layer a client writes in layer.save.
public struct LayerRevision: Sendable, Hashable, Codable {
    public var id: String
    public var targetBlobSHA256: String
    public var pageNumber: Int64
    public var drawingBlob: String
    public var strokesBlob: String

    public init(id: String, targetBlobSHA256: String, pageNumber: Int64, drawingBlob: String, strokesBlob: String) {
        self.id = id
        self.targetBlobSHA256 = targetBlobSHA256
        self.pageNumber = pageNumber
        self.drawingBlob = drawingBlob
        self.strokesBlob = strokesBlob
    }

    enum CodingKeys: String, CodingKey {
        case id
        case targetBlobSHA256 = "target_blob_sha256"
        case pageNumber = "page_number"
        case drawingBlob = "drawing_blob"
        case strokesBlob = "strokes_blob"
    }
}
