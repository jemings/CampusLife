import SwiftUI
import VisionKit

/// The camera reading QR codes; each text it reads goes to read, as often as the camera finds it again. The simulator
/// has no camera, so only a device shows it (#115).
struct QRScanner: UIViewControllerRepresentable {
    let read: @MainActor (String) -> Void

    static var isAvailable: Bool {
        DataScannerViewController.isSupported && DataScannerViewController.isAvailable
    }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])], qualityLevel: .balanced,
            recognizesMultipleItems: false, isHighFrameRateTrackingEnabled: false, isHighlightingEnabled: true
        )
        scanner.delegate = context.coordinator
        try? scanner.startScanning()
        return scanner
    }

    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        context.coordinator.read = read
    }

    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
        scanner.stopScanning()
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(read: read)
    }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        var read: @MainActor (String) -> Void

        init(read: @escaping @MainActor (String) -> Void) {
            self.read = read
        }

        func dataScanner(
            _ dataScanner: DataScannerViewController, didAdd addedItems: [RecognizedItem], allItems: [RecognizedItem]
        ) {
            for case .barcode(let barcode) in addedItems {
                if let text = barcode.payloadStringValue {
                    read(text)
                }
            }
        }
    }
}
