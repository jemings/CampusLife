import CampusLifeKit
import PencilKit
import UIKit
import Wire

/// The one place that turns PencilKit's drawing into strokes.v1 and handwriting into pictures (#17, HARNESS "strokes.v1의
/// 좌표와 점"). A canvas counts in points of the page's PageBox, from the top left of the page as displayed.
enum PencilInk {
    /// How far apart the points sampled from a curve are, in points of the page.
    static let spacing: CGFloat = 2

    /// The strokes of drawing as strokes.v1: points on the curve, not PencilKit's control points.
    static func strokes(of drawing: PKDrawing, on box: PageBox) -> Strokes {
        Strokes(pageBox: box, strokes: drawing.strokes.flatMap { stroke -> [Stroke] in
            let path = stroke.path
            guard !path.isEmpty else { return [] }
            let whole = CGFloat(0)...CGFloat(path.count - 1)
            // A stroke cut by a mask, as one pasted from another app, is what is left of it.
            return (stroke.mask == nil ? [whole] : stroke.maskedPathRanges).map { range in
                points(of: path, in: range, stroke: stroke, on: box)
            }
        })
    }

    private static func points(of path: PKStrokePath, in range: ClosedRange<CGFloat>, stroke: PKStroke, on box: PageBox) -> Stroke {
        let transform = stroke.transform
        let scale = abs(transform.a * transform.d - transform.b * transform.c).squareRoot()
        var sampled = Array(path.interpolatedPoints(in: range, by: .distance(spacing)))
        sampled.append(path.interpolatedPoint(at: range.upperBound))
        let widths = sampled.map { rounded(Double(max($0.size.width, $0.size.height) * scale)) }
        let width = widths.max() ?? 1
        return Stroke(
            ink: ink(stroke.ink.inkType), color: hex(stroke.ink.color), width: width,
            points: zip(sampled, widths).map { point, own in
                let place = point.location.applying(transform)
                let opacity = rounded(Double(point.opacity))
                return StrokePoint(
                    x: Double(place.x) / box.w, y: Double(place.y) / box.h, width: own == width ? nil : own,
                    opacity: opacity < 1 ? opacity : nil
                )
            }
        )
    }

    private static func rounded(_ number: Double) -> Double {
        (number * 1000).rounded() / 1000
    }

    private static func ink(_ type: PKInk.InkType) -> Ink {
        switch type {
        case .pencil: .pencil
        case .marker: .marker
        default: .pen
        }
    }

    /// #rrggbbaa in sRGB, as color looks in light mode.
    static func hex(_ color: UIColor) -> String {
        let light = color.resolvedColor(with: UITraitCollection(userInterfaceStyle: .light)).cgColor
        let srgb = CGColorSpace(name: CGColorSpace.sRGB).flatMap { light.converted(to: $0, intent: .defaultIntent, options: nil) }
        var parts = srgb?.components ?? []
        if parts.count != 4 { parts = [0, 0, 0, 1] }
        return "#" + parts.map { String(format: "%02x", Int((min(max($0, 0), 1) * 255).rounded())) }.joined()
    }

    // MARK: pictures

    /// The longer side of a picture of a page, in pixels: about that of the largest iPad's screen.
    private static let longest = 2400.0

    private static func scale(_ box: PageBox) -> CGFloat {
        longest / max(box.w, box.h)
    }

    static func image(of drawing: PKDrawing, on box: PageBox) -> UIImage {
        var image = UIImage()
        UITraitCollection(userInterfaceStyle: .light).performAsCurrent {
            image = drawing.image(from: CGRect(x: 0, y: 0, width: box.w, height: box.h), scale: scale(box))
        }
        return image
    }

    static func image(ofDrawing file: URL, on box: PageBox) throws -> UIImage? {
        image(of: try PKDrawing(data: Data(contentsOf: file)), on: box)
    }

    /// What the Hub drew of a layer, stretched to the four sides of the page as displayed and turned no way (HARNESS
    /// "overlay"); nil when file is no PDF.
    static func image(ofOverlay file: URL, on box: PageBox) -> UIImage? {
        guard let page = CGPDFDocument(file as CFURL)?.page(at: 1) else { return nil }
        let drawn = page.getBoxRect(.mediaBox)
        guard drawn.width > 0, drawn.height > 0 else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = scale(box)
        format.opaque = false
        return UIGraphicsImageRenderer(size: CGSize(width: box.w, height: box.h), format: format).image { context in
            context.cgContext.translateBy(x: 0, y: box.h)
            context.cgContext.scaleBy(x: box.w / drawn.width, y: -box.h / drawn.height)
            context.cgContext.translateBy(x: -drawn.minX, y: -drawn.minY)
            context.cgContext.drawPDFPage(page)
        }
    }
}

/// What a canvas hands over as the pen is lifted. A PKDrawing is a value nothing changes once it is handed over.
struct DrawnInk: @unchecked Sendable {
    let drawing: PKDrawing
    let box: PageBox
}
