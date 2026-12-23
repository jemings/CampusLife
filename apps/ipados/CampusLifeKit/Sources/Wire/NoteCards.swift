public enum NoteCards {
    public static func data(of block: [String: JSONValue], artifactID: String, courseID: String?) -> ItemData? { nil }

    public static func made(
        of blocks: [[String: JSONValue]], artifactID: String, cards: [[String: JSONValue]]
    ) -> [String] { [] }
}
