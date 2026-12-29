import SwiftUI
import TenshuSdk

// The Places surface (`maps-app.md` §6 / handoff §1.1): the list of your places, and the way to add
// one.
//
// ⚠⚠ **One list, not the Compose screen's four tabs.** Saved, For you and Contribute have nothing
// behind them in `:place-service` (no bookmark field, no suggestion source, no contribution queue),
// so on iOS they are left out of the shell until each works (`maps-app.md` §7.2;
// `docs/how-to/app-store-release.md` §4, guideline 5.6). The shared `PlacesViewModel` still carries
// all four sections; this view reads `yours`, which is where every stored place projects.
//
// ⚠⚠ **Add a place is the way in on a phone with only Maps.** A place made here is a
// `:place-service` row like one Timeline records, so it is the same list either way.

@MainActor
private final class PlacesModel: ObservableObject {
    @Published var state: PlacesUiState?
    private let vm: PlacesViewModel

    init() {
        vm = MapsSurface.shared.placesViewModel()
    }

    func observe() async {
        // SKIE renders a `StateFlow` as a throwing `AsyncSequence`; it never actually throws here
        // (the warning about an unreachable `catch` is a known SKIE artefact, §6 of the parity doc).
        do { for try await value in vm.uiState { state = value } } catch {}
    }
}

struct PlacesView: View {
    /// Opens a place that was just added; a row in the list links to its own.
    let onOpenPlace: (String) -> Void
    let onOpenRegions: () -> Void

    @StateObject private var model = PlacesModel()
    @State private var addingPlace = false
    @State private var addedPlaceId: String?
    private let today = MapsSurface.shared.today()

    var body: some View {
        List {
            Section {
                Button { addingPlace = true } label: {
                    Label("Add a place", systemImage: "mappin.and.ellipse")
                }
            }
            if let places = model.state?.yours {
                Section {
                    if places.isEmpty {
                        emptyNote
                    } else {
                        ForEach(places, id: \.id) { place in
                            NavigationLink(value: MapsRoute.place(id: place.id)) {
                                PlaceRow(place: place, today: today)
                            }
                        }
                    }
                } footer: {
                    Text("Places are yours. They stay on your devices, end-to-end encrypted.")
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("Places")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                // The gear opens the offline-region picker — `maps-region-delivery.md` D5 puts the
                // picker in Maps, and this is the entry point the Compose top bar uses too.
                Button { onOpenRegions() } label: { Image(systemName: "gearshape") }
                    .accessibilityLabel("Offline maps")
            }
        }
        .task { await model.observe() }
        // The new place opens once the sheet is gone: its detail is where the map with the pin is,
        // and a push under a sheet that is still on screen is dropped.
        .sheet(isPresented: $addingPlace, onDismiss: {
            if let id = addedPlaceId {
                addedPlaceId = nil
                onOpenPlace(id)
            }
        }) {
            AddPlaceView { id in
                addedPlaceId = id
                addingPlace = false
            }
        }
    }

    // ⚠ Two literals, not one `Text` over a ternary: a ternary of string literals is a `String`,
    // which `Text` prints as it stands and never looks up in the catalogue.
    @ViewBuilder private var emptyNote: some View {
        if MapsSurface.shared.controlReachable() {
            MapsEmptyNote(
                title: "No places yet",
                systemImage: "mappin.slash",
                text: "Add one by putting a pin on the map. Places that Tenshu Timeline records on this iPhone appear here too."
            )
        } else {
            MapsEmptyNote(
                title: "Places are locked",
                systemImage: "lock",
                text: "Nothing to show until Tenshu Control is unlocked."
            )
        }
    }
}

/// One place row: avatar, name (+ label chip), address · visits. The chevron is the link's own.
private struct PlaceRow: View {
    let place: MapsPlace
    let today: Kotlinx_datetimeLocalDate
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        // At the accessibility sizes the chip goes under the name and nothing is cut off.
        let large = typeSize.isAccessibilitySize
        let title = large
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: 2))
            : AnyLayout(HStackLayout(spacing: 6))
        HStack(spacing: 12) {
            CategoryAvatar(category: place.category)
            VStack(alignment: .leading, spacing: 2) {
                title {
                    MapsPlaceName(place: place)
                        .lineLimit(large ? nil : 2)
                    if let role = place.roleText { MapsLabelChip(text: role) }
                }
                if let sub = subtitle {
                    Text(sub).font(.subheadline).foregroundStyle(.secondary).lineLimit(large ? nil : 2)
                }
            }
        }
    }

    /// "address · 12 visits · 3 days ago", dropping whatever the store cannot answer.
    ///
    /// ⚠ Against the real `:place-service` this is usually **empty** — address, visit counts and
    /// visit history have no home in the store yet (`MapsPlaceProjection`). Composing the parts
    /// and dropping the blanks is what keeps that honest instead of rendering " · 0 visits".
    private var subtitle: String? {
        var parts: [String] = []
        if !place.address.isEmpty { parts.append(place.address) }
        if let visits = place.visitCountText { parts.append(visits) }
        if let last = place.lastVisitText(today: today) { parts.append(last) }
        return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }
}

extension Color {
    /// A `#RRGGBB` tone from the shared model (`PlacePhoto.tone`) — the reverse of
    /// `Color.basemapHex`, which the map layer uses for the route line.
    init?(hex: String) {
        var s = hex.trimmingCharacters(in: .whitespaces)
        if s.hasPrefix("#") { s.removeFirst() }
        guard s.count == 6, let v = UInt32(s, radix: 16) else { return nil }
        self.init(
            red: Double((v >> 16) & 0xFF) / 255.0,
            green: Double((v >> 8) & 0xFF) / 255.0,
            blue: Double(v & 0xFF) / 255.0
        )
    }
}
