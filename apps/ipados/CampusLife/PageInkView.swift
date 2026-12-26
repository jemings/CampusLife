import CampusLifeKit
import PDFKit
import PencilKit
import UIKit
import Wire

/// The handwriting of one page, laid over it by PDFKit and never into the file (#16 decision 16). Inside, all counts in
/// points of the page as displayed, whatever the page's rotation, CropBox and zoom are: fit finds where PDFKit shows it.
final class PageInkView: UIView {
    let number: Int64
    let space: PageSpace
    private let page: PDFPage
    private weak var pdf: PDFView?
    let content = UIView()
    private var layers: [String: UIImageView] = [:]
    /// What this window wrote last here, drawn until the page shows it from the disk.
    private let last = UIImageView()
    private(set) var canvas: PKCanvasView?

    /// nil for a page that is not written on, as its box is empty.
    init?(page: PDFPage, number: Int64, in pdf: PDFView) {
        guard let space = PageInkView.space(of: page) else { return nil }
        self.number = number
        self.space = space
        self.page = page
        self.pdf = pdf
        super.init(frame: CGRect(x: 0, y: 0, width: space.pageBox.w, height: space.pageBox.h))
        backgroundColor = .clear
        isUserInteractionEnabled = false
        content.layer.anchorPoint = .zero
        content.bounds = bounds
        content.clipsToBounds = true
        addSubview(content)
        last.frame = content.bounds
        content.addSubview(last)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { nil }

    static func space(of page: PDFPage) -> PageSpace? {
        func box(_ rect: CGRect) -> PageSpace.Box { PageSpace.Box(rect.minX, rect.minY, rect.maxX, rect.maxY) }
        return PageSpace(mediaBox: box(page.bounds(for: .mediaBox)), cropBox: box(page.bounds(for: .cropBox)), rotate: Int64(page.rotation))
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        fit()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        setNeedsLayout()
        // Its tools show for the canvas that takes the input.
        if window != nil { canvas?.becomeFirstResponder() }
    }

    /// Lays content over the page where PDFKit shows it: its three corners say how it is turned and scaled there.
    func fit() {
        let box = space.pageBox
        var (origin, right, down) = (
            bounds.origin, CGPoint(x: bounds.maxX, y: bounds.minY), CGPoint(x: bounds.minX, y: bounds.maxY)
        )
        if let pdf, isDescendant(of: pdf) {
            func corner(_ x: Double, _ y: Double) -> CGPoint {
                let point = space.userSpace(PageSpace.Point(x: x, y: y))
                return convert(pdf.convert(CGPoint(x: point.x, y: point.y), from: page), from: pdf)
            }
            (origin, right, down) = (corner(0, 0), corner(1, 0), corner(0, 1))
        }
        let transform = CGAffineTransform(
            a: (right.x - origin.x) / box.w, b: (right.y - origin.y) / box.w,
            c: (down.x - origin.x) / box.h, d: (down.y - origin.y) / box.h, tx: 0, ty: 0
        )
        guard abs(transform.a * transform.d - transform.b * transform.c) > 1e-9 else { return }
        content.transform = transform
        content.center = origin
    }

    /// Draws pictures in their order, the last on top, with the canvas in the place of the layer own. One without an image
    /// keeps its place.
    func show(_ pictures: [(id: String, image: UIImage?)], own: String?) {
        for (id, view) in layers where !pictures.contains(where: { $0.id == id && $0.image != nil }) {
            view.removeFromSuperview()
            layers[id] = nil
        }
        for (place, picture) in pictures.enumerated() {
            guard let image = picture.image else { continue }
            let view = layers[picture.id] ?? UIImageView(frame: content.bounds)
            if layers[picture.id] == nil {
                layers[picture.id] = view
                content.addSubview(view)
            }
            view.image = image
            view.layer.zPosition = CGFloat(place)
        }
        let place = CGFloat(pictures.firstIndex { $0.id == own } ?? pictures.count)
        canvas?.layer.zPosition = place
        last.layer.zPosition = place
        ownID = own
        hideOwn()
    }

    private var ownID: String?

    /// The layer this device goes on in is drawn once: by the canvas, or by what it wrote last.
    private func hideOwn() {
        for (id, view) in layers { view.isHidden = id == ownID && (canvas != nil || last.image != nil) }
    }

    /// Shows what is not on the disk yet; nil once the page shows it from there.
    func hold(_ image: UIImage?) {
        last.image = image
        hideOwn()
    }

    /// canvas: laid out over content by PageCanvas.
    func write(with canvas: PKCanvasView) {
        self.canvas?.removeFromSuperview()
        self.canvas = canvas
        content.addSubview(canvas)
        canvas.layer.zPosition = last.layer.zPosition
        isUserInteractionEnabled = true
        hold(nil)
    }

    func putAway() {
        canvas?.removeFromSuperview()
        canvas = nil
        isUserInteractionEnabled = false
        hideOwn()
    }
}

/// The canvas of a page being written on. Everything it holds after each change is handed to changed, also what PencilKit
/// finishes after the canvas is off the screen.
@MainActor
final class PageCanvas: NSObject, PKCanvasViewDelegate {
    let page: InkPage
    let view: PKCanvasView = TracedCanvas()
    private let box: PageBox
    private let changed: (DrawnInk) -> Void
    private var handed: PKDrawing
    private(set) var isDrawing = false

    /// How much larger the canvas is laid out than the page's points, for a sharp line: PencilKit counts the drawing in
    /// points of the page all the same.
    private static let sharpness: CGFloat = 2

    init(page: InkPage, box: PageBox, drawing: PKDrawing, changed: @escaping (DrawnInk) -> Void) {
        self.page = page
        self.box = box
        self.changed = changed
        handed = drawing
        super.init()
        view.overrideUserInterfaceStyle = .light
        view.backgroundColor = .clear
        view.isOpaque = false
        view.isScrollEnabled = false
        let size = CGSize(width: box.w * Self.sharpness, height: box.h * Self.sharpness)
        view.bounds = CGRect(origin: .zero, size: size)
        view.center = CGPoint(x: box.w / 2, y: box.h / 2)
        view.transform = CGAffineTransform(scaleX: 1 / Self.sharpness, y: 1 / Self.sharpness)
        view.contentInsetAdjustmentBehavior = .never
        view.minimumZoomScale = Self.sharpness
        view.maximumZoomScale = Self.sharpness
        view.zoomScale = Self.sharpness
        // Zooming holds the middle still, which moves the page away from the corner and makes the content larger.
        view.contentSize = size
        view.contentOffset = .zero
        view.drawing = drawing
        view.delegate = self
    }

    var ink: DrawnInk { DrawnInk(drawing: view.drawing, box: box) }

    /// Hands over what the canvas holds, unless that was done.
    func handOver() {
        let ink = ink
        guard ink.drawing != handed else { return }
        handed = ink.drawing
        changed(ink)
    }

    func canvasViewDidBeginUsingTool(_ canvasView: PKCanvasView) { isDrawing = true }

    func canvasViewDidEndUsingTool(_ canvasView: PKCanvasView) { isDrawing = false }

    func canvasViewDrawingDidChange(_ canvasView: PKCanvasView) { handOver() }
}

/// [DEBUG-280] Temporary: who gives the canvas the input and who takes it away.
final class TracedCanvas: PKCanvasView {
    override func becomeFirstResponder() -> Bool {
        let before = state
        let took = super.becomeFirstResponder()
        Self.write("become \(took) before[\(before)] after[\(state)]")
        return took
    }

    override func resignFirstResponder() -> Bool {
        let before = state
        let left = super.resignFirstResponder()
        Self.write("resign \(left) before[\(before)]", stack: true)
        return left
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        Self.write("window \(window != nil) [\(state)]")
    }

    private var state: String {
        var top = window?.rootViewController
        var sheets: [String] = []
        while let up = top?.presentedViewController {
            sheets.append("\(type(of: up)) presenting=\(up.isBeingPresented) dismissing=\(up.isBeingDismissed)")
            top = up
        }
        return "first=\(isFirstResponder) key=\(window?.isKeyWindow ?? false) up=\(sheets)"
    }

    private static func write(_ line: String, stack: Bool = false) {
        var text = "[DEBUG-280] \(Date().timeIntervalSince1970) pid=\(getpid()) \(line)\n"
        if stack { text += Thread.callStackSymbols.dropFirst(2).prefix(22).map { "    \($0)\n" }.joined() }
        guard let file = fopen("/tmp/campuslife-280.log", "a") else { return }
        fputs(text, file)
        fclose(file)
    }
}
