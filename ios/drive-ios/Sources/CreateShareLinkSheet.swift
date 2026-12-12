import SwiftUI
import UIKit
import TenshuSdk

// Create-share-link sheet (full-parity UI, step B — sharing cluster), bound to the real
// `CreateShareLinkViewModel`. Presented from the file detail screen: generate a Mode-A link for a
// file, then hand it to another app or copy its canonical URL.
//
// Both actions are offered, as on the KMP side (`ui/common/ShareText.kt`): `ShareLink` is the
// system share sheet — how WhatsApp / Messages / AirDrop get the link — and copying is a separate
// intent, not a fallback. ⚠ Never route the link through a web share-intent redirector
// (`wa.me/?text=`): the `#k=` fragment is only invisible to servers while it stays a fragment.
struct CreateShareLinkSheet: View {
    let filePath: String

    @Environment(\.dismiss) private var dismiss
    @StateObject private var model: ShareLinkModel

    init(filePath: String) {
        self.filePath = filePath
        _model = StateObject(wrappedValue: ShareLinkModel(filePath: filePath))
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Label(model.state.fileName, systemImage: "link")
                }

                if model.state.link != nil {
                    Section("Anyone with this link can view") {
                        Text(model.copyableURL)
                            .font(.footnote.monospaced())
                            .textSelection(.enabled)
                        if let url = URL(string: model.copyableURL) {
                            ShareLink(
                                item: url,
                                subject: Text("A file shared with you: \(model.state.fileName)")
                            ) {
                                Label("Share", systemImage: "square.and.arrow.up")
                            }
                        }
                        Button {
                            model.copy()
                        } label: {
                            model.copied
                                ? Label("Copied", systemImage: "checkmark")
                                : Label("Copy Link", systemImage: "doc.on.doc")
                        }
                    }
                } else {
                    Section {
                        Button {
                            model.generate()
                        } label: {
                            if model.state.isCreating {
                                ProgressView()
                            } else {
                                Label("Generate Link", systemImage: "link.badge.plus")
                            }
                        }
                        .disabled(model.state.isCreating)
                    }
                }

                if DriveShareSurface.shared.createShareLinkNeedsSync(state: model.state) {
                    NeedsSyncSection()
                } else if let error = DriveShareSurface.shared.createShareLinkErrorMessage(state: model.state) {
                    Section { Text(error).font(.caption).foregroundStyle(.red) }
                }
            }
            .navigationTitle("Share Link")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
            .task { await model.observe() }
        }
    }
}

/// The link failed for want of a storage plan: the relay keeps the shared copy, so a link needs sync.
/// ⚠ Not an error tone. On a phone set up without Tenshu Control this is the ordinary answer (guideline
/// 4.2.3(i): Drive works alone, sync is the extra), and the next step depends on whether Control is
/// on this phone: open its Storage screen, or get it.
@MainActor
private struct NeedsSyncSection: View {
    @Environment(\.openURL) private var openURL
    private let controlInstalled = RealmStorageSurface.shared.canOpenControl()

    var body: some View {
        Section {
            if controlInstalled {
                Text("Sharing a link needs sync, because the link opens an encrypted copy kept on Tenshu's server. Open Tenshu Control and set up storage, then share from here.")
                    .font(.callout)
                Button {
                    RealmStorageSurface.shared.openControlServices()
                } label: {
                    Label("Open Tenshu Control", systemImage: "arrow.up.forward.app")
                }
            } else {
                Text("Sharing a link needs sync, because the link opens an encrypted copy kept on Tenshu's server. Sync comes with Tenshu Control, a free app. Everything else in Drive works without it.")
                    .font(.callout)
                // ⚠ No button while Control's App Store page is not configured: one that opens nothing
                // is worse than none (`ControlAppStore`).
                if let store = ControlAppStore.url {
                    Button {
                        openURL(store)
                    } label: {
                        Label("Get Tenshu Control", systemImage: "arrow.down.app")
                    }
                }
            }
        }
    }
}

@MainActor
final class ShareLinkModel: ObservableObject {
    @Published var state: CreateShareLinkUiState
    @Published var copied = false

    private let vm: CreateShareLinkViewModel

    init(filePath: String) {
        let vm = DriveShareSurface.shared.createShareLink(filePath: filePath)
        self.vm = vm
        self.state = vm.uiState.value
    }

    /// The canonical URL (the VM assembles host + shareId + secret fragment).
    var copyableURL: String { vm.onCopyLinkRequested() ?? "" }

    func observe() async {
        for await s in vm.uiState { state = s }
    }

    func generate() { vm.onGenerateLinkClicked() }

    func copy() {
        if let url = vm.onCopyLinkRequested() {
            UIPasteboard.general.string = url
            copied = true
        }
    }
}
