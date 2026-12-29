import SwiftUI
import TenshuSdk

// The offline region picker (`maps-region-delivery.md` D5 — Maps owns the picker) — the SwiftUI twin
// of `RegionPickerScreen`. Lists the catalog with honest sizes + install state; installed regions
// can be deleted, available ones downloaded.
//
// ⚠⚠ **Two failures, two sets of words.** A catalogue that could not be read is not a catalogue
// with nothing in it, and a download that failed is not a feature that is missing. The view model
// reports them as separate messages; each gets its own text and its own way to try again.
//
// ⚠⚠ **The Compose picker is a list, not a map**, and this mirrors it. It is worth stating because
// "region picker" sounds like a map-with-a-rectangle-you-drag: the catalog is a fixed, signed set of
// pre-built extracts (`maps-region-delivery.md`), so there is nothing to draw a selection box on —
// the choice is which of N named regions to hold. That is why nothing here uses `TenshuMapView`'s
// `interactive` flag, which remains unexercised across all three consumers.
//
// ⚠⚠ The copy says what the **iOS** renderer does, which is not what Android's does. iOS has no
// streamed region path (B-4, `ios-fit-timeline-maps-parity.md` §3.4): the map draws only from a
// downloaded region or the bundled Firenze demo, and falls back to a schematic sketch elsewhere — it
// never fetches tiles. So nothing here may say "the map fetches the tiles it needs". And the region
// store is durable since P4-1 (`IosFileDatabase`), so "this session only" is gone too. ⚠ The copy
// makes no claim about sharing a region across apps: that depends on the App Group (§P4-2).
@MainActor
private final class RegionPickerModel: ObservableObject {
    @Published var state: RegionPickerUiState?
    @Published var downloadFailed = false
    private let vm: RegionPickerViewModel

    init() {
        vm = MapsSurface.shared.regionPickerViewModel()
    }

    func observe() async {
        do {
            for try await value in vm.uiState {
                state = value
                switch value.message {
                case .some(.catalogUnavailable):
                    // The row that says so reads `catalogStale`, which stands until a read works.
                    vm.consumeMessage()
                case .some(.downloadUnavailable):
                    downloadFailed = true
                    vm.consumeMessage()
                default:
                    break
                }
            }
        } catch {}
    }

    /// Read the catalogue again. The failure row stays until that read has answered.
    func retry() { vm.refresh() }

    func download(_ id: String) { vm.download(regionId: id) }

    func delete(_ id: String) { vm.delete(regionId: id) }
}

struct RegionPickerView: View {
    @StateObject private var model = RegionPickerModel()

    var body: some View {
        List {
            // Maps has no Settings screen of its own; this is the app's map-configuration surface,
            // so the renderer election belongs here — above the regions, because electing Apple
            // Maps changes what a region is *for*.
            MapRendererSection(
                disclosure: "Off by default. Tenshu's map is drawn on this device, so opening a place sends nothing anywhere. Apple Maps covers everywhere, but Apple sees which place you open, and when. Only for this app, and you can turn it off at any time."
            )

            Section {
                regionRows
            } header: {
                Text("Regions")
            } footer: {
                Text("Tenshu's map comes from the regions you download and a small built-in area. Downloaded regions work without a connection and stay on this device until you delete them.")
            }
            // The legal entries: this is the screen Maps' settings gear opens (Maps has no Settings
            // screen), so the in-app privacy policy (App Store guideline 5.1.1(i);
            // ios/ios-release/Sources) and the open-source notices, with the map data's own credits
            // (docs/oss-licences.md), live here.
            Section {
                PrivacyPolicyLink()
                OpenSourceLicencesLink(data: OssDataCredit.basemap)
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle("Offline maps")
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.observe() }
        .alert("Couldn't download this region", isPresented: $model.downloadFailed) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("Check your connection and free space, then try again. Regions you already have keep working.")
        }
    }

    @ViewBuilder private var regionRows: some View {
        if !MapsSurface.shared.controlReachable() {
            // With no runtime the catalogue is served by nothing
            // (`NotConnectedRegionRepository`); the banner above says how to get one.
            note("The region catalogue lives behind Tenshu Control. Unlock Control to see it.")
        } else if let state = model.state, !state.loading {
            if state.regions.isEmpty && state.refreshing {
                // Not "there are no regions": the read that would say so has not answered.
                loadingRow
            } else if state.regions.isEmpty && state.catalogStale {
                note("Couldn't load the list of regions. Check your connection and try again.")
                Button("Try Again") { model.retry() }
            } else if state.regions.isEmpty {
                note("There are no regions to download right now.")
            } else {
                ForEach(state.regions, id: \.regionId) { region in
                    RegionRow(
                        region: region,
                        onDownload: { model.download(region.regionId) },
                        onDelete: { model.delete(region.regionId) }
                    )
                }
                if state.catalogStale {
                    // The rows above are the last list that loaded (the view model keeps it).
                    note("Couldn't refresh the list of regions, so it may be out of date.")
                    Button("Try Again") { model.retry() }
                        .disabled(state.refreshing)
                }
            }
        } else {
            loadingRow
        }
    }

    private var loadingRow: some View {
        ProgressView().frame(maxWidth: .infinity)
    }

    private func note(_ text: LocalizedStringKey) -> some View {
        Text(text).foregroundStyle(.secondary)
    }
}

private struct RegionRow: View {
    let region: RegionItem
    let onDownload: () -> Void
    let onDelete: () -> Void

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: region.name)
                // ⚠ `formatRegionSize`, never the raw byte count: a `Text` interpolation of an Int is
                // locale-grouped, so 2.1 GB would read "2.100 MB" in a decimal-comma locale.
                size.font(.subheadline).foregroundStyle(.secondary)
            }
            Spacer(minLength: 8)
            if region.installed {
                // `.borderless`, so the button takes its own taps and not the whole row's.
                Button(role: .destructive, action: onDelete) {
                    Image(systemName: "trash")
                        .frame(minWidth: 44, minHeight: 44)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.borderless)
                .accessibilityLabel("Delete this region")
            } else {
                Button("Get", action: onDownload)
                    .buttonStyle(.bordered)
                    .buttonBorderShape(.capsule)
                    .frame(minHeight: 44)
            }
        }
    }

    private var size: Text {
        let size = formatRegionSize(region.byteSize)
        return region.installed ? Text("\(size), downloaded") : Text(verbatim: size)
    }
}
