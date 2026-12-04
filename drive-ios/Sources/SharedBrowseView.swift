import SwiftUI
import TenshuSdk

/// One folder level inside a shared realm.
struct SharedBrowseRoute: Hashable {
    let realmId: String
    let parentFileId: String
    let title: String
}

/// One file inside a shared realm.
struct SharedFileRoute: Hashable {
    let realmId: String
    let fileId: String
    let name: String
}

// A member's view of a shared folder, bound to the same `SharedBrowseViewModel` as Android and
// desktop: folders drill in, files open in `SharedFileView`.
struct SharedBrowseView: View {
    let route: SharedBrowseRoute

    @StateObject private var model: SharedBrowseModel

    init(route: SharedBrowseRoute) {
        self.route = route
        _model = StateObject(wrappedValue: SharedBrowseModel(route: route))
    }

    var body: some View {
        Group {
            if model.state.loading {
                ProgressView()
            } else if model.state.error {
                Text("Couldn't load this shared folder").foregroundStyle(.secondary)
            } else if model.state.entries.isEmpty {
                Text("This folder is empty").foregroundStyle(.secondary)
            } else {
                List(model.state.entries, id: \.fileId) { entry in
                    if entry.isFolder {
                        NavigationLink(value: SharedBrowseRoute(
                            realmId: route.realmId,
                            parentFileId: entry.fileId,
                            title: entry.name
                        )) {
                            Label(entry.name, systemImage: "folder")
                        }
                    } else {
                        NavigationLink(value: SharedFileRoute(
                            realmId: route.realmId,
                            fileId: entry.fileId,
                            name: entry.name
                        )) {
                            Label(entry.name, systemImage: "doc")
                        }
                    }
                }
            }
        }
        .navigationTitle(model.state.title)
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.observe() }
        .task { await model.watchWhileShown() }
    }
}

@MainActor
final class SharedBrowseModel: ObservableObject {
    @Published var state: SharedBrowseUiState

    private let vm: SharedBrowseViewModel

    init(route: SharedBrowseRoute) {
        let vm = DriveShareSurface.shared.sharedBrowse(
            realmId: route.realmId,
            parentFileId: route.parentFileId,
            title: route.title
        )
        self.vm = vm
        self.state = vm.uiState.value
    }

    func observe() async {
        for await s in vm.uiState { state = s }
    }

    // SL-8's D10: re-reads the listing while the screen is shown.
    func watchWhileShown() async {
        try? await vm.watchWhileShown()
    }
}

// One shared file, open for a member: the same viewer as a personal file's (`FilePreviewView.swift`), over a shared
// source, so it offers the read-only actions and closes when access to the folder ends.
struct SharedFileView: View {
    let route: SharedFileRoute

    var body: some View {
        FileViewer(model: FileViewerModel(viewModel: DriveFileViewerSurface.shared.sharedFile(
            realmId: route.realmId,
            fileId: route.fileId,
            name: route.name
        ))) {
            EmptyView()
        }
    }
}
