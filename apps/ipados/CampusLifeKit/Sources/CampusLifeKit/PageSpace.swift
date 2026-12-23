import Wire

/// A page of a PDF as it is displayed: the one place that turns PDF user space into the coordinates of strokes.v1 and back
/// (HARNESS "strokes.v1의 좌표와 점").
public struct PageSpace: Sendable, Hashable {
    /// A box of a PDF page in user space, origin bottom left. A PDF may name its two corners in either order.
    public struct Box: Sendable, Hashable {
        public let left, bottom, right, top: Double

        public init(_ x0: Double, _ y0: Double, _ x1: Double, _ y1: Double) {
            (left, right) = (min(x0, x1), max(x0, x1))
            (bottom, top) = (min(y0, y1), max(y0, y1))
        }

        var width: Double { right - left }
        var height: Double { top - bottom }
    }

    public struct Point: Sendable, Hashable {
        public var x: Double
        public var y: Double

        public init(x: Double, y: Double) {
            self.x = x
            self.y = y
        }
    }

    /// What of the page is displayed: its CropBox as far as its MediaBox goes.
    public let box: Box
    /// Clockwise: 0, 90, 180 or 270.
    public let rotation: Int64

    /// nil when nothing of the page is displayed, or it is turned by no quarter: such a page is not written on.
    public init?(mediaBox: Box, cropBox: Box?, rotate: Int64) {
        let crop = cropBox ?? mediaBox
        let (left, right) = (max(mediaBox.left, crop.left), min(mediaBox.right, crop.right))
        let (bottom, top) = (max(mediaBox.bottom, crop.bottom), min(mediaBox.top, crop.top))
        let sides = 0.nextUp...Strokes.longest
        guard rotate % 90 == 0, sides.contains(right - left), sides.contains(top - bottom) else { return nil }
        box = Box(left, bottom, right, top)
        rotation = (rotate % 360 + 360) % 360
    }

    public var pageBox: PageBox {
        rotation % 180 == 0
            ? PageBox(w: box.width, h: box.height, rotation: rotation)
            : PageBox(w: box.height, h: box.width, rotation: rotation)
    }

    /// The place of a point of PDF user space on the page as displayed, 0 to 1 from its top left corner.
    public func displayed(_ point: Point) -> Point {
        let u = (point.x - box.left) / box.width
        let v = (box.top - point.y) / box.height
        switch rotation {
        case 90: return mutated ? Point(x: v, y: 1 - u) : Point(x: 1 - v, y: u)
        case 180: return Point(x: 1 - u, y: 1 - v)
        case 270: return Point(x: v, y: 1 - u)
        default: return Point(x: u, y: v)
        }
    }

    /// The point of PDF user space at a place on the page as displayed.
    public func userSpace(_ place: Point) -> Point {
        let (u, v): (Double, Double) =
            switch rotation {
            case 90: (place.y, 1 - place.x)
            case 180: (1 - place.x, 1 - place.y)
            case 270: (1 - place.y, place.x)
            default: (place.x, place.y)
            }
        return Point(x: box.left + u * box.width, y: box.top - v * box.height)
    }
}
