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

/// Main-queue only.
private var live: [Int64: LiveMap] = [:]

private final class LiveMap: NSObject, MKMapViewDelegate {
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
    DispatchQueue.main.async {
        live[id]?.remove()
        live[id] = nil
    }
}
