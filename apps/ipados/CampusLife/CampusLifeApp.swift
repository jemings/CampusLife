import CampusLifeKit
import SwiftUI

@main
struct CampusLifeApp: App {
    @State private var opened = AppServices.open()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            switch opened {
            case .success(let services):
                RootView(services: services)
            case .failure(let failure):
                ContentUnavailableView(
                    "저장소를 열 수 없습니다", systemImage: "externaldrive.badge.exclamationmark",
                    description: Text(failure.description)
                )
            }
        }
        .onChange(of: phase) { _, phase in
            guard case .success(let services) = opened else { return }
            switch phase {
            case .active: services.schedule.becameActive()
            case .background: services.schedule.wentToBackground()
            default: break
            }
        }
    }
}

/// The sidebar sections of the shell; each scene keeps the one chosen.
enum SidebarSection: String, CaseIterable, Identifiable {
    case materials
    case link
    case sync

    var id: String { rawValue }

    var title: String {
        switch self {
        case .materials: "Hub의 자료"
        case .link: "Hub 연결"
        case .sync: "동기화"
        }
    }

    var symbol: String {
        switch self {
        case .materials: "folder"
        case .link: "qrcode.viewfinder"
        case .sync: "arrow.triangle.2.circlepath"
        }
    }
}

struct RootView: View {
    let services: AppServices
    @SceneStorage("section") private var chosen = SidebarSection.link.rawValue

    var body: some View {
        NavigationSplitView {
            List(SidebarSection.allCases, selection: selection) { section in
                Label(section.title, systemImage: section.symbol)
            }
            .navigationTitle("CampusLife")
        } detail: {
            switch SidebarSection(rawValue: chosen) ?? .link {
            case .materials:
                MaterialsView(screen: services.materials, toPairing: { chosen = SidebarSection.link.rawValue })
            case .link:
                PairingView(screen: services.pairing)
            case .sync:
                SyncView(status: services.status)
            }
        }
        .task {
            services.pairing.load()
            services.materials.reload()
        }
    }

    private var selection: Binding<String?> {
        Binding(get: { chosen }, set: { chosen = $0 ?? SidebarSection.link.rawValue })
    }
}
