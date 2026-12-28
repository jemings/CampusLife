import AVKit
import CampusLifeKit
import Combine
import PDFKit
import Wire

/// What one window has open of "Hub의 자료" (#178 decision 5), with the PDF, the handwriting and the player it is shown
/// with. RootView holds it, so it lasts as long as the window does and not as a view that draws it: SwiftUI lets go of what
/// a view off the screen holds (#280). The handwriting and the playback end when what is open is closed, here or by
/// the Hub (decision 10), or another is opened (decision 6); the rules are ViewerWindow's.
@MainActor
final class ViewerScreen: ObservableObject {
    @Published private(set) var state: ViewerWindow.State
    /// The PDF open, once it was read.
    @Published private(set) var document: PDFDocument?
    /// Whether the file open does not read as a PDF.
    @Published private(set) var isUnreadable = false

    private let window: ViewerWindow
    private let works: InkWorks
    private let sound: SoundDesk
    private let held = Held()
    private var shown: Shown?

    /// What has to be ended, not only let go of. Each change of it comes with one of state.
    @MainActor private final class Held {
        var ink: InkScreen?
        var playback: Playback?

        func endInk() {
            ink?.close()
            ink = nil
        }

        func endPlayback() {
            playback?.end()
            playback = nil
        }
    }

    /// A copy fetched again after it went is read again, though its path is the same.
    private struct Shown: Equatable {
        let id: Int
        let attempt: Int
    }

    init(window: ViewerWindow, works: InkWorks, sound: SoundDesk) {
        self.window = window
        self.works = works
        self.sound = sound
        state = window.state
        // As CardsScreen: what a press does shows in the same turn.
        window.changed = { [weak self] in
            if Thread.isMainThread {
                MainActor.assumeIsolated { self?.take() }
            } else {
                Task { @MainActor in self?.take() }
            }
        }
    }

    /// The window is gone, whoever closed it: what was drawn is handed over, the pen is free and the sound stops.
    deinit {
        Task { @MainActor [held] in
            held.endInk()
            held.endPlayback()
        }
    }

    /// The handwriting of the PDF open.
    var ink: InkScreen? { held.ink }

    /// The player of the recording open.
    var playback: Playback? { held.playback }

    func view(_ entry: MaterialShelf.Entry, page: Int = 0) { window.view(entry, page: page) }

    func open(_ jump: Jump, name: String?, mediaType: String? = nil) { window.open(jump, name: name, mediaType: mediaType) }

    /// A citation that opens nothing here: words says why.
    func miss(_ words: String) { window.miss(words) }

    func missedSeen() { window.missedSeen() }

    /// The user goes to a screen; the sheet of the document would be over it.
    func showScreen() {
        held.ink?.leaveMatters()
        window.showScreen()
    }

    func showDocument() { window.showDocument() }

    func showAlone(_ alone: Bool) { window.showAlone(alone) }

    func turned(page: Int) { window.turned(page: page) }

    func go(to page: Int) { window.go(to: page) }

    func show(text: Bool) { window.show(text: text) }

    func export(_ entry: MaterialShelf.Entry) { window.export(entry) }

    /// A copy of file under name for the save sheet; exported(_:) removes it once the sheet ends.
    func exportCopy(of file: URL, name: String?) -> URL { window.exportCopy(of: file, name: name) }

    func exported(_ copy: URL) { window.exported(copy) }

    func fetchLarge(_ purpose: MaterialsModel.Purpose) { window.fetchLarge(purpose) }

    func retry(_ purpose: MaterialsModel.Purpose) { window.retry(purpose) }

    func close(_ purpose: MaterialsModel.Purpose) { window.close(purpose) }

    /// Takes the window's state as it is now, not the one a change came with: a later change may have come first.
    private func take() {
        let now = window.state
        if let ink = held.ink, ink.target != now.open?.paper { held.endInk() }
        if now.open?.id != state.open?.id || now.open?.step == .purged {
            held.endPlayback()
            shown = nil
            document = nil
            isUnreadable = false
        }
        state = now
        guard let open = now.open else { return }
        held.ink?.turned(to: open.page)
        if case .showing(let file, let attempt) = open.step, shown != Shown(id: open.id, attempt: attempt) {
            shown = Shown(id: open.id, attempt: attempt)
            show(open, from: file)
        }
    }

    private func show(_ open: MaterialsModel.Session, from file: URL) {
        document = nil
        isUnreadable = false
        if case .time(let ms, let mediaType)? = open.place {
            let playback = Playback(sound: sound)
            playback.load(file: file, mediaType: mediaType, at: ms)
            held.playback = playback
        }
        guard let paper = open.paper else { return }
        // Held before it is read, so no cleanup takes it while it is open (#17).
        let ink = held.ink ?? works.screen(paper)
        held.ink = ink
        // Where the pen is stays before the user, though the window becomes too narrow for both in the middle of a stroke.
        ink.began = { [weak self] in self?.showDocument() }
        ink.turned(to: open.page)
        if let read = PDFDocument(url: file) {
            document = read
            window.opened(pages: read.pageCount)
        } else if !FileManager.default.fileExists(atPath: file.path) {
            window.lost()
        } else {
            isUnreadable = true
        }
    }
}

/// The player of a recording and where the transcript marks it: where it was sought, then where it plays. Of all windows,
/// only the one last pressed sounds (#178 decision 5).
@MainActor
final class Playback: ObservableObject {
    @Published private(set) var player: AVPlayer?
    @Published private var playhead = Playhead()
    private let sound: SoundDesk
    private let id = UUID()
    private var rates: AnyCancellable?

    init(sound: SoundDesk = SoundDesk()) {
        self.sound = sound
    }

    /// The time whose line the transcript marks.
    var shownMs: Int64 { playhead.ms }

    /// Shows file at ms, silent until the user plays it.
    func load(file: URL, mediaType: String?, at ms: Int64) {
        let next = MediaPane.player(file: file, mediaType: mediaType)
        player = next
        // The player's own controls start it too.
        rates = NotificationCenter.default.publisher(for: AVPlayer.rateDidChangeNotification, object: next)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.rateChanged() }
        seek(ms)
    }

    private func rateChanged() {
        guard let player, player.rate > 0 else { return }
        sound.take(id, silence: { [weak self] in
            MainActor.assumeIsolated { self?.player?.pause() }
        })
    }

    /// The recording is closed.
    func end() {
        rates = nil
        player?.pause()
        player = nil
        sound.release(id)
    }

    /// Plays from ms, as the user asks with a tap on its line.
    func play(from ms: Int64) {
        seek(ms)
        player?.play()
    }

    /// Goes to ms, playing or not as before; the transcript marks the line there at once.
    private func seek(_ ms: Int64) {
        let move = playhead.move(to: ms)
        player?.seek(to: CMTime(value: ms, timescale: 1000), toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] _ in
            Task { @MainActor in self?.playhead.ended(move) }
        }
    }

    /// Where the player is now, while it plays.
    func follow() {
        guard let player, player.rate > 0 else { return }
        playhead.follow(Int64((player.currentTime().seconds * 1000).rounded(.down)))
    }
}
