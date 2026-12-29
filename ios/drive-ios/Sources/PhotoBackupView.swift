import SwiftUI
import Photos
import UIKit
import TenshuSdk

// P6b (ios-drive-parity.md): the Synced-Folders reframe as an iOS Settings section — "Back up my
// Photos". The backup ENGINE + the PhotoKit source live in Kotlin (`PhotoBackupSurface` over the
// shared `SyncedFolderController`); this owns the iOS-side story: photo-library consent, the
// enable toggle, a live status footer, and a foreground "Back up now" catch-up — the reliable core
// of the honest "open the app to finish" UX (iOS grants no guaranteed background wake).
struct PhotoBackupSection: View {
    @StateObject private var model = PhotoBackupModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Section {
            Toggle(isOn: Binding(get: { model.enabled }, set: { model.setEnabled($0) })) {
                Label("Back up my Photos", systemImage: "photo.on.rectangle.angled")
            }
            // ⚠ Disabled until the stored switch is read: shown off before that, a tap would
            // turn on a backup that is already on.
            .disabled(model.busy || !model.known)

            if model.enabled {
                // The per-album selection entry point — narrows backup below the whole
                // library, and is what makes the new-album prompt able to fire at all.
                // ⚠ Not under limited access: iOS shows Drive no album then, and the backup
                // takes the photos the user allowed (the notice below says so).
                if model.mediaAccess != "limited" {
                    NavigationLink {
                        BackupScopeView()
                    } label: {
                        HStack {
                            Label("Photos to back up", systemImage: "rectangle.stack")
                            Spacer()
                            Text(model.scopeSummary)
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Toggle(isOn: Binding(get: { model.includeVideos }, set: { model.setIncludeVideos($0) })) {
                    Label("Include videos", systemImage: "video")
                }
                // The limit is said where the choice is made: a video over it is skipped, not tried.
                Text("Videos over \(Int(PhotoBackupSurface.shared.maxVideoGigabytes)) GB are left out.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)

                // The new-album prompt is its OWN switch, independent of the master
                // toggle — same split as Android's "Ask about new folders". Turning it
                // off stops the notification, never the backup.
                //
                // Disabled in All Photos mode because there is genuinely nothing to
                // announce: a new album's contents are already being backed up. Same
                // reasoning as Android disabling it without full media access — an
                // active-looking switch would promise something that cannot happen.
                Toggle(isOn: Binding(
                    get: { model.askAboutNewAlbums },
                    set: { model.setAskAboutNewAlbums($0) }
                )) {
                    Label("Ask about new albums", systemImage: "bell.badge")
                }
                .disabled(model.scopeIsAllPhotos || model.mediaAccess == "limited")

                if model.scopeIsAllPhotos, model.mediaAccess != "limited" {
                    // Say WHY it is inert rather than leaving a greyed switch unexplained.
                    Text("Applies when you back up selected albums. With All Photos, a new album is already included.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }

                Button {
                    model.backupNow()
                } label: {
                    Label("Back up now", systemImage: "arrow.clockwise")
                }
                .disabled(model.busy)
            }

            // Limited-access notice — the iOS twin of Android's partial-access notice.
            // Advisory, not a gate: under "limited" the photos the user picked genuinely
            // do back up. Without it the shortfall is invisible, because PhotoKit answers
            // every fetch happily and the library just looks smaller than it is.
            if model.enabled, model.mediaAccess != "full" {
                VStack(alignment: .leading, spacing: 8) {
                    // `String(localized:)` on each arm: a ternary of literals is a `String`, which
                    // `Text` shows verbatim, so these read English in every language.
                    Text(model.mediaAccess == "limited"
                         ? String(localized: "Drive can only see selected photos")
                         : String(localized: "Drive cannot see your photos"))
                        .font(.subheadline.weight(.semibold))
                    Text(model.mediaAccess == "limited"
                         ? String(localized: "You chose to share specific photos, so Drive cannot see your albums or notice new ones. Only the photos you picked are backed up.")
                         : String(localized: "Photo backup needs access to your photo library. Without it, nothing is backed up."))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Button("Open Settings") { model.openSystemSettings() }
                        .font(.footnote)
                }
                .padding(.vertical, 4)
            }
        } header: {
            Text("Photo Backup")
        } footer: {
            Text(model.footer)
        }
        .task { await model.start() }
        .onAppear { model.refreshMediaAccess() }
        // The grant can change in iOS Settings while this screen stays open behind it.
        .onChange(of: scenePhase) { phase in
            if phase == .active { model.refreshMediaAccess() }
        }
    }
}

@MainActor
final class PhotoBackupModel: ObservableObject {
    /// The stored settings have been read. ⚠ Until then `enabled`, the scope and `includeVideos`
    /// are placeholders, not the user's settings.
    @Published var known = false
    @Published var enabled = false
    /// The engine's status as data, worded by [BackupStatusWords]; nil until the first value.
    @Published var status: BackupStatusCopy?
    @Published var busy = false
    /// "full" | "limited" | "denied", read live from Kotlin (never cached — the grant
    /// can change in Settings while Drive is backgrounded).
    @Published var mediaAccess = "full"
    /// Whether the new-album prompt is on (its own preference, not the master switch).
    @Published var askAboutNewAlbums = true
    /// Whether videos are backed up too; off until the user turns it on.
    @Published var includeVideos = false
    /// In All Photos mode the prompt has nothing to announce, so its switch is inert.
    @Published var scopeIsAllPhotos = true
    /// The albums picked in per-album mode.
    @Published var selectedAlbumCount = 0

    /// Right-hand summary on the "Photos to back up" row.
    ///
    /// ⚠⚠ Derived from the OBSERVED selection, never a one-off read. It used to be read once on
    /// appear — while backup was still off, when no bucket is stored and the selection reads as
    /// "per-album, nothing picked" — so the row said "None" for the whole first backup, beside
    /// "Backing up 10 of 14…". Turning backup on writes the library bucket; the flow sees it land.
    var scopeSummary: String {
        if scopeIsAllPhotos { return String(localized: "All Photos") }
        switch selectedAlbumCount {
        case 0: return String(localized: "None")
        case 1: return String(localized: "1 album")
        default: return String(localized: "\(selectedAlbumCount) albums")
        }
    }

    /// ⚠ Already in the app's language: `Text` shows a `String` verbatim, so every arm localizes here.
    var footer: String {
        if !enabled {
            return String(localized: "Automatically back up your photos to Drive, end-to-end encrypted. Videos are backed up only if you turn them on. iOS backs up in the background when it can. Open Drive to catch up.")
        }
        guard let status else { return String(localized: "Backing up your photo library.") }
        return BackupStatusWords.text(status)
    }

    private var started = false

    /// Observe the durable enabled pref + the live status text (both Kotlin Flows via SKIE).
    func start() async {
        if started { return }
        started = true
        Task {
            for await stored in PhotoBackupSurface.shared.observeSettings() {
                self.known = stored != nil
                // Not known any more (the graph is being rebuilt): off, never the last value.
                self.enabled = stored?.enabled ?? false
                guard let stored else { continue }
                self.scopeIsAllPhotos = stored.allPhotos
                self.selectedAlbumCount = Int(stored.albumCount)
                self.includeVideos = stored.includeVideos
            }
        }
        Task { for await status in PhotoBackupSurface.shared.observeStatus() { self.status = status } }
        Task {
            for await on in PhotoBackupSurface.shared.observeAskAboutNewAlbums() {
                self.askAboutNewAlbums = on.boolValue
            }
        }
        refreshMediaAccess()
    }

    /// Re-read the photo-library grant. Called on appear and after the consent dialog;
    /// iOS offers no change notification for it, so it is polled at the points where it
    /// can plausibly have changed rather than cached.
    func refreshMediaAccess() {
        mediaAccess = PhotoBackupSurface.shared.mediaAccessState()
    }

    func openSystemSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    /// Enabling first requests photo-library authorization; a denial leaves the toggle off.
    func setEnabled(_ on: Bool) {
        Task {
            if on {
                let granted = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
                guard granted == .authorized || granted == .limited else {
                    refreshMediaAccess()
                    return
                }
                refreshMediaAccess()
            }
            busy = true
            try? await PhotoBackupSurface.shared.setEnabled(enabled: on)
            busy = false
        }
    }

    func setIncludeVideos(_ on: Bool) {
        includeVideos = on
        Task {
            // What was stored: a write that did not land must not leave the switch showing on.
            let stored = try? await PhotoBackupSurface.shared.setIncludeVideos(enabled: on)
            includeVideos = stored?.boolValue ?? false
        }
    }

    /// Toggle the new-album prompt. Notification permission is asked for HERE — the
    /// moment the user opts into being notified — rather than when backup is enabled,
    /// which is a different decision.
    func setAskAboutNewAlbums(_ on: Bool) {
        askAboutNewAlbums = on
        Task {
            if on { await NewFolderPrompt.requestAuthorizationIfNeeded() }
            try? await PhotoBackupSurface.shared.setAskAboutNewAlbums(enabled: on)
        }
    }

    /// Foreground catch-up — run one drain pass now ("open the app to finish").
    func backupNow() {
        Task {
            busy = true
            _ = try? await PhotoBackupSurface.shared.backupNow()
            busy = false
        }
    }
}

/// The backup status in the app's language, keyed by `BackupStatusCopy.key`.
///
/// ⚠⚠ Translation only: Kotlin decided the state (`PhotoBackupSurface.observeStatus`), and its
/// English is the fallback for a key this table does not know. Same split as `SyncStripWords`.
/// Each German line translates this file's own English, which differs from Compose's in places
/// (e.g. "Paused: no storage plan" where Compose says "Paused: no storage").
enum BackupStatusWords {
    static func text(_ status: BackupStatusCopy) -> String { sentence(status) + tooLarge(status) }

    /// Videos the run left out as larger than the backup takes on iPhone.
    private static func tooLarge(_ status: BackupStatusCopy) -> String {
        switch Int(status.tooLarge) {
        case 0: return ""
        case 1: return String(localized: " · 1 video too large to back up")
        case let n: return String(localized: " · \(n) videos too large to back up")
        }
    }

    private static func sentence(_ status: BackupStatusCopy) -> String {
        switch status.key {
        case "off":
            return String(localized: "Off")
        case "up_to_date":
            return String(localized: "Your photos are backed up")
        case "backing_up":
            return String(localized: "Backing up \(Int(status.current)) of \(Int(status.total))…")
        case "paused_by_user":
            return String(localized: "Paused: you stopped backup")
        case "paused_no_storage":
            return String(localized: "Paused: no storage plan") + waiting(status)
        case "paused_storage":
            return String(localized: "Paused: storage full") + waiting(status)
        case "paused_no_connection":
            return String(localized: "Paused: no connection") + waiting(status)
        case "waiting_wifi":
            return String(localized: "Waiting for Wi-Fi") + waiting(status)
        case "waiting_charging":
            return String(localized: "Waiting to charge") + waiting(status)
        case "nothing_new":
            return String(localized: "Nothing new to back up · \(Int(status.alreadyInRealm)) already in your Drive")
        case "finished":
            let uploaded = Int(status.uploaded)
            let done = uploaded == 1
                ? String(localized: "Backed up 1 photo")
                : String(localized: "Backed up \(uploaded) photos")
            return status.alreadyInRealm > 0
                ? done + String(localized: " · \(Int(status.alreadyInRealm)) already in your Drive")
                : done
        case "finished_with_failures":
            let done = String(localized: "Backed up \(Int(status.uploaded)), \(Int(status.failed)) failed")
            if status.failureKind == "could_not_check" {
                return done + String(localized: ": couldn't check whether they're already backed up, will retry")
            }
            if status.failureKind == "not_enough_device_space" {
                return done + String(localized: ": not enough free space on this device")
            }
            // The engine's own reason is English; shown as it is rather than dropped.
            return status.failureReason.map { "\(done): \($0)" } ?? done
        default:
            return status.text
        }
    }

    private static func waiting(_ status: BackupStatusCopy) -> String {
        switch Int(status.waiting) {
        case 0: return ""
        case 1: return String(localized: " · 1 file waiting")
        case let n: return String(localized: " · \(n) files waiting")
        }
    }
}
