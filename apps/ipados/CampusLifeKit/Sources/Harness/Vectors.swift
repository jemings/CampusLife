import Foundation
import Wire

private struct ResolveVector: Decodable {
    let explicit: CloudPolicy?
    let courseDefault: CloudPolicy?
    let globalDefault: CloudPolicy
    let expected: CloudPolicy

    enum CodingKeys: String, CodingKey {
        case explicit, expected
        case courseDefault = "course_default"
        case globalDefault = "global_default"
    }
}

private struct MinVector: Decodable {
    let policies: [CloudPolicy]
    let expected: CloudPolicy
}

private struct TextHashVector: Decodable {
    let text: String
    let hash: String
}

private struct TimeRuleVector: Decodable {
    let rule: LocalTimeRule
    let occurrences: [Occurrence]
}

/// One check per vector file; a check gives nil when the Swift function agrees with the vector.
func vectorChecks(fixtureRoot root: URL) -> [() -> String?] {
    var all: [() -> String?] = []
    all += checks(root, "policy/resolve", ResolveVector.self) { vector in
        (CloudPolicy.resolve(explicit: vector.explicit, courseDefault: vector.courseDefault, globalDefault: vector.globalDefault), vector.expected)
    }
    all += checks(root, "policy/min", MinVector.self) { vector in
        (try CloudPolicy.effective(vector.policies), vector.expected)
    }
    all += checks(root, "text_hash", TextHashVector.self) { vector in
        (textHash(vector.text), vector.hash)
    }
    all += checks(root, "time_rule/expand", TimeRuleVector.self) { vector in
        (try vector.rule.occurrences(), vector.occurrences)
    }
    return all
}

private func checks<Vector: Decodable, Value: Equatable>(
    _ root: URL,
    _ directory: String,
    _ vector: Vector.Type,
    compute: @escaping (Vector) throws -> (actual: Value, expected: Value)
) -> [() -> String?] {
    let base = root.appending(path: directory, directoryHint: .isDirectory)
    return jsonFiles(under: base).map { relative in
        let check: () -> String? = {
            let name = "\(directory)/\(relative)"
            do {
                let (actual, expected) = try compute(WireJSON.decode(Vector.self, from: Data(contentsOf: base.appending(path: relative))))
                return actual == expected ? nil : "\(name): gives \(actual), the vector expects \(expected)"
            } catch {
                return "\(name): \(error)"
            }
        }
        return check
    }
}
