import CampusLifeKit
import SwiftUI

/// "저장 공간" (#168): the retention, what "공간 확보" would drop, and the question before anything goes.
struct StorageView: View {
    @ObservedObject var screen: StorageScreen

    var body: some View {
        Form {
            Section {
                Stepper(
                    "백업된 원본을 \(screen.retentionDays)일 동안 두기",
                    value: Binding(get: { screen.retentionDays }, set: { screen.setRetentionDays($0) }),
                    in: StorageSettings.retentionDaysAllowed
                )
                .accessibilityIdentifier("storage.days")
            } footer: {
                Text("Hub 백업에 든 원본은 백업된 때부터 이 날 수가 지나면 동기화 뒤에 이 iPad에서 지웁니다. 지운 원본은 Hub에서 다시 받아 엽니다.")
            }
            Section {
                if let plan = screen.plan {
                    LabeledContent("지울 수 있는 원본", value: "\(plan.copies.count)개 · \(MaterialViewer.size(plan.bytes))")
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("storage.plan")
                    if !plan.notBackedUp.isEmpty {
                        Text("Hub 백업에 들지 않은 원본 \(plan.notBackedUp.count)개는 저절로 지우지 않습니다. 노트북에서 백업을 실행하세요.")
                            .accessibilityIdentifier("storage.notBackedUp")
                    }
                }
                Button("공간 확보", role: .destructive) { screen.ask() }
                    .disabled(screen.freeing != .idle)
                    .accessibilityIdentifier("storage.free")
                if screen.waits {
                    Text("처리 중입니다. 동기화 중이면 동기화가 끝난 뒤에 이어집니다.")
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("storage.waiting")
                }
                if let notice = screen.notice {
                    Text(Self.text(notice)).accessibilityIdentifier("storage.notice")
                }
            } footer: {
                Text("Hub가 받았다고 답한 원본만 지울 수 있습니다.")
            }
        }
        .navigationTitle("저장 공간")
        .onAppear { screen.reload() }
        .alert("공간 확보", isPresented: asking, presenting: screen.asked) { plan in
            if plan.copies.isEmpty {
                Button("확인", role: .cancel) {}
            } else {
                Button("지우기", role: .destructive) { screen.free(plan) }
                Button("취소", role: .cancel) {}
            }
        } message: { plan in
            Text(Self.warning(plan))
        }
    }

    private var asking: Binding<Bool> {
        Binding(get: { screen.asked != nil }, set: { shown in if !shown { screen.cancel() } })
    }

    /// What goes, and that some of it is only on the laptop or only on the previous Hub (D14, D25).
    static func warning(_ plan: LocalCleanup.Plan) -> String {
        if plan.copies.isEmpty { return "지울 원본이 없습니다." }
        var lines = ["원본 \(plan.copies.count)개(\(MaterialViewer.size(plan.bytes)))를 이 iPad에서 지웁니다."]
        if !plan.notBackedUp.isEmpty {
            lines.append("그중 \(plan.notBackedUp.count)개는 아직 Hub 백업에 들지 않아 노트북에만 있습니다.")
        }
        if !plan.previousHubOnly.isEmpty {
            lines.append("그중 \(plan.previousHubOnly.count)개는 이전 Hub에만 있습니다. 이 iPad는 그 Hub의 백업 여부를 모릅니다.")
        }
        return lines.joined(separator: "\n")
    }

    static func text(_ notice: StorageScreen.Notice) -> String {
        switch notice {
        case .freed(let dropped) where dropped.left.isEmpty: "원본 \(dropped.deleted.count)개를 지웠습니다."
        case .freed(let dropped): "원본 \(dropped.deleted.count)개를 지웠습니다. \(dropped.left.count)개는 지우지 못했습니다."
        case .failed(let why): "저장 공간을 읽거나 정리하지 못했습니다. \(why)"
        }
    }
}
