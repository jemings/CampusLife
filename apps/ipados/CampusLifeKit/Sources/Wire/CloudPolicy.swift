/// common/cloud_policy, from the most restrictive: the order is the policy's meaning (D8).
public enum CloudPolicy: String, Sendable, Hashable, Codable, CaseIterable, Comparable {
    case blocked
    case localOnly = "local_only"
    case cloudAllowed = "cloud_allowed"

    /// The explicit policy, else the course's default_cloud_policy, else the global default (A6); an explicit one may be looser.
    public static func resolve(explicit: CloudPolicy?, courseDefault: CloudPolicy?, globalDefault: CloudPolicy) -> CloudPolicy {
        explicit ?? courseDefault ?? globalDefault
    }

    /// The most restrictive policy over every input of a provider call (D8).
    public static func effective(_ policies: [CloudPolicy]) throws -> CloudPolicy {
        guard let policy = policies.min() else {
            throw WireFormatError("a provider call has at least one input")
        }
        return policy
    }

    public static func < (lhs: CloudPolicy, rhs: CloudPolicy) -> Bool {
        allCases.firstIndex(of: lhs)! < allCases.firstIndex(of: rhs)!
    }
}
