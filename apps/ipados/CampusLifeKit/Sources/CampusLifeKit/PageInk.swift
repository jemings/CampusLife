import Foundation
import Wire

/// What a page draws of its handwriting, read from this device alone (#17 decision 9): the layers in the order they lie, the
/// last on top.
public struct PageInk: Sendable, Hashable {
    public enum Look: Sendable, Hashable {
        /// This device's own, from the PencilKit drawing it keeps.
        case drawing(String)
        /// Any other, from the PDF the Hub drew of its strokes.
        case overlay(String)
        /// It has ink and the Hub has sent no overlay of it: not drawn yet, or it could not be.
        case notDrawn
    }

    public struct Layer: Sendable, Hashable, Identifiable {
        public let id: String
        public let look: Look
    }

    public let layers: [Layer]
    /// The layer this device goes on in, which an open canvas draws in its place. Another of its own is drawn beside the
    /// canvas, as one with a stroke that came late (InkDesk).
    public let own: String?
    /// How many layers wait beside another for the user's choice; they are drawn one over the other until then.
    public let conflicts: Int
    /// How many refused saves the page has. They are in no layer.
    public let refused: Int
}

/// Where a canvas starts: what it goes on from, and the PencilKit drawing to put in it; nil of both on a page this device
/// has not written on.
public enum InkStart: Sendable, Hashable {
    case ready(Handwriting.Canvas?, drawing: Data?)
    /// The strokes hold what this app does not know: they are drawn, and not written on.
    case newer
    /// The files of this device's own layer are not here, and did not come.
    case unavailable(MaterialFiles.Reason)
}

extension StoreDatabase {
    func pageInk(of shown: Handwriting.Shown, on page: InkPage, open: OpenCanvas?, has: (String) -> Bool) throws -> PageInk {
        let inked = Dictionary(try cachedLayers(on: page).map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
        let layers = try shown.layers.compactMap { layer -> PageInk.Layer? in
            if layer.isOwn && has(layer.drawing) { return PageInk.Layer(id: layer.id, look: .drawing(layer.drawing)) }
            if let sent = inked[layer.id], sent.strokesBlob == layer.strokes, !sent.hasInk { return nil }
            let subject = "blob:\(layer.strokes)"
            let overlays = try cached(entity: EntityName.artifact.rawValue, holding: subject).compactMap { try? jsonValue([String: JSONValue].self, from: $0.data) }
            guard case .string(let overlay)? = currentArtifact(overlays, subjectRef: subject, artifactType: "overlay")?["content_blob"]
            else { return PageInk.Layer(id: layer.id, look: .notDrawn) }
            return PageInk.Layer(id: layer.id, look: .overlay(overlay))
        }
        var own = shown.canvas?.layerID
        if let open {
            let same = shown.layers.filter { $0.isOwn && $0.strokes == open.at?.strokes }.map(\.id)
            own = same.first { $0 == open.at?.layerID } ?? same.first
        }
        return PageInk(layers: layers, own: own, conflicts: shown.conflicts.count, refused: shown.refused.count)
    }
}
