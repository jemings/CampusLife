import CampusLifeKit
import SwiftUI

/// The address and the code typed in one window, kept there while it shows another section and gone once they paired.
struct PairingDraft: Equatable {
    var hubURL = "" { didSet { if hubURL != oldValue { sent = false } } }
    var code = "" { didSet { if code != oldValue { sent = false } } }
    /// "연결" was pressed on them as they are.
    var sent = false

    var isEmpty: Bool { hubURL.isEmpty && code.isEmpty }
}

/// Pairing with the Hub: the QR code the Hub shows, or its address and code typed, and a new token for the Device.
struct PairingView: View {
    @ObservedObject var screen: PairingScreen
    @Binding var draft: PairingDraft
    /// Something was typed here since the fields were entered, cleared again or not.
    @State private var typed = false
    @FocusState private var typing: Bool
    @State private var scanning = false
    @State private var scannerTrouble: String?

    var body: some View {
        Form {
            Section("연결된 Hub") {
                if let linked = screen.state.linked {
                    LabeledContent("주소", value: linked.hubURL.absoluteString)
                    LabeledContent("Hub", value: String(linked.hubID.prefix(8)))
                    LabeledContent("이 기기", value: String(linked.deviceID.prefix(8)))
                    Button("새 토큰 받기") { screen.reissue() }
                        .disabled(screen.state.busy)
                } else {
                    Text("아직 연결된 Hub가 없습니다.")
                }
            }
            Section("QR 코드") {
                if QRScanner.isAvailable {
                    Button(scanning ? "스캔 닫기" : "QR 코드 스캔") {
                        if !scanning {
                            screen.rescan()
                            scannerTrouble = nil
                        }
                        scanning.toggle()
                    }
                    if scanning {
                        QRScanner(read: { screen.scanned($0) }) { trouble in
                            scannerTrouble = trouble
                            scanning = false
                        }
                        .frame(minHeight: 320)
                    }
                    if let scannerTrouble {
                        Text("\(scannerTrouble) 아래에 주소와 코드를 입력하세요.")
                    }
                } else {
                    Text("이 기기에서는 카메라로 QR 코드를 읽을 수 없습니다. 아래에 주소와 코드를 입력하세요.")
                }
            }
            Section("직접 입력") {
                TextField("Hub 주소", text: $draft.hubURL)
                    .focused($typing)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)
                    .accessibilityIdentifier("pairing.url")
                TextField("코드 (4자 8묶음)", text: $draft.code)
                    .focused($typing)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .font(.body.monospaced())
                    .accessibilityIdentifier("pairing.code")
                Button("연결") {
                    draft.sent = true
                    screen.typed(hubURL: draft.hubURL, code: draft.code)
                }
                    .disabled(screen.state.busy)
                    .accessibilityIdentifier("pairing.connect")
            }
            if screen.state.busy {
                ProgressView()
            }
            if let notice = screen.state.notice {
                Section {
                    Text(text(for: notice))
                }
            }
        }
        .keepsText(while: !draft.isEmpty || typing && typed)
        .onChange(of: draft) { _, draft in typed = !draft.isEmpty || typed && typing }
        .onChange(of: screen.state, initial: true) { _, state in
            if state.notice == .paired, !state.busy, draft.sent {
                typed = false
                draft = PairingDraft()
            }
        }
        .navigationTitle("Hub 연결")
        .confirmationDialog(
            "다른 Hub로 옮길까요?", isPresented: otherHubAsked, titleVisibility: .visible
        ) {
            Button("옮기기", role: .destructive) { screen.confirmOtherHub() }
            Button("지금 Hub 유지", role: .cancel) { screen.cancelOtherHub() }
        } message: {
            Text("보내지 않은 변경 \(screen.state.otherHub ?? 0)건이 새 Hub로 갑니다. 지금 Hub에서 받은 내용은 이 기기에서 지워집니다.")
        }
    }

    private var otherHubAsked: Binding<Bool> {
        Binding(get: { screen.state.otherHub != nil }, set: { shown in if !shown { screen.cancelOtherHub() } })
    }

    private func text(for notice: PairingModel.Notice) -> String {
        switch notice {
        case .notAnOffer: "CampusLife Hub의 QR 코드가 아닙니다."
        case .badCode: "코드는 16진수 32자입니다."
        case .badAddress: "Hub 주소는 https:// 로 시작하는 호스트 이름입니다."
        case .secretSent: "이 코드는 이미 보냈습니다. Hub에서 새 코드를 받으세요."
        case .paired: "Hub와 연결했습니다."
        case .refused: "Hub가 코드를 받지 않았습니다. Hub에서 새 코드를 받으세요."
        case .notReached: "Hub에 닿지 못했습니다. 이 코드는 다시 보내지 않으니 Hub에서 새 코드를 받으세요."
        case .otherHubAnswered: "QR 코드의 Hub가 아닌 다른 Hub가 답했습니다."
        case .failed: "연결하지 못했습니다."
        case .reissued: "새 토큰을 받았습니다."
        case .reissueRefused: "Hub가 새 토큰을 주지 않았습니다."
        case .reissueNotReached: "Hub에 닿지 못해 새 토큰을 받지 못했습니다."
        case .tryLater: "Hub가 잠시 뒤에 다시 하라고 했습니다. \(screen.state.retryInMinutes ?? 1)분 뒤에 다시 하세요."
        case .pairedNotKept:
            "Hub는 이 기기를 연결했지만 이 기기에 연결 정보를 저장하지 못했습니다. Hub에서 기기 \(screen.state.orphanDevice ?? "")를 해지하고 다시 연결하세요."
        }
    }
}

/// The last pass and a button to run one now.
struct SyncView: View {
    @ObservedObject var status: SyncStatus

    var body: some View {
        Form {
            Section("마지막 동기화") {
                Text(status.line)
            }
            Button("지금 동기화") { status.syncNow() }
                .disabled(status.running)
            Section {
                Toggle("비싼 망에서도 큰 파일 보내기", isOn: Binding(get: { status.largeOnAnyNetwork }, set: { status.setLargeOnAnyNetwork($0) }))
                    .accessibilityIdentifier("sync.large")
            } footer: {
                Text("50 MB가 넘는 파일은 Wi-Fi처럼 비싸지 않은 망을 기다려 보냅니다. 켜면 셀룰러에서도 보냅니다.")
            }
        }
        .navigationTitle("동기화")
    }
}
