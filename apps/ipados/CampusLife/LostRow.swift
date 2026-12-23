import SwiftUI

/// A line over a list of something typed that is not stored and is open nowhere: what it is, "다시 열기" where it can be
/// opened, and "버리기". The button of name.open and name.drop, the line of name.
struct LostRow: View {
    let text: String
    let name: String
    /// nil when there is nothing to open.
    var onOpen: (() -> Void)?
    let onDrop: () -> Void

    var body: some View {
        VStack(alignment: .leading) {
            Text(text).foregroundStyle(.red).accessibilityIdentifier(name)
            HStack {
                if let onOpen {
                    Button("다시 열기") { onOpen() }.accessibilityIdentifier("\(name).open")
                }
                Button("버리기", role: .destructive) { onDrop() }.accessibilityIdentifier("\(name).drop")
            }
            .buttonStyle(.borderless)
        }
    }
}

extension View {
    /// Asks question before dropping goes, while there is one.
    func asksToDrop<Lost>(_ question: String, _ dropping: Binding<Lost?>, drop: @escaping (Lost) -> Void) -> some View {
        confirmationDialog(
            question, isPresented: Binding(get: { dropping.wrappedValue != nil }, set: { if !$0 { dropping.wrappedValue = nil } }),
            titleVisibility: .visible, presenting: dropping.wrappedValue
        ) { lost in
            Button("버리기", role: .destructive) { drop(lost) }
            Button("취소", role: .cancel) {}
        }
    }
}
