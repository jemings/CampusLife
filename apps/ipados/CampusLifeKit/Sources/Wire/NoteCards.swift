import Foundation

/// What a block of an AI note makes a card of, and which blocks have their card (#236 decisions 2 and 4; HARNESS "cards
/// vector"): the Hub's rule, so that a card made on one device is known on every other. The blocks and the cards are the
/// JSON the Hub sent.
public enum NoteCards {
    /// The data of the create of a card of block of the note artifactID, nil for a block that makes none. A question's
    /// card claims no answer: the note gives none.
    public static func data(of block: [String: JSONValue], artifactID: String, courseID: String?) -> ItemData? {
        guard let id = text(block["id"]), let type = text(block["block_type"]) else { return nil }
        let front = kept(text(block["text"]))
        var quiz: [String: JSONValue] = [:]
        if type == "quiz", case .object(let payload)? = block["payload"] { quiz = payload }
        let mcq = Self.mcq(of: quiz)
        guard !front.isEmpty, type == "question" || mcq != nil else { return nil }
        var fields: [String: JSONValue] = ["forked_from_artifact": .string(artifactID), "forked_from_block": .string(id)]
        if let courseID { fields["course_id"] = .string(courseID) }
        if case .array(let refs)? = block["refs"], !refs.isEmpty {
            fields["refs"] = .array([.object(["key": .string("1"), "locators": .array(refs)])])
        }
        var explanation = ""
        if let mcq {
            fields["mcq"] = .object(mcq)
            explanation = kept(text(quiz["explanation"]))
        }
        return ItemData(kind: .flashcard, title: front, body: explanation.isEmpty ? nil : explanation, fields: fields)
    }

    /// The ids of blocks that have a card in cards, in their order: one out of the trash, of the note artifactID, made of
    /// a block of the same question, whatever it was edited into since. A card that names no block, as one made before
    /// cards did, is judged by the question it holds now.
    public static func made(
        of blocks: [[String: JSONValue]], artifactID: String, cards: [[String: JSONValue]]
    ) -> [String] {
        var questions: [(id: String, question: Question)] = []
        for block in blocks {
            guard let id = text(block["id"]), let data = Self.data(of: block, artifactID: artifactID, courseID: nil) else { continue }
            questions.append((id, Question(front: data.title, fields: data.fields)))
        }
        var asked: Set<Question> = []
        for card in cards {
            guard case .object(let fields)? = card["fields"], text(card["kind"]) == ItemKind.flashcard.rawValue,
                text(fields["forked_from_artifact"]) == artifactID, (card["deleted_at"] ?? .null) == .null
            else { continue }
            if let block = text(fields["forked_from_block"]) {
                if let named = questions.first(where: { $0.id == block }) { asked.insert(named.question) }
            } else {
                asked.insert(Question(front: text(card["title"]) ?? "", fields: fields))
            }
        }
        return questions.filter { asked.contains($0.question) }.map(\.id)
    }

    /// The mcq of a quiz's payload, nil when it has no two choices that are text, or no answer among them.
    private static func mcq(of payload: [String: JSONValue]) -> [String: JSONValue]? {
        guard case .array(let written)? = payload["choices"], case .integer(let answer)? = payload["answer"] else { return nil }
        let choices = written.map { kept(text($0)) }
        guard choices.count >= 2, !choices.contains(""), 0 <= answer, answer < Int64(choices.count) else { return nil }
        return ["choices": .array(choices.map(JSONValue.string)), "answer": .integer(answer)]
    }
}

/// What makes two cards of one note the same: the question, with its choices and its answer. Text is its UTF-8, as
/// Swift's String == takes canonically equivalent texts as equal.
private struct Question: Hashable {
    let front: [UInt8]
    let choices: [[UInt8]]?
    let answer: Int64?

    init(front: String, fields: [String: JSONValue]) {
        self.front = Array(front.utf8)
        guard case .object(let mcq)? = fields["mcq"] else {
            choices = nil
            answer = nil
            return
        }
        if case .array(let written)? = mcq["choices"] { choices = written.map { Array((text($0) ?? "").utf8) } } else { choices = [] }
        if case .integer(let index)? = mcq["answer"] { answer = index } else { answer = nil }
    }
}

private func text(_ value: JSONValue?) -> String? {
    if case .string(let text)? = value { return text }
    return nil
}

/// A model's text as a card keeps it: without the footnote marks the model wrote, NFC with LF line ends, and no white
/// space at its ends. It goes scalar by scalar: "[^" before a combining mark, or "\r\n", is one Character.
private func kept(_ text: String?) -> String {
    let unmarked = withoutFootnotes(Array((text ?? "").unicodeScalars))
    var line = String.UnicodeScalarView()
    for (index, scalar) in unmarked.enumerated() {
        let before = index > 0 ? unmarked[index - 1] : nil
        if scalar == "\n", before == "\r" { continue }
        if scalar == "^", before == "[" { line.append(" ") }
        line.append(scalar == "\r" ? "\n" : scalar)
    }
    let scalars = Array(String(line).precomposedStringWithCanonicalMapping.unicodeScalars)
    guard let first = scalars.firstIndex(where: { !whiteSpace.contains($0) }),
        let last = scalars.lastIndex(where: { !whiteSpace.contains($0) })
    else { return "" }
    return String(String.UnicodeScalarView(scalars[first...last]))
}

/// scalars without each "[^", what follows it but a bracket, and "]".
private func withoutFootnotes(_ scalars: [Unicode.Scalar]) -> [Unicode.Scalar] {
    var left: [Unicode.Scalar] = []
    var at = 0
    while at < scalars.count {
        if scalars[at] == "[", at + 1 < scalars.count, scalars[at + 1] == "^",
            let end = scalars[(at + 2)...].firstIndex(where: { $0 == "[" || $0 == "]" }), scalars[end] == "]" {
            at = end + 1
        } else {
            left.append(scalars[at])
            at += 1
        }
    }
    return left
}

/// What Python's str.strip takes off, which no CharacterSet holds alike (HARNESS).
private let whiteSpace: Set<Unicode.Scalar> = [
    "\t", "\n", "\u{B}", "\u{C}", "\r", "\u{1C}", "\u{1D}", "\u{1E}", "\u{1F}", " ", "\u{85}", "\u{A0}", "\u{1680}", "\u{2000}",
    "\u{2001}", "\u{2002}", "\u{2003}", "\u{2004}", "\u{2005}", "\u{2006}", "\u{2007}", "\u{2008}", "\u{2009}", "\u{200A}", "\u{2028}",
    "\u{2029}", "\u{202F}", "\u{205F}", "\u{3000}",
]
