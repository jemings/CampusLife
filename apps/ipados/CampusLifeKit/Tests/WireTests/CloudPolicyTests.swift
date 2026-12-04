import Testing
import Wire

struct CloudPolicyTests {
    @Test func theOrderIsFromTheMostRestrictive() {
        #expect(CloudPolicy.blocked < .localOnly)
        #expect(CloudPolicy.localOnly < .cloudAllowed)
    }

    @Test func aProviderCallWithoutInputsHasNoEffectivePolicy() {
        #expect(throws: (any Error).self) { try CloudPolicy.effective([]) }
    }
}
