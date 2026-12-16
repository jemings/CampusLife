import Foundation
import Harness
import Testing

struct ContractHarnessTests {
    static let fixturesRoot = URL(
        filePath: "../../../../../packages/api-contracts/fixtures",
        directoryHint: .isDirectory,
        relativeTo: URL(filePath: #filePath)
    ).standardizedFileURL

    static let schemaFixtureKinds: Set<String> = ["valid", "forward", "invalid"]

    func scratchDirectory() -> URL {
        FileManager.default.temporaryDirectory.appending(path: "contract-harness-\(UUID().uuidString)")
    }

    @Test func everyFixtureDecodesEveryValidOneEncodesAndEveryVectorAgrees() throws {
        let out = scratchDirectory()
        defer { try? FileManager.default.removeItem(at: out) }

        let report = try runHarness(fixtureRoot: Self.fixturesRoot, out: out)

        #expect(report.problems == [])
        #expect(report.written > 0 && report.forwardRead > 0 && report.vectorsRun > 0)
    }

    @Test func everyVectorFileOfTheContractIsRunTheLocalTimeRuleExpansionOnesAmongThem() throws {
        let out = scratchDirectory()
        defer { try? FileManager.default.removeItem(at: out) }
        let kinds = try FileManager.default.contentsOfDirectory(atPath: Self.fixturesRoot.path)
            .filter { !Self.schemaFixtureKinds.contains($0) && !$0.hasPrefix(".") }
        let vectorFiles = kinds.reduce(0) { count, kind in
            count + jsonFiles(under: Self.fixturesRoot.appending(path: kind, directoryHint: .isDirectory)).count
        }

        #expect(try runHarness(fixtureRoot: Self.fixturesRoot, out: out).vectorsRun == vectorFiles)
        #expect(jsonFiles(under: Self.fixturesRoot.appending(path: "time_rule/expand", directoryHint: .isDirectory)).count >= 14)
    }

    @Test func aFixtureTheModelsCannotReadIsAProblemAndWritesNoOutput() throws {
        let root = scratchDirectory()
        let out = scratchDirectory()
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: out)
        }
        let instants = root.appending(path: "valid/common/instant", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: instants, withIntermediateDirectories: true)
        try Data(#""2026-03-02T09:00:00.000Z""#.utf8).write(to: instants.appending(path: "good.json"))
        try Data(#""2026-03-02T09:00:00Z""#.utf8).write(to: instants.appending(path: "no_millis.json"))

        let report = try runHarness(fixtureRoot: root, out: out)

        #expect(report.written == 1)
        #expect(report.validProblems.count == 1)
        #expect(report.validProblems.first?.hasPrefix("valid/common/instant/no_millis.json") == true)
        #expect(!FileManager.default.fileExists(atPath: out.appending(path: "common/instant/no_millis.json").path))
    }

    @Test(arguments: ["artifact/lecture_note", "artifact/transcript", "artifact/body"])
    func aNoteOrTranscriptBodyGoesThroughTheAppsReader(_ schemaID: String) throws {
        // The reader the app opens bodies with (#16 PR8d decision 2) refuses a block without its id; plain JSON would not.
        let root = scratchDirectory()
        let out = scratchDirectory()
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: out)
        }
        let bodies = root.appending(path: "valid/\(schemaID)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: bodies, withIntermediateDirectories: true)
        try Data(#"{"v": 1, "blocks": [{"id": "a", "block_type": "paragraph", "refs": []}]}"#.utf8).write(to: bodies.appending(path: "good.json"))
        try Data(#"{"v": 1, "blocks": [{"block_type": "paragraph", "refs": []}]}"#.utf8).write(to: bodies.appending(path: "no_id.json"))

        let report = try runHarness(fixtureRoot: root, out: out)

        #expect(report.written == 1)
        #expect(report.validProblems.count == 1)
        #expect(report.validProblems.first?.hasPrefix("valid/\(schemaID)/no_id.json") == true)
    }

    @Test func theOutputIsTheModelsEncodingNotTheFixtureBytes() throws {
        let root = scratchDirectory()
        let out = scratchDirectory()
        defer {
            try? FileManager.default.removeItem(at: root)
            try? FileManager.default.removeItem(at: out)
        }
        let instants = root.appending(path: "valid/common/instant", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: instants, withIntermediateDirectories: true)
        try Data("  \"2026-03-02T09:00:00.000Z\"\n".utf8).write(to: instants.appending(path: "spaced.json"))

        _ = try runHarness(fixtureRoot: root, out: out)

        #expect(try Data(contentsOf: out.appending(path: "common/instant/spaced.json")) == Data("\"2026-03-02T09:00:00.000Z\"".utf8))
    }

    private func jsonFiles(under directory: URL) -> [URL] {
        let entries = FileManager.default.enumerator(at: directory, includingPropertiesForKeys: nil)
        return (entries?.allObjects ?? []).compactMap { $0 as? URL }.filter { $0.pathExtension == "json" }
    }
}
