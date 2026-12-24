import AVKit
import CampusLifeKit
import PDFKit
import SwiftUI
import UIKit
import Wire

/// "Hub의 자료": the files the Hub sent by course, opened in PDFKit, kept offline or saved elsewhere. The scene keeps
/// the course, the document and the page open (decision 15).
struct MaterialsView: View {
    @ObservedObject var screen: MaterialsScreen
    @ObservedObject var works: InkWorks
    let toPairing: () -> Void
    @SceneStorage("materials.course") private var course: String?
    @SceneStorage("materials.document") private var document: String?
    @SceneStorage("materials.page") private var page = 0
    @State private var restored = false
    @State private var clearing = false
    @State private var saved = false

    var body: some View {
        List {
            if screen.shelf.courses.isEmpty && screen.shelf.unfiled.isEmpty {
                Text("Hub에서 온 자료가 아직 없습니다.")
                    .foregroundStyle(.secondary)
            }
            if !works.unsaved.isEmpty {
                UnsavedInkRow(works: works, name: { screen.name(of: $0) })
            }
            ForEach(screen.shelf.courses) { course in
                Section {
                    ForEach(course.entries) { entry in
                        row(entry, in: course.id)
                    }
                } header: {
                    Text(course.term.map { "\(course.title) · \($0)" } ?? course.title)
                }
            }
            if !screen.shelf.unfiled.isEmpty {
                Section("과목 없음") {
                    ForEach(screen.shelf.unfiled) { entry in
                        row(entry, in: nil)
                    }
                }
            }
        }
        .navigationTitle("Hub의 자료")
        .toolbar {
            Button("내려받은 자료 지우기", role: .destructive) { clearing = true }
        }
        .confirmationDialog(
            "내려받은 자료를 이 iPad에서 지웁니다. 보관한 자료도 지웁니다. 필기한 PDF와 열어 둔 PDF는 남깁니다. Hub에는 그대로 있습니다.",
            isPresented: $clearing, titleVisibility: .visible
        ) {
            Button("지우기", role: .destructive) { screen.clear() }
        }
        .alert("내려받은 자료를 지웠습니다. Hub에는 그대로 있습니다.", isPresented: clearedShown) {
            Button("확인") {}
        }
        .alert("저장했습니다.", isPresented: $saved) {
            Button("확인") {}
        }
        .alert(screen.missed ?? "", isPresented: Binding(get: { screen.missed != nil }, set: { if !$0 { screen.missedSeen() } })) {
            Button("확인") {}
        }
        .fullScreenCover(isPresented: viewing) {
            if let session = screen.session {
                MaterialViewer(
                    screen: screen, works: works, session: session,
                    close: close,
                    toPairing: {
                        close()
                        toPairing()
                    },
                    exported: { picked in
                        saved = picked
                        close()
                    },
                    turned: { turnedTo in
                        page = turnedTo
                        screen.turned(page: turnedTo)
                    }
                )
            }
        }
        .onAppear {
            screen.reload()
            restore()
        }
        .onChange(of: screen.shelf) {
            restore()
        }
    }

    private func row(_ entry: MaterialShelf.Entry, in courseID: String?) -> some View {
        Button {
            course = courseID
            document = entry.id
            page = 0
            screen.view(entry)
        } label: {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(entry.attachment.originalFilename ?? "이름 없는 파일")
                    if let session = entry.session {
                        Text(session.date.map { "\(session.title) · \($0)" } ?? session.title)
                            .font(.caption).foregroundStyle(.secondary)
                    }
                    if let note = Self.note(entry.material) {
                        Text(note).font(.caption).foregroundStyle(.secondary)
                    }
                }
                Spacer()
                if screen.isKept(entry) {
                    Image(systemName: "pin.fill").foregroundStyle(.orange)
                        .accessibilityLabel("보관함")
                }
            }
        }
        .swipeActions {
            if Self.opens(entry.material) {
                let kept = screen.isKept(entry)
                Button(kept ? "보관 해제" : "보관") { screen.keep(entry, !kept) }
                    .tint(.orange)
            }
            Button("저장") { screen.export(entry) }
        }
        .contextMenu {
            if Self.opens(entry.material) {
                let kept = screen.isKept(entry)
                Button(kept ? "보관 해제" : "오프라인으로 보관") { screen.keep(entry, !kept) }
            }
            Button("저장") { screen.export(entry) }
        }
    }

    static func opens(_ material: Wire.Material) -> Bool {
        switch material {
        case .original, .rendition: true
        case .noRendition, .unsupported, .identifying: false
        }
    }

    static func note(_ material: Wire.Material) -> String? {
        switch material {
        case .original, .rendition: nil
        case .identifying: "판별 중"
        case .noRendition: "열람용 PDF가 아직 없습니다. 원본을 저장할 수 있습니다."
        case .unsupported: "이 형식은 앱에서 열 수 없습니다. 원본을 저장할 수 있습니다."
        }
    }

    /// Opens again the document the scene had open, once the shelf holds it.
    private func restore() {
        guard !restored, screen.session == nil, let document else { return }
        guard let entry = screen.entry(document, under: course) else { return }
        restored = true
        screen.view(entry, page: page)
    }

    private func close() {
        document = nil
        page = 0
        screen.close()
    }

    private var viewing: Binding<Bool> {
        Binding(get: { screen.session != nil }, set: { if !$0 { close() } })
    }

    private var clearedShown: Binding<Bool> {
        Binding(get: { screen.cleared }, set: { if !$0 { screen.clearedSeen() } })
    }
}

/// One open: its progress, the file, why it did not open, the large-file question, or where to save it.
struct MaterialViewer: View {
    @ObservedObject var screen: MaterialsScreen
    let works: InkWorks
    let session: MaterialsModel.Session
    let close: () -> Void
    let toPairing: () -> Void
    /// Whether the user picked where to save, rather than cancelling.
    let exported: (Bool) -> Void
    let turned: (Int) -> Void
    @State private var showsText = false

    var body: some View {
        NavigationStack {
            content
                .navigationTitle(session.subject.name ?? "이름 없는 파일")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("닫기", action: close)
                    }
                    if case .shelved = session.subject, session.purpose == .view {
                        ToolbarItem(placement: .principal) {
                            Picker("보기", selection: $showsText) {
                                Text("문서").tag(false)
                                Text("텍스트").tag(true)
                            }
                            .pickerStyle(.segmented)
                        }
                    }
                }
        }
    }

    @ViewBuilder private var content: some View {
        switch session.step {
        case .fetching(let bytes, let of):
            if let bytes, let of {
                ProgressView(value: Double(bytes), total: Double(max(of, 1))) {
                    Text("Hub에서 받는 중: \(Self.size(bytes)) / \(Self.size(of))")
                }
                .padding()
            } else {
                ProgressView("Hub에서 받는 중…")
            }
        case .showing(let file, let attempt):
            if showsText {
                ExtractionPane(reading: screen.text)
            } else if case .time(let ms, let mediaType)? = screen.place {
                MediaPane(file: file, offsetMs: ms, mediaType: mediaType, transcript: screen.transcript)
            } else if case .picture? = screen.place {
                PicturePane(file: file)
            } else {
                DocumentPane(
                    screen: screen, works: works, blob: session.subject.viewedBlob, file: file, attempt: attempt, page: session.page,
                    slides: screen.slides, turned: turned
                )
            }
        case .unavailable(let reason):
            ContentUnavailableView {
                Label("열지 못했습니다", systemImage: "exclamationmark.triangle")
            } description: {
                Text(Self.why(reason))
            } actions: {
                switch reason {
                case .notPaired, .unauthorized, .otherHub:
                    Button("연결 화면으로", action: toPairing)
                case .cleared:
                    Button("다시 열기") { screen.retry() }
                default:
                    Button("다시 시도") { screen.retry() }
                }
            }
        case .large(let bytes):
            ContentUnavailableView {
                Label("큰 파일", systemImage: "antenna.radiowaves.left.and.right")
            } description: {
                Text("남은 \(Self.size(bytes))를 데이터 요금제 네트워크로 받을까요?")
            } actions: {
                Button("받기") { screen.fetchLarge() }
                Button("취소", action: close)
            }
        case .choosing(let file):
            ExportPicker(screen: screen, file: file, name: session.subject.name, done: exported)
        }
    }

    static func size(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    /// The reasons as Android words them, said of this iPad.
    static func why(_ reason: MaterialFiles.Reason) -> String {
        switch reason {
        case .notPaired: "이 iPad는 Hub와 연결되어 있지 않습니다."
        case .offline: "Hub에 닿지 않습니다. 노트북이 켜져 있고 이 iPad가 같은 Tailscale 네트워크에 있는지 확인하세요."
        case .notOnHub: "Hub에 이 파일이 없습니다. Hub에서 지워졌을 수 있습니다."
        case .unauthorized: "Hub가 이 iPad의 토큰을 받지 않았습니다. 연결 화면에서 상태를 확인하세요."
        case .otherHub: "연결한 Hub가 아닌 다른 Hub가 답했습니다. 연결 화면에서 확인하세요."
        case .damaged: "받은 파일이 Hub의 sha256과 맞지 않거나 이 iPad에 저장하지 못했습니다. 다시 받아 보세요."
        case .noRoom: "iPad에 남은 공간이 모자랍니다. 파일 크기에 더해 200 MB가 비어 있어야 합니다."
        case .cleared: "사본이 정리되어 멈췄습니다. 다시 열면 받습니다."
        }
    }
}

/// A PDF open at its page; a slide waiting for its page goes there once the deck's slide count is known. A copy fetched
/// again after it went is read again though its path is the same.
struct DocumentPane: View {
    @ObservedObject var screen: MaterialsScreen
    let works: InkWorks
    /// The sha256 of the PDF, which its handwriting is on.
    let blob: String?
    let file: URL
    let attempt: Int
    let page: Int
    let slides: Int64?
    let turned: (Int) -> Void
    @State private var document: PDFDocument?
    @State private var unreadable = false
    @State private var ink: InkScreen?
    /// The page the bar turned to, in place of the one asked for.
    @State private var turnedByBar: PDFPaneView.Ask?
    /// The page the reader is on, once it turned; until then the one asked for.
    @State private var current: Int?

    var body: some View {
        Group {
            if let document, let ink {
                WrittenPane(
                    ink: ink, document: document, page: turnedByBar ?? PDFPaneView.Ask(page: page),
                    current: min(current ?? page, document.pageCount - 1),
                    turn: { turnedByBar = PDFPaneView.Ask(page: $0, time: (turnedByBar?.time ?? 0) + 1) },
                    turned: { turnedTo in
                        current = turnedTo
                        turned(turnedTo)
                    }
                )
            } else if unreadable {
                ContentUnavailableView("열지 못했습니다", systemImage: "doc.questionmark", description: Text("PDF로 읽을 수 없는 파일입니다."))
            } else {
                ProgressView()
            }
        }
        .task(id: Shown(file: file, attempt: attempt)) {
            unreadable = false
            current = nil
            turnedByBar = nil
            // The PDF before is another file, and is not to be written on as this one.
            document = nil
            // Held before it is read, so no cleanup takes it while it is open (#17).
            if ink?.target != blob {
                ink?.close()
                ink = blob.map { works.screen($0) }
            }
            ink?.turned(to: page)
            if let opened = PDFDocument(url: file) {
                document = opened
                screen.placeSlide(pages: opened.pageCount)
            } else if !FileManager.default.fileExists(atPath: file.path) {
                screen.lost()
            } else {
                unreadable = true
            }
        }
        .onChange(of: page) { turnedByBar = nil }
        .onDisappear {
            ink?.close()
            ink = nil
        }
        .onChange(of: slides) {
            if let document {
                screen.placeSlide(pages: document.pageCount)
            }
        }
    }

    private struct Shown: Hashable {
        let file: URL
        let attempt: Int
    }
}

/// The text of the file's extraction, block by block.
struct ExtractionPane: View {
    let reading: MaterialsScreen.Reading

    var body: some View {
        switch reading {
        case .none, .reading:
            ProgressView("텍스트를 읽는 중…")
        case .missing:
            ContentUnavailableView("텍스트가 아직 없습니다", systemImage: "doc.text", description: Text("Hub가 이 파일의 텍스트를 아직 뽑지 않았습니다."))
        case .unreadable:
            ContentUnavailableView("텍스트를 열지 못했습니다", systemImage: "exclamationmark.triangle")
        case .read(let extraction):
            List {
                ForEach(extraction.blocks) { block in
                    Text(block.text)
                        .font(block.type == "heading" ? .headline : .body)
                        .textSelection(.enabled)
                }
                if extraction.cut {
                    Text("텍스트가 길어 앞부분만 보여 줍니다.").foregroundStyle(.secondary)
                }
            }
        }
    }
}

/// A recording segment, started at the time a citation names, beside the segment's transcript (#16 PR8d decision 7):
/// the line heard now is marked, and a tap on a line plays from it.
struct MediaPane: View {
    let file: URL
    let offsetMs: Int64
    let mediaType: String?
    let transcript: ShelfModel.TranscriptReading
    @StateObject private var playback = Playback()

    var body: some View {
        HStack(spacing: 0) {
            VideoPlayer(player: playback.player)
                .accessibilityIdentifier("media-pane")
            TranscriptList(reading: transcript, shownMs: playback.shownMs, play: playback.play(from:))
                .frame(width: 380)
        }
        .task(id: file) {
            playback.load(file: file, mediaType: mediaType, at: offsetMs)
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(500))
                playback.follow()
            }
        }
    }

    /// A player of file as mediaType says it is: the copies are named by sha256, without the extension AVFoundation
    /// would otherwise go by (#16 PR8d decision 10).
    static func player(file: URL, mediaType: String?) -> AVPlayer {
        let options: [String: Any] = mediaType.map { [AVURLAssetOverrideMIMETypeKey: $0] } ?? [:]
        return AVPlayer(playerItem: AVPlayerItem(asset: AVURLAsset(url: file, options: options)))
    }
}

/// The player of the recording open and where the transcript marks it: where it was sought, then where it plays.
@MainActor
final class Playback: ObservableObject {
    @Published private(set) var player: AVPlayer?
    @Published private var playhead = Playhead()

    /// The time whose line the transcript marks.
    var shownMs: Int64 { playhead.ms }

    /// Shows file at ms, silent until the user plays it.
    func load(file: URL, mediaType: String?, at ms: Int64) {
        let next = MediaPane.player(file: file, mediaType: mediaType)
        player = next
        seek(ms)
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

/// The lines of a segment's transcript with the time each was heard at; the one heard now is marked "지금".
struct TranscriptList: View {
    let reading: ShelfModel.TranscriptReading
    let shownMs: Int64
    /// Plays from a time.
    let play: (Int64) -> Void

    var body: some View {
        switch reading {
        case .none, .reading:
            ProgressView("전사를 읽는 중…")
        case .missing:
            ContentUnavailableView("전사가 아직 없습니다", systemImage: "text.bubble", description: Text("Hub가 이 녹음을 아직 글로 옮기지 않았습니다."))
        case .unreadable:
            ContentUnavailableView("전사를 열지 못했습니다", systemImage: "exclamationmark.triangle")
        case .read(let transcript):
            let now = transcript.line(at: shownMs)
            List(Array(transcript.lines.enumerated()), id: \.element.id) { index, line in
                Button {
                    if let start = line.startMs { play(start) }
                } label: {
                    HStack(alignment: .firstTextBaseline) {
                        Text(line.startMs.map(Self.clock) ?? "").font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                        Text(verbatim: line.text)
                    }
                }
                .listRowBackground(line.id == now ? Color.accentColor.opacity(0.18) : nil)
                .accessibilityIdentifier("transcript.line.\(index)")
                .accessibilityValue(line.id == now ? "지금" : "")
            }
        }
    }

    /// ms as m:ss.
    static func clock(_ ms: Int64) -> String {
        let seconds = ms / 1000
        return String(format: "%lld:%02lld", seconds / 60, seconds % 60)
    }
}

/// A photo a citation names, whole: the box of an image_region is not drawn (#16 PR8d decision 5).
struct PicturePane: View {
    let file: URL
    @State private var image: UIImage?
    @State private var unreadable = false

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image).resizable().scaledToFit().accessibilityIdentifier("picture-pane")
            } else if unreadable {
                ContentUnavailableView("열지 못했습니다", systemImage: "photo", description: Text("그림으로 읽을 수 없는 파일입니다."))
            } else {
                ProgressView()
            }
        }
        .task(id: file) {
            if let read = UIImage(contentsOfFile: file.path) {
                image = read
            } else {
                unreadable = true
            }
        }
    }
}

/// The system's save sheet for a copy of file under name. The copies are named by sha256, so the sheet gets a link
/// under the file's own name, removed once the sheet ends.
struct ExportPicker: UIViewControllerRepresentable {
    let screen: MaterialsScreen
    let file: URL
    let name: String?
    let done: (Bool) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(screen: screen, done: done)
    }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let copy = screen.exportCopy(of: file, name: name)
        context.coordinator.copy = copy
        let picker = UIDocumentPickerViewController(forExporting: [copy], asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: UIDocumentPickerViewController, coordinator: Coordinator) {
        coordinator.ended()
    }

    @MainActor final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let screen: MaterialsScreen
        let done: (Bool) -> Void
        var copy: URL?

        init(screen: MaterialsScreen, done: @escaping (Bool) -> Void) {
            self.screen = screen
            self.done = done
        }

        func ended() {
            guard let copy else { return }
            self.copy = nil
            screen.exported(copy)
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            ended()
            done(true)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            ended()
            done(false)
        }
    }
}
