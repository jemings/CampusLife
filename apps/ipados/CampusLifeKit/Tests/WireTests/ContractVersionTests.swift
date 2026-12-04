import Foundation
import Testing
import Wire

struct ContractVersionTests {
    static let contractPackageInit = URL(
        filePath: "../../../../../packages/api-contracts/src/campuslife_contracts/__init__.py",
        directoryHint: .notDirectory,
        relativeTo: URL(filePath: #filePath)
    ).standardizedFileURL

    @Test func theClientSpeaksTheContractVersionOfTheContractPackage() throws {
        let declared = try String(contentsOf: Self.contractPackageInit, encoding: .utf8)
            .split(separator: "\n")
            .filter { $0.hasPrefix("CONTRACT_VERSION = ") }
            .compactMap { Int64($0.dropFirst("CONTRACT_VERSION = ".count)) }

        #expect(declared == [contractVersion])
    }
}
