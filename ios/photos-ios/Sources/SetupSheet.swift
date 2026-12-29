import SwiftUI
import TenshuSdk

// The first-run *Set up Photos* sheet, its strip above the feed and Settings → On-device recognition on iOS
// (`photos-feature-onboarding.md` §4, OB-3b).
//
// ⚠⚠ Swift decides nothing here: which rows exist, their state, their sizes, what *Continue* asks for
// and when the sheet shows are the shared `SetupSheetState`'s, through `PhotosSetup`. This file words
// and draws them.
// ⚠⚠ Every switch starts off. A *Ready* row is drawn on and cannot be changed. *Not now* weighs what
// *Continue* weighs, and the sheet cannot be swiped away: leaving it any other way would answer it
// for the user.

/// Bridges `PhotosSetup` to SwiftUI, for the whole app run (the holder outlives every screen).
@MainActor
final class PhotosSetupModel: ObservableObject {
    static let shared = PhotosSetupModel()

    @Published private(set) var sheet: [PhotosSetupRow]?
    /// The sheet's *Places* page (§21), while the sheet is up and has one.
    @Published private(set) var places: PhotosSetupPlaces?
    @Published private(set) var rows: [PhotosSetupRow] = []
    @Published private(set) var strip: [PhotosSetupLine] = []
    @Published private(set) var fallback: [PhotosSetupRow] = []
    @Published private(set) var paused = false
    private var started = false

    func observe() {
        guard !started else { return }
        started = true
        Task { for await value in PhotosSetup.shared.sheet() { sheet = value } }
        Task { for await value in PhotosSetup.shared.places() { places = value } }
        Task { for await value in PhotosSetup.shared.rows() { rows = value } }
        #if DEV_HARNESS
        // `-photosSetupStrip`: two downloads under way, for a fixture library with no models to fetch.
        if ProcessInfo.processInfo.arguments.contains("-photosSetupStrip") {
            strip = ["search", "people"].map {
                PhotosSetupLine(
                    feature: $0, capabilityId: $0, phase: "downloading", reason: "",
                    downloadedMegabytes: 12, totalMegabytes: 383, indexedFiles: 0, totalFiles: 0
                )
            }
        } else {
            Task { for await value in PhotosSetup.shared.strip() { strip = value } }
        }
        #else
        Task { for await value in PhotosSetup.shared.strip() { strip = value } }
        #endif
        Task { for await value in PhotosSetup.shared.fallback() { fallback = value } }
        Task { for await value in PhotosSetup.shared.paused() { paused = value.boolValue } }
    }
}

enum PhotosSetupWords {
    static var device: String { PhotosSurface.shared.deviceNoun() }

    static func title(_ feature: String) -> String {
        switch feature {
        case "search": return String(localized: "By what’s in them")
        case "words": return String(localized: "By the words in them")
        case "people": return String(localized: "People")
        default: return String(localized: "Pets")
        }
    }

    /// The name in Settings. ⚠ Not [title]: *By what’s in them* reads only under the sheet's *Find your
    /// photos*, which Settings does not have.
    static func settingsTitle(_ feature: String) -> String {
        switch feature {
        case "search": return String(localized: "Objects and scenes")
        case "words": return String(localized: "Text in photos")
        default: return title(feature)
        }
    }

    static func line(_ feature: String) -> String {
        switch feature {
        case "search": return String(localized: "Search for things like “beach” or “red car”.")
        // ⚠ No word of Drive documents: iOS has no document index (`PhotosLocalRuntime.setupSheet`).
        case "words": return String(localized: "Signs, receipts and screenshots.")
        case "people":
            return String(localized: "Groups photos of the same person. Face data stays on this \(device); only names sync. Off deletes it.")
        default: return String(localized: "Groups your cats and dogs so you can name them.")
        }
    }

    static func size(_ megabytes: Int64) -> String {
        megabytes <= 0 ? String(localized: "No download") : String(localized: "\(megabytes) MB")
    }

    static func status(_ row: PhotosSetupRow) -> String {
        switch row.status {
        case "ready": return String(localized: "Ready")
        case "alreadyDownloaded": return String(localized: "Already downloaded")
        case "onElsewhere":
            return String(localized: "On for your other devices. Turn on here too?") + " · "
                + (row.downloaded ? String(localized: "Already downloaded") : size(row.megabytes))
        default: return size(row.megabytes)
        }
    }

    static func stripName(_ feature: String) -> String {
        switch feature {
        case "search": return String(localized: "Getting search ready")
        case "words": return String(localized: "Reading the text in your photos")
        case "people": return String(localized: "Finding people")
        default: return String(localized: "Finding pets")
        }
    }

    static func detail(_ line: PhotosSetupLine) -> String {
        switch line.phase {
        case "queued": return String(localized: "Waiting")
        case "downloading":
            return line.totalMegabytes > 0
                ? String(localized: "\(min(line.downloadedMegabytes, line.totalMegabytes)) of \(line.totalMegabytes) MB")
                : String(localized: "Waiting")
        case "indexing":
            if line.totalFiles > 0 { return String(localized: "Indexing \(line.indexedFiles) of \(line.totalFiles)") }
            switch line.reason {
            case "noBackend": return String(localized: "Preparing the model")
            case "notReady": return String(localized: "Waiting: too warm or low on power")
            default: return String(localized: "Indexing your photos")
            }
        case "paused": return String(localized: "Paused")
        default: return String(localized: "Couldn’t finish")
        }
    }
}

/// The sheet: an inset grouped list, *Continue* full width and *Not now* under it (§4, iOS). With a
/// *Places* page (§21) page 1's button is *Next*, and page 2's *Done* answers both pages at once.
struct PhotosSetupSheetView: View {
    let rows: [PhotosSetupRow]
    var places: PhotosSetupPlaces? = nil
    @State private var ticked: Set<String> = []
    @State private var mobileData = false
    @State private var onPlaces = false
    /// The user's Apple Maps answer; `nil` until they touch it, and then the shared start (AP-D1).
    @State private var appleMaps: Bool?
    @State private var searchOnline = false

    private var showsPlaces: Bool { places != nil && (onPlaces || rows.isEmpty) }

    private var total: Int64 { PhotosSetup.shared.downloadMegabytes(features: Array(ticked)) }

    var body: some View {
        if showsPlaces, let places {
            placesPage(places)
        } else {
            featuresPage
        }
    }

    /// Page 2 (§21, iOS): Apple Maps, chosen at the start (AP-D1), and *Find places by name online*, off.
    /// No *Download maps* and no *Load the map online*: iOS keeps no region and streams no map (AP-D5).
    private func placesPage(_ places: PhotosSetupPlaces) -> some View {
        let apple = places.appleMapsOn || (appleMaps ?? places.appleMapsFirst)
        return NavigationStack {
            List {
                Section {
                    Toggle(isOn: Binding(get: { apple }, set: { appleMaps = $0 })) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(verbatim: PlacesAppleMapsWords.title)
                            Text(verbatim: PlacesAppleMapsWords.line).font(.footnote).foregroundStyle(PhotosListColors.detail)
                        }
                    }
                    .disabled(places.appleMapsOn)
                    .accessibilityIdentifier("setup-apple-maps")
                    Toggle(isOn: Binding(get: { places.searchOnlineOn || searchOnline }, set: { searchOnline = $0 })) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Find places by name online")
                            Text("Sends what you type, never where your photos were taken.")
                                .font(.footnote).foregroundStyle(PhotosListColors.detail)
                        }
                    }
                    .disabled(places.searchOnlineOn)
                    .accessibilityIdentifier("setup-search-online")
                } footer: {
                    Text("You can change these later in Settings.")
                }
            }
            .listStyle(.insetGrouped)
            .setupSheetSpacing()
            .navigationTitle("Places")
            .toolbar {
                if !rows.isEmpty {
                    ToolbarItem(placement: .navigationBarLeading) {
                        Button("Back") { onPlaces = false }.accessibilityIdentifier("setup-back")
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 8) {
                    Button {
                        // ⚠⚠ Only a toggle still on, and not already stored, is a yes (AP-D1).
                        PhotosSetup.shared.accept(
                            features: Array(ticked),
                            allowsCellular: mobileData,
                            appleMaps: apple && !places.appleMapsOn,
                            searchOnline: searchOnline && !places.searchOnlineOn
                        )
                    } label: {
                        Text("Done").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .accessibilityIdentifier("setup-done")
                    Button("Not now") { PhotosSetup.shared.skip() }
                        .controlSize(.large)
                        .accessibilityIdentifier("setup-skip")
                }
                .padding()
                .background(.bar)
            }
        }
        .interactiveDismissDisabled()
    }

    private var featuresPage: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(rows, id: \.feature) { row in
                        let ready = row.status == "ready"
                        Toggle(isOn: Binding(
                            get: { ready || ticked.contains(row.feature) },
                            set: { on in if on { ticked.insert(row.feature) } else { ticked.remove(row.feature) } }
                        )) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(verbatim: PhotosSetupWords.title(row.feature))
                                Text(verbatim: PhotosSetupWords.line(row.feature)).font(.footnote).foregroundStyle(PhotosListColors.detail)
                                Text(verbatim: PhotosSetupWords.status(row)).font(.footnote).foregroundStyle(PhotosListColors.detail)
                            }
                        }
                        .disabled(ready)
                        .accessibilityIdentifier("setup-row-\(row.feature)")
                    }
                } header: {
                    // The intro is the rows' header, not a section of its own: a section adds its own gap.
                    VStack(alignment: .leading, spacing: 12) {
                        // ⚠ A header is already drawn secondary: a second `.secondary` here fades it to near-invisible.
                        Text("Everything runs on this \(PhotosSetupWords.device). You can change it later in Settings.")
                            .font(.subheadline)
                            // A sentence, not a heading: VoiceOver's heading list names the section once.
                            .accessibilityRemoveTraits(.isHeader)
                        Text("Find your photos")
                    }
                    .textCase(nil)
                }
                Section {
                    Toggle("Also use mobile data", isOn: $mobileData)
                        .accessibilityIdentifier("setup-mobile-data")
                } footer: {
                    Text(verbatim: totalLine).accessibilityIdentifier("setup-total")
                }
            }
            .listStyle(.insetGrouped)
            .setupSheetSpacing()
            .navigationTitle("Set up Photos")
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 8) {
                    Button {
                        if places != nil {
                            onPlaces = true
                        } else if ticked.isEmpty {
                            PhotosSetup.shared.skip()
                        } else {
                            PhotosSetup.shared.accept(features: Array(ticked), allowsCellular: mobileData, appleMaps: false, searchOnline: false)
                        }
                    } label: {
                        Text(places != nil ? "Next" : "Continue").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .accessibilityIdentifier("setup-continue")
                    Button("Not now") { PhotosSetup.shared.skip() }
                        .controlSize(.large)
                        .accessibilityIdentifier("setup-skip")
                }
                .padding()
                .background(.bar)
            }
        }
        .interactiveDismissDisabled()
    }

    private var totalLine: String {
        if total <= 0 { return String(localized: "Nothing to download") }
        return mobileData ? String(localized: "\(total) MB to download") : String(localized: "\(total) MB to download, waits for Wi-Fi")
    }
}

/// Above the feed, one quiet line per setup under way, then a line per feature to finish on its page.
struct PhotosSetupStrip: View {
    @ObservedObject var model: PhotosSetupModel
    let openModels: () -> Void

    var body: some View {
        if !model.strip.isEmpty || !model.fallback.isEmpty {
            VStack(spacing: 0) {
                ForEach(model.strip, id: \.capabilityId) { line in
                    HStack {
                        Text(verbatim: "\(PhotosSetupWords.stripName(line.feature)) · \(PhotosSetupWords.detail(line))")
                            .font(.footnote)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        action(line)
                    }
                    .padding(.vertical, 6)
                    .accessibilityIdentifier("setup-strip-\(line.capabilityId)")
                }
                ForEach(model.fallback, id: \.feature) { row in
                    HStack {
                        Text(verbatim: "\(PhotosSetupWords.settingsTitle(row.feature)) · \(String(localized: "Finish setting this up in Settings"))")
                            .font(.footnote)
                            .frame(maxWidth: .infinity, alignment: .leading)
                        Button("Open") {
                            PhotosSetup.shared.dismiss(capabilityId: row.capabilityId)
                            openModels()
                        }
                        .font(.footnote)
                    }
                    .padding(.vertical, 6)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 4)
            .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .padding(.horizontal, 12)
            .accessibilityIdentifier("setup-strip")
        }
    }

    @ViewBuilder
    private func action(_ line: PhotosSetupLine) -> some View {
        if line.phase == "paused" || (model.paused && line.phase == "indexing") {
            Button("Resume") { PhotosSetup.shared.setPaused(paused: false) }.font(.footnote)
        } else if line.phase == "indexing" {
            Button("Pause") { PhotosSetup.shared.setPaused(paused: true) }.font(.footnote)
        } else if line.phase == "failed" {
            Button("Dismiss") { PhotosSetup.shared.dismiss(capabilityId: line.capabilityId) }.font(.footnote)
        }
    }
}

/// Settings → On-device recognition (§22): the sheet's rows, the everyday place to look, and the models
/// they use. Each opens Photos' Models page.
struct PhotosRecognitionSection: View {
    @ObservedObject var model: PhotosSetupModel
    let openModels: () -> Void

    var body: some View {
        if !model.rows.isEmpty || PhotosSettings.modelsOffered {
            Section {
                ForEach(model.rows, id: \.feature) { row in
                    Button(action: openModels) {
                        PushRow(
                            title: PhotosSetupWords.settingsTitle(row.feature),
                            status: row.onHere ? String(localized: "On") : String(localized: "Off") + " · " + PhotosSetupWords.status(row),
                            detail: PhotosSetupWords.line(row.feature)
                        )
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("settings-feature-\(row.feature)")
                }
                if PhotosSettings.modelsOffered {
                    Button(action: openModels) {
                        PushRow(title: PhotosModelsCopy.shared.MODELS, status: PhotosModelsCopy.shared.MODELS_ROW_DETAIL, detail: nil)
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("settings-models")
                }
            } header: {
                Text("On-device recognition")
            } footer: {
                Text("AI models on this \(PhotosSetupWords.device) can look through your photos. Your photos aren’t sent anywhere for this.")
            }
        }
    }
}

/// Settings' *Find places by name online* (`photos-feature-onboarding.md` §19.9): this device's
/// switch, the same row the setup sheet writes on Android and desktop. Drawn only over a connected
/// graph. ⚠ What the user sees; the in-process proxy reads the same row before a word leaves.
@MainActor
final class PlaceSearchOnlineModel: ObservableObject {
    @Published private(set) var available = false
    @Published var on = false
    private var tasks: [Task<Void, Never>] = []

    /// ⚠ Observes from creation, never from the row's `onAppear`: the row is drawn only once
    /// `available`, so it would never start.
    init() {
        tasks.append(Task { [weak self] in
            for await value in PhotosPlaceSearch.shared.available() { self?.available = value.boolValue }
        })
        tasks.append(Task { [weak self] in
            for await value in PhotosPlaceSearch.shared.on() { self?.on = value.boolValue }
        })
    }

    /// Shown at once; a write that fails is answered with the stored value, which flips it back.
    func set(_ value: Bool) {
        on = value
        PhotosPlaceSearch.shared.setOn(on: value)
    }

    deinit { tasks.forEach { $0.cancel() } }
}

/// Settings' *Apple Maps* for the places map (`photos-feature-onboarding.md` §21): this phone's switch,
/// the one the setup sheet's *Places* page writes. Kept on the phone alone, so it is always drawn.
@MainActor
final class PlacesAppleMapsModel: ObservableObject {
    @Published var on = false
    private var tasks: [Task<Void, Never>] = []

    init() {
        tasks.append(Task { [weak self] in
            for await value in PhotosPlacesMap.shared.appleMapsOn() { self?.on = value.boolValue }
        })
    }

    func set(_ value: Bool) {
        on = value
        PhotosPlacesMap.shared.setAppleMaps(on: value)
    }

    deinit { tasks.forEach { $0.cancel() } }
}

enum PlacesAppleMapsWords {
    static let title = String(localized: "Show the map with Apple Maps")
    /// ⚠ Says what it sends (T-MR-05), and what off means on this phone today (AP-D5).
    static var line: String {
        String(localized: "Works everywhere. Apple sees which areas you look at on the map. Off, the map stays empty on this \(PhotosSetupWords.device) and nothing is sent.")
    }
}

/// Settings → Places: this phone's two switches, each the one the setup sheet's *Places* page writes.
struct PlacesSettingsSection: View {
    @StateObject private var appleMaps = PlacesAppleMapsModel()
    @StateObject private var searchOnline = PlaceSearchOnlineModel()

    var body: some View {
        Section("Places") {
            Toggle(isOn: Binding(get: { appleMaps.on }, set: { appleMaps.set($0) })) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(verbatim: PlacesAppleMapsWords.title)
                    Text(verbatim: PlacesAppleMapsWords.line).font(.footnote).foregroundStyle(PhotosListColors.detail)
                }
            }
            .accessibilityIdentifier("settings-apple-maps")
            if searchOnline.available {
                Toggle(isOn: Binding(get: { searchOnline.on }, set: { searchOnline.set($0) })) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Find places by name online")
                        Text("Sends what you type, never where your photos were taken.")
                            .font(.footnote)
                            .foregroundStyle(PhotosListColors.detail)
                    }
                }
                .accessibilityIdentifier("settings-search-online")
            }
        }
    }
}

private extension View {
    /// The sheet's sections sit closer than a settings screen's: iOS's compact section gap (iOS 17+).
    @ViewBuilder func setupSheetSpacing() -> some View {
        if #available(iOS 17.0, *) {
            self.listSectionSpacing(.compact)
        } else {
            self
        }
    }
}
