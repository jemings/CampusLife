import CampusLifeKit
import Foundation
import Testing

@testable import CampusLife

/// What the sync screen says about the last pass the app ran.
@MainActor
struct SyncStatusTests {
    struct NoSchedule: SyncSchedule {
        func requestSync() {}
        func keepPeriodic() {}
        func requestLarge() {}
        func stopUntilUserActs() {}
    }

    struct Broken: Error, CustomStringConvertible {
        var description: String { "the store is broken" }
    }

    let status = SyncStatus(
        schedule: NoSchedule(), transfer: TransferSettings(store: DefaultsStore(defaults: UserDefaults(suiteName: UUID().uuidString)!))
    )

    @Test func aPassThatFailedSaysSoAndIsNotShownAsNoPass() {
        let none = status.line
        status.syncNow()

        status.ended(.failure(Broken()))

        #expect(status.line != none)
        #expect(status.line.contains("동기화하지 못했습니다"))
        #expect(status.line.contains("the store is broken"))
        #expect(!status.running)
    }

    @Test func aPassAfterAFailureShowsWhatItDid() {
        status.ended(.failure(Broken()))

        status.ended(.success(.synced()))

        #expect(status.line == "동기화했습니다.")
    }

    @Test func aTokenTheHubStillRefusesAsksForANewPairingNotANewToken() {
        status.ended(.success(.unauthorized))

        #expect(status.line.contains("다시 연결"))
        #expect(!status.line.contains("새 토큰"))
    }
}
