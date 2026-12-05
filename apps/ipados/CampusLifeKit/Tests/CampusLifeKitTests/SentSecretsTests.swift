import Foundation
import Testing

@testable import CampusLifeKit

/// The secrets this device sent, case for case with Android's SentSecretsTest.
final class SentSecretsTests {
    static let first = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    static let second = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

    let folder: URL
    var file: URL { folder.appending(path: "sent") }

    init() throws {
        folder = FileManager.default.temporaryDirectory.appending(path: "sent-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
    }

    deinit {
        try? FileManager.default.removeItem(at: folder)
    }

    @Test func aSecretIsSentOnceAlsoAfterARestart() throws {
        #expect(try SentSecrets(file: file).add(Self.first))

        let restarted = SentSecrets(file: file)
        #expect(try !restarted.add(Self.first))
        #expect(try restarted.add(Self.second))
        #expect(try !SentSecrets(file: file).add(Self.second))
        #expect(try FileManager.default.contentsOfDirectory(atPath: folder.path) == ["sent"])
    }

    @Test func aSecretTheHubPutOffMayGoAgain() throws {
        let sent = SentSecrets(file: file)
        _ = try sent.add(Self.first)
        _ = try sent.add(Self.second)

        try sent.remove(Self.first)

        #expect(try SentSecrets(file: file).add(Self.first))
        #expect(try !SentSecrets(file: file).add(Self.second))
    }

    @Test func theFileKeepsNoSecretInTheClear() throws {
        _ = try SentSecrets(file: file).add(Self.first)

        let text = String(decoding: try Data(contentsOf: file), as: UTF8.self)
        #expect(!text.contains(Self.first))
        #expect(text == "3ba3f5f43b92602683c19aee62a20342b084dd5971ddd33808d81a328879a547\n")
    }

    @Test func aFileThatCannotBeReadOrWrittenThrows() throws {
        try FileManager.default.createDirectory(at: file, withIntermediateDirectories: true)

        #expect(throws: (any Error).self) { try SentSecrets(file: self.file).add(Self.first) }
    }
}
