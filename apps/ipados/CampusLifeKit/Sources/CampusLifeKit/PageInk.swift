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
    /// How many of layers are another Device's, which this one can go on in.
    public let others: Int
    /// How many layers wait beside another for the user's choice; they are drawn one over the other until then.
    public let conflicts: Int
    /// How many refused saves the page has. They are in no layer.
    public let refused: Int
    /// How many of layers are this device's and not own: it can go on in one of them instead (Handwriting.pick).
    public var pickable = 0
}

/// A layer as the user is asked about it (#17 PR6b).
public struct InkSide: Sendable, Hashable, Identifiable {
    public let layer: Handwriting.Layer
    /// nil when all of it was erased.
    public let look: PageInk.Look?
    /// When the Hub first drew these strokes; nil when none of its drawings is here. Nothing tells when they were written: a
    /// Device may have been offline, and a restored Hub draws them again.
    public let drawnAt: Instant?

    public var id: String { layer.id }
}

/// Two layers of which the user keeps both or one.
public struct InkConflict: Sendable, Hashable {
    public let sibling: InkSide
    public let original: InkSide
    /// The user chose between these before, and the Hub changed nothing, as one of them had changed by then.
    public let isAskedAgain: Bool
}

/// What the user can do about the handwriting of a page.
public struct InkMatters: Sendable, Hashable {
    /// The one to be asked about now: a choice may change the others.
    public let conflict: InkConflict?
    public let conflicts: Int
    /// The user may not choose yet (Handwriting.Chosen.isAhead).
    public let isAhead: Bool
    /// The layers of other Devices that this one can go on in.
    public let others: [InkSide]
    public let refused: [Handwriting.Refused]
    /// This device's layers, when there is more than one to go on in, and the id of the one it goes on in now.
    public let own: [InkSide]
    public let goesOnIn: String?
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
    func pageInk(of shown: Handwriting.Shown, on page: InkPage, open: OpenCanvas?, file: (String) -> URL?) throws -> PageInk {
        let layers = try shown.layers.compactMap { layer in try look(of: layer, has: { file($0) != nil }).map { PageInk.Layer(id: layer.id, look: $0) } }
        let theirs = Set(shown.layers.filter { !$0.isOwn }.map(\.id))
        var own = shown.own
        if let open {
            let same = shown.layers.filter { $0.isOwn && $0.strokes == open.at?.strokes }.map(\.id)
            own = same.first { $0 == open.at?.layerID } ?? same.first
        }
        let others = layers.filter { theirs.contains($0.id) }.count
        let drawn = Set(layers.map(\.id))
        let pickable = shown.layers.filter { $0.isOwn && $0.id != own && drawn.contains($0.id) && !isErased($0, file: file) }
        return PageInk(
            layers: layers, own: own, others: others, conflicts: shown.conflicts.count, refused: shown.refused.count,
            pickable: pickable.count
        )
    }

    /// Whether the strokes here of layer hold none; what the Hub says of it look knows.
    private func isErased(_ layer: Handwriting.Layer, file: (String) -> URL?) -> Bool {
        file(layer.strokes).flatMap { try? Data(contentsOf: $0) }.map(Strokes.isErased) == true
    }

    /// What is drawn of layer; nil when all of it was erased.
    private func look(of layer: Handwriting.Layer, has: (String) -> Bool) throws -> PageInk.Look? {
        if layer.isOwn && has(layer.drawing) { return .drawing(layer.drawing) }
        if try cachedLayers(on: layer.page).contains(where: { $0.id == layer.id && $0.strokesBlob == layer.strokes && !$0.hasInk }) { return nil }
        guard case .string(let overlay)? = currentArtifact(try overlays(of: layer), subjectRef: "blob:\(layer.strokes)", artifactType: "overlay")?["content_blob"]
        else { return .notDrawn }
        return .overlay(overlay)
    }

    private func overlays(of layer: Handwriting.Layer) throws -> [[String: JSONValue]] {
        try cached(entity: EntityName.artifact.rawValue, holding: "blob:\(layer.strokes)").compactMap { try? jsonValue([String: JSONValue].self, from: $0.data) }
            .filter { $0["subject_ref"] == .string("blob:\(layer.strokes)") && $0["artifact_type"] == .string("overlay") }
    }

    func matters(of shown: Handwriting.Shown, file: (String) -> URL?) throws -> InkMatters {
        func side(_ layer: Handwriting.Layer) throws -> InkSide {
            let drawn = try overlays(of: layer).compactMap { overlay -> Instant? in
                if case .string(let at)? = overlay["created_at"] { try? Instant(parsing: at) } else { nil }
            }
            var look = try look(of: layer) { file($0) != nil }
            if case .drawing? = look, isErased(layer, file: file) { look = nil }
            return InkSide(layer: layer, look: look, drawnAt: drawn.min())
        }
        let conflict = try shown.conflicts.first.map { sibling, original in
            let isAskedAgain = try inkRows(in: [.settled]).contains { row in
                guard row.op == layerResolve, case .resolveLayer(let chosen)? = try? jsonValue(Mutation.self, from: row.body) else { return false }
                return chosen.siblingID == sibling.id && chosen.originalID == original.id
            }
            return InkConflict(sibling: try side(sibling), original: try side(original), isAskedAgain: isAskedAgain)
        }
        // One erased is of no use to go on in, but the user is told that the pen is there.
        let own = try shown.layers.filter(\.isOwn).map(side).filter { $0.look != nil || $0.id == shown.own }
        return InkMatters(
            conflict: conflict, conflicts: shown.conflicts.count, isAhead: shown.isAhead,
            others: try shown.layers.filter { !$0.isOwn }.map(side).filter { $0.look != nil },
            refused: shown.refused, own: own.count > 1 ? own : [], goesOnIn: shown.own
        )
    }
}
