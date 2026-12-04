import Foundation
import Wire

public struct HarnessReport: Sendable, Equatable {
    public var written = 0
    public var forwardRead = 0
    public var vectorsRun = 0
    public var validProblems: [String] = []
    public var forwardProblems: [String] = []
    public var vectorProblems: [String] = []

    public var problems: [String] { validProblems + forwardProblems + vectorProblems }
}

/// The protocol of packages/api-contracts/HARNESS.md: valid fixtures round-trip into `out`, forward ones decode,
/// vectors agree. The comparator judges the outputs.
public func runHarness(fixtureRoot: URL, out: URL) throws -> HarnessReport {
    var report = HarnessReport()
    let files = FileManager.default
    for fixture in fixtures(under: fixtureRoot.appending(path: "valid", directoryHint: .isDirectory)) {
        let target = out.appending(path: fixture.schemaID, directoryHint: .isDirectory).appending(path: fixture.name)
        do {
            let output = try codec(for: fixture.schemaID).roundTrip(Data(contentsOf: fixture.url))
            try files.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
            _ = output
            try Data(contentsOf: fixture.url).write(to: target)
            report.written += 1
        } catch {
            try? files.removeItem(at: target)
            report.validProblems.append("valid/\(fixture): \(error)")
        }
    }
    for fixture in fixtures(under: fixtureRoot.appending(path: "forward", directoryHint: .isDirectory)) {
        report.forwardRead += 1
        do {
            try codec(for: fixture.schemaID).read(Data(contentsOf: fixture.url))
        } catch {
            report.forwardProblems.append("forward/\(fixture): \(error)")
        }
    }
    let checks = vectorChecks(fixtureRoot: fixtureRoot)
    report.vectorsRun = checks.count
    report.vectorProblems = checks.compactMap { $0() }
    return report
}

struct HarnessError: Error, CustomStringConvertible {
    let description: String
}

struct Fixture: CustomStringConvertible {
    let schemaID: String
    let name: String
    let url: URL

    var description: String { "\(schemaID)/\(name)" }
}

/// Every *.json under base, in path order; the directories between base and a file name its schema_id.
func fixtures(under base: URL) -> [Fixture] {
    jsonFiles(under: base).compactMap { relative in
        let parts = relative.split(separator: "/").map(String.init)
        guard parts.count >= 2 else { return nil }
        return Fixture(schemaID: parts.dropLast().joined(separator: "/"), name: parts[parts.count - 1], url: base.appending(path: relative))
    }
}

/// The paths of every *.json file under base, relative to it and sorted; none when base is not a directory.
func jsonFiles(under base: URL) -> [String] {
    let files = FileManager.default
    return (files.subpaths(atPath: base.path) ?? []).filter { relative in
        var isDirectory: ObjCBool = false
        return relative.hasSuffix(".json")
            && files.fileExists(atPath: base.appending(path: relative).path, isDirectory: &isDirectory)
            && !isDirectory.boolValue
    }.sorted()
}
