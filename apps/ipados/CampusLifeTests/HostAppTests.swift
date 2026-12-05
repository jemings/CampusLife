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

    /// The app opened its store as it launched, before this test ran.
    @Test func theStoreIsLeftOutOfBackupsSoARestoredIPadPairsAgain() throws {
        let directory = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: false
        ).appending(path: "CampusLife", directoryHint: .isDirectory)

        #expect(FileManager.default.fileExists(atPath: directory.appending(path: "store.db").path))
        #expect(try directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
    }

    /// Decision 13: a locked iPad that was unlocked once since it started can still sync in the background.
    @Test func theStoreOpensFromTheFirstUnlock() throws {
        let directory = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: false
        ).appending(path: "CampusLife", directoryHint: .isDirectory)

        for path in [directory.path, directory.appending(path: "store.db").path] {
            let protection = try FileManager.default.attributesOfItem(atPath: path)[.protectionKey] as? FileProtectionType
            #expect(protection == .completeUntilFirstUserAuthentication, "\(path): \(String(describing: protection))")
        }
    }

    @Test func theCameraIsAskedForWithAReasonAsTheQRCodeNeedsIt() throws {
        let reason = try #require(Bundle.main.object(forInfoDictionaryKey: "NSCameraUsageDescription") as? String)
        #expect(!reason.isEmpty)
    }
}
