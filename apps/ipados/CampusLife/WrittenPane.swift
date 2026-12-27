import CampusLifeKit
import PDFKit
import SwiftUI

/// A PDF with its handwriting: the pages, "필기", and what the page on the screen has to say of its handwriting (#17).
struct WrittenPane: View {
    @ObservedObject var ink: InkScreen
    let document: PDFDocument
    let page: PDFPaneView.Ask
    /// The page on the screen, from 0.
    let current: Int
    let turn: (Int) -> Void
    let turned: (Int) -> Void

    var body: some View {
        PDFPaneView(document: document, page: page, current: current, ink: ink, writes: ink.mode == .writing, turned: { turnedTo in
            ink.turned(to: turnedTo)
            turned(turnedTo)
        })
        .overlay(alignment: .topLeading) { notes }
        .overlay(alignment: .bottomTrailing) {
            HStack(spacing: 12) {
                if ink.mode == .writing {
                    Button { turn(current - 1) } label: {
                        Label("이전 쪽", systemImage: "chevron.left").frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                        .disabled(current == 0)
                        .accessibilityIdentifier("ink.previous")
                }
                Text("\(current + 1) / \(document.pageCount)쪽")
                    .font(.caption.monospacedDigit())
                    .accessibilityIdentifier("pdf-page")
                if ink.mode == .writing {
                    Button { turn(current + 1) } label: {
                        Label("다음 쪽", systemImage: "chevron.right").frame(width: 44, height: 44).contentShape(Rectangle())
                    }
                        .disabled(current + 1 >= document.pageCount)
                        .accessibilityIdentifier("ink.next")
                }
            }
            .labelStyle(.iconOnly)
            .padding(.horizontal, 10)
            .padding(.vertical, 4)
            .background(.thinMaterial, in: Capsule())
            .padding()
        }
        .sheet(item: Binding(get: { ink.matters }, set: { if $0 == nil { ink.leaveMatters() } }), onDismiss: { ink.mattersGone() }) { matters in
            MattersSheet(screen: matters, close: { ink.leaveMatters() })
        }
        .toolbar {
            if let page = ink.pages[ink.number], page.conflicts + page.refused + page.others + page.pickable > 0 {
                ToolbarItem(placement: .primaryAction) {
                    Button("이 쪽의 필기", systemImage: "square.3.layers.3d") { ink.openMatters(on: paper) }
                        .labelStyle(.titleAndIcon)
                        .accessibilityIdentifier("ink.matters")
                }
            }
            ToolbarItem(placement: .primaryAction) {
                if ink.mode == .writing {
                    Button("필기 마침") { ink.stop() }.accessibilityIdentifier("ink.stop")
                } else {
                    Button("필기", systemImage: "pencil.tip.crop.circle") { ink.write() }
                        .labelStyle(.titleAndIcon)
                        .accessibilityIdentifier("ink.write")
                }
            }
        }
    }

    private var paper: UIImage? {
        document.page(at: Int(ink.number) - 1).map { $0.thumbnail(of: CGSize(width: 900, height: 900), for: .cropBox) }
    }

    @ViewBuilder private var notes: some View {
        let said = InkWords.of(ink.pages[ink.number] ?? InkPages.Page(), unreadable: ink.unreadable.contains(ink.number), isWritten: ink.canvas != nil)
        if ink.isOpening || ink.notice != nil || !said.isEmpty || !ink.unsaved.isEmpty {
            VStack(alignment: .leading, spacing: 6) {
                if let unsaved = InkWords.of(ink.unsaved) {
                    Text(unsaved).foregroundStyle(.red).accessibilityIdentifier("ink.unsaved")
                    Button("저장 다시 시도") { ink.again() }
                }
                if ink.isOpening { ProgressView("이 쪽의 필기를 여는 중…") }
                if let notice = ink.notice { Text(notice).accessibilityIdentifier("ink.notice") }
                ForEach(said, id: \.self) { Text($0) }
                if case .unavailable? = ink.pages[ink.number]?.missing {
                    Button("필기 다시 받기") { ink.reload(again: true) }
                }
            }
            .font(.caption)
            .padding(10)
            .frame(maxWidth: 360, alignment: .leading)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
            .padding()
        }
    }
}

/// What the screens say of handwriting.
enum InkWords {
    /// Of a page, in the order the user can do something about it.
    static func of(_ page: InkPages.Page, unreadable: Bool, isWritten: Bool = false) -> [String] {
        var said: [String] = []
        if page.refused > 0 {
            // A canvas opened before the Hub refused them has their strokes.
            let unseen = isWritten ? "" : " 여기에는 보이지 않습니다."
            said.append("Hub가 받지 않은 필기가 이 쪽에 \(page.refused)개 있습니다.\(unseen) \"이 쪽의 필기\"나 \"확인 필요\"에서 다시 저장하거나 버리세요.")
        }
        if page.conflicts > 0 { said.append("이 쪽에 서로 어긋난 필기가 있습니다. 둘 다 남겨 두고 겹쳐 보입니다. 어느 것을 둘지 \"이 쪽의 필기\"에서 고르세요.") }
        if isWritten && page.pickable > 0 {
            said.append("이 쪽에 이 iPad의 필기가 더 있습니다. 지금 이어 쓰는 필기만 지울 수 있습니다. 다른 필기에 이어 쓰거나 그것을 지우려면 \"필기 마침\"을 누르고 \"이 쪽의 필기\"에서 고르세요.")
        }
        if let missing = page.missing {
            let what = page.showsBefore ? "다른 필기의 바뀐 내용을" : page.layers.isEmpty ? "이 쪽의 필기를" : "이 쪽의 필기 일부를"
            switch missing {
            case .notDrawn: said.append("\(what) Hub가 아직 그리지 않았거나 그리지 못했습니다.")
            case .coming: said.append("\(what) Hub에서 받는 중입니다.")
            case .unavailable(let reason):
                said.append("\(what) 받지 못했습니다. " + (reason == .cleared ? "받은 사본이 정리되었습니다." : MaterialViewer.why(reason)))
            }
            if page.showsBefore { said.append("바뀌기 전의 필기를 보입니다.") }
        }
        if unreadable { said.append("이 쪽의 필기 일부를 그리지 못했습니다. 필기는 지워지지 않았습니다.") }
        return said
    }

    /// Of what is only in memory, a line for each document and reason; nil when nothing is. name says which document, where
    /// more than one may be meant.
    static func of(_ unsaved: [UnsavedInk], name: ((String) -> String?)? = nil) -> String? {
        let targets = unsaved.map(\.page.target).reduce(into: [String]()) { if !$0.contains($1) { $0.append($1) } }
        let lines = targets.flatMap { target in
            [(true, true), (true, false), (false, true), (false, false)].compactMap { isTooLarge, isOnThePage -> String? in
                let pages = unsaved
                    .filter { $0.page.target == target && ($0.trouble == .tooLarge) == isTooLarge && $0.isOnThePage == isOnThePage }
                    .map(\.page.number)
                if pages.isEmpty { return nil }
                let document = name.map { "\($0(target) ?? "이름을 알 수 없는 문서") · " } ?? ""
                let numbers = Set(pages).sorted().map { "\($0)쪽" }.joined(separator: ", ")
                return "\(document)\(numbers)\(isOnThePage ? "의" : "을 떠난 뒤에 끝난") 필기를 저장하지 못했습니다. \(why(isTooLarge, isOnThePage))"
            }
        }
        return lines.isEmpty ? nil : (lines + ["저장하기 전에 앱이 꺼지면 사라집니다."]).joined(separator: "\n")
    }

    private static func why(_ isTooLarge: Bool, _ isOnThePage: Bool) -> String {
        switch (isTooLarge, isOnThePage) {
        case (true, true): "한 쪽에 담을 수 있는 양을 넘었습니다. 그 쪽의 필기를 조금 지우면 저장합니다."
        case (true, false): "한 쪽에 담을 수 있는 양을 넘었고, 지금 그 쪽에 보이지 않아 줄일 수 없습니다. \"버리기\"로 버릴 수 있습니다."
        case (false, true): "iPad에 남은 공간이 모자랄 수 있습니다."
        case (false, false): "iPad에 남은 공간이 모자랄 수 있습니다. 공간을 비운 뒤 \"저장 다시 시도\"를 누르세요."
        }
    }
}

/// On the list of the documents: handwriting that is only in memory, of pages no window writes on.
struct UnsavedInkRow: View {
    @ObservedObject var works: InkWorks
    /// The name of the document whose PDF has a sha256.
    let name: (String) -> String?
    @State private var dropping: [UnsavedInk]?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(InkWords.of(works.unsaved, name: name) ?? "").foregroundStyle(.red)
            HStack {
                Button("저장 다시 시도") { works.again() }
                Button("버리기", role: .destructive) { dropping = works.unsaved }
            }
            .buttonStyle(.borderless)
        }
        .confirmationDialog(
            "저장하지 못한 필기를 버릴까요? 되찾을 수 없습니다.", isPresented: Binding(get: { dropping != nil }, set: { if !$0 { dropping = nil } }),
            titleVisibility: .visible, presenting: dropping
        ) { asked in
            Button("버리기", role: .destructive) { works.drop(asked) }
        } message: { asked in
            Text(InkWords.of(asked, name: name) ?? "")
        }
    }
}
