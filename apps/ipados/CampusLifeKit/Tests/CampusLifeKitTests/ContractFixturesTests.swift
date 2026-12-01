import Foundation
import Testing

struct ContractFixturesTests {
    static let fixturesRoot = URL(
        filePath: "../../../../../packages/api-contracts/fixtures",
        directoryHint: .isDirectory,
        relativeTo: URL(filePath: #filePath)
    ).standardizedFileURL

    @Test(arguments: ["valid", "forward", "invalid", "policy", "text_hash", "time_rule"])
    func everyFixtureKindHoldsJSONFiles(kind: String) throws {
        let directory = Self.fixturesRoot.appending(path: kind, directoryHint: .isDirectory)
        let entries = try #require(FileManager.default.enumerator(at: directory, includingPropertiesForKeys: nil))
        let jsonFiles = entries.compactMap { $0 as? URL }.filter { $0.pathExtension == "json" }
        #expect(!jsonFiles.isEmpty, "no JSON file under \(directory.path)")
    }
}
