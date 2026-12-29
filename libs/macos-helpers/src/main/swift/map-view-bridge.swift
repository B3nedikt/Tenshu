// The elected full-screen Apple map: a live MKMapView, added as a child of a Compose window's content
// view (`docs/proposals/ios-apple-maps-option.md` §8.6). Loaded only when an elected surface asks for
// it; `MacLiveMapView` is the Kotlin face.
//
// Every AppKit touch happens on the main queue. Callers arrive on the AWT event thread, which must never
// wait for the main thread (AWT's main thread can be waiting for it), so nothing here blocks: a call
// queues its work and `tenshu_mapview_status` reports the outcome.
//
// No entitlement is involved, and none may be added: claiming `com.apple.developer.maps` without a
// provisioning profile is an instant SIGKILL (§8.1).
import AppKit
import MapKit

private let statusPending: Int32 = 0
private let statusReady: Int32 = 1
private let statusFailed: Int32 = 2
private let statusGone: Int32 = -1

/// The ids and outcomes, readable from any thread.
private enum Registry {
    private static let lock = NSLock()
    private static var nextId: Int64 = 1
    private static var statuses: [Int64: Int32] = [:]

    static func open() -> Int64 {
        lock.lock(); defer { lock.unlock() }
        let id = nextId
        nextId += 1
        statuses[id] = statusPending
        return id
    }

    static func set(_ id: Int64, _ status: Int32) {
        lock.lock(); defer { lock.unlock() }
        if statuses[id] != nil { statuses[id] = status }
    }

    static func status(_ id: Int64) -> Int32 {
        lock.lock(); defer { lock.unlock() }
        return statuses[id] ?? statusGone
    }

    static func close(_ id: Int64) {
        lock.lock(); defer { lock.unlock() }
        statuses[id] = nil
    }
}

/// What every live map answers, whatever it draws. Main-queue only.
private protocol HostedMap: AnyObject {
    var map: MKMapView { get }
    func place(x: Double, y: Double, width: Double, height: Double)
    func setDark(_ dark: Bool)
    func remove()
}

/// Main-queue only.
private var live: [Int64: HostedMap] = [:]

private final class LiveMap: NSObject, MKMapViewDelegate, HostedMap {
    let id: Int64
    let map = MKMapView(frame: .zero)
    private weak var content: NSView?
    private let line: MKPolyline
    private let color: NSColor
    private var hasRendered = false
    private var userMoved = false
    private var fitted: (x: Double, y: Double, scale: Double)?
    private let maxZoom: Double

    init(id: Int64, content: NSView, coordinates: [CLLocationCoordinate2D], rgb: UInt32, dark: Bool, maxZoom: Double) {
        self.id = id
        self.maxZoom = maxZoom
        self.content = content
        line = coordinates.withUnsafeBufferPointer { MKPolyline(coordinates: $0.baseAddress!, count: $0.count) }
        color = NSColor(
            srgbRed: CGFloat((rgb >> 16) & 0xFF) / 255,
            green: CGFloat((rgb >> 8) & 0xFF) / 255,
            blue: CGFloat(rgb & 0xFF) / 255,
            alpha: 1
        )
        super.init()
        map.delegate = self
        map.showsCompass = false
        map.showsZoomControls = false
        map.showsScale = false
        map.showsUserLocation = false
        map.pointOfInterestFilter = .excludingAll
        // North-up, as on every other Tenshu route map: a trace that can be spun only loses the reader.
        map.isRotateEnabled = false
        map.isPitchEnabled = false
        map.isZoomEnabled = true
        map.isScrollEnabled = true
        setDark(dark)
        map.addOverlay(line)
        content.addSubview(map, positioned: .above, relativeTo: nil)
    }

    func place(x: Double, y: Double, width: Double, height: Double) {
        guard let content else { return }
        let flippedY = content.isFlipped ? y : content.bounds.height - y - height
        map.frame = NSRect(x: x, y: flippedY, width: width, height: height)
        if !userMoved { fit() }
    }

    func setDark(_ dark: Bool) {
        map.appearance = NSAppearance(named: dark ? .darkAqua : .aqua)
    }

    func remove() {
        map.delegate = nil
        map.removeOverlays(map.overlays)
        map.removeFromSuperview()
    }

    /// Frames the route with the same 15 % margin as `routeCameraFrame`, and never closer than the shared
    /// `BASEMAP_MAX_ZOOM`: a workout recorded standing still has a bounding box of a few metres, at which
    /// Apple's basemap has nothing to draw.
    private func fit() {
        let size = map.bounds.size
        guard size.width > 1, size.height > 1 else { return }
        let inset = max(16, min(size.width, size.height) * 0.15)
        map.setVisibleMapRect(
            routeVisibleRect(line.boundingMapRect, viewport: size, inset: inset, maxZoom: maxZoom),
            animated: false
        )
        fitted = cameraKey()
    }

    private func cameraKey() -> (x: Double, y: Double, scale: Double) {
        let rect = map.visibleMapRect
        return (rect.midX, rect.midY, rect.size.width / max(map.bounds.width, 1))
    }

    /// A resize keeps the centre and scale, so only a real pan or zoom changes this key. Once the user has
    /// moved the map, a later resize must not snap it back to the route.
    func mapView(_ mapView: MKMapView, regionDidChangeAnimated animated: Bool) {
        guard let fitted, !userMoved else { return }
        let now = cameraKey()
        let tolerance = max(fitted.scale, 1) * 2
        if abs(now.x - fitted.x) > tolerance || abs(now.y - fitted.y) > tolerance
            || abs(now.scale - fitted.scale) / max(fitted.scale, 1) > 0.01 {
            userMoved = true
        }
    }

    func mapView(_ mapView: MKMapView, rendererFor overlay: MKOverlay) -> MKOverlayRenderer {
        guard let polyline = overlay as? MKPolyline else { return MKOverlayRenderer(overlay: overlay) }
        let renderer = MKPolylineRenderer(polyline: polyline)
        renderer.strokeColor = color
        renderer.lineWidth = 4
        renderer.lineJoin = .round
        renderer.lineCap = .round
        return renderer
    }

    func mapViewDidFinishRenderingMap(_ mapView: MKMapView, fullyRendered: Bool) {
        if fullyRendered { hasRendered = true }
    }

    /// Only a map that never drew, in a window someone can see, counts as failed. A later error, such as
    /// a dropped connection while panning, leaves the tiles on screen and MapKit retries by itself. A
    /// covered window or a locked screen says nothing about the map: it loads again when shown.
    func mapViewDidFailLoadingMap(_ mapView: MKMapView, withError error: Error) {
        guard !hasRendered, map.window?.occlusionState.contains(.visible) == true else { return }
        Registry.set(id, statusFailed)
    }
}

/// The visible rect that frames [route] inside [inset], at no closer than [maxZoom]. ⚠ The floor is per
/// viewport point, as in `routeCameraFrame`: a fixed distance would zoom closer as the window grows.
func routeVisibleRect(_ route: MKMapRect, viewport: CGSize, inset: CGFloat, maxZoom: Double) -> MKMapRect {
    let usableWidth = max(Double(viewport.width - inset * 2), 1)
    let usableHeight = max(Double(viewport.height - inset * 2), 1)
    // MapLibre's world is 512 points wide at zoom 0.
    let floor = MKMapSize.world.width / (512 * pow(2, maxZoom))
    let scale = max(route.size.width / usableWidth, route.size.height / usableHeight, floor)
    let width = Double(viewport.width) * scale
    let height = Double(viewport.height) * scale
    return MKMapRect(x: route.midX - width / 2, y: route.midY - height / 2, width: width, height: height)
}

/// `window` is the `NSWindow` pointer Compose reports. It is only ever compared with the live window
/// list, never dereferenced, so a stale or wrong value fails cleanly.
@_cdecl("tenshu_mapview_create")
public func tenshu_mapview_create(
    _ window: Int64,
    _ latitudes: UnsafePointer<Double>,
    _ longitudes: UnsafePointer<Double>,
    _ count: Int32,
    _ rgb: UInt32,
    _ dark: Int32,
    _ hidden: Int32,
    _ x: Double,
    _ y: Double,
    _ width: Double,
    _ height: Double,
    _ maxZoom: Double
) -> Int64 {
    let id = Registry.open()
    guard count >= 2 else {
        Registry.set(id, statusFailed)
        return id
    }
    let coordinates = (0..<Int(count)).map {
        CLLocationCoordinate2D(latitude: latitudes[$0], longitude: longitudes[$0])
    }
    DispatchQueue.main.async {
        // Destroyed before this ran: nothing may be created, so nothing reaches Apple.
        guard Registry.status(id) == statusPending else { return }
        guard let target = NSApp.windows.first(where: {
            Int64(Int(bitPattern: Unmanaged.passUnretained($0).toOpaque())) == window
        }), let content = target.contentView else {
            Registry.set(id, statusFailed)
            return
        }
        let entry = LiveMap(id: id, content: content, coordinates: coordinates, rgb: rgb, dark: dark != 0, maxZoom: maxZoom)
        entry.map.isHidden = hidden != 0
        entry.place(x: x, y: y, width: width, height: height)
        live[id] = entry
        Registry.set(id, statusReady)
    }
    return id
}

@_cdecl("tenshu_mapview_set_frame")
public func tenshu_mapview_set_frame(_ id: Int64, _ x: Double, _ y: Double, _ width: Double, _ height: Double) {
    DispatchQueue.main.async { live[id]?.place(x: x, y: y, width: width, height: height) }
}

@_cdecl("tenshu_mapview_set_hidden")
public func tenshu_mapview_set_hidden(_ id: Int64, _ hidden: Int32) {
    DispatchQueue.main.async { live[id]?.map.isHidden = hidden != 0 }
}

@_cdecl("tenshu_mapview_set_dark")
public func tenshu_mapview_set_dark(_ id: Int64, _ dark: Int32) {
    DispatchQueue.main.async { live[id]?.setDark(dark != 0) }
}

@_cdecl("tenshu_mapview_status")
public func tenshu_mapview_status(_ id: Int64) -> Int32 {
    Registry.status(id)
}

/// Closes the id first, so a create still queued behind this call finds it gone and does nothing.
@_cdecl("tenshu_mapview_destroy")
public func tenshu_mapview_destroy(_ id: Int64) {
    Registry.close(id)
    PlacesEvents.close(id)
    DispatchQueue.main.async {
        live[id]?.remove()
        live[id] = nil
    }
}

// MARK: - Photos' places map (`photos-feature-onboarding.md` §21, AP-2)
//
// Each located photo as its own thumbnail, grouped by MapKit's clustering, and the current photo larger
// and never grouped (AP-D4). The Kotlin face is `MacLiveMapView`'s `places…` calls; it gates creating
// this on the places map's own *Apple Maps* switch, never on the hero election.
//
// Nothing here calls Kotlin. What the map has to say (a tap, the area after the user's move, a thumbnail
// it needs) waits in `PlacesEvents` until Kotlin reads it with `tenshu_placesmap_next_event`, so no
// AppKit callback ever waits on the JVM.

private let placesEventNone: Int32 = 0
private let placesEventArea: Int32 = 1
private let placesEventOpen: Int32 = 2
private let placesEventThumbnail: Int32 = 3

/// What each places map has to tell Kotlin, readable from any thread.
private enum PlacesEvents {
    private static let lock = NSLock()
    /// Only the latest area counts: the list follows where the map is, not where it passed.
    private static var areas: [Int64: [Double]] = [:]
    /// Each with the pins' generation it was raised under: an index names a photo only in its own list.
    private static var opens: [Int64: [(index: Int, generation: Int)]] = [:]
    private static var thumbnails: [Int64: [(index: Int, generation: Int)]] = [:]

    // ⚠ Each adder drops an event for a destroyed map: a delegate call can still land between
    // `tenshu_mapview_destroy` and the main-queue removal, and nothing would ever read it.

    static func area(_ id: Int64, south: Double, west: Double, north: Double, east: Double) {
        guard Registry.status(id) != statusGone else { return }
        lock.lock(); defer { lock.unlock() }
        areas[id] = [south, west, north, east]
    }

    static func open(_ id: Int64, _ index: Int, _ generation: Int) {
        guard Registry.status(id) != statusGone else { return }
        lock.lock(); defer { lock.unlock() }
        opens[id, default: []].append((index, generation))
    }

    static func wantThumbnail(_ id: Int64, _ index: Int, _ generation: Int) {
        guard Registry.status(id) != statusGone else { return }
        lock.lock(); defer { lock.unlock() }
        thumbnails[id, default: []].append((index, generation))
    }

    /// The next event, written into [out] (four doubles; an open or a thumbnail is its index, then the
    /// pins' generation). A tap first: it is what the user is waiting for.
    static func next(_ id: Int64, _ out: UnsafeMutablePointer<Double>) -> Int32 {
        lock.lock(); defer { lock.unlock() }
        if var queue = opens[id], !queue.isEmpty {
            let open = queue.removeFirst()
            out[0] = Double(open.index)
            out[1] = Double(open.generation)
            opens[id] = queue
            return placesEventOpen
        }
        if let area = areas.removeValue(forKey: id) {
            for i in 0..<4 { out[i] = area[i] }
            return placesEventArea
        }
        if var queue = thumbnails[id], !queue.isEmpty {
            let wanted = queue.removeFirst()
            out[0] = Double(wanted.index)
            out[1] = Double(wanted.generation)
            thumbnails[id] = queue
            return placesEventThumbnail
        }
        return placesEventNone
    }

    static func close(_ id: Int64) {
        lock.lock(); defer { lock.unlock() }
        areas[id] = nil
        opens[id] = nil
        thumbnails[id] = nil
    }
}

/// A photo on the map, by its place in the list Kotlin handed over.
private class PlacesPin: NSObject, MKAnnotation {
    let index: Int
    let time: Int64
    let coordinate: CLLocationCoordinate2D

    init(index: Int, time: Int64, coordinate: CLLocationCoordinate2D) {
        self.index = index
        self.time = time
        self.coordinate = coordinate
    }
}

/// The highlighted photo: never clustered, drawn above the rest (PM-D5's circle).
private final class PlacesCurrentPin: PlacesPin {}

/// A thumbnail in a white rounded frame, with a count for a group. ⚠ The view is larger than the frame by
/// [badgeRoom] at the top and right, where the count sits: MapKit clips an annotation view to its bounds.
private final class PlacesPinView: MKAnnotationView {
    static let reuse = "places-pin"
    static let clusterReuse = "places-cluster"
    private static let badgeRoom: CGFloat = 9
    private let card = CALayer()
    private let photo = CALayer()
    private let badge = NSTextField(labelWithString: "")

    override var isFlipped: Bool { true }

    override init(annotation: MKAnnotation?, reuseIdentifier: String?) {
        super.init(annotation: annotation, reuseIdentifier: reuseIdentifier)
        wantsLayer = true
        card.backgroundColor = NSColor.white.cgColor
        card.cornerRadius = 8
        card.shadowColor = NSColor.black.cgColor
        card.shadowOpacity = 0.25
        card.shadowRadius = 3
        card.shadowOffset = CGSize(width: 0, height: -1)
        layer?.addSublayer(card)
        photo.contentsGravity = .resizeAspectFill
        photo.masksToBounds = true
        photo.cornerRadius = 6
        photo.backgroundColor = NSColor.windowBackgroundColor.cgColor
        card.addSublayer(photo)
        badge.font = .systemFont(ofSize: 11, weight: .semibold)
        badge.textColor = .white
        badge.alignment = .center
        badge.drawsBackground = true
        badge.backgroundColor = .systemBlue
        badge.wantsLayer = true
        badge.layer?.cornerRadius = 9
        badge.layer?.masksToBounds = true
        addSubview(badge)
    }

    required init?(coder: NSCoder) { fatalError("not from a storyboard") }

    func show(count: Int, highlighted: Bool, thumbnail: NSImage?) {
        let edge: CGFloat = highlighted ? 60 : 44
        let room = Self.badgeRoom
        frame = CGRect(x: 0, y: 0, width: edge + room, height: edge + room)
        // The card's bottom centre on the coordinate, as before the room was added.
        centerOffset = CGPoint(x: room / 2, y: -(edge + room) / 2)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        card.frame = CGRect(x: 0, y: room, width: edge, height: edge)
        photo.frame = card.bounds.insetBy(dx: 2, dy: 2)
        card.borderWidth = highlighted ? 3 : 0
        card.borderColor = NSColor.systemBlue.cgColor
        CATransaction.commit()
        badge.isHidden = count < 2
        badge.stringValue = "\(count)"
        badge.sizeToFit()
        let width = max(18, badge.frame.width + 8)
        badge.frame = CGRect(x: edge + room - width, y: 0, width: width, height: 18)
        displayPriority = .required
        zPriority = highlighted ? .max : .defaultUnselected
        setThumbnail(thumbnail)
    }

    func setThumbnail(_ thumbnail: NSImage?) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        photo.contents = thumbnail
        CATransaction.commit()
    }
}

private final class PlacesLiveMap: NSObject, MKMapViewDelegate, HostedMap {
    let id: Int64
    let map = MKMapView(frame: .zero)
    private weak var content: NSView?
    private var pins: [PlacesPin] = []
    private var current: PlacesCurrentPin?
    /// Bounded: panning a large library would otherwise keep every thumbnail it ever showed.
    private let thumbnails: NSCache<NSNumber, NSImage> = {
        let cache = NSCache<NSNumber, NSImage>()
        cache.countLimit = 400
        return cache
    }()
    private var asked = Set<Int>()
    /// Counts the lists handed over, 0 for the first, as `ApplePlacesMapController` counts them.
    private var generation = -1
    /// The views on screen and the photo each shows, so a thumbnail that lands finds them.
    private let showing = NSMapTable<PlacesPinView, NSNumber>.weakToStrongObjects()
    private var hasRendered = false
    /// The user has moved the map since the last fit: every change from now on is theirs (PM-D7).
    private var userMoved = false
    /// A fit asked for before the view had a size.
    private var fitPending = false
    private var hasFitted = false
    /// The frame is being set: a region change now is the resize's, never the user's.
    private var placing = false
    /// ⚠⚠ Whose a change is, is decided by input, never by the camera: MapKit settles a fit and a resize
    /// after the call returns, so a camera compared with the last fit reads them as moves (a resize
    /// narrowed the list). The uptime of the user's last mouse, scroll, pinch or key on this map.
    private var lastInput: TimeInterval = -.infinity
    /// The change now under way began just after the user's input.
    private var changeIsUsers = false
    private var monitor: Any?

    init(id: Int64, content: NSView, pins: [PlacesPin], dark: Bool) {
        self.id = id
        self.content = content
        super.init()
        map.delegate = self
        map.showsCompass = false
        // A mouse has no pinch: the buttons are its zoom.
        map.showsZoomControls = true
        map.showsScale = false
        map.showsUserLocation = false
        map.pointOfInterestFilter = .excludingAll
        map.isRotateEnabled = false
        map.isPitchEnabled = false
        map.register(PlacesPinView.self, forAnnotationViewWithReuseIdentifier: PlacesPinView.reuse)
        map.register(PlacesPinView.self, forAnnotationViewWithReuseIdentifier: PlacesPinView.clusterReuse)
        setDark(dark)
        setPins(pins)
        content.addSubview(map, positioned: .above, relativeTo: nil)
        // Local to this app's own events; it reads and passes every one on.
        monitor = NSEvent.addLocalMonitorForEvents(
            matching: [.leftMouseDown, .leftMouseDragged, .rightMouseDragged, .otherMouseDragged, .scrollWheel, .magnify, .smartMagnify, .keyDown]
        ) { [weak self] event in
            self?.note(event)
            return event
        }
    }

    private func note(_ event: NSEvent) {
        guard !map.isHidden, let window = map.window, event.window === window else { return }
        let here: Bool
        if event.type == .keyDown {
            here = (window.firstResponder as? NSView)?.isDescendant(of: map) == true
        } else {
            here = map.bounds.contains(map.convert(event.locationInWindow, from: nil))
        }
        if here { lastInput = event.timestamp }
    }

    private var inputIsRecent: Bool { ProcessInfo.processInfo.systemUptime - lastInput < USER_CHANGE_WINDOW }

    func place(x: Double, y: Double, width: Double, height: Double) {
        guard let content else { return }
        let flippedY = content.isFlipped ? y : content.bounds.height - y - height
        // Until the user moves it, the map keeps the whole library in view as the window changes size.
        // ⚠ Decided before the frame changes, which MapKit reports as a region change.
        // ⚠ Nor while their input is under way: MapKit reports a drag once it is over.
        let refit = fitPending || (hasFitted && !userMoved && !inputIsRecent)
        placing = true
        map.frame = NSRect(x: x, y: flippedY, width: width, height: height)
        placing = false
        if refit { fit() } else if userMoved { reportArea() }
    }

    func setDark(_ dark: Bool) {
        map.appearance = NSAppearance(named: dark ? .darkAqua : .aqua)
    }

    func remove() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
        map.delegate = nil
        map.removeAnnotations(map.annotations)
        map.removeFromSuperview()
    }

    /// A new list (a re-read): the indices name other photos now, so every thumbnail is asked for again.
    /// ⚠ Never fits: a re-read keeps the map where the user put it (PM-D5).
    func setPins(_ next: [PlacesPin]) {
        map.removeAnnotations(map.annotations)
        current = nil
        thumbnails.removeAllObjects()
        asked = []
        generation += 1
        pins = next
        map.addAnnotations(next)
    }

    func setCurrent(_ index: Int) {
        if let old = current { map.removeAnnotation(old) }
        current = nil
        guard index >= 0, index < pins.count else { return }
        let pin = pins[index]
        let next = PlacesCurrentPin(index: index, time: pin.time, coordinate: pin.coordinate)
        current = next
        map.addAnnotation(next)
    }

    /// No image (an empty or unreadable one) is a load that failed: asked for again when its pin next shows.
    func setThumbnail(_ index: Int, _ data: Data) {
        guard let image = NSImage(data: data) else {
            asked.remove(index)
            return
        }
        thumbnails.setObject(image, forKey: NSNumber(value: index))
        asked.remove(index)
        let views = showing.keyEnumerator().allObjects.compactMap { $0 as? PlacesPinView }
        for view in views where showing.object(forKey: view)?.intValue == index { view.setThumbnail(image) }
    }

    /// The library in view: the opening's camera (AP-D4), and the only move the app makes.
    func fit() {
        let size = map.bounds.size
        guard size.width > 1, size.height > 1 else {
            fitPending = true
            return
        }
        fitPending = false
        userMoved = false
        placing = true
        show(pins.map(\.coordinate), minimumMeters: 20_000, animated: false)
        placing = false
        changeIsUsers = false
        hasFitted = true
    }

    /// Frames [coordinates] with room for the pins, which stand above their place and are wider than it.
    private func show(_ coordinates: [CLLocationCoordinate2D], minimumMeters: Double, animated: Bool) {
        var rect = MKMapRect.null
        for coordinate in coordinates {
            let point = MKMapPoint(coordinate)
            rect = rect.union(MKMapRect(x: point.x, y: point.y, width: 0, height: 0))
        }
        guard !rect.isNull else { return }
        // A single place still shows its surroundings.
        let minimum = minimumMeters * MKMapPointsPerMeterAtLatitude(rect.origin.coordinate.latitude)
        if rect.size.width < minimum { rect = rect.insetBy(dx: -(minimum - rect.size.width) / 2, dy: 0) }
        if rect.size.height < minimum { rect = rect.insetBy(dx: 0, dy: -(minimum - rect.size.height) / 2) }
        map.setVisibleMapRect(rect, edgePadding: NSEdgeInsets(top: 80, left: 40, bottom: 24, right: 48), animated: animated)
    }

    /// The widest distance, in metres, between [coordinates] and the first of them.
    private func spread(_ coordinates: [CLLocationCoordinate2D]) -> Double {
        guard let first = coordinates.first else { return 0 }
        let origin = MKMapPoint(first)
        return coordinates.map { origin.distance(to: MKMapPoint($0)) }.max() ?? 0
    }

    func mapView(_ mapView: MKMapView, regionWillChangeAnimated animated: Bool) {
        if !placing { changeIsUsers = inputIsRecent }
    }

    /// A change that began on the user's input (a drag, a scroll, a pinch, a double click, the zoom
    /// buttons, a key) is theirs: from then on every change is reported, momentum included, until the next
    /// fit. A fit, a resize and MapKit settling either are never reported.
    func mapView(_ mapView: MKMapView, regionDidChangeAnimated animated: Bool) {
        if placing { return }
        if !userMoved {
            guard changeIsUsers || inputIsRecent else { return }
            userMoved = true
        }
        reportArea()
    }

    /// The visible area, for the list to follow (PM-D7).
    private func reportArea() {
        let region = map.region
        let south = max(-90, region.center.latitude - region.span.latitudeDelta / 2)
        let north = min(90, region.center.latitude + region.span.latitudeDelta / 2)
        if region.span.longitudeDelta >= 360 {
            PlacesEvents.area(id, south: south, west: -180, north: north, east: 180)
            return
        }
        PlacesEvents.area(
            id,
            south: south,
            west: wrap(region.center.longitude - region.span.longitudeDelta / 2),
            north: north,
            east: wrap(region.center.longitude + region.span.longitudeDelta / 2)
        )
    }

    private func wrap(_ lng: Double) -> Double {
        var value = lng
        while value > 180 { value -= 360 }
        while value < -180 { value += 360 }
        return value
    }

    func mapView(_ mapView: MKMapView, viewFor annotation: MKAnnotation) -> MKAnnotationView? {
        if let cluster = annotation as? MKClusterAnnotation {
            let view = mapView.dequeueReusableAnnotationView(withIdentifier: PlacesPinView.clusterReuse, for: cluster) as! PlacesPinView
            // The newest member's thumbnail, as Apple's own Photos shows a group.
            let members = cluster.memberAnnotations.compactMap { $0 as? PlacesPin }
            if let newest = members.max(by: { $0.time < $1.time }) {
                view.show(count: members.count, highlighted: false, thumbnail: thumbnail(newest.index))
                showing.setObject(NSNumber(value: newest.index), forKey: view)
            }
            return view
        }
        guard let pin = annotation as? PlacesPin else { return nil }
        let view = mapView.dequeueReusableAnnotationView(withIdentifier: PlacesPinView.reuse, for: pin) as! PlacesPinView
        let highlighted = pin is PlacesCurrentPin
        view.clusteringIdentifier = highlighted ? nil : "photos"
        view.show(count: 1, highlighted: highlighted, thumbnail: thumbnail(pin.index))
        showing.setObject(NSNumber(value: pin.index), forKey: view)
        return view
    }

    /// The thumbnail if it is here; otherwise asked for once, and drawn when it lands.
    private func thumbnail(_ index: Int) -> NSImage? {
        if let image = thumbnails.object(forKey: NSNumber(value: index)) { return image }
        if asked.insert(index).inserted { PlacesEvents.wantThumbnail(id, index, generation) }
        return nil
    }

    func mapView(_ mapView: MKMapView, didSelect view: MKAnnotationView) {
        mapView.deselectAnnotation(view.annotation, animated: false)
        if let cluster = view.annotation as? MKClusterAnnotation {
            let members = cluster.memberAnnotations.compactMap { $0 as? PlacesPin }
            if spread(members.map(\.coordinate)) < 50 {
                // Taken in one spot: no zoom splits them, so the group opens as its newest photo.
                if let newest = members.max(by: { $0.time < $1.time }) { PlacesEvents.open(id, newest.index, generation) }
                return
            }
            // A click on a group opens it up: the user's move, so the list follows.
            userMoved = true
            show(members.map(\.coordinate), minimumMeters: 500, animated: true)
        } else if let pin = view.annotation as? PlacesPin {
            PlacesEvents.open(id, pin.index, generation)
        }
    }

    func mapViewDidFinishRenderingMap(_ mapView: MKMapView, fullyRendered: Bool) {
        if fullyRendered { hasRendered = true }
    }

    /// As the route map: only a map that never drew, in a window someone can see, has failed.
    func mapViewDidFailLoadingMap(_ mapView: MKMapView, withError error: Error) {
        guard !hasRendered, map.window?.occlusionState.contains(.visible) == true else { return }
        Registry.set(id, statusFailed)
    }
}

/// How soon after the user's input a region change may begin and still be theirs, in seconds.
private let USER_CHANGE_WINDOW: TimeInterval = 0.75

private func placesPins(
    _ latitudes: UnsafePointer<Double>,
    _ longitudes: UnsafePointer<Double>,
    _ times: UnsafePointer<Int64>,
    _ count: Int32
) -> [PlacesPin] {
    (0..<Int(max(count, 0))).map {
        PlacesPin(index: $0, time: times[$0], coordinate: CLLocationCoordinate2D(latitude: latitudes[$0], longitude: longitudes[$0]))
    }
}

/// Queues the places map in `window`; it fits the library once it has a size. `tenshu_mapview_set_frame`,
/// `_set_hidden`, `_set_dark`, `_status` and `_destroy` serve it as they serve the route map.
@_cdecl("tenshu_placesmap_create")
public func tenshu_placesmap_create(
    _ window: Int64,
    _ latitudes: UnsafePointer<Double>,
    _ longitudes: UnsafePointer<Double>,
    _ times: UnsafePointer<Int64>,
    _ count: Int32,
    _ dark: Int32,
    _ hidden: Int32,
    _ x: Double,
    _ y: Double,
    _ width: Double,
    _ height: Double
) -> Int64 {
    let id = Registry.open()
    // Copied now: the caller's memory is gone once this returns.
    let pins = placesPins(latitudes, longitudes, times, count)
    DispatchQueue.main.async {
        // Destroyed before this ran: nothing may be created, so nothing reaches Apple.
        guard Registry.status(id) == statusPending else { return }
        guard let target = NSApp.windows.first(where: {
            Int64(Int(bitPattern: Unmanaged.passUnretained($0).toOpaque())) == window
        }), let content = target.contentView else {
            Registry.set(id, statusFailed)
            return
        }
        let entry = PlacesLiveMap(id: id, content: content, pins: pins, dark: dark != 0)
        entry.map.isHidden = hidden != 0
        entry.fit()
        entry.place(x: x, y: y, width: width, height: height)
        live[id] = entry
        Registry.set(id, statusReady)
    }
    return id
}

@_cdecl("tenshu_placesmap_set_points")
public func tenshu_placesmap_set_points(
    _ id: Int64,
    _ latitudes: UnsafePointer<Double>,
    _ longitudes: UnsafePointer<Double>,
    _ times: UnsafePointer<Int64>,
    _ count: Int32
) {
    let pins = placesPins(latitudes, longitudes, times, count)
    DispatchQueue.main.async { (live[id] as? PlacesLiveMap)?.setPins(pins) }
}

/// The highlighted photo, by index; -1 for none.
@_cdecl("tenshu_placesmap_set_current")
public func tenshu_placesmap_set_current(_ id: Int64, _ index: Int32) {
    DispatchQueue.main.async { (live[id] as? PlacesLiveMap)?.setCurrent(Int(index)) }
}

/// An encoded thumbnail (any format ImageIO reads) for the photo at [index].
@_cdecl("tenshu_placesmap_set_thumbnail")
public func tenshu_placesmap_set_thumbnail(_ id: Int64, _ index: Int32, _ bytes: UnsafePointer<UInt8>, _ length: Int32) {
    let data = Data(bytes: bytes, count: Int(max(length, 0)))
    DispatchQueue.main.async { (live[id] as? PlacesLiveMap)?.setThumbnail(Int(index), data) }
}

/// Frames the whole library: the opening, and *Show all*.
@_cdecl("tenshu_placesmap_fit")
public func tenshu_placesmap_fit(_ id: Int64) {
    DispatchQueue.main.async { (live[id] as? PlacesLiveMap)?.fit() }
}

/// The next thing the map has to say: 0 nothing, 1 the area after the user's move (`out` = south, west,
/// north, east), 2 a photo clicked (`out[0]` = its index), 3 a thumbnail wanted (`out[0]` = its index).
@_cdecl("tenshu_placesmap_next_event")
public func tenshu_placesmap_next_event(_ id: Int64, _ out: UnsafeMutablePointer<Double>) -> Int32 {
    PlacesEvents.next(id, out)
}
