import CampusLifeKit
import Combine
import SwiftUI
import UIKit
import Wire
import os

/// "이 쪽의 필기": what the user can do about the handwriting of one page (#17 PR6b). It asks what the kit says there is to
/// ask (Handwriting.matters), and what a press does or refuses is the kit's too.
@MainActor
final class MattersScreen: ObservableObject, Identifiable {
    enum Picture {
        case coming
        case drawn(UIImage)
        /// All of it was erased: there is nothing more to see.
        case erased
        /// Why it cannot be shown.
        case missing(String)
    }

    @Published private(set) var matters: InkMatters?
    /// By the strokes they are of.
    @Published private(set) var pictures: [String: Picture] = [:]
    /// The strokes of the layers that were on the screen.
    @Published private(set) var seen: Set<String> = []
    /// What the last press came to, when nothing was done.
    @Published private(set) var said: String?
    /// While a press waits for the files, or for a pass to end.
    @Published private(set) var isWaiting = false

    let page: InkPage
    let paper: UIImage?
    let rejected: RejectedScreen
    private let box: PageBox
    private let works: InkWorks
    private let adopted: (_ hasLeft: Bool) -> Void
    private let left = OSAllocatedUnfairLock(initialState: false)
    private var hasLeft: Bool { left.withLock { $0 } }
    /// The files being fetched, so that a reload does not ask for them again.
    private var fetching: Set<String> = []

    /// adopted: another Device's handwriting is this iPad's now, or the user picked one of its own, to be written on.
    /// hasLeft: the user left before that was done.
    init(page: InkPage, box: PageBox, paper: UIImage?, works: InkWorks, adopted: @escaping (_ hasLeft: Bool) -> Void) {
        (self.page, self.box, self.paper, self.works, self.adopted) = (page, box, paper, works, adopted)
        rejected = works.rejected
        reload()
    }

    /// The user left: what is still fetched is of no use, and nothing is done with it.
    func close() {
        left.withLock { $0 = true }
    }

    /// again: what did not come before may come now.
    func reload(again: Bool = false) {
        rejected.reload()
        let (ink, page) = (works.ink, page)
        Task { [weak self] in
            let read = await Task.detached { Result { try ink.matters(on: page) } }.value
            guard let self else { return }
            switch read {
            case .success(let matters): show(matters, again: again)
            case .failure(let error): said = "이 쪽의 필기를 읽지 못했습니다. \(error)"
            }
        }
    }

    /// The refused handwriting of the page, as "확인 필요" has it.
    func refused(_ entries: [Rejected.Entry]) -> [Rejected.Entry] {
        entries.filter { $0.ink?.page == page }
    }

    // MARK: pictures

    private func show(_ matters: InkMatters, again: Bool) {
        self.matters = matters
        let sides = [matters.conflict?.sibling, matters.conflict?.original].compactMap { $0 } + matters.own + matters.others
        for side in sides {
            let strokes = side.layer.strokes
            switch pictures[strokes] {
            case .drawn, .erased: continue
            case .missing where !again && side.look != .notDrawn: continue
            default: break
            }
            switch side.look {
            case nil: pictures[strokes] = .erased
            case .notDrawn: pictures[strokes] = .missing("Hub가 이 필기를 아직 그리지 않았거나 그리지 못했습니다.")
            case .drawing(let sha256): draw(strokes, from: sha256, isOverlay: false)
            case .overlay(let sha256): draw(strokes, from: sha256, isOverlay: true)
            }
        }
        for refused in matters.refused where pictures[refused.strokes] == nil {
            draw(refused.strokes, from: refused.drawing, isOverlay: false)
        }
    }

    private func draw(_ strokes: String, from sha256: String, isOverlay: Bool) {
        guard fetching.insert(strokes).inserted else { return }
        pictures[strokes] = .coming
        let (ink, files, box, left) = (works.ink, works.files, box, left)
        Task { [weak self] in
            let (image, reason) = await Task.detached { () -> (UIImage?, MaterialFiles.Reason?) in
                var file = ink.file(sha256)
                if file == nil {
                    switch try? files.open(sha256, large: true, stopped: { left.withLock { $0 } }) {
                    case .ready(let opened): file = opened
                    case .unavailable(let reason): return (nil, reason)
                    case .large, .progress, nil: return (nil, .offline)
                    }
                }
                guard let file else { return (nil, nil) }
                return (isOverlay ? PencilInk.image(ofOverlay: file, on: box) : try? PencilInk.image(ofDrawing: file, on: box), nil)
            }.value
            guard let self else { return }
            fetching.remove(strokes)
            pictures[strokes] = image.map(Picture.drawn) ?? .missing(
                reason.map { "이 필기를 받지 못했습니다. \(MaterialViewer.why($0))" } ?? "이 필기의 파일을 읽지 못해 그릴 수 없습니다."
            )
        }
    }

    /// The picture of strokes is on the screen.
    func saw(_ strokes: String) {
        seen.insert(strokes)
    }

    // MARK: presses

    func hasSeenBoth(_ conflict: InkConflict) -> Bool {
        seen.isSuperset(of: [conflict.sibling.layer.strokes, conflict.original.layer.strokes])
    }

    func choose(_ keep: LayerKept, of conflict: InkConflict) {
        let (ink, seen) = (works.ink, seen)
        wait { try ink.resolve(conflict.sibling.layer, conflict.original.layer, keep: keep, seen: seen) } then: { screen, chosen in
            switch chosen {
            case .done: screen.said = nil
            case .changed: screen.said = Self.changed
            case .isWrittenOn: screen.said = RejectedScreen.isWrittenOn
            case .unseen: screen.said = Self.unseen
            // the sheet says it for as long as it is so (InkMatters.isAhead)
            case .isAhead: break
            }
        }
    }

    func goOn(in side: InkSide) {
        let (ink, files, left) = (works.ink, works.files, left)
        let hasLeft: @Sendable () -> Bool = { left.withLock { $0 } }
        wait { try ink.adopt(side.layer, hasLeft: hasLeft) { try files.open($0, large: true, stopped: hasLeft) } } then: { screen, adopted in
            switch adopted {
            case .done: screen.adopted(screen.hasLeft)
            case .changed: screen.said = Self.changed
            case .isWrittenOn: screen.said = RejectedScreen.isWrittenOn
            case .left: break
            case .newer: screen.said = "더 새 버전의 앱으로 쓴 필기입니다. 앱을 업데이트하면 이어 쓸 수 있습니다."
            case .unavailable(let reason): screen.said = "이어 쓰는 데 필요한 파일을 받지 못해 시작하지 않았습니다. \(MaterialViewer.why(reason))"
            }
        }
    }

    /// The pen goes on in side, one of this iPad's own. What a canvas has still to save goes on where it was written, and a
    /// canvas opened before that is saved would too.
    func pick(_ side: InkSide) {
        if works.desk.openCanvas(on: page) != nil || works.desk.unsaved(on: page) != nil {
            said = RejectedScreen.isWrittenOn
            return
        }
        let ink = works.ink
        wait { try ink.pick(side.layer) } then: { screen, isPicked in
            if isPicked { screen.adopted(screen.hasLeft) } else { screen.said = Self.changed }
        }
    }

    private func wait<Answer: Sendable>(
        _ press: @escaping @Sendable () throws -> Answer, then: @escaping @MainActor (MattersScreen, Answer) -> Void
    ) {
        guard !isWaiting else { return }
        isWaiting = true
        said = nil
        // Holds the screen until the press is done: the sheet may be gone by then, and the pen still has to hear of it.
        Task {
            let answer = await Task.detached(priority: .userInitiated) { Result { try press() } }.value
            isWaiting = false
            switch answer {
            case .success(let answer): then(self, answer)
            case .failure(let error): said = "하지 못했습니다. \(error)"
            }
            reload()
            works.refresh()
        }
    }

    static let changed = "그 사이 이 쪽의 필기가 달라져 아무것도 바꾸지 않았습니다. 지금 모습을 보고 다시 고르세요."
    static let isAhead = "이 iPad에서 이 쪽에 쓴 필기를 아직 Hub와 맞추지 못했습니다. 동기화한 뒤 고르세요. 그때까지 두 필기는 모두 남아 있습니다."
    static let unseen = "둘 다 이 화면에 보인 뒤에만 하나를 고를 수 있습니다. \"둘 다 두기\"는 지금도 할 수 있고, 아무 필기도 잃지 않습니다."
}
