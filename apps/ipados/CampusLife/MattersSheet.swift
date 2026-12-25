import CampusLifeKit
import SwiftUI
import Wire

struct MattersSheet: View {
    @ObservedObject var screen: MattersScreen
    @ObservedObject private var rejected: RejectedScreen
    let close: () -> Void
    @State private var asked: Asked?
    @State private var discarding: Rejected.Entry?

    /// What the user is asked about before it is done.
    private enum Asked {
        case keep(LayerKept, InkConflict)
        case goOn(InkSide)
    }

    init(screen: MattersScreen, close: @escaping () -> Void) {
        self.screen = screen
        rejected = screen.rejected
        self.close = close
    }

    var body: some View {
        NavigationStack {
            Form {
                if let said = screen.said {
                    Section { Text(said).foregroundStyle(.red).accessibilityIdentifier("matters.said") }
                }
                if screen.isWaiting { Section { ProgressView("처리하는 중…") } }
                if let conflict = screen.matters?.conflict { choice(conflict) }
                ForEach(screen.refused(rejected.entries)) { refused($0) }
                if let matters = screen.matters, !matters.own.isEmpty { picking(matters) }
                if let others = screen.matters?.others, !others.isEmpty { goingOn(others) }
                if let matters = screen.matters, matters.conflict == nil, matters.others.isEmpty, matters.own.isEmpty, screen.refused(rejected.entries).isEmpty {
                    Text("이 쪽의 필기에 확인할 것이 없습니다.").foregroundStyle(.secondary)
                }
            }
            .disabled(screen.isWaiting)
            .navigationTitle("\(screen.page.number)쪽의 필기")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("닫기", action: close).accessibilityIdentifier("matters.close") }
            }
        }
        .confirmationDialog(title, isPresented: isAsked, titleVisibility: .visible, presenting: asked) { asked in
            switch asked {
            case .keep(let keep, let conflict):
                Button("이것만 두기", role: .destructive) { screen.choose(keep, of: conflict) }
            case .goOn(let side): Button("이어 쓰기") { screen.goOn(in: side) }
            }
        } message: { asked in
            switch asked {
            case .keep(let keep, let conflict): Text(MattersWords.lost(keep == .sibling ? conflict.original : conflict.sibling))
            case .goOn: Text(MattersWords.goingOn)
            }
        }
        .onChange(of: rejected.entries) { screen.reload() }
        .onDisappear { rejected.seen() }
    }

    private var isAsked: Binding<Bool> { Binding(get: { asked != nil }, set: { if !$0 { asked = nil } }) }

    private var title: String {
        if case .goOn? = asked { "이 필기에 이어 쓸까요?" } else { "이 필기만 둘까요?" }
    }

    // MARK: the choice

    private func choice(_ conflict: InkConflict) -> some View {
        let isSeen = screen.hasSeenBoth(conflict), isAhead = screen.matters?.isAhead == true
        return Section {
            if conflict.isAskedAgain { Text(MattersWords.askedAgain) }
            if isAhead { Text(MattersScreen.isAhead).accessibilityIdentifier("matters.ahead") }
            // Side by side, so that both are before the user at once.
            HStack(alignment: .top, spacing: 16) {
                ForEach([LayerKept.original, .sibling], id: \.self) { keep in
                    let side = keep == .original ? conflict.original : conflict.sibling
                    VStack(alignment: .leading, spacing: 8) {
                        told(side)
                        picture(side.layer.strokes)
                        Button("이것만 두기") { asked = .keep(keep, conflict) }
                            .disabled(!isSeen || isAhead)
                            .accessibilityIdentifier("matters.keep.\(keep.rawValue)")
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            .buttonStyle(.bordered)
            if !isSeen && !isAhead { Text(MattersScreen.unseen).font(.caption).foregroundStyle(.secondary) }
            Button("둘 다 두기") { screen.choose(.both, of: conflict) }.disabled(isAhead).accessibilityIdentifier("matters.keep.both")
        } header: {
            Text("어긋난 필기")
        } footer: {
            Text(MattersWords.about(conflicts: screen.matters?.conflicts ?? 1))
        }
    }

    @ViewBuilder private func told(_ side: InkSide) -> some View {
        Text(MattersWords.who(side)).font(.headline)
        if let when = MattersWords.when(side) { Text(when).font(.caption).foregroundStyle(.secondary) }
    }

    /// Its identity is that of the strokes: others in its place are seen anew.
    private func picture(_ strokes: String) -> some View { drawn(strokes).id(strokes) }

    @ViewBuilder private func drawn(_ strokes: String) -> some View {
        switch screen.pictures[strokes] {
        case .coming, nil: ProgressView("필기를 받는 중…")
        case .erased: Text("모두 지워 획이 없습니다.").onAppear { screen.saw(strokes) }
        case .missing(let why): Text(why).font(.caption).accessibilityIdentifier("matters.missing")
        case .drawn(let image):
            ZStack {
                if let paper = screen.paper { Image(uiImage: paper).resizable() }
                Image(uiImage: image).resizable()
            }
            .aspectRatio(image.size, contentMode: .fit)
            .frame(maxHeight: 420)
            .background(.white)
            .border(.separator)
            .accessibilityElement()
            .accessibilityLabel("필기 그림")
            .onAppear { screen.saw(strokes) }
        }
    }

    // MARK: this iPad's own

    private func picking(_ matters: InkMatters) -> some View {
        Section {
            ForEach(matters.own) { side in
                HStack(alignment: .top, spacing: 16) {
                    picture(side.layer.strokes).frame(width: 160)
                    VStack(alignment: .leading, spacing: 8) {
                        told(side)
                        if side.id == matters.goesOnIn {
                            Text("지금 이어 쓰는 필기")
                        } else {
                            Button("이 필기에 이어 쓰기") { screen.pick(side) }
                                .buttonStyle(.bordered)
                                .accessibilityIdentifier("matters.pick")
                        }
                    }
                }
            }
        } header: {
            Text("이 iPad의 필기")
        } footer: {
            Text(MattersWords.picking)
        }
    }

    // MARK: another Device's

    private func goingOn(_ others: [InkSide]) -> some View {
        Section {
            ForEach(others) { side in
                HStack(alignment: .top, spacing: 16) {
                    picture(side.layer.strokes).frame(width: 220)
                    VStack(alignment: .leading, spacing: 8) {
                        told(side)
                        Button("이어 쓰기") { asked = .goOn(side) }
                            .buttonStyle(.bordered)
                            .accessibilityIdentifier("matters.go-on")
                    }
                }
            }
        } header: {
            Text("다른 기기의 필기")
        } footer: {
            Text(MattersWords.goingOn)
        }
    }

    // MARK: refused

    private func refused(_ entry: Rejected.Entry) -> some View {
        Section("Hub가 받지 않은 필기") {
            HStack(alignment: .top, spacing: 16) {
                if let ink = entry.ink { picture(ink.strokes).frame(width: 220) }
                VStack(alignment: .leading, spacing: 8) {
                    Text(entry.why)
                    if let milliseconds = entry.answeredAtMs {
                        Text(RejectedView.when(answeredAtMs: milliseconds)).font(.caption).foregroundStyle(.secondary)
                    }
                    if let left = rejected.notDropped, left.seq == entry.seq { Text(left.text).font(.caption).foregroundStyle(.red) }
                    HStack {
                        if entry.ink?.isSavable == true {
                            Button("다시 저장") { rejected.saveAgain(entry) }.accessibilityIdentifier("matters.save-again")
                        }
                        Button("버리기", role: .destructive) { discarding = entry }.accessibilityIdentifier("matters.discard")
                    }
                    .buttonStyle(.bordered)
                    .confirmationDialog(
                        RejectedView.discardsInk, isPresented: Binding(get: { discarding == entry }, set: { if !$0 { discarding = nil } }),
                        titleVisibility: .visible
                    ) {
                        Button("버리기", role: .destructive) { rejected.discard(entry) }
                    } message: {
                        Text(RejectedView.question(entry))
                    }
                }
            }
        }
    }
}

/// What "이 쪽의 필기" says.
enum MattersWords {
    static func who(_ side: InkSide) -> String { side.layer.isOwn ? "이 iPad" : "다른 기기" }

    /// Never told as the time of writing, which nothing here knows.
    static func when(_ side: InkSide) -> String? {
        side.drawnAt.map { "Hub가 그린 때: \(RejectedView.when(answeredAtMs: $0.millisecondsSinceEpoch))" }
    }

    static func lost(_ side: InkSide) -> String {
        "다른 필기(\([who(side), when(side)].compactMap { $0 }.joined(separator: " · ")))는 모든 기기에서 사라지고, 앱에서 되돌릴 수 없습니다."
    }

    static func about(conflicts: Int) -> String {
        let more = conflicts > 1 ? " 이 쪽에 이런 필기가 \(conflicts)개 있어 하나씩 묻습니다." : ""
        return "같은 필기를 서로 모르고 따로 고친 것입니다. 둘 다 두면 지금처럼 겹쳐 보이고, 이 둘은 다시 묻지 않습니다.\(more)"
    }

    static let askedAgain = "전에 고르셨지만 그 사이 필기가 달라져 Hub가 아무것도 바꾸지 않았습니다. 지금 모습을 보고 다시 고르세요."

    static let picking = """
        이 쪽에 이 iPad의 필기가 여럿입니다. 펜과 지우개는 한 번에 한 필기에만 쓰입니다. 여기서 고른 필기에 이어 쓰고, \
        고르기만 해서는 아무 필기도 바뀌지 않습니다.
        """

    static let goingOn = """
        다른 기기의 필기를 이 iPad의 필기로 복사해 이어 씁니다. 원래 필기는 Hub에 남지만 어느 기기에서도 더는 그리지 않습니다. \
        그 기기에서 원래 필기를 더 쓰면 어긋난 필기가 되어, 어느 것을 둘지 묻습니다.
        """
}
