import SwiftUI
import TenshuSdk

// Place detail (`maps-app.md` §6 / handoff §1.2) — the SwiftUI twin of `PlaceDetailScreen` +
// `PlaceDetailContent`: map hero, the offline honesty line, the contextual "keep this area offline"
// row, identity, visit history and photos where the store has any, and Rename.
//
// ⚠⚠ Three things the Compose screen draws are left out here until they do something
// (`maps-app.md` §7.2): the Save pill and bookmark (the store has no bookmark field), the
// "Trips through here" card (it drew an open-elsewhere arrow and opened nothing), and an empty
// History card (nothing reads visits into Maps, so it could only ever be empty).
//
// Retains the `PlaceDetailViewModel` — not just its state flow — so `keepOffline` reaches the same
// instance the screen observes.
@MainActor
private final class MapsPlaceDetailModel: ObservableObject {
    @Published var state: MapsPlaceDetailUiState?
    private let vm: MapsPlaceDetailViewModel

    init(placeId: String) {
        vm = MapsSurface.shared.placeViewModel(placeId: placeId)
    }

    func observe() async {
        do { for try await value in vm.uiState { state = value } } catch {}
    }

    func keepOffline() { vm.keepOffline() }
}

struct MapsPlaceDetailView: View {
    @StateObject private var model: MapsPlaceDetailModel
    /// The renderer election: the on-device line under the map is false while Apple draws it.
    @ObservedObject private var election = MapRendererControl.shared
    private let today = MapsSurface.shared.today()
    private let placeId: String
    @State private var renaming = false
    @State private var newName = ""
    @State private var renameFailed = false

    init(placeId: String) {
        self.placeId = placeId
        _model = StateObject(wrappedValue: MapsPlaceDetailModel(placeId: placeId))
    }

    var body: some View {
        Group {
            switch model.state.map({ onEnum(of: $0) }) {
            case .some(.loaded(let loaded)):
                loadedBody(loaded)
            case .some(.notFound):
                MapsEmptyNote(title: "Place not found", systemImage: "mappin.slash")
            default:
                ProgressView()
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.observe() }
    }

    @ViewBuilder private func loadedBody(_ loaded: MapsPlaceDetailUiStateLoaded) -> some View {
        let place = loaded.place
        List {
            Section {
                hero(place: place, loaded: loaded)
                    .listRowInsets(EdgeInsets())
                    .listRowSeparator(.hidden)
                identity(place)
            } footer: {
                // ⚠ Not while Apple draws the map: Apple then sees this place, so the line would be
                // false. And not while the question below is open, whose first answer says the same.
                if place.hasCoordinate, election.choiceAsked, election.renderer != .mapKit {
                    Text("This map is drawn on your device. Nobody sees which place you open.")
                }
            }
            if place.hasCoordinate { MapChoiceSection() }
            // Shown only when a region actually covers this place.
            if let offer = loaded.offlineOffer {
                Section {
                    OfflineOfferRow(
                        offer: offer,
                        downloading: loaded.offlineDownloading,
                        progress: loaded.offlineProgress?.floatValue,
                        failed: loaded.offlineFailed,
                        onKeepOffline: { model.keepOffline() }
                    )
                }
            }
            if place.visitCount > 0 || !place.recentVisits.isEmpty || place.firstVisit != nil {
                history(place)
            }
            if !place.photos.isEmpty {
                Section("Photos") {
                    HStack(spacing: 2) {
                        ForEach(Array(place.photos.enumerated()), id: \.offset) { _, photo in
                            Rectangle().fill(Color(hex: photo.tone) ?? Color.accentColor.opacity(0.3))
                        }
                    }
                    .frame(height: 100)
                    .listRowInsets(EdgeInsets())
                }
            }
        }
        .listStyle(.insetGrouped)
        // The name itself is in the first section, where a long one can wrap.
        .navigationTitle("Place")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    newName = place.name
                    renaming = true
                } label: {
                    Image(systemName: "pencil")
                }
                .accessibilityLabel("Rename")
            }
        }
        .alert("Rename this place", isPresented: $renaming) {
            TextField("Name", text: $newName)
            Button("Cancel", role: .cancel) {}
            Button("Save") { rename() }
        }
        .alert("Couldn't rename this place", isPresented: $renameFailed) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("Nothing was changed. Try again.")
        }
    }

    /// The detail observes the store, so a stored name shows without a reload. An empty name is
    /// not sent: the alert's Save cannot be disabled on iOS 16, so it closes and changes nothing.
    private func rename() {
        let name = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        Task {
            let stored = try? await MapsSurface.shared.renamePlace(id: placeId, name: name)
            if stored == nil { renameFailed = true }
        }
    }

    // MARK: - Hero

    @ViewBuilder private func hero(place: MapsPlace, loaded: MapsPlaceDetailUiStateLoaded) -> some View {
        // ⚠ Gated on a real coordinate, not on nullability: `MapsPlaceProjection` fills
        // `location` unconditionally and `(0, 0)` is the Atlantic (D11). See
        // `MapsPlace.hasCoordinate`.
        if place.hasCoordinate, let location = place.location {
            MapsPlaceMap(
                latitude: location.latitude,
                longitude: location.longitude,
                regionBundlePath: loaded.regionBundlePath
            )
            .frame(height: 240)
        } else {
            // The caller takes the row's insets off for the map, so the note brings its own.
            MapsEmptyNote(title: "No location recorded for this place yet", systemImage: "mappin.slash")
                .padding(.horizontal)
        }
    }

    // MARK: - Identity, history

    @ViewBuilder private func identity(_ place: MapsPlace) -> some View {
        HStack(spacing: 12) {
            CategoryAvatar(category: place.category)
            VStack(alignment: .leading, spacing: 2) {
                MapsPlaceName(place: place)
                    .font(.title3.weight(.semibold))
                    .accessibilityAddTraits(.isHeader)
                // ⚠ Only what the store answers: a role the user confirmed, and an address when
                // there is one. Every other place projects as `store`, which stands for "unknown"
                // (`MapsPlaceProjection`) and must not be printed as if it were a shop.
                if let role = place.roleText {
                    Text(verbatim: role).font(.subheadline).foregroundStyle(.secondary)
                }
                if !place.address.isEmpty {
                    Text(verbatim: place.address).font(.subheadline).foregroundStyle(.secondary)
                }
            }
        }
    }

    /// ⚠ The caller draws this only when there is history: `:place-service` carries none yet
    /// (`MapsPlaceProjection`), so against the real store it is not drawn.
    private func history(_ place: MapsPlace) -> some View {
        Section("History") {
            if let last = place.lastVisitText(today: today) {
                Text("Last visit \(last.lowercased())")
            }
            if let visits = place.visitCountText {
                Text(visits)
            }
            ForEach(Array(place.recentVisits.enumerated()), id: \.offset) { _, date in
                Text(date.display).foregroundStyle(.secondary)
            }
            if let first = place.firstVisit {
                Text("First seen \(first.display)").foregroundStyle(.secondary)
            }
        }
    }
}

/// "Keep this area offline" (`maps-region-delivery.md` §7.1 track 3d) — the `OfflineOfferRow` twin.
///
/// ⚠⚠ On iOS the map above does **not** stream (B-4): without a region it is the bundled demo or a
/// schematic sketch, so the copy never says "the map keeps streaming". What the download buys is a
/// real map of the area that works with **no network at all**, and the row names the price up front
/// because a region is hundreds of megabytes.
private struct OfflineOfferRow: View {
    let offer: OfflineRegionOffer
    let downloading: Bool
    let progress: Float?
    let failed: Bool
    let onKeepOffline: () -> Void

    private var actionable: Bool { !offer.installed && !downloading }

    var body: some View {
        if actionable {
            Button(action: onKeepOffline) { content }
        } else {
            content
        }
    }

    private var content: some View {
        Label {
            VStack(alignment: .leading, spacing: 2) {
                title
                hint.font(.subheadline).foregroundStyle(Color.secondary)
            }
        } icon: {
            icon
        }
    }

    @ViewBuilder private var icon: some View {
        if downloading, let progress {
            // Determinate: the ring is the actual bytes on disk (the proxy's staging file), so a
            // stalled download visibly stalls instead of spinning a lie.
            ProgressView(value: Double(progress)).progressViewStyle(.circular)
        } else if downloading {
            ProgressView()
        } else if failed {
            Image(systemName: "exclamationmark.triangle").foregroundStyle(Color.red)
        } else {
            Image(systemName: offer.installed ? "checkmark.circle" : "arrow.down.circle")
        }
    }

    private var title: Text {
        if downloading { return Text("Keeping \(offer.name) offline: \(Int((progress ?? 0) * 100))%") }
        if offer.installed { return Text("\(offer.name) is kept offline") }
        if failed { return Text("Couldn't keep \(offer.name) offline") }
        return Text("Keep \(offer.name) offline")
    }

    @ViewBuilder private var hint: some View {
        if failed, actionable {
            Text("Nothing else is affected. Tap to try again.")
        } else if actionable {
            Text("\(formatRegionSize(offer.byteSize)). Works without a connection.")
        }
    }
}
