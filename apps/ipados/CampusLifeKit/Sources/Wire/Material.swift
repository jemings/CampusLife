/// What opens for an Attachment (#76 decision 1; HARNESS "material vector"): a Blob to show as a PDF, or why there is
/// none. Clients do not render Office or HWP files themselves; the Hub renders them to PDF (FILE-INGESTION §5).
public enum Material: Sendable, Hashable {
    /// The Attachment's own Blob: a PDF.
    case original(blob: String)
    /// The rendition of the Attachment's Blob that opens, kept as the JSON the Hub sent, and its content Blob.
    case rendition(artifact: [String: JSONValue], blob: String)
    /// A type the Hub renders, whose rendition is not here (yet). Why is #8's processing_summary, not this.
    case noRendition
    /// A type nothing here or on the Hub shows as a PDF: the original can only be saved.
    case unsupported
    /// The Hub has not said what the bytes are yet.
    case identifying

    public static let pdf = "application/pdf"

    /// The detected types a Hub converter renders to PDF (D31): the harness holds this set to the contract's
    /// fixtures/rendered_media_types, as the Python reference and the Android client are held, and the Hub's tests hold
    /// every render converter its default registry is given to the Python one.
    public static let renderedMediaTypes: Set<String> = [
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/msword",
        "application/vnd.ms-powerpoint",
        "application/vnd.ms-excel",
        "application/x-hwp",
        "application/hwp+zip",
    ]

    /// A PDF the Hub detected opens itself. Otherwise a rendition of the Attachment's Blob opens, whatever the type, since
    /// a newer Hub may render more: the current one of those a drawn layer has ink on, or of all when none is (#17 decision
    /// 14). `artifacts` and `layers` are the ones the app keeps, the Artifacts as the Hub sent them; an app that keeps no
    /// layers passes none, and then handwriting does not hold its rendition open. Without a rendition, an Attachment the Hub
    /// has not identified is `identifying` (a declared type is the sender's word, not the bytes), one of a type the Hub renders has `noRendition`, and any other is `unsupported`. Throws when the rendition that opens
    /// has no content Blob.
    public static func of(
        _ attachment: Attachment, artifacts: [[String: JSONValue]], layers: [AnnotationLayer]
    ) throws -> Material {
        let detected = attachment.detectedMime
        if detected == pdf { return .original(blob: attachment.blobSHA256) }
        if let rendition = renditionToOpen(artifacts, layers: layers, subjectRef: "blob:\(attachment.blobSHA256)") {
            guard case .string(let blob)? = rendition["content_blob"] else {
                throw WireFormatError("a rendition without its content_blob")
            }
            return .rendition(artifact: rendition, blob: blob)
        }
        guard let detected else { return .identifying }
        return renderedMediaTypes.contains(detected) ? .noRendition : .unsupported
    }

    private static func renditionToOpen(
        _ artifacts: [[String: JSONValue]], layers: [AnnotationLayer], subjectRef: String
    ) -> [String: JSONValue]? {
        let writtenOn = Set(layers.filter { $0.hasInk && $0.adoptedBy == nil }.map { JSONValue.string($0.targetBlobSHA256) })
        let withInk = artifacts.filter { artifact in artifact["content_blob"].map { writtenOn.contains($0) } ?? false }
        return currentArtifact(withInk, subjectRef: subjectRef, artifactType: "rendition")
            ?? currentArtifact(artifacts, subjectRef: subjectRef, artifactType: "rendition")
    }
}
