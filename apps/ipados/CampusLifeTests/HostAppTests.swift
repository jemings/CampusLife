import Foundation
import Testing
import UIKit

@testable import CampusLife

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

    /// The simulator reports no file protection, given or not, so a device checks the class itself (#115). Here giving
    /// it must not fail the launch.
    @Test func theStoreIsGivenItsProtectionWithoutFailingTheLaunch() throws {
        let directory = FileManager.default.temporaryDirectory.appending(path: "protect-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        try Data("store".utf8).write(to: directory.appending(path: "store.db"))

        try Parts.protect(directory)
    }

    @Test func theCameraIsAskedForWithAReasonAsTheQRCodeNeedsIt() throws {
        let reason = try #require(Bundle.main.object(forInfoDictionaryKey: "NSCameraUsageDescription") as? String)
        #expect(!reason.isEmpty)
    }
}
