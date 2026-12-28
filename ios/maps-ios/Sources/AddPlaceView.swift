import MapLibre
import SwiftUI
import TenshuSdk

// Add a place: a name and a pin. The user moves the map under a fixed pin, names the spot, and the
// place is stored through `:place-service` (`MapsSurface.addPlace`), where Timeline's places live too.
//
// ⚠⚠ **The pin comes from the map, never from the device.** Maps does not use location
// (`project.yml`, the purpose strings), so there is no "use where I am" here and none may be added
// without rewriting those strings and the listing's first privacy sentence in the same change.
//
// ⚠⚠ **Always the on-device map, even for a user who elected Apple Maps.** The election covers the
// place hero and the full-screen route (`ios-apple-maps-option.md` D6); a chooser the user pans
// around would tell Apple every area they considered. So the choice of where to look is limited to
// what this iPhone holds: the built-in area and each downloaded region.
//
// ⚠ What the map can show is what a place can be pinned on. A pin moved off the held map cannot be
// saved, and the screen says to download that region first, because the user would otherwise be
// pinning on blank tiles.

/// One map this iPhone holds that a pin can be placed on.
private struct PinArea: Identifiable, Equatable {
    /// `""` for the built-in area, else the region id.
    let id: String
    /// `nil` for the built-in area, which the menu names itself.
    let regionName: String?
    /// What the archive covers; `nil` when it does not say, and then nothing is refused.
    let bounds: PinBounds?

    var isBuiltIn: Bool { id.isEmpty }

    var startCentre: CLLocationCoordinate2D {
        guard let bounds else { return CLLocationCoordinate2D(latitude: 43.7696, longitude: 11.2558) }
        return CLLocationCoordinate2D(
            latitude: (bounds.minLatitude + bounds.maxLatitude) / 2,
            longitude: (bounds.minLongitude + bounds.maxLongitude) / 2
        )
    }

    /// A zoom that shows most of the area: a city for the built-in extract, a country for a region.
    var startZoom: Double {
        guard let bounds else { return 12 }
        let span = max(bounds.maxLongitude - bounds.minLongitude, 0.0001)
        return min(13, max(4, log2(360 / span) + 0.5))
    }
}

private struct PinBounds: Equatable {
    let minLatitude: Double
    let minLongitude: Double
    let maxLatitude: Double
    let maxLongitude: Double

    func contains(_ c: CLLocationCoordinate2D) -> Bool {
        c.latitude >= minLatitude && c.latitude <= maxLatitude
            && c.longitude >= minLongitude && c.longitude <= maxLongitude
    }
}

@MainActor
private final class AddPlaceModel: ObservableObject {
    @Published var areas: [PinArea] = []
    @Published var selected: PinArea?
    /// The selected region's archive; `nil` for the built-in area and while one is being opened.
    @Published var regionPath: String?
    @Published var opening = false
    @Published var regionUnreadable = false
    @Published var saving = false
    @Published var saveFailed = false

    func load() async {
        var found: [PinArea] = []
        if BasemapAssets.demoArchiveTileUrl != nil {
            let b = BasemapAssets.demoArchiveBounds
            found.append(PinArea(
                id: "",
                regionName: nil,
                bounds: b.map {
                    PinBounds(
                        minLatitude: $0.minLatitude, minLongitude: $0.minLongitude,
                        maxLatitude: $0.maxLatitude, maxLongitude: $0.maxLongitude
                    )
                }
            ))
        }
        let held = (try? await MapsSurface.shared.heldAreas()) ?? []
        for area in held {
            found.append(PinArea(
                id: area.regionId,
                regionName: area.name,
                bounds: PinBounds(
                    minLatitude: area.minLatitude, minLongitude: area.minLongitude,
                    maxLatitude: area.maxLatitude, maxLongitude: area.maxLongitude
                )
            ))
        }
        areas = found
        // A region the user chose to download is where they are likelier to want a pin than the
        // built-in extract.
        if let first = found.first(where: { !$0.isBuiltIn }) ?? found.first {
            await select(first)
        }
    }

    func select(_ area: PinArea) async {
        selected = area
        regionPath = nil
        regionUnreadable = false
        guard !area.isBuiltIn else {
            // An archive still being opened for the region the user just left must not keep the
            // progress row up over this one.
            opening = false
            return
        }
        opening = true
        let path = try? await MapsSurface.shared.regionPath(regionId: area.id)
        // A slower answer for an area the user has since left must not replace the current one.
        guard selected == area else { return }
        opening = false
        regionPath = path
        regionUnreadable = path == nil
    }

    func save(name: String, at coordinate: CLLocationCoordinate2D) async -> String? {
        saving = true
        defer { saving = false }
        let id = try? await MapsSurface.shared.addPlace(
            name: name, latitude: coordinate.latitude, longitude: coordinate.longitude
        )
        if id == nil { saveFailed = true }
        return id
    }
}

struct AddPlaceView: View {
    /// Called with the stored place's id. The caller dismisses.
    let onSaved: (String) -> Void

    @StateObject private var model = AddPlaceModel()
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme
    @State private var name = ""
    /// Where the pin is. `nil` until the map has reported once.
    @State private var centre: CLLocationCoordinate2D?
    @FocusState private var nameFocused: Bool

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Name", text: $name)
                        .textInputAutocapitalization(.words)
                        .submitLabel(.done)
                        .focused($nameFocused)
                }
                Section {
                    if model.areas.count > 1 { areaPicker }
                    map
                        .frame(height: 320)
                        .frame(maxWidth: .infinity)
                        .background(Color.accentColor.opacity(0.12))
                        .listRowInsets(EdgeInsets())
                        .listRowSeparator(.hidden)
                    pinHint
                } footer: {
                    Text("You can pin places in the built-in area and in regions you downloaded under Offline maps. Maps never uses your location.")
                }
            }
            .navigationTitle("Add a place")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { save() }
                        .disabled(!canSave)
                }
            }
            .task { await model.load() }
            .alert("Couldn't save this place", isPresented: $model.saveFailed) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("Nothing was saved. Try again.")
            }
        }
    }

    private var areaPicker: some View {
        Picker("Map", selection: Binding(
            get: { model.selected?.id ?? "" },
            set: { id in
                // Picking the area already shown changes nothing: its map stays, and so does the
                // centre it last reported.
                guard id != model.selected?.id,
                      let area = model.areas.first(where: { $0.id == id }) else { return }
                centre = nil
                Task { await model.select(area) }
            }
        )) {
            ForEach(model.areas) { area in areaLabel(area).tag(area.id) }
        }
    }

    private func areaLabel(_ area: PinArea) -> Text {
        if let regionName = area.regionName { return Text(verbatim: regionName) }
        return Text("Built-in area")
    }

    @ViewBuilder private var map: some View {
        if model.opening {
            VStack(spacing: 10) {
                ProgressView()
                Text("Opening this region's map…").font(.footnote).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if let area = model.selected, !model.regionUnreadable, let style = style(for: area) {
            PlacePinMap(
                styleJSON: style,
                start: area.startCentre,
                zoom: area.startZoom,
                onCentre: { centre = $0 }
            )
            // A different area is a different map with a different start, not the same one moved.
            .id(area.id)
            .overlay { BasemapPin(tint: .accentColor) }
            .overlay(alignment: .bottomTrailing) { BasemapAttributionChip() }
        } else {
            VStack(spacing: 10) {
                Image(systemName: "map").font(.title2).foregroundStyle(.tertiary)
                // Two literals: a ternary of string literals is a `String`, which is not looked up.
                Group {
                    if model.regionUnreadable {
                        Text("This region's map couldn't be opened. Choose another map, or download the region again under Offline maps.")
                    } else {
                        Text("There is no map on this iPhone to pin a place on yet. Download a region under Offline maps.")
                    }
                }
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    @ViewBuilder private var pinHint: some View {
        if pinIsOffTheMap {
            Label("The pin is outside this map. Move it back, or download the region it is in under Offline maps.", systemImage: "exclamationmark.triangle")
                .font(.footnote)
                .foregroundStyle(Color(.systemOrange))
        } else {
            Label("Move the map until the pin is on the place.", systemImage: "hand.draw")
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }

    private func style(for area: PinArea) -> String? {
        let c = area.startCentre
        return BasemapStyle.point(
            BasemapCoord(latitude: c.latitude, longitude: c.longitude, zoom: area.startZoom),
            dark: colorScheme == .dark,
            regionBundlePath: area.isBuiltIn ? nil : model.regionPath
        )
    }

    private var pinIsOffTheMap: Bool {
        guard let centre, let bounds = model.selected?.bounds else { return false }
        return !bounds.contains(centre)
    }

    private var canSave: Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && centre != nil && !pinIsOffTheMap && !model.saving
    }

    private func save() {
        guard let centre else { return }
        nameFocused = false
        Task {
            if let id = await model.save(name: name, at: centre) { onSaved(id) }
        }
    }
}

/// The pannable map under the fixed pin. It reports its centre whenever it settles; the pin itself
/// is SwiftUI chrome over the middle of the view (`BasemapPin`), the same one the place hero wears.
///
/// ⚠ Its own representable, not `TenshuMapView` with `interactive: true`: that view re-applies its
/// camera on every SwiftUI update, which is right for a hero that is told where to look and wrong for
/// a map the user is moving. This one is given a start and then left alone.
private struct PlacePinMap: UIViewRepresentable {
    let styleJSON: String
    let start: CLLocationCoordinate2D
    let zoom: Double
    let onCentre: (CLLocationCoordinate2D) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onCentre: onCentre) }

    func makeUIView(context: Context) -> MLNMapView {
        // Constructed WITH the style, as `TenshuMapView` is: `MLNMapView(frame:)` alone would
        // briefly resolve MapLibre's built-in remote style.
        let map = MLNMapView(frame: .zero, styleJSON: styleJSON)
        map.backgroundColor = .clear
        map.logoView.isHidden = true
        map.attributionButton.isHidden = true
        map.showsCompassView = false
        map.showsUserLocation = false
        // The pin is drawn over the middle of this view, so the map's centre has to be the middle
        // too: no inset for a navigation bar or a keyboard the view slides under.
        map.automaticallyAdjustsContentInset = false
        map.isRotateEnabled = false
        map.isPitchEnabled = false
        map.minimumZoomLevel = max(3, zoom - 2)
        map.setCenter(start, zoomLevel: zoom, animated: false)
        map.delegate = context.coordinator
        return map
    }

    func updateUIView(_ map: MLNMapView, context: Context) {
        // Light/dark only: the archive and the start belong to the view's identity.
        if map.styleJSON != styleJSON { map.styleJSON = styleJSON }
        context.coordinator.onCentre = onCentre
    }

    final class Coordinator: NSObject, MLNMapViewDelegate {
        var onCentre: (CLLocationCoordinate2D) -> Void

        init(onCentre: @escaping (CLLocationCoordinate2D) -> Void) {
            self.onCentre = onCentre
        }

        func mapView(_ mapView: MLNMapView, regionDidChangeAnimated animated: Bool) {
            onCentre(mapView.centerCoordinate)
        }

        func mapViewDidFinishLoadingMap(_ mapView: MLNMapView) {
            onCentre(mapView.centerCoordinate)
        }
    }
}
