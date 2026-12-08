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
                            // Size and date from the owner's file (drive-shared-placements.md §4.3), the same
                            // line Android draws; none until the owner has written them on.
                            Label {
                                VStack(alignment: .leading) {
                                    Text(entry.name)
                                    if let line = entry.subLine {
                                        Text(line).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                            } icon: {
                                SharedThumbnailIcon(model: model, entry: entry)
                            }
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

    // The owner's stored thumbnail (drive-shared-placements.md §11.4), through the shared view model so the
    // listing's re-reads do not fetch it again. Nil draws the row's icon.
    func thumbnail(_ entry: SharedFolderEntry, maxPx: Int32) async -> UIImage? {
        guard !entry.thumbnails.isEmpty else { return nil }
        let data: Foundation.Data? = try? await DriveShareSurface.shared.sharedThumbnail(
            model: vm, entry: entry, maxPx: maxPx
        )
        guard let data else { return nil }
        return UIImage(data: data)
    }
}

// A shared file's leading image: its thumbnail once loaded, the document glyph until then or when it has none.
private struct SharedThumbnailIcon: View {
    let model: SharedBrowseModel
    let entry: SharedFolderEntry

    @Environment(\.displayScale) private var displayScale
    @State private var image: UIImage?

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image)
                    .resizable()
                    .aspectRatio(contentMode: .fill)
                    .frame(width: 28, height: 28)
                    .clipShape(RoundedRectangle(cornerRadius: 4))
            } else {
                Image(systemName: "doc")
            }
        }
        .task(id: "\(entry.fileId)/\(entry.thumbnails)") {
            image = await model.thumbnail(entry, maxPx: Int32((28 * displayScale).rounded(.up)))
        }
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
