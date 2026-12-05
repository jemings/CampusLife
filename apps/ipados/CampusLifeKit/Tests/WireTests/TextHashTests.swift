import Testing
import Wire

struct TextHashTests {
    /// The contract's vectors are short; these lengths put the padding at the edges of a 64-byte block.
    @Test(arguments: [
        (String(repeating: "a", count: 55), "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318"),
        ("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq", "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"),
        (String(repeating: "a", count: 64), "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb"),
        (
            "abcdefghbcdefghicdefghijdefghijkefghijklfghijklmghijklmnhijklmnoijklmnopjklmnopqklmnopqrlmnopqrsmnopqrstnopqrstu",
            "cf5b16a778af8380036ce59e7b0492370b249b11e8f07a51afac45037afee9d1"
        ),
    ])
    func aTextOfAnyLengthHashesToItsSHA256(text: String, hash: String) {
        #expect(textHash(text) == hash)
    }
}

struct SHA256Tests {
    /// A file is hashed as it is read: the digest does not depend on where the reads cut it.
    @Test(arguments: [1, 7, 63, 64, 65, 1000])
    func bytesFedInPiecesHashAsTheyDoAtOnce(piece: Int) {
        let bytes = Array(String(repeating: "abcdefghbcdefghicdefghij", count: 50).utf8)
        var digest = SHA256()
        for start in stride(from: 0, to: bytes.count, by: piece) {
            digest.update(bytes[start..<min(start + piece, bytes.count)])
        }
        var whole = SHA256()
        whole.update(bytes)

        #expect(digest.hex() == whole.hex())
        #expect(whole.hex() == textHash(String(decoding: bytes, as: UTF8.self)))
    }

    @Test func aDigestCanBeReadAndFedOnAfterwards() {
        var digest = SHA256()
        digest.update(Array("a".utf8))
        let first = digest.hex()
        digest.update(Array("bc".utf8))

        #expect(first == "ca978112ca1bbdcafac231b39a23dc4da786eff8147c4e72b9807785afee48bb")
        #expect(digest.hex() == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        #expect(SHA256().hex() == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    }
}
