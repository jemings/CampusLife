import Foundation
import Harness

let arguments = CommandLine.arguments
guard arguments.count == 3 else {
    FileHandle.standardError.write(Data("usage: contract-harness <fixture root> <output directory>\n".utf8))
    exit(2)
}
do {
    let report = try runHarness(
        fixtureRoot: URL(filePath: arguments[1], directoryHint: .isDirectory),
        out: URL(filePath: arguments[2], directoryHint: .isDirectory)
    )
    report.problems.forEach { print($0) }
    print("\(report.written) outputs written, \(report.forwardRead) forward fixtures read, \(report.vectorsRun) vectors run")
    exit(report.forwardProblems.isEmpty && report.vectorProblems.isEmpty ? 0 : 1)
} catch {
    FileHandle.standardError.write(Data("contract-harness: \(error)\n".utf8))
    exit(2)
}
