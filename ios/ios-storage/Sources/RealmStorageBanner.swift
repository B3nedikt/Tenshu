import SwiftUI
import TenshuSdk

/// The realm-storage banner (`drive-synced-folders.md` §8b.5c) — the iOS half of the strip every
/// Android app shows, shared by every first-party iOS app. Since SS-1b (`suite-sync-status.md`) it
/// also says when this device's sync is broken: locked, not recognised, needs attention, offline.
/// And when a service of this app waits for an update (`core-schema-fence-relaxation.md` §4.16).
///
/// ⚠ Compiled INTO each app target via `ios/ios-storage/storage.yml`, the same convention
/// `ios-shell` / `ios-onboarding` / `ios-basemap` use — a SwiftPM package cannot be used here
/// because a `.binaryTarget` resolves before any build phase runs, and the Gradle-built
/// `TenshuSdk` framework does not exist yet at that point.
///
/// The Android/desktop banner is Compose and no iOS app links a Compose UI module, so this is a
/// second renderer rather than a port. What it is *not* is a second decision: the `NoPlan` / `Full`
/// / `Ok` rule stays in Kotlin (`evaluateRealmStorage`, in `:storage-service-common` with its own
/// tests) and `RealmStorageSurface` hands over the decision as data (`SyncStripCopy`), worded below
/// — the shape `PhotoBackupSurface.observeStatus()` uses too. Two renderers, one rule, so the platforms
/// cannot come to disagree about when a realm counts as full.
///
/// ⚠⚠ iOS is where this gap is worst, not least. `ios-services-status-and-purchase.md` §3.5
/// measured a realm created on iOS sitting at **0 blocks** on the relay with two devices correctly
/// paired: `StorageSyncGate` holds the personal realm's push until a plan is bound, and nothing
/// anywhere said so. The rescue needed a *second, non-iOS device* — an iOS-only user had no in-app
/// path out at all.
struct RealmStorageBanner: View {
    /// Called with each answer about the realm's state, whether or not it shows a bar, in the same
    /// main-actor turn as the bar's text. A root that lays its content out only after the first
    /// answer does not have the bar push it down.
    var onAnswer: () -> Void = {}

    @StateObject private var model = RealmStorageModel()
    @Environment(\.openURL) private var openURL

    var body: some View {
        // ⚠ One container with ONE observation on it, whether or not there is text. The bar and
        // the "nothing to say" case used to be two branches that each started the observation, so
        // the first line of text switched branch under its own observer.
        ZStack {
            // Still has to observe with nothing to say, or a realm that fills while the app is
            // open never says so — and a view with no content never runs its task.
            Color.clear.frame(height: 0)
            // `nil` text means "nothing to say" — the whole strip disappears, rather than
            // rendering an empty coloured bar.
            if let text = model.text {
                bar(text)
            }
        }
        .modifier(RealmStorageObservation(model: model, onAnswer: onAnswer))
    }

    private func bar(_ text: String) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: model.isError ? "exclamationmark.triangle.fill" : "icloud.slash")
                .foregroundStyle(model.isError ? Color.orange : Color.secondary)
                .accessibilityHidden(true)

            Text(text)
                .font(.footnote)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)

            // ⚠ Offered only when Control can actually be reached. Drive on iOS runs its own
            // in-process runtime and works perfectly without Control installed, so "no route"
            // is an ordinary state — and a button that goes nowhere is worse than no button.
            // ⚠ The label is Kotlin's (SS-1b): *Manage storage* for storage, *Open Control* for a
            // device Control must unlock or add again, none for offline, which recovers by itself.
            // ⚠ No Control on this phone (never installed, or uninstalled after sync was on,
            // `ios-standalone-first-launch.md` §4.5, §9.12): every problem whose answer is in Control
            // (*Manage storage*, *Open Control*, the standalone *Get Tenshu Control*) offers Control's
            // App Store page instead, and nothing while that page is not configured.
            if model.canOpenControl, let label = model.actionLabel {
                Button(label) { RealmStorageSurface.shared.openControlServices() }
                    .font(.footnote.weight(.semibold))
                    .fixedSize()
            } else if model.actionLabel != nil, let store = ControlAppStore.url {
                Button(String(localized: "Get Tenshu Control")) { openURL(store) }
                    .font(.footnote.weight(.semibold))
                    .fixedSize()
            }

            // Only the standalone notice (`ios-standalone-first-launch.md` §9.14): closed once, this
            // app does not say it again. No problem with sync has this button.
            if model.dismissible {
                Button { RealmStorageSurface.shared.dismissStandaloneNotice() } label: {
                    Image(systemName: "xmark")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.secondary)
                        // Drawn at 28 pt so the bar keeps its height; tappable at 44 pt.
                        .frame(width: 28, height: 28)
                        .padding(8)
                        .contentShape(Rectangle())
                        .padding(-8)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(String(localized: "Dismiss"))
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .frame(maxWidth: .infinity, alignment: .leading)
        // ⚠ Full is an error tone; no plan is NOT. The app works and the data is safe, it is
        // simply not leaving the device — colouring that as a fault on every screen of an
        // unfunded realm is the loudest possible way to say "you have not paid".
        .background(model.isError ? Color.orange.opacity(0.16) : Color.secondary.opacity(0.14))
    }
}

/// Follows the Kotlin flows into the model for as long as the banner is mounted and the scene is
/// active.
///
/// ⚠⚠ The task's body AWAITS the observation, and that is the whole fix
/// (`ios-sync-activity-indicator.md` §10.2 item 11). The model used to start two detached `Task`s
/// behind a `started` flag: nothing cancelled them, so their Kotlin collectors outlived a banner
/// that had been discarded, for the life of the process. SwiftUI cancels this task when the banner
/// goes away and when the scene stops being active, and cancellation is what ends a collector.
///
/// ⚠ A restart (the scene coming back) re-reads the same values from the flows and does not clear
/// the model first, so a bar that is up does not blink.
private struct RealmStorageObservation: ViewModifier {
    let model: RealmStorageModel
    let onAnswer: () -> Void
    @Environment(\.scenePhase) private var scenePhase

    func body(content: Content) -> some View {
        content.task(id: scenePhase == .active) {
            guard scenePhase == .active else { return }
            await model.observe(onAnswer: onAnswer)
        }
    }
}

@MainActor
final class RealmStorageModel: ObservableObject {
    @Published var text: String?
    @Published var isError = false
    @Published var actionLabel: String?
    @Published var canOpenControl = false
    @Published var dismissible = false

    /// Which call of [observe] owns the published values: a cancelled call unwinds some time after
    /// its replacement has started, and must not publish over it.
    private var run = 0

    /// Follow the three Kotlin flows (via SKIE) until the calling task is cancelled.
    ///
    /// ⚠ It holds no task. This IS the observation, and all three collectors are children of the task
    /// that called it.
    /// ⚠ `canOpenControl` is read once per observation rather than observed: it depends on whether
    /// Control is installed and on this app's `LSApplicationQueriesSchemes`. Neither changes while
    /// the app is in the foreground, and iOS offers no notification for it.
    func observe(onAnswer: @escaping () -> Void = {}) async {
        run += 1
        let mine = run
        let controlInstalled = RealmStorageSurface.shared.canOpenControl()
        canOpenControl = controlInstalled
        await withTaskGroup(of: Void.self) { group in
            group.addTask { @MainActor in
                for await strip in RealmStorageSurface.shared.observeStrip(controlInstalled: controlInstalled) {
                    guard self.run == mine else { return }
                    self.text = strip.map(SyncStripWords.text)
                    self.actionLabel = strip.flatMap(SyncStripWords.actionLabel)
                    self.dismissible = strip?.dismissible ?? false
                    onAnswer()
                }
            }
            group.addTask { @MainActor in
                for await isError in RealmStorageSurface.shared.observeIsError() {
                    guard self.run == mine else { return }
                    self.isError = isError.boolValue
                }
            }
        }
    }
}

/// The strip's words in the app's language, keyed by `SyncStripCopy.key`.
///
/// ⚠⚠ Translation only: Kotlin decided which strip shows (`RealmStorageSurface.observeStrip`), and
/// its English is the fallback for a key this table does not know. The German is word for word
/// `:ui-core`'s `suite_sync_*` / `realm_storage_*`, the Compose apps' copy of the same strip.
/// ⚠ This file compiles into every app, so each of the ten apps' `Localizable.xcstrings` carries
/// these keys.
enum SyncStripWords {
    static func text(_ strip: SyncStripCopy) -> String {
        switch strip.key {
        case "storage_full":
            if let used = strip.used, let limit = strip.limit {
                return String(localized: "Storage full: \(used) of \(limit) used. Your data stays on this device and nothing is deleted, but it can't sync until you free up space or get more.")
            }
            return String(localized: "Storage full. Your data stays on this device and nothing is deleted, but it can't sync until you free up space or get more.")
        case "no_plan":
            return String(localized: "Not syncing. This device has no storage plan, so your data stays on this device. Set up storage to sync across your devices.")
        case "this_iphone_only":
            // ⚠ Names Control only when there is a store link to get it from (`ControlAppStore`).
            if ControlAppStore.url == nil {
                return String(localized: "Saved on this iPhone only. Deleting the Tenshu apps deletes it.")
            }
            return String(localized: "Saved on this iPhone only. Deleting the Tenshu apps deletes it. Get Tenshu Control to sync and back it up.")
        case "locked":
            return String(localized: "Tenshu is locked. Unlock Control to sync with your other devices.")
        case "device_unrecognized":
            return String(localized: "This device isn't connected to your account any more, so nothing syncs here. Your data on it is safe. Open Control and add this device again from one of your other devices. Don't use Forget this device first, or anything still waiting to upload would be lost.")
        case "waiting_for_update":
            return String(localized: "Update this app to get everything. Some new changes from your other devices will appear after the update, and that data can't be changed on this device until then. Everything already here is safe.")
        case "needs_update":
            return String(localized: "Update this app to keep syncing. Your other devices use a newer version of Tenshu, so their latest changes aren't arriving on this device. Everything already here is safe.")
        case "needs_attention":
            return String(localized: "Storage needs attention on this device. Your changes are saved here but can't sync yet. Open Control to sync on this device.")
        case "offline":
            return String(localized: "Offline. Your changes are saved on this device and will sync when you reconnect.")
        default:
            return strip.text
        }
    }

    static func actionLabel(_ strip: SyncStripCopy) -> String? {
        switch strip.actionLabel {
        case nil: return nil
        case "Set up storage": return String(localized: "Set up storage")
        case "Manage storage": return String(localized: "Manage storage")
        case "Open Control": return String(localized: "Open Control")
        case "Get Tenshu Control": return String(localized: "Get Tenshu Control")
        case let other?: return other
        }
    }
}
