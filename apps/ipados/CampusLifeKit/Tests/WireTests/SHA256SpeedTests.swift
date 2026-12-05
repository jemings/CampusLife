import Foundation
import Testing
import Wire

/// Measures SHA256 over 64 MiB fed in the 64 KiB pieces BlobFiles reads; runs only when asked.
struct SHA256SpeedTests {
    @Test(.enabled(if: ProcessInfo.processInfo.environment["CAMPUSLIFE_MEASURE_SHA256"] != nil))
    func sixtyFourMiBInPiecesOf64KiB() {
        let buffer = (0..<65_536).map { UInt8($0 % 251) }
        var digest = SHA256()
        let elapsed = ContinuousClock().measure {
            for _ in 0..<1024 {
                digest.update(buffer[0..<buffer.count])
            }
        }
        let seconds = Double(elapsed.components.seconds) + Double(elapsed.components.attoseconds) / 1e18
        print("SHA256-MEASURE 64 MiB in \(seconds) s, \(64 / seconds) MiB/s")
        #expect(digest.hex() == "77a0c90e19a4122c3bb62fa54f710f121a215a2123ea7f0b38ec1b1265bcac83")
    }
}
