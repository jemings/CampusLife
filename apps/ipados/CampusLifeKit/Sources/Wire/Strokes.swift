/// annotation_layer/strokes (strokes.v1): the file a layer's strokes_blob holds. Coordinates are fractions of the page as
/// displayed, its box and rotation applied, origin top left, and may lie outside it (D12, D42).
public struct Strokes: Sendable, Hashable, Codable {
    public var v: Int64
    public var pageBox: PageBox
    /// In the order drawn; empty when everything was erased.
    public var strokes: [Stroke]

    public init(pageBox: PageBox, strokes: [Stroke]) {
        v = 1
        self.pageBox = pageBox
        self.strokes = strokes
    }

    enum CodingKeys: String, CodingKey {
        case v, strokes
        case pageBox = "page_box"
    }
}

/// The size in points (1/72 inch) the page is displayed at, and the clockwise rotation that size already has.
public struct PageBox: Sendable, Hashable, Codable {
    public var w: Double
    public var h: Double
    public var rotation: Int64

    public init(w: Double, h: Double, rotation: Int64) {
        self.w = w
        self.h = h
        self.rotation = rotation
    }
}

public struct Stroke: Sendable, Hashable, Codable {
    public var ink: Ink
    /// #rrggbbaa in sRGB, as it looks in light mode.
    public var color: String
    /// In points of the PageBox, for the points that have none of their own.
    public var width: Double
    /// Points on the curve, joined by straight segments; one point is a dot.
    public var points: [StrokePoint]

    public init(ink: Ink, color: String, width: Double, points: [StrokePoint]) {
        self.ink = ink
        self.color = color
        self.width = width
        self.points = points
    }
}

public struct StrokePoint: Sendable, Hashable, Codable {
    public var x: Double
    public var y: Double
    /// In place of the stroke's.
    public var width: Double?
    /// How much of the color's own alpha is left here: all of it when absent.
    public var opacity: Double?

    public init(x: Double, y: Double, width: Double? = nil, opacity: Double? = nil) {
        self.x = x
        self.y = y
        self.width = width
        self.opacity = opacity
    }
}
