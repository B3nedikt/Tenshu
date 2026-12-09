import SwiftUI
import PDFKit
import AVKit
import ImageIO
import TenshuSdk

// The one file viewer (drive-content-preview.md §2.1), for a personal file and a shared one alike, bound to the
// same `FilePreviewViewModel` as Android and desktop. The source decides how the bytes load and which actions show:
// the owner of a personal file gets its details and *Open in another app*; a member of a shared folder gets
// *Save a copy* and, for passive types, *Open in another app*. The bytes reach a private temp file in bounded reads,
// which is also what keeps a large file off the SKIE byte bridge.

/// A personal file's viewer, pushed from the file list.
struct FilePreviewView: View {
    let path: String
    let name: String

    var body: some View {
        FileViewer(model: FileViewerModel(viewModel: DriveFileViewerSurface.shared.personalFile(path: path))) {
            NavigationLink(value: FileDetailRoute(path: path, name: name)) {
                Image(systemName: "info.circle")
            }
            .accessibilityIdentifier("file-info")
        }
    }
}

/// The file detail screen pushed from the preview's ⓘ (the old direct tap destination).
struct FileDetailRoute: Hashable {
    let path: String
    let name: String
}

struct FileViewer<OwnerActions: View>: View {
    @StateObject private var model: FileViewerModel
    private let ownerActions: OwnerActions

    @Environment(\.dismiss) private var dismiss

    init(model: @autoclosure @escaping () -> FileViewerModel, @ViewBuilder ownerActions: () -> OwnerActions) {
        _model = StateObject(wrappedValue: model())
        self.ownerActions = ownerActions()
    }

    var body: some View {
        viewer
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .safeAreaInset(edge: .top, spacing: 0) {
                if model.isBusy { transferProgress }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if let message = model.resultMessage { resultBanner(message) }
            }
            .navigationTitle(model.state.name)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .primaryAction) {
                    if model.isMember {
                        Button {
                            model.save()
                        } label: {
                            Label("Save a copy", systemImage: "square.and.arrow.down")
                        }
                        .disabled(!model.actionsEnabled)
                        .accessibilityIdentifier("shared-file-save")
                    } else {
                        ownerActions
                    }

                    if model.state.canOpenExternally {
                        Button {
                            model.openInAnotherApp()
                        } label: {
                            Label("Open in another app", systemImage: "square.and.arrow.up")
                        }
                        .disabled(!model.actionsEnabled)
                        .accessibilityIdentifier(model.isMember ? "shared-file-open" : "file-open")
                    }
                }
            }
            .task { await model.observe() }
            .onChange(of: DriveFileViewerSurface.shared.accessEnded(state: model.state)) { ended in
                if ended { dismiss() }
            }
            .onDisappear { model.pausePlayback() }
            .sheet(item: $model.exportFile, onDismiss: { model.exportDismissed() }) { file in
                DocumentExporter(url: file.url) { saved in model.exportFinished(saved: saved) }
            }
            .sheet(item: $model.shareFile) { file in
                ActivitySheet(url: file.url)
            }
    }

    @ViewBuilder private var viewer: some View {
        switch model.content {
        case .loading:
            VStack(spacing: 16) {
                ProgressView()
                // How far a slow download has got, once its size is known (`drive-content-preview.md` §2.2).
                if let figures = model.fetchFigures {
                    Text("\(figures.written) of \(figures.total)")
                        .foregroundStyle(.secondary)
                }
            }
        case .unavailable(let reason):
            if let reason {
                // Already copy, from the shared error catalogue.
                Text(verbatim: reason)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
                    .padding(24)
            } else {
                message("This file can't be opened right now. Check your connection and try again.")
            }
        case .tooLarge:
            message("This image is too large to show here. You can save a copy or open it in another app.")
        case .noPreview:
            if !model.isMember {
                message("There's no preview for this file type. You can open it in another app.")
            } else if model.state.canOpenExternally {
                message("There's no preview for this file type. You can save a copy or open it in another app.")
            } else {
                message("There's no preview for this file type. You can save a copy.")
            }
        case .imageFailed:
            message("This image can't be shown.")
        case .pdfFailed:
            message("This PDF can't be opened.")
        case .image(let image):
            ZoomableImage(image: image)
        case .pdf(let document):
            PdfKitView(document: document)
        case .video(let player):
            VideoPlayer(player: player).onAppear { player.play() }
        case .text(let lines, let truncated):
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    if truncated {
                        Group {
                            if model.isMember {
                                Text("Showing the beginning of this file. Save a copy to see all of it.")
                            } else {
                                Text("Showing the beginning of this file. Open it in another app to see all of it.")
                            }
                        }
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .padding(.bottom, 8)
                    }
                    ForEach(lines.indices, id: \.self) { index in
                        Text(verbatim: lines[index]).textSelection(.enabled)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding()
            }
        }
    }

    private var transferProgress: some View {
        ProgressView(value: model.progress)
            .progressViewStyle(.linear)
            .background(.bar)
    }

    private func message(_ text: LocalizedStringKey) -> some View {
        Text(text)
            .multilineTextAlignment(.center)
            .foregroundStyle(.secondary)
            .padding(24)
    }

    private func resultBanner(_ text: LocalizedStringKey) -> some View {
        Text(text)
            .font(.callout)
            .padding(.horizontal, 16)
            .padding(.vertical, 10)
            .background(.regularMaterial, in: Capsule())
            .padding(.bottom, 12)
            .task {
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                model.resultShown()
            }
    }
}

/// A local file presented in a sheet.
struct ViewerLocalFile: Identifiable {
    let url: URL
    var id: String { url.path }
}

@MainActor
final class FileViewerModel: ObservableObject {
    enum Content {
        case loading
        /// The reason, as copy, when there is one; a shared file has a sentence of its own.
        case unavailable(String?)
        case tooLarge
        case noPreview
        case imageFailed
        case pdfFailed
        case image(UIImage)
        case pdf(PDFDocument)
        case video(AVPlayer)
        case text([String], truncated: Bool)
    }

    @Published var state: FilePreviewUiState
    @Published var content: Content = .loading
    @Published var exportFile: ViewerLocalFile?
    @Published var shareFile: ViewerLocalFile?

    private let vm: FilePreviewViewModel
    private var streamLoader: StreamingVideoLoader?
    private var renderedKey: String?
    private var exportAnswered = false

    init(viewModel: FilePreviewViewModel) {
        self.vm = viewModel
        self.state = viewModel.uiState.value
    }

    // ⚠ In deinit and not onDisappear: switching tabs also fires onDisappear, and the file must
    // still be there when the user comes back and taps Save.
    deinit {
        vm.release()
    }

    var isMember: Bool { DriveFileViewerSurface.shared.isMember(state: state) }

    var isBusy: Bool { DriveFileViewerSurface.shared.isBusy(state: state) }

    var actionsEnabled: Bool {
        !isBusy && DriveFileViewerSurface.shared.phase(state: state) != "loading"
    }

    /// The downloaded and total size, after the same moment as Android's figures so a file already here never
    /// flashes them; `nil` before Control reports a size.
    var fetchFigures: (written: String, total: String)? {
        guard state.slow, state.totalBytes > 0 else { return nil }
        return (
            ByteSizeFormatKt.formatByteSize(sizeInBytes: state.bytesRead),
            ByteSizeFormatKt.formatByteSize(sizeInBytes: state.totalBytes)
        )
    }

    var progress: Double {
        guard state.totalBytes > 0 else { return 0 }
        return min(1, Double(state.bytesRead) / Double(state.totalBytes))
    }

    var resultMessage: LocalizedStringKey? {
        switch DriveFileViewerSurface.shared.result(state: state) {
        case "saved": return "Saved"
        case "save_failed": return "Couldn't save this file"
        case "open_failed": return "Couldn't open this file"
        default: return nil
        }
    }

    func observe() async {
        for await s in vm.uiState { apply(s) }
    }

    func save() { vm.onSaveClicked() }
    func openInAnotherApp() { vm.onOpenExternallyClicked() }
    func resultShown() { vm.onResultShown() }
    func pausePlayback() {
        if case .video(let player) = content { player.pause() }
    }

    func exportFinished(saved: Bool) {
        exportAnswered = true
        if saved {
            DriveFileViewerSurface.shared.saved(viewModel: vm)
        } else {
            DriveFileViewerSurface.shared.saveCancelled(viewModel: vm)
        }
    }

    /// A sheet swiped away reports through neither delegate callback, and must not stay "in progress".
    func exportDismissed() {
        if !exportAnswered { DriveFileViewerSurface.shared.saveCancelled(viewModel: vm) }
    }

    private func apply(_ next: FilePreviewUiState) {
        state = next
        if let path = next.saveRequestPath {
            vm.onSaveLaunched()
            exportAnswered = false
            exportFile = ViewerLocalFile(url: URL(fileURLWithPath: path))
        }
        if let path = next.openRequestPath {
            vm.onOpenLaunched()
            shareFile = ViewerLocalFile(url: URL(fileURLWithPath: path))
        }
        render(next)
    }

    /// Builds the viewer once per distinct source, so a progress tick never recreates a player.
    private func render(_ s: FilePreviewUiState) {
        let surface = DriveFileViewerSurface.shared
        let phase = surface.phase(state: s)
        let kind = surface.kind(state: s)
        let key = [phase, kind, s.localPath ?? "", s.text == nil ? "" : "text",
                   s.videoStream == nil ? "" : "stream", s.tooLargeToPreview ? "large" : ""]
            .joined(separator: "|")
        guard key != renderedKey else { return }
        renderedKey = key

        switch phase {
        case "loading": content = .loading
        case "unavailable": content = .unavailable(surface.unavailableMessage(state: s))
        default:
            if s.tooLargeToPreview {
                content = .tooLarge
                return
            }
            switch kind {
            case "image":
                guard let path = s.localPath else {
                    content = .imageFailed
                    return
                }
                content = .loading
                Task { [weak self] in
                    let image = await Task.detached(priority: .userInitiated) {
                        Self.boundedImage(atPath: path)
                    }.value
                    guard let self, self.renderedKey == key else { return }
                    self.content = image.map(Content.image) ?? .imageFailed
                }
            case "pdf":
                if let path = s.localPath, let document = PDFDocument(url: URL(fileURLWithPath: path)) {
                    content = .pdf(document)
                } else {
                    content = .pdfFailed
                }
            case "video":
                if let session = surface.videoSession(state: s) {
                    let loader = StreamingVideoLoader(session: session, fileName: s.name)
                    streamLoader = loader
                    content = .video(loader.makePlayer())
                } else if let path = s.localPath {
                    content = .video(AVPlayer(url: URL(fileURLWithPath: path)))
                } else {
                    content = .unavailable(nil)
                }
            case "text":
                if let text = s.text {
                    // By Character, where "\r\n" is one newline; `.newlines` would split it in two.
                    let lines = text.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline)
                        .map(String.init)
                    content = .text(lines, truncated: s.textTruncated)
                } else {
                    content = .noPreview
                }
            default:
                content = .noPreview
            }
        }
    }
}

extension FileViewerModel {
    /// The file's size limit says nothing about its pixels: a small PNG can declare enormous
    /// dimensions, so this decodes to a bounded edge rather than through `UIImage(contentsOfFile:)`.
    nonisolated static func boundedImage(atPath path: String) -> UIImage? {
        let url = URL(fileURLWithPath: path) as CFURL
        let sourceOptions = [kCGImageSourceShouldCache: false] as CFDictionary
        guard let source = CGImageSourceCreateWithURL(url, sourceOptions) else { return nil }
        let options = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: 4096,
        ] as CFDictionary
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options).map { UIImage(cgImage: $0) }
    }
}

/// Aspect-fit image with pinch-to-zoom (double-tap resets).
struct ZoomableImage: View {
    let image: UIImage
    @State private var scale: CGFloat = 1
    @State private var lastScale: CGFloat = 1

    var body: some View {
        Image(uiImage: image)
            .resizable()
            .scaledToFit()
            .scaleEffect(scale)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .gesture(
                MagnificationGesture()
                    .onChanged { value in scale = max(1, lastScale * value) }
                    .onEnded { _ in lastScale = scale }
            )
            .onTapGesture(count: 2) {
                withAnimation {
                    scale = 1
                    lastScale = 1
                }
            }
    }
}

/// Native PDFKit rendering — the seam drive-content-preview.md §4.1 reserved for iOS
/// (the Compose `PdfDocument` actuals are deliberately android+desktop only).
private struct PdfKitView: UIViewRepresentable {
    let document: PDFDocument

    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.displayMode = .singlePageContinuous
        view.document = document
        return view
    }

    func updateUIView(_ view: PDFView, context: Context) {
        if view.document !== document { view.document = document }
    }
}

/// The system "Save to Files" sheet, copying a local file without reading it into memory.
private struct DocumentExporter: UIViewControllerRepresentable {
    let url: URL
    let onFinished: (Bool) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onFinished: onFinished) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [url], asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        private let onFinished: (Bool) -> Void

        init(onFinished: @escaping (Bool) -> Void) {
            self.onFinished = onFinished
        }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            onFinished(!urls.isEmpty)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            onFinished(false)
        }
    }
}

/// The system share sheet, which is how iOS opens a file in another app.
private struct ActivitySheet: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
