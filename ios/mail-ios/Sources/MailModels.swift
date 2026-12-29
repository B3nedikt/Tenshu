import SwiftUI
import TenshuSdk
import UniformTypeIdentifiers

// The SwiftUI owners of Mail's shared view models (`:mail-shared-logic`, built by `MailSurface`).
//
// ⚠⚠ Every model here ends its view model in `deinit` (`MailSurface.close`): nothing on iOS
// clears a Kotlin view model, so an abandoned one would keep its collectors (and an open
// conversation its whole-body retries) for the life of the process.
//
// SKIE renders a `StateFlow` as an `AsyncSequence`; the `do`/`catch` is the sibling apps' form and
// never catches anything here.

@MainActor
final class MailboxModel: ObservableObject {
    let viewModel = MailSurface.shared.mailboxViewModel()
    @Published var state: MailboxUiState?

    /// The rows of the view, a page at a time (`MailboxListBinding`). ⚠ Each row calls
    /// `list.touch(index:)` as it appears: that is what loads the next page.
    lazy var list: MailboxListBinding = MailSurface.shared.mailboxList(mailbox: viewModel)
    @Published var rows: [MailConversation] = []
    /// `LOADING`, `EMPTY`, `LOADED`, `FAILED`, `PREPARING` or `NOT_READY` (`MailSurface.listStatus`).
    @Published var listStatus: String = "LOADING"

    /// The copy of the file being imported (`MailSurface.importFile`). Removed once the import has
    /// ended, and before the next one starts: an mbox can be gigabytes.
    private var importCopy: URL?

    func observe() async {
        async let state: Void = observeState()
        async let rows: Void = observeRows()
        async let status: Void = observeListStatus()
        _ = await (state, rows, status)
    }

    private func observeRows() async {
        do {
            for try await value in list.rows {
                rows = value
            }
        } catch {}
    }

    private func observeListStatus() async {
        do {
            for try await value in MailSurface.shared.listStatus(list: list) {
                listStatus = value
            }
        } catch {}
    }

    private func observeState() async {
        do {
            for try await value in viewModel.uiState {
                state = value
                if value.importing == nil, value.importQuestion == nil, importCopy != nil,
                   value.lastImport != nil || value.importNote != nil || value.problem != nil {
                    removeImportCopy()
                }
            }
        } catch {}
    }

    /// Import [picked], a file from the document picker: copied into this app's temporary
    /// directory first, because the Kotlin reader opens it by path, twice, after the picker's
    /// security-scoped access has ended.
    func importFile(_ picked: URL) -> Bool {
        removeImportCopy()
        let scoped = picked.startAccessingSecurityScopedResource()
        defer { if scoped { picked.stopAccessingSecurityScopedResource() } }
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("mail-import", isDirectory: true)
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
        let copy = directory.appendingPathComponent(picked.lastPathComponent)
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            try FileManager.default.copyItem(at: picked, to: copy)
        } catch {
            return false
        }
        importCopy = copy
        MailSurface.shared.importFile(mailbox: viewModel, path: copy.path)
        return true
    }

    private func removeImportCopy() {
        guard let copy = importCopy else { return }
        try? FileManager.default.removeItem(at: copy.deletingLastPathComponent())
        importCopy = nil
    }

    deinit {
        if let copy = importCopy { try? FileManager.default.removeItem(at: copy.deletingLastPathComponent()) }
        MailSurface.shared.close(viewModel: viewModel)
    }
}

@MainActor
final class ConversationModel: ObservableObject {
    let viewModel: ConversationViewModel
    @Published var state: ConversationUiState?

    init(threadId: String, folder: String, label: String?) {
        viewModel = MailSurface.shared.conversationViewModel(threadId: threadId, folder: folder, label: label)
    }

    func observe() async {
        do { for try await value in viewModel.uiState { state = value } } catch {}
    }

    /// The attachment written to a temporary file for the "Save to Files" picker, or `nil` after the
    /// view model has said why not.
    func temporaryFile(attachmentId: String, fileName: String) async -> URL? {
        let path = try? await MailSurface.shared.attachmentToTemporaryFile(
            conversation: viewModel, attachmentId: attachmentId, fileName: fileName
        )
        return path.map { URL(fileURLWithPath: $0) }
    }

    deinit { MailSurface.shared.close(viewModel: viewModel) }
}

@MainActor
final class ComposeModel: ObservableObject {
    let viewModel: ComposeViewModel
    @Published var state: ComposeUiState?

    init(_ viewModel: ComposeViewModel) { self.viewModel = viewModel }

    func observe() async {
        do { for try await value in viewModel.uiState { state = value } } catch {}
    }

    /// Attach [picked], a file from the document picker. Read whole while the picker's access holds.
    func attach(_ picked: URL) async {
        let scoped = picked.startAccessingSecurityScopedResource()
        defer { if scoped { picked.stopAccessingSecurityScopedResource() } }
        let type = UTType(filenameExtension: picked.pathExtension)
        let mime = type?.preferredMIMEType ?? "application/octet-stream"
        do {
            try await MailSurface.shared.attachFile(
                composer: viewModel, path: picked.path, fileName: picked.lastPathComponent, mimeType: mime
            )
        } catch {
            viewModel.onAttachFileFailed()
        }
    }

    deinit { MailSurface.shared.close(viewModel: viewModel) }
}

@MainActor
final class SearchModel: ObservableObject {
    let viewModel = MailSurface.shared.searchViewModel()
    @Published var state: MailSearchUiState?

    func observe() async {
        do { for try await value in viewModel.uiState { state = value } } catch {}
    }

    deinit { MailSurface.shared.close(viewModel: viewModel) }
}

/// What the composer sheet is opened for. Identifiable so `.sheet(item:)` builds one composer per
/// opening, and a second opening never reuses the first one's view model.
struct ComposerRequest: Identifiable {
    let id = UUID()
    let make: () -> ComposeViewModel

    static func new() -> ComposerRequest { ComposerRequest { MailSurface.shared.blankMessageViewModel() } }
    static func draft(_ draftId: String) -> ComposerRequest { ComposerRequest { MailSurface.shared.draftViewModel(draftId: draftId) } }
    static func reply(_ reply: MailReply) -> ComposerRequest { ComposerRequest { MailSurface.shared.replyViewModel(reply: reply) } }
}
