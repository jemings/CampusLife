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

    @Test func isAnIPadOnlyAppThatSupportsEveryOrientationAndMultipleScenes() throws {
        let info = try #require(Bundle.main.infoDictionary)
        #expect(info["UIDeviceFamily"] as? [Int] == [2])
        let orientations = try #require(info["UISupportedInterfaceOrientations~ipad"] as? [String])
        #expect(Set(orientations) == [
            "UIInterfaceOrientationPortrait", "UIInterfaceOrientationPortraitUpsideDown",
            "UIInterfaceOrientationLandscapeLeft", "UIInterfaceOrientationLandscapeRight",
        ])
        let manifest = try #require(info["UIApplicationSceneManifest"] as? [String: Any])
        #expect(manifest["UIApplicationSupportsMultipleScenes"] as? Bool == true)
    }

    @Test func theCameraIsAskedForWithAReasonAsTheQRCodeNeedsIt() throws {
        let reason = try #require(Bundle.main.object(forInfoDictionaryKey: "NSCameraUsageDescription") as? String)
        #expect(!reason.isEmpty)
    }
}
