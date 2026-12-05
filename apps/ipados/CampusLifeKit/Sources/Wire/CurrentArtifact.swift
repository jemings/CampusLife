/// Of the Artifacts of `artifactType` about `subjectRef`, the one whose (created_at, id) is greatest; nil when there is
/// none (#8 decision 4; HARNESS "current vector"). The app keeps Artifacts as the JSON the Hub sent, so this reads that
/// JSON. A purged Artifact is not among them: its tombstone removed it. created_at has one fixed form and an id is
/// lowercase hex, so both order as text.
public func currentArtifact(
    _ artifacts: [[String: JSONValue]], subjectRef: String, artifactType: String
) -> [String: JSONValue]? {
    artifacts
        .filter { stringMember($0["subject_ref"]) == subjectRef && stringMember($0["artifact_type"]) == artifactType }
        .max { orderKey($0) < orderKey($1) }
}

private func orderKey(_ artifact: [String: JSONValue]) -> (String, String) {
    (stringMember(artifact["created_at"]) ?? "", stringMember(artifact["id"]) ?? "")
}

private func stringMember(_ value: JSONValue?) -> String? {
    if case .string(let text)? = value { return text }
    return nil
}
