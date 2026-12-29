import SwiftUI
import TenshuSdk
import UIKit

// Save to device (drive-save-to-device.md). The shared `DeviceExportController` stages the chosen
// files, or a whole folder, in the app's tmp directory and then asks this shell to show the
// system's export picker; the user picks where they land. This file is that picker, the progress
// while staging runs, and the one sentence when it ends.

/// The staged items waiting for the picker.
struct PendingDeviceExport: Identifiable {
    let id = UUID()
    let urls: [URL]
    let done: (KotlinBoolean?) -> Void
}

@MainActor
final class DeviceExportModel: ObservableObject {
    static let shared = DeviceExportModel()

    @Published var progress: ExportProgress?
    @Published var pending: PendingDeviceExport?
    @Published var message: String?

    /// ⚠ A counter, not a flag: the host's `.task` is cancelled when the paired screen leaves
    /// and runs again when it returns, and a latched flag would leave the second run blind.
    private var observers = 0

    /// Once, at app start: without a presenter the shared layer reports nowhere to save.
    func install() {
        DriveExportSurface.shared.installPresenter { [weak self] paths, done in
            Task { @MainActor in
                guard let self else {
                    _ = done(KotlinBoolean(bool: false))
                    return
                }
                self.pending = PendingDeviceExport(
                    urls: paths.map { URL(fileURLWithPath: $0) },
                    done: { answer in _ = done(answer) }
                )
            }
        }
    }

    func observe() async {
        if observers > 0 { return }
        observers += 1
        defer { observers -= 1 }
        for await state in DriveExportSurface.shared.state {
            progress = DriveExportSurface.shared.running(state: state)
            // ⚠ An export that ended while the picker was up took its staged files with it.
            if progress == nil { pending = nil }
            if let outcome = DriveExportSurface.shared.finished(state: state) {
                message = Self.sentence(outcome)
                DriveExportSurface.shared.dismiss()
            }
        }
    }

    func start(path: String, isFolder: Bool) {
        if !DriveExportSurface.shared.start(path: path, isFolder: isFolder) {
            message = String(localized: "Another save is still running.")
        }
    }

    /// The picker answered. ⚠ `nil` is the user closing it, which is not a failure.
    func pickerFinished(_ export: PendingDeviceExport, saved: Bool?) {
        if pending?.id == export.id { pending = nil }
        export.done(saved.map { KotlinBoolean(bool: $0) })
    }

    /// Both numbers when some failed, so a partial save never reads as done.
    private static func sentence(_ outcome: ExportOutcome) -> String {
        let saved = Int(outcome.saved)
        let failed = Int(outcome.failed)
        if outcome.nothingToSave { return String(localized: "Nothing to save: there are no files in it.") }
        if saved == 0 { return String(localized: "Couldn’t save to this device.") }
        if failed == 0 { return String(localized: "Saved: \(saved)") }
        return String(localized: "Saved: \(saved). Not saved: \(failed)")
    }
}

/// Hosts the export's progress, picker and result above whatever screen is showing.
private struct DeviceExportHost: ViewModifier {
    @ObservedObject private var model = DeviceExportModel.shared

    func body(content: Content) -> some View {
        content
            .safeAreaInset(edge: .bottom) {
                if let progress = model.progress {
                    HStack(spacing: 12) {
                        if progress.total == 0 {
                            ProgressView()
                            Text("Preparing to save…")
                        } else {
                            ProgressView(value: Double(progress.done), total: Double(progress.total))
                                .frame(width: 64)
                            Text("Saving \(min(Int(progress.done) + 1, Int(progress.total))) of \(Int(progress.total))")
                        }
                        Spacer()
                        Button("Cancel") { DriveExportSurface.shared.cancel() }
                    }
                    .font(.subheadline)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(.regularMaterial)
                    .accessibilityIdentifier("device-export-progress")
                }
            }
            .task { await model.observe() }
            .sheet(item: $model.pending) { export in
                DeviceExportPicker(urls: export.urls) { saved in
                    model.pickerFinished(export, saved: saved)
                }
            }
            .alert(
                model.message ?? "",
                isPresented: Binding(get: { model.message != nil }, set: { if !$0 { model.message = nil } })
            ) {
                Button("OK", role: .cancel) {}
            }
    }
}

extension View {
    func deviceExportHost() -> some View { modifier(DeviceExportHost()) }
}

/// The system's export picker over several items. A directory is exported as a directory.
private struct DeviceExportPicker: UIViewControllerRepresentable {
    let urls: [URL]
    let onFinished: (Bool?) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onFinished: onFinished) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: urls, asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let onFinished: (Bool?) -> Void
        private var answered = false

        init(onFinished: @escaping (Bool?) -> Void) {
            self.onFinished = onFinished
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            answer(!urls.isEmpty)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            answer(nil)
        }

        /// ⚠ A sheet swiped away calls neither delegate method: the staged export would wait forever.
        deinit { if !answered { onFinished(nil) } }

        private func answer(_ saved: Bool?) {
            if answered { return }
            answered = true
            onFinished(saved)
        }
    }
}
