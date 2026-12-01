import Foundation
import Testing
import UIKit

struct HostAppTests {
    @Test func runsInsideTheAppBundle() {
        #expect(Bundle.main.bundleIdentifier == "campuslife.ipados")
    }

    @Test @MainActor func runsOnAnIPad() {
        #expect(UIDevice.current.userInterfaceIdiom == .pad)
    }
}
