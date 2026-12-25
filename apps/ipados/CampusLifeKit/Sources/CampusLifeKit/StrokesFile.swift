import Foundation
import Wire

extension Strokes {
    /// The bounds of strokes.v1 (HARNESS "strokes.v1의 좌표와 점"). A file past one is refused whole, with the page's save.
    static let farthest = 100.0
    static let longest = 1_000_000.0
    static let mostBytes = 32 * 1024 * 1024

    /// What Handwriting throws for a page whose strokes take more than a Hub reads.
    public struct TooLarge: Error, Sendable, Hashable {
        public let bytes: Int
    }

    /// The file of these strokes as this app writes one: places rounded to 5 decimals and no more than 100 pages away,
    /// widths and opacities inside their bounds, a stroke without a point left out. Strokes that are the same give the same
    /// bytes, and so the same sha256. Throws for a number that is none.
    func written() throws -> Data {
        var file = self
        file.strokes = try strokes.compactMap { stroke in
            var stroke = stroke
            stroke.width = try Self.length(stroke.width)
            stroke.points = try stroke.points.map { point in
                StrokePoint(
                    x: try Self.place(point.x), y: try Self.place(point.y), width: try point.width.map(Self.length),
                    opacity: try point.opacity.map { min(max(try Self.finite($0), 0), 1) }
                )
            }
            return stroke.points.isEmpty ? nil : stroke
        }
        let data = try WireJSON.encode(file)
        if data.count > Self.mostBytes { throw TooLarge(bytes: data.count) }
        return data
    }

    /// Whether this app knows all that file holds, and so may write the page again: it would drop what it does not know.
    /// Such a page is drawn and not gone on with.
    public static func isWhollyKnown(_ file: Data) -> Bool {
        guard let strokes = try? WireJSON.decode(Strokes.self, from: file), strokes.v == 1,
              let said = try? WireJSON.decode(JSONValue.self, from: file), let known = try? JSONValue(encoding: strokes)
        else { return false }
        return members(said).isSubset(of: members(known))
    }

    /// Whether file is of a page that was wholly erased.
    static func isErased(_ file: Data) -> Bool {
        (try? WireJSON.decode(Strokes.self, from: file))?.strokes.allSatisfy(\.points.isEmpty) == true
    }

    /// The names of the members in value, each with those it is in. Names alone: a number may be written in two ways.
    private static func members(_ value: JSONValue, in path: String = "") -> Set<String> {
        switch value {
        case .object(let members):
            return members.reduce(into: []) { names, member in
                let name = "\(path).\(member.key)"
                names.insert(name)
                names.formUnion(Self.members(member.value, in: name))
            }
        case .array(let values):
            return values.reduce(into: []) { $0.formUnion(members($1, in: path)) }
        default:
            return []
        }
    }

    private static func finite(_ number: Double) throws -> Double {
        guard number.isFinite else { throw StoreError.refused("a stroke holds a number that is none") }
        return number
    }

    private static func place(_ number: Double) throws -> Double {
        (min(max(try finite(number), -farthest), farthest) * 100_000).rounded() / 100_000
    }

    private static func length(_ number: Double) throws -> Double {
        min(max(try finite(number), 0.001), longest)
    }
}
