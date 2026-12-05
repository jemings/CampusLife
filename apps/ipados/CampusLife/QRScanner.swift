import SwiftUI
import VisionKit

/// The camera reading QR codes; each text it reads goes to read, as often as the camera finds it again. The simulator
/// has no camera, so only a device shows it (#115).
struct QRScanner: UIViewControllerRepresentable {
    let read: @MainActor (String) -> Void
    /// Why the camera cannot scan, as the user refused it or it would not start; the screen closes the scanner.
    let unavailable: @MainActor (String) -> Void

    static var isAvailable: Bool {
        DataScannerViewController.isSupported && DataScannerViewController.isAvailable
    }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let scanner = DataScannerViewController(
            recognizedDataTypes: [.barcode(symbologies: [.qr])], qualityLevel: .balanced,
            recognizesMultipleItems: false, isHighFrameRateTrackingEnabled: false, isHighlightingEnabled: true
        )
        scanner.delegate = context.coordinator
        do {
            try scanner.startScanning()
        } catch {
            let coordinator = context.coordinator
            // Not during this update of the view: the screen changes its state in answer.
            Task { @MainActor in coordinator.unavailable("카메라를 시작하지 못했습니다(\(error)).") }
        }
        return scanner
    }

    func updateUIViewController(_ scanner: DataScannerViewController, context: Context) {
        context.coordinator.read = read
        context.coordinator.unavailable = unavailable
    }

    static func dismantleUIViewController(_ scanner: DataScannerViewController, coordinator: Coordinator) {
        scanner.stopScanning()
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(read: read, unavailable: unavailable)
    }

    @MainActor
    final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        var read: @MainActor (String) -> Void
        var unavailable: @MainActor (String) -> Void

        init(read: @escaping @MainActor (String) -> Void, unavailable: @escaping @MainActor (String) -> Void) {
            self.read = read
            self.unavailable = unavailable
        }

        /// Also what a tap on Don't Allow at the first camera prompt ends in.
        func dataScanner(
            _ dataScanner: DataScannerViewController, becameUnavailableWithError error: DataScannerViewController.ScanningUnavailable
        ) {
            switch error {
            case .cameraRestricted:
                unavailable("CampusLife가 카메라를 쓸 수 없습니다. 설정에서 카메라 접근을 허용하세요.")
            default:
                unavailable("이 기기에서는 카메라로 QR 코드를 읽을 수 없습니다.")
            }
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
