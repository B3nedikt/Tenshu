import SwiftUI
import TenshuSdk

// Maps' shared SwiftUI chrome — the twin of `:maps-shared-ui`'s `components/` + `theme/` packages
// (`maps-app.md` §6 Ph4 / handoff §3–§4). Everything here is presentation only; every value it
// renders comes from `:maps-shared-logic`.
//
// Every Maps screen is an inset grouped `List` or a `Form`: margins, section spacing, row insets and
// corner radii are the system's, so there are no layout constants here.

// MARK: - Glyphs

/// The category glyph, as SF Symbols. `:maps-shared-ui`'s `MapsIcons.forCategory` maps the design's
/// Lucide set onto `material-icons-extended` approximations; this is the same mapping onto Apple's
/// set, which is what a native iOS surface should wear.
enum MapsGlyph {
    static func category(_ category: PlaceCategory) -> String {
        switch category {
        case .home: return "house"
        case .work: return "briefcase"
        case .cafe: return "cup.and.saucer"
        case .restaurant: return "fork.knife"
        case .park: return "tree"
        // ⚠ Not a shop glyph: `store` is what a place with no confirmed role projects as
        // (`MapsPlaceProjection`), so on real data it means "a place", which is a pin.
        case .store: return "mappin"
        case .culture: return "building.columns"
        case .transit: return "tram"
        case .viewpoint: return "mountain.2"
        }
    }
}

/// The category avatar — the circle + glyph `CategoryAvatar` draws.
///
/// ⚠ **Deliberately un-tinted.** The by-category accent (`categoryAccent`) is an *opt-in* seam and
/// its Compose default is `enabled = false`, which resolves to the plain Amethyst `primary` /
/// `secondaryContainer` roles. Reproducing the oklch derivation here would make iOS the only surface
/// where the tint is on by default, so this mirrors the default rather than the option.
struct CategoryAvatar: View {
    let category: PlaceCategory
    /// Grows with the text beside it.
    @ScaledMetric(relativeTo: .body) private var size: CGFloat = 40

    var body: some View {
        ZStack {
            Circle().fill(Color.accentColor.opacity(0.16))
            Image(systemName: MapsGlyph.category(category))
                .font(.system(size: size * 0.44, weight: .regular))
                .foregroundStyle(Color.accentColor)
        }
        .frame(width: size, height: size)
    }
}

// MARK: - Primitives

extension MapsPlace {
    /// What to print beside the name: the place's own label, else the role the user confirmed. Nil
    /// when the name already says it, so a place called "Home" does not read "Home, Home".
    /// ⚠ No other category is printed: `store` stands for "unknown" (`MapsPlaceProjection`).
    var roleText: String? {
        let role: String?
        if let label, label != "Home", label != "Work" {
            role = label
        } else if category == .home {
            role = String(localized: "Home")
        } else if category == .work {
            role = String(localized: "Work")
        } else {
            role = label
        }
        guard let role, role.localizedCaseInsensitiveCompare(name) != .orderedSame else { return nil }
        return role
    }
}

/// The "Home" / "Work" chip beside a name (`LabelChip`).
struct MapsLabelChip: View {
    let text: String
    var body: some View {
        Text(text)
            .font(.caption2.weight(.medium))
            .padding(.horizontal, 7)
            .padding(.vertical, 2)
            .background(Color.accentColor.opacity(0.15), in: Capsule())
            .foregroundStyle(Color.accentColor)
    }
}

/// The place's own name, or a stand-in for one nobody has named.
struct MapsPlaceName: View {
    let place: MapsPlace
    var body: some View {
        if place.name.isEmpty { Text("Unnamed place") } else { Text(verbatim: place.name) }
    }
}

/// What a screen or a section says when it has nothing to show: an honest line, never invented rows
/// (D4). The system view for this is iOS 17+; the deployment target is 16.0.
struct MapsEmptyNote: View {
    let title: LocalizedStringKey
    let systemImage: String
    var text: LocalizedStringKey? = nil

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: systemImage)
                .font(.largeTitle)
                .foregroundStyle(.secondary)
                .accessibilityHidden(true)
            Text(title).font(.headline)
            if let text {
                Text(text).font(.subheadline).foregroundStyle(.secondary)
            }
        }
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity)
        .padding(.vertical)
    }
}

// MARK: - Model conveniences

extension MapsPlace {
    /// Whether this place has a real coordinate to put on a map.
    ///
    /// ⚠⚠ Nullability is **not** the gate. `MapsPlaceProjection` fills `location` unconditionally
    /// from the store's `latE7`/`lngE7`, which are `0` for a place that has never been located — and
    /// `(0, 0)` is a specific point in the Atlantic, so an ungated hero would render a confidently
    /// wrong patch of empty sea instead of an honest placeholder. Same gate `PlaceDetailScreen`
    /// applies on Compose, and the same one `timeline-ios`'s `Place.hasCoordinate` records (D11).
    var hasCoordinate: Bool {
        guard let l = location else { return false }
        return l.latitude != 0 || l.longitude != 0
    }

    /// "3 days ago" for the last visit, via `:maps-shared-logic`'s locale-independent bucketing —
    /// the split ADR 0016 mandates (logic emits the form + magnitude, the UI writes the words).
    func lastVisitText(today: Kotlinx_datetimeLocalDate) -> String? {
        guard let visit = lastVisit else { return nil }
        let r = MapsFormat.shared.relativeVisit(today: today, visit: visit)
        switch r.form {
        case .today: return "Today"
        case .yesterday: return "Yesterday"
        case .daysAgo: return "\(r.value) days ago"
        case .weeksAgo: return r.value == 1 ? "1 week ago" : "\(r.value) weeks ago"
        case .monthsAgo: return r.value == 1 ? "1 month ago" : "\(r.value) months ago"
        case .yearsAgo: return r.value == 1 ? "1 year ago" : "\(r.value) years ago"
        }
    }

    /// "12 visits" / "1 visit" / nil when the store cannot answer (`visitCountText`).
    var visitCountText: String? {
        guard visitCount > 0 else { return nil }
        return visitCount == 1 ? "1 visit" : "\(visitCount) visits"
    }
}

extension Kotlinx_datetimeLocalDate {
    /// "5 Jun 2026" — the same shape `fit-ios` renders its record dates in.
    var display: String {
        let months = ["", "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"]
        let m = Int(monthNumber)
        return "\(Int(dayOfMonth)) \(months.indices.contains(m) ? months[m] : "") \(Int(year))"
    }
}

/// Coarse, honest size for a region bundle — GB above 1024 MB, else whole MB. The Swift twin of
/// `PlaceDetailScreen.formatRegionSize`; the size is the point, because a region is hundreds of
/// megabytes and the map already works without it.
func formatRegionSize(_ bytes: Int64) -> String {
    let mib = Double(bytes) / (1024.0 * 1024.0)
    if mib >= 1024.0 {
        return "\((mib / 1024.0 * 10).rounded() / 10.0) GB"
    }
    return "\(Int64(mib)) MB"
}
