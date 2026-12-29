import MapKit
import SwiftUI
import TenshuSdk

// The places map on iOS (`photos-feature-onboarding.md` §21, AP-1): the library's photographs with a
// location on Apple Maps, and the list of those in view under it.
//
// ⚠⚠ Swift decides nothing about what is listed: the shared `PlacesMapViewModel` reads the library,
// filters by the area the user moved the map to and keeps the current photograph, as it does for Compose
// (`photos-places-map.md` PM-D5/PM-D7). This file draws it.
// ⚠⚠ Apple draws the map only while this device's *Apple Maps* switch is on (AP-D1, threat model
// T-MR-05). Off, no `MKMapView` is ever created: iOS streams no map of its own (AP-D5), so the map's
// place says so and offers the switch.
// ⚠⚠ The list follows the map, never the reverse (PM-D5): the camera moves only when the screen opens
// and on *Show all*; scrolling the list moves the highlighted photo, never the camera.

@MainActor
final class PlacesMapModel: ObservableObject {
    let viewModel: PlacesMapViewModel
    @Published private(set) var state: PlacesMapUiState
    @Published private(set) var appleMaps = false

    init() {
        viewModel = PhotosSurface.shared.placesMap()
        state = viewModel.state.value
    }

    func observe() async {
        await withTaskGroup(of: Void.self) { group in
            group.addTask { @MainActor in for await value in self.viewModel.state { self.state = value } }
            group.addTask { @MainActor in
                for await on in PhotosPlacesMap.shared.appleMapsOn() { self.appleMaps = on.boolValue }
            }
        }
    }
}

/// One row of the list: a day's header, or up to a grid row of photographs. [index] is the row's first
/// item in `PlacesMapUiState.items`, which `onFirstVisibleItem` takes.
private struct PlacesRow: Identifiable {
    let index: Int
    let header: PlacesMapItemDayHeader?
    let photos: [PhotosPhoto]
    /// ⚠ What the row shows, never its index: photographs arriving above the screen would hand every row
    /// below them a new identity, and the list would jump (`PlacesListAnchor`).
    var id: String { header.map { "day-\($0.dayStartMs)" } ?? photos.first?.path ?? "" }

    static func rows(_ items: [PlacesMapItem], columns: Int) -> [PlacesRow] {
        var rows: [PlacesRow] = []
        var run: [PhotosPhoto] = []
        var runStart = 0
        func flush() {
            var start = runStart
            for chunk in stride(from: 0, to: run.count, by: columns) {
                rows.append(PlacesRow(index: start, header: nil, photos: Array(run[chunk..<min(chunk + columns, run.count)])))
                start += columns
            }
            run = []
        }
        for (i, item) in items.enumerated() {
            if let header = item as? PlacesMapItemDayHeader {
                flush()
                rows.append(PlacesRow(index: i, header: header, photos: []))
            } else if let tile = item as? PlacesMapItemTile {
                if run.isEmpty { runStart = i }
                run.append(tile.photo)
            }
        }
        flush()
        return rows
    }
}

private struct RowBottoms: PreferenceKey {
    static var defaultValue: [Int: CGFloat] = [:]
    static func reduce(value: inout [Int: CGFloat], nextValue: () -> [Int: CGFloat]) {
        value.merge(nextValue(), uniquingKeysWith: { $1 })
    }
}

/// Keeps the row on screen on screen while photographs arrive above it, as the Compose grid's keys do.
/// ⚠ iOS 17 and later; on 16 the list moves by what arrived.
private struct PlacesListAnchor: ViewModifier {
    @State private var row: String?

    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) { content.scrollPosition(id: $row, anchor: .top) } else { content }
    }
}

private struct PlacesListTargets: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) { content.scrollTargetLayout() } else { content }
    }
}

private struct PlacesViewerRoute: Hashable { let path: String }

struct PlacesMapScreen: View {
    @StateObject private var model = PlacesMapModel()
    @State private var viewing: PlacesViewerRoute?

    var body: some View {
        GeometryReader { geometry in
            // The shared rule: under 600 points wide the sheet, wider the list beside the map.
            if PlacesMapKt.placesMapLayoutFor(widthDp: Float(geometry.size.width)) == .mapOverSheet {
                PlacesSheetLayout(height: geometry.size.height, map: { map }, header: { sheetHeader }, list: { list })
            } else {
                HStack(spacing: 0) {
                    map
                    Divider()
                    VStack(spacing: 0) {
                        sheetHeader.padding(.top, 8)
                        list
                    }
                    .frame(width: 360)
                }
            }
        }
        .navigationTitle(PhotosWords.say(PlacesMapCopy.shared.TITLE))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if model.state.following {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(PhotosWords.say(PlacesMapCopy.shared.SHOW_ALL)) { model.viewModel.showAll() }
                        .accessibilityIdentifier("places-show-all")
                }
            }
        }
        .task { await model.observe() }
        .navigationDestination(isPresented: Binding(get: { viewing != nil }, set: { if !$0 { viewing = nil } })) {
            if let viewing {
                PhotoViewerScreen(photos: model.state.photos, path: viewing.path) { model.viewModel.retry() }
            }
        }
    }

    // MARK: Map

    @ViewBuilder
    private var map: some View {
        if model.appleMaps {
            PlacesAppleMap(
                photos: model.state.mapPhotos,
                current: model.state.current,
                opening: Int(model.state.opening),
                onArea: { south, west, north, east in
                    model.viewModel.onVisibleArea(
                        area: PhotosSurface.shared.placesMapArea(south: south, west: west, north: north, east: east)
                    )
                },
                onOpen: { viewing = PlacesViewerRoute(path: $0.path) }
            )
            .accessibilityIdentifier("places-map")
        } else {
            // ⚠⚠ No map is created: off is off (AP-D1). The words say what turning it on sends.
            VStack(spacing: 14) {
                Image(systemName: "map").font(.largeTitle).foregroundStyle(.secondary)
                Text(PhotosWords.say(PlacesMapCopy.shared.APPLE_MAPS_OFF))
                    .font(.subheadline)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
                Button(PhotosWords.say(PlacesMapCopy.shared.USE_APPLE_MAPS)) { PhotosPlacesMap.shared.setAppleMaps(on: true) }
                    .buttonStyle(.borderedProminent)
                    .accessibilityIdentifier("places-use-apple-maps")
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Color(uiColor: .secondarySystemBackground))
            .accessibilityIdentifier("places-no-map")
        }
    }

    // MARK: Sheet header and list

    private var sheetHeader: some View {
        HStack(alignment: .firstTextBaseline) {
            Text(verbatim: model.state.current.map { PhotosDates.day($0.capturedAtMs) } ?? "")
                .font(.headline)
                .accessibilityIdentifier("places-day")
            Spacer()
            Text(verbatim: countLine).font(.subheadline).foregroundStyle(.secondary)
        }
        .padding(.horizontal, 16)
        .padding(.bottom, 8)
    }

    private var countLine: String {
        let count = Int32(model.state.photos.count)
        return model.state.following
            ? PhotosWords.say(PlacesMapCopy.shared.inArea(count: count, of: model.state.libraryCount))
            : PhotosWords.say(PlacesMapCopy.shared.subtitle(count: model.state.libraryCount))
    }

    @ViewBuilder
    private var list: some View {
        if let status = model.state.statusText {
            VStack(spacing: 12) {
                if model.state.busy { ProgressView() }
                Text(PhotosWords.say(status)).multilineTextAlignment(.center).foregroundStyle(.secondary)
                if model.state.failed { Button("Try Again") { model.viewModel.retry() } }
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        } else {
            PlacesList(items: model.state.items, onFirstVisible: { model.viewModel.onFirstVisibleItem(index: Int32($0)) }) {
                viewing = PlacesViewerRoute(path: $0.path)
            }
        }
    }
}

/// The day-grouped grid. It reports its first visible row to the view model, which moves the highlighted
/// photo on the map; nothing here moves the camera (PM-D5).
private struct PlacesList: View {
    let items: [PlacesMapItem]
    let onFirstVisible: (Int) -> Void
    let onOpen: (PhotosPhoto) -> Void
    @StateObject private var previews = PreviewGate()
    @Environment(\.displayScale) private var scale
    @State private var reported = -1

    var body: some View {
        GeometryReader { geometry in
            let columns = 3
            let spacing: CGFloat = 2
            let edge = floor((geometry.size.width - spacing * CGFloat(columns - 1)) / CGFloat(columns))
            ScrollView {
                LazyVStack(alignment: .leading, spacing: spacing) {
                    ForEach(PlacesRow.rows(items, columns: columns)) { row in
                        Group {
                            if let header = row.header {
                                HStack {
                                    Text(verbatim: PhotosDates.day(header.dayStartMs)).font(.subheadline.weight(.semibold))
                                    Spacer()
                                    Text(verbatim: PhotosWords.say(PhotoCountKt.photoCount(count: header.count)))
                                        .font(.footnote).foregroundStyle(.secondary)
                                }
                                .padding(.horizontal, 12)
                                .padding(.top, 10)
                                .padding(.bottom, 4)
                            } else {
                                HStack(spacing: spacing) {
                                    ForEach(row.photos, id: \.path) { photo in
                                        Button { onOpen(photo) } label: {
                                            PhotoTileView(photo: photo, edgePoints: edge, scale: scale, previews: previews)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                        }
                        .background(GeometryReader { frame in
                            Color.clear.preference(key: RowBottoms.self, value: [row.index: frame.frame(in: .named("places-list")).maxY])
                        })
                    }
                }
                .modifier(PlacesListTargets())
            }
            .modifier(PlacesListAnchor())
            .coordinateSpace(name: "places-list")
            .accessibilityIdentifier("places-list")
            .onPreferenceChange(RowBottoms.self) { bottoms in
                // The first row any of which is still on screen.
                guard let first = bottoms.filter({ $0.value > 0 }).keys.min(), first != reported else { return }
                reported = first
                onFirstVisible(first)
            }
        }
    }
}

/// The phone layout: the map above, the list in a sheet resting at the shared fraction of the height.
/// ⚠⚠ As Google's and Android's (`photos-places-map.md`, phone layout): only the handle and the header
/// drag the sheet; a swipe on the photographs scrolls them inside it. The map is laid out above the
/// resting sheet, so the area it reports is the part on screen.
private struct PlacesSheetLayout<MapView: View, Header: View, ListView: View>: View {
    let height: CGFloat
    @ViewBuilder let map: () -> MapView
    @ViewBuilder let header: () -> Header
    @ViewBuilder let list: () -> ListView

    /// The sheet's top edge once raised; `nil` at rest.
    @State private var top: CGFloat?
    @GestureState private var dragging: CGFloat = 0

    private var restTop: CGFloat { height * (1 - CGFloat(PlacesMapKt.PLACES_SHEET_PEEK_FRACTION)) }

    var body: some View {
        let settled = top ?? restTop
        let shown = min(max(settled + dragging, 0), restTop)
        let raised = shown < restTop / 2
        ZStack(alignment: .top) {
            map().frame(height: restTop + placesSheetCorner)
            VStack(spacing: 0) {
                VStack(spacing: 6) {
                    Capsule().fill(Color.secondary.opacity(0.5)).frame(width: 36, height: 5).padding(.top, 8)
                    header()
                }
                .frame(maxWidth: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture()
                        .updating($dragging) { value, state, _ in state = value.translation.height }
                        .onEnded { value in
                            let end = settled + value.predictedEndTranslation.height
                            withAnimation(.spring(response: 0.3, dampingFraction: 0.9)) {
                                top = end < restTop / 2 ? 0 : nil
                            }
                        }
                )
                // ⚠ Without a drag too, for VoiceOver and Switch Control.
                .accessibilityElement(children: .combine)
                .accessibilityAction(named: Text(PhotosWords.say(raised ? PlacesMapCopy.shared.SHEET_LOWER : PlacesMapCopy.shared.SHEET_RAISE))) {
                    withAnimation { top = raised ? nil : 0 }
                }
                .accessibilityIdentifier("places-sheet-handle")
                list()
            }
            // As tall as the space below its top edge, never taller: the list's last rows stay on screen.
            .frame(height: height - shown, alignment: .top)
            .background(
                TopRoundedRectangle(radius: placesSheetCorner)
                    .fill(Color(uiColor: .systemBackground))
                    .shadow(color: .black.opacity(0.15), radius: 6, y: -1)
            )
            .offset(y: shown)
            .accessibilityIdentifier("places-sheet")
        }
        .frame(height: height, alignment: .top)
    }
}

/// The sheet's top corner radius; the map reaches under it.
private let placesSheetCorner: CGFloat = 16

/// Top corners rounded only (`UnevenRoundedRectangle` is iOS 17; the floor is 16).
private struct TopRoundedRectangle: Shape {
    let radius: CGFloat
    func path(in rect: CGRect) -> Path {
        Path(UIBezierPath(roundedRect: rect, byRoundingCorners: [.topLeft, .topRight], cornerRadii: CGSize(width: radius, height: radius)).cgPath)
    }
}

// MARK: - Apple Maps

/// A photograph on the map: its own thumbnail, clustered by MapKit with its neighbours.
class PlacesPhotoPin: NSObject, MKAnnotation {
    let photo: PhotosPhoto
    let coordinate: CLLocationCoordinate2D
    init(photo: PhotosPhoto, coordinate: CLLocationCoordinate2D) {
        self.photo = photo
        self.coordinate = coordinate
    }
}

/// The highlighted photograph: never clustered, drawn above the rest (PM-D5's circle).
final class PlacesCurrentPin: PlacesPhotoPin {}

private func placesCoordinate(_ photo: PhotosPhoto) -> CLLocationCoordinate2D? {
    guard let lat = photo.latE7?.int64Value, let lng = photo.lngE7?.int64Value else { return nil }
    return CLLocationCoordinate2D(latitude: Double(lat) / 1e7, longitude: Double(lng) / 1e7)
}

/// A thumbnail in a white rounded frame, with a count for a cluster.
final class PlacesPinView: MKAnnotationView {
    static let reuse = "places-pin"
    static let clusterReuse = "places-cluster"
    private let imageView = UIImageView()
    private let badge = UILabel()
    private var loading: Task<Void, Never>?

    override init(annotation: MKAnnotation?, reuseIdentifier: String?) {
        super.init(annotation: annotation, reuseIdentifier: reuseIdentifier)
        backgroundColor = .white
        layer.cornerRadius = 8
        layer.shadowColor = UIColor.black.cgColor
        layer.shadowOpacity = 0.25
        layer.shadowRadius = 3
        layer.shadowOffset = CGSize(width: 0, height: 1)
        imageView.contentMode = .scaleAspectFill
        imageView.clipsToBounds = true
        imageView.layer.cornerRadius = 6
        imageView.backgroundColor = .secondarySystemBackground
        addSubview(imageView)
        badge.font = .systemFont(ofSize: 12, weight: .semibold)
        badge.textColor = .white
        badge.backgroundColor = .systemBlue
        badge.textAlignment = .center
        badge.layer.cornerRadius = 10
        badge.clipsToBounds = true
        addSubview(badge)
    }

    required init?(coder: NSCoder) { fatalError("not from a storyboard") }

    override func prepareForReuse() {
        super.prepareForReuse()
        loading?.cancel()
        imageView.image = nil
    }

    func show(photo: PhotosPhoto, count: Int, highlighted: Bool, scale: CGFloat) {
        let edge: CGFloat = highlighted ? 60 : 44
        frame = CGRect(x: 0, y: 0, width: edge, height: edge)
        centerOffset = CGPoint(x: 0, y: -edge / 2)
        imageView.frame = bounds.insetBy(dx: 2, dy: 2)
        layer.borderWidth = highlighted ? 3 : 0
        layer.borderColor = UIColor.systemBlue.cgColor
        badge.isHidden = count < 2
        badge.text = "\(count)"
        badge.sizeToFit()
        let width = max(20, badge.bounds.width + 10)
        badge.frame = CGRect(x: edge - width / 2 - 4, y: -8, width: width, height: 20)
        displayPriority = .required
        zPriority = highlighted ? .max : .defaultUnselected
        let pixels = Int(edge * scale)
        if let hit = TileImageLoader.cached(photo: photo, edgePixels: pixels) {
            imageView.image = hit
            return
        }
        loading?.cancel()
        loading = Task { @MainActor [weak self] in
            let image = await TileImageLoader.load(photo: photo, edgePixels: pixels)
            guard !Task.isCancelled else { return }
            self?.imageView.image = image
        }
    }
}

/// `MKMapView` over the library (`photos-feature-onboarding.md` §21, AP-D4). ⚠⚠ Created only while the
/// *Apple Maps* switch is on (the caller's check): creating it is what talks to Apple (T-MR-05).
struct PlacesAppleMap: UIViewRepresentable {
    let photos: [PhotosPhoto]
    let current: PhotosPhoto?
    /// The map's opening generation (`PlacesMapUiState.opening`): *Show all*, which frames the library
    /// again whatever the user did.
    let opening: Int
    let onArea: (Double, Double, Double, Double) -> Void
    let onOpen: (PhotosPhoto) -> Void
    @Environment(\.displayScale) private var scale

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> MKMapView {
        let map = MKMapView()
        map.delegate = context.coordinator
        map.pointOfInterestFilter = .excludingAll
        map.showsUserLocation = false
        map.isRotateEnabled = false
        map.isPitchEnabled = false
        map.register(PlacesPinView.self, forAnnotationViewWithReuseIdentifier: PlacesPinView.reuse)
        map.register(PlacesPinView.self, forAnnotationViewWithReuseIdentifier: PlacesPinView.clusterReuse)
        context.coordinator.attachGestureWatch(map)
        return map
    }

    func updateUIView(_ map: MKMapView, context: Context) {
        let coordinator = context.coordinator
        coordinator.parent = self
        // ⚠ The shared state keeps one list per read, so its size and ends say whether it changed: a
        // full compare would walk the library on every scroll of the list.
        let signature = "\(photos.count)|\(photos.first?.path ?? "")|\(photos.last?.path ?? "")"
        if coordinator.drawnPhotos != signature {
            coordinator.drawnPhotos = signature
            map.removeAnnotations(map.annotations.filter { !($0 is PlacesCurrentPin) })
            map.addAnnotations(photos.compactMap { photo in placesCoordinate(photo).map { PlacesPhotoPin(photo: photo, coordinate: $0) } })
            // Photographs outside the map frame the library again, until the user first touches it (PM-D5).
            if !coordinator.userMoving { coordinator.fit(map, photos) }
        }
        if coordinator.drawnCurrent != current?.path {
            coordinator.drawnCurrent = current?.path
            map.removeAnnotations(map.annotations.filter { $0 is PlacesCurrentPin })
            if let current, let at = placesCoordinate(current) { map.addAnnotation(PlacesCurrentPin(photo: current, coordinate: at)) }
        }
        // ⚠ Once the user has touched the map only a new opening (*Show all*) moves it.
        if coordinator.drawnOpening != opening {
            let reopened = coordinator.drawnOpening != nil
            coordinator.drawnOpening = opening
            if reopened { coordinator.fit(map, photos, again: true) }
        }
    }

    final class Coordinator: NSObject, MKMapViewDelegate, UIGestureRecognizerDelegate {
        var parent: PlacesAppleMap
        var drawnPhotos = ""
        var drawnCurrent: String?
        var drawnOpening: Int?
        /// A move the user made, not the opening's fit: only that narrows the list (PM-D7).
        private(set) var userMoving = false
        /// What the last fit framed, so the same extent is not framed twice.
        private var framed = MKMapRect.null

        init(_ parent: PlacesAppleMap) { self.parent = parent }

        func attachGestureWatch(_ map: MKMapView) {
            let pan = UIPanGestureRecognizer(target: self, action: #selector(touched(_:)))
            pan.delegate = self
            let pinch = UIPinchGestureRecognizer(target: self, action: #selector(touched(_:)))
            pinch.delegate = self
            // MapKit's own double tap zooms too: that is the user's move as well.
            let doubleTap = UITapGestureRecognizer(target: self, action: #selector(touched(_:)))
            doubleTap.numberOfTapsRequired = 2
            doubleTap.delegate = self
            map.addGestureRecognizer(pan)
            map.addGestureRecognizer(pinch)
            map.addGestureRecognizer(doubleTap)
        }

        @objc private func touched(_ recognizer: UIGestureRecognizer) {
            if recognizer.state == .began || recognizer.state == .recognized { userMoving = true }
        }

        func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { true }

        func fit(_ map: MKMapView, _ photos: [PhotosPhoto], again: Bool = false) {
            var rect = MKMapRect.null
            for photo in photos {
                guard let at = placesCoordinate(photo) else { continue }
                let point = MKMapPoint(at)
                rect = rect.union(MKMapRect(x: point.x, y: point.y, width: 0, height: 0))
            }
            guard !rect.isNull, again || framed.isNull || !MKMapRectEqualToRect(rect, framed) else { return }
            framed = rect
            // A single place still shows its surroundings.
            let minimum = 20_000.0 * MKMapPointsPerMeterAtLatitude(rect.origin.coordinate.latitude)
            if rect.size.width < minimum { rect = rect.insetBy(dx: -(minimum - rect.size.width) / 2, dy: 0) }
            if rect.size.height < minimum { rect = rect.insetBy(dx: 0, dy: -(minimum - rect.size.height) / 2) }
            userMoving = false
            map.setVisibleMapRect(rect, edgePadding: UIEdgeInsets(top: 48, left: 32, bottom: 48, right: 32), animated: false)
        }

        /// ⚠ Every change after the user's move is theirs until the next fit (the only move the app makes):
        /// MapKit may report a fling's deceleration as a change of its own, and its end is where the user is.
        func mapView(_ map: MKMapView, regionDidChangeAnimated animated: Bool) {
            guard userMoving else { return }
            let region = map.region
            let south = max(-90, region.center.latitude - region.span.latitudeDelta / 2)
            let north = min(90, region.center.latitude + region.span.latitudeDelta / 2)
            if region.span.longitudeDelta >= 360 {
                parent.onArea(south, -180, north, 180)
                return
            }
            parent.onArea(south, wrap(region.center.longitude - region.span.longitudeDelta / 2), north,
                          wrap(region.center.longitude + region.span.longitudeDelta / 2))
        }

        private func wrap(_ lng: Double) -> Double {
            var value = lng
            while value > 180 { value -= 360 }
            while value < -180 { value += 360 }
            return value
        }

        func mapView(_ map: MKMapView, viewFor annotation: MKAnnotation) -> MKAnnotationView? {
            if let cluster = annotation as? MKClusterAnnotation {
                let view = map.dequeueReusableAnnotationView(withIdentifier: PlacesPinView.clusterReuse, for: cluster) as! PlacesPinView
                // The newest member's thumbnail, as Apple's own Photos shows a group.
                let pins = cluster.memberAnnotations.compactMap { $0 as? PlacesPhotoPin }
                if let newest = pins.max(by: { $0.photo.capturedAtMs < $1.photo.capturedAtMs }) {
                    view.show(photo: newest.photo, count: pins.count, highlighted: false, scale: parent.scale)
                }
                return view
            }
            guard let pin = annotation as? PlacesPhotoPin else { return nil }
            let view = map.dequeueReusableAnnotationView(withIdentifier: PlacesPinView.reuse, for: pin) as! PlacesPinView
            let highlighted = pin is PlacesCurrentPin
            view.clusteringIdentifier = highlighted ? nil : "photos"
            view.show(photo: pin.photo, count: 1, highlighted: highlighted, scale: parent.scale)
            return view
        }

        func mapView(_ map: MKMapView, didSelect view: MKAnnotationView) {
            map.deselectAnnotation(view.annotation, animated: false)
            if let cluster = view.annotation as? MKClusterAnnotation {
                // A tap on a group opens it up: the user's move, so the list follows.
                userMoving = true
                map.showAnnotations(cluster.memberAnnotations, animated: true)
            } else if let pin = view.annotation as? PlacesPhotoPin {
                parent.onOpen(pin.photo)
            }
        }
    }
}
