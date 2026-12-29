import BackgroundTasks
import Photos
import SwiftUI
import TenshuSdk
import UIKit

// The photo-library backup Photos runs while Tenshu Drive is not on this iPhone
// (`photos-ios-standalone-library.md` §6). The engine, the PhotoKit source and the cursors are
// Kotlin's (`PhotoBackupSurface`, `PhotosBackup`); this file is what only Swift can do: the
// Settings section, the photo-library question, the background session and the refresh task.
//
// ⚠⚠ Photos reads the photo library only after the user turned the switch on here. Nothing in
// this file runs a fetch at launch, and Kotlin builds no engine until the question was answered.

/// What a launch owes the backup, before any view exists.
enum PhotoBackupLaunch {
    static func install() {
        // ⚠ Before the runtime is installed: until Kotlin has this answer it reads "Drive is here".
        PhotosBackup.shared.installDriveProbe {
            KotlinBoolean(bool: UIApplication.shared.canOpenURL(URL(string: "tenshu-drive://")!))
        }
        PhotosBackup.shared.installBackgroundUploadBridge(uploadBridge: PhotoBackupUpload.shared)
        PhotoBackupRefresh.register()
    }

    /// Photos came to the front: Drive may have been installed or removed since.
    @MainActor
    static func foreground() {
        DriveOnThisDevice.shared.refresh()
        PhotosBackup.shared.refresh()
        PhotoBackupRefresh.scheduleFromTheStoredSwitch()
    }
}

/// The backup's uploads through a background `URLSession`, so a transfer outlives Photos'
/// suspension. Drive's `BackgroundUpload` is the precedent; the session is Photos' own.
///
/// ⚠⚠ Its identifier differs from the model download's (`ModelDownload.sessionId`) and from
/// Drive's: iOS hands a session's events to whoever asks by identifier.
/// ⚠ What it sends is a sealed chunk, never a key or a photo's bytes in the clear; the headers
/// carry a short-lived device-signed token made fresh for each transfer.
final class PhotoBackupUpload: NSObject, BackgroundUploadBridge, URLSessionTaskDelegate {
    static let shared = PhotoBackupUpload()

    static let sessionId = "app.tenshu.photos.content-upload"

    /// Stored by the app delegate's `handleEventsForBackgroundURLSession`, called once the session
    /// has replayed its events after a relaunch.
    var backgroundCompletionHandler: (() -> Void)?

    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.background(withIdentifier: PhotoBackupUpload.sessionId)
        config.isDiscretionary = false
        config.sessionSendsLaunchEvents = true
        return URLSession(configuration: config, delegate: self, delegateQueue: nil)
    }()

    /// Attaches to the session so transfers that ended while Photos was not running report.
    func reattach() { _ = session }

    func enqueue(ref: String, filePath: String, urlString: String, headers: [String: String]) {
        guard let url = URL(string: urlString) else {
            PhotosBackup.shared.onBackgroundUploadCompleted(ref: ref, statusCode: -1, errorMessage: "invalid url")
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = "PUT"
        for (field, value) in headers { request.setValue(value, forHTTPHeaderField: field) }
        // A background session uploads from a file only: the staged chunk.
        let task = session.uploadTask(with: request, fromFile: URL(fileURLWithPath: filePath))
        task.taskDescription = ref
        task.resume()
    }

    func liveTaskRefs(completion: @escaping ([String]) -> Void) {
        session.getAllTasks { tasks in
            completion(
                tasks
                    .filter { $0.state == .running || $0.state == .suspended }
                    .compactMap(\.taskDescription)
            )
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let status = (task.response as? HTTPURLResponse)?.statusCode ?? (error == nil ? 200 : -1)
        PhotosBackup.shared.onBackgroundUploadCompleted(
            ref: task.taskDescription ?? "",
            statusCode: Int32(status),
            errorMessage: error?.localizedDescription
        )
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        DispatchQueue.main.async {
            let handler = self.backgroundCompletionHandler
            self.backgroundCompletionHandler = nil
            handler?()
        }
    }
}

/// The background-refresh wake for the backup. ⚠ Armed only while the backup is Photos' and on:
/// with Drive installed the wake is Drive's (`app.tenshu.drive.refresh`).
enum PhotoBackupRefresh {
    static let taskId = "app.tenshu.photos.backup-refresh"

    /// During launch: `BGTaskScheduler` refuses a registration after it.
    static func register() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: taskId, using: nil) { task in
            guard let refresh = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            handle(refresh)
        }
    }

    /// Arms the next wake, or takes it back when the backup is not Photos' to run.
    @MainActor
    static func schedule(backupOn: Bool) {
        guard backupOn, PhotosBackup.shared.runnerName() == "photos" else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskId)
            return
        }
        let request = BGAppRefreshTaskRequest(identifier: taskId)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            // Expected on the simulator; the foreground drain still covers what the user sees.
            print("[photos-backup] refresh not armed: \(error)")
        }
    }

    /// Arms or takes back the wake from the switch as it is stored: the switch may have been
    /// turned on in Drive, before Drive was removed.
    ///
    /// ⚠⚠ The stored row, read once (`storedEnabled`), never the first value of `observeEnabled`:
    /// that is its seed, `false`, and would take the wake back at every foreground and at the
    /// start of every wake. ⚠ A switch that could not be read (no graph, no identity yet) changes
    /// nothing: only a stored "off" cancels.
    @MainActor
    static func scheduleFromTheStoredSwitch() {
        Task { @MainActor in
            guard let stored = try? await PhotoBackupSurface.shared.storedEnabled() else { return }
            schedule(backupOn: stored.boolValue)
        }
    }

    private static func handle(_ task: BGAppRefreshTask) {
        // The task is completed once: an expiry cancels the work, which then also ends.
        let done = OnceOnly()
        let work = Task {
            // ⚠ A background launch builds no view, so nothing else installs the runtime; and
            // Drive may have been installed since Photos was last in front.
            await MainActor.run {
                if PhotosLocalRuntime.shared.isProvisioned() { PhotosLocalRuntime.shared.install() }
                PhotosBackup.shared.refresh()
                // A grant is one wake: the next is armed first, while the backup is Photos' and on.
                scheduleFromTheStoredSwitch()
            }
            let status = (try? await PhotosLocalRuntime.shared.runBackupRefresh(maxWaitSeconds: 15)) ?? "backup-refresh threw"
            print("[photos-backup] \(status)")
            done.once { task.setTaskCompleted(success: true) }
        }
        task.expirationHandler = {
            work.cancel()
            done.once { task.setTaskCompleted(success: false) }
        }
    }
}

/// Runs the first block it is given and no later one. Any thread.
private final class OnceOnly: @unchecked Sendable {
    private let lock = NSLock()
    private var ran = false

    func once(_ block: () -> Void) {
        lock.lock()
        let first = !ran
        ran = true
        lock.unlock()
        if first { block() }
    }
}

/// Whether the backup's switch can be turned on: the backup keeps an encrypted copy on Tenshu's
/// server, so it needs a storage plan (PSL-D8). ⚠⚠ Without one the switch is shown, off and
/// explained, never hidden: Drive's `SyncAvailability` is the same rule.
///
/// ⚠ Live only once a plan is *confirmed*, with or without Control: unknown reads as none.
/// Control being installed says nothing about a plan, and a live switch on a realm without one
/// would ask for the photo library and then back nothing up.
@MainActor
final class BackupSyncAvailability: ObservableObject {
    static let shared = BackupSyncAvailability()

    @Published private(set) var available = false
    /// Which sentence the disabled switch gets: Control is here and has no plan, or is not here.
    @Published private(set) var controlInstalled = RealmStorageSurface.shared.canOpenControl()

    private var run = 0

    /// Follows the plan until the calling task is cancelled. Started again on each foreground.
    func observe() async {
        run += 1
        let mine = run
        controlInstalled = RealmStorageSurface.shared.canOpenControl()
        for await hasPlan in RealmStorageSurface.shared.observeHasPlan() {
            guard run == mine else { return }
            available = hasPlan?.boolValue == true
        }
    }
}

/// Settings → *Backup*. Always shown (§6.6): the live switch while Drive is not on this iPhone,
/// where the backup is while it is.
struct PhotoBackupSettingsSection: View {
    @ObservedObject private var drive = DriveOnThisDevice.shared
    @ObservedObject private var sync = BackupSyncAvailability.shared
    @StateObject private var model = PhotoBackupSettingsModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Section {
            if drive.installed {
                HStack {
                    Text(String(localized: "Photo backup"))
                    Spacer()
                    // Nothing until the stored switch is read: "Off" would be a guess.
                    if model.known {
                        Text(model.enabled ? String(localized: "On") : String(localized: "Off"))
                            .foregroundStyle(.secondary)
                    }
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("settings-backup-status")
                Button(String(localized: "Open Tenshu Drive")) { drive.open() }
                    .accessibilityIdentifier("settings-backup-open-drive")
            } else {
                // ⚠ A backup that is on stays live with no plan: this is the only place that
                // turns it off and that says why it is paused.
                Toggle(isOn: Binding(get: { model.on }, set: { model.setEnabled($0) })) {
                    Text(String(localized: "Back up my photos"))
                }
                // ⚠ Disabled until the stored switch is read: shown off before that, a tap would
                // turn on a backup that is already on.
                .disabled(model.busy || !live || !model.known)
                .accessibilityIdentifier("settings-backup-switch")

                if model.on {
                    // ⚠ Not under limited access: iOS shows Photos no album then, and the backup
                    // takes the photos the user allowed (the notice below says so).
                    if model.mediaAccess != "limited" {
                        NavigationLink {
                            PhotoBackupScopeView()
                        } label: {
                            HStack {
                                Text(String(localized: "Photos to back up"))
                                Spacer()
                                Text(model.scopeSummary).foregroundStyle(.secondary)
                            }
                        }
                    }
                    Toggle(isOn: Binding(get: { model.includeVideos }, set: { model.setIncludeVideos($0) })) {
                        Text(String(localized: "Include videos"))
                    }
                    .accessibilityIdentifier("settings-backup-videos")
                    // The limit is said where the choice is made: a video over it is skipped, not tried.
                    Text(String(localized: "Videos over \(Int(PhotoBackupSurface.shared.maxVideoGigabytes)) GB are left out."))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Button(String(localized: "Back up now")) { model.backupNow() }
                        .disabled(model.busy)
                }

                if let notice = model.accessNotice {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(notice.title).font(.subheadline.weight(.semibold))
                        Text(notice.body).font(.footnote).foregroundStyle(.secondary)
                        Button(String(localized: "Open Settings")) { model.openSystemSettings() }
                            .font(.footnote)
                    }
                    .padding(.vertical, 4)
                }
            }
        } header: {
            Text(String(localized: "Backup"))
        } footer: {
            Text(footer)
        }
        .task(id: scenePhase) {
            guard scenePhase == .active else { return }
            model.refreshAccess()
            await sync.observe()
        }
        .task { await model.start() }
    }

    /// The switch can be used: a plan is confirmed, or the backup is on and can be turned off.
    private var live: Bool { sync.available || model.on }

    private var footer: String {
        if drive.installed { return String(localized: "Backup runs in Tenshu Drive.") }
        if !live {
            return sync.controlInstalled
                ? String(localized: "Photo backup needs sync, because it keeps an end-to-end encrypted copy of your photos on Tenshu's server. Open Tenshu Control and set up storage, then turn it on here.")
                : String(localized: "Photo backup needs sync, because it keeps an end-to-end encrypted copy of your photos on Tenshu's server. Sync is optional and comes with Tenshu Control, a free app.")
        }
        if !model.on {
            return String(localized: "Keeps an end-to-end encrypted copy of your photos in your Tenshu storage. Videos are backed up only if you turn them on. Photos reads your photo library only after you turn this on. iOS backs up in the background when it can. Open Photos to catch up.")
        }
        guard let status = model.status else { return String(localized: "Backing up your photo library.") }
        return PhotoBackupStatusWords.text(status)
    }
}

@MainActor
final class PhotoBackupSettingsModel: ObservableObject {
    struct Notice {
        let title: String
        let body: String
    }

    /// The stored settings have been read. ⚠ Until then `enabled`, the scope and `includeVideos`
    /// are placeholders, not the user's settings: the engine starts some seconds after Photos.
    @Published var known = false
    /// The stored switch. ⚠ Shared with Drive on this iPhone: Drive may have left it on.
    @Published var enabled = false
    @Published var status: BackupStatusCopy?
    @Published var busy = false
    /// "full" | "limited" | "denied", read live: the grant can change in Settings meanwhile.
    @Published var mediaAccess = "denied"
    /// The user has answered the photo-library question on this iPhone, for Photos.
    @Published var answered = false
    @Published var scopeIsAllPhotos = true
    @Published var selectedAlbumCount = 0
    /// Whether videos are backed up too; off until the user turns it on.
    @Published var includeVideos = false

    /// What the switch shows: on only when Photos can read what it would back up.
    var on: Bool { known && enabled && mediaAccess != "denied" }

    var scopeSummary: String {
        if scopeIsAllPhotos { return String(localized: "All Photos") }
        switch selectedAlbumCount {
        case 0: return String(localized: "None")
        case 1: return String(localized: "1 album")
        default: return String(localized: "\(selectedAlbumCount) albums")
        }
    }

    /// Said only once the user has answered: before that the switch itself asks.
    var accessNotice: Notice? {
        guard answered else { return nil }
        switch mediaAccess {
        case "limited" where enabled:
            return Notice(
                title: String(localized: "Photos can only see selected photos"),
                body: String(localized: "You chose to share specific photos, so only the photos you picked are backed up.")
            )
        case "denied":
            return Notice(
                title: String(localized: "Photos cannot see your photo library"),
                body: String(localized: "Photo backup needs access to your photo library. Without it, nothing is backed up.")
            )
        default:
            return nil
        }
    }

    private var started = false

    func start() async {
        if started { return }
        started = true
        Task {
            for await stored in PhotoBackupSurface.shared.observeSettings() {
                self.known = stored != nil
                guard let stored else { continue }
                self.enabled = stored.enabled
                self.scopeIsAllPhotos = stored.allPhotos
                self.selectedAlbumCount = Int(stored.albumCount)
                self.includeVideos = stored.includeVideos
            }
        }
        Task { for await status in PhotoBackupSurface.shared.observeStatus() { self.status = status } }
        refreshAccess()
    }

    /// ⚠ Reads the grant's status, which asks nothing: only `requestAuthorization` asks.
    func refreshAccess() {
        answered = PHPhotoLibrary.authorizationStatus(for: .readWrite) != .notDetermined
        mediaAccess = PhotoBackupSurface.shared.mediaAccessState()
    }

    func openSystemSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }

    /// ⚠⚠ The one place Photos asks for the photo library: the first tap that turns backup on.
    func setEnabled(_ wanted: Bool) {
        Task {
            busy = true
            defer { busy = false }
            if wanted {
                let granted = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
                refreshAccess()
                guard granted == .authorized || granted == .limited else { return }
                // Now that Photos may read the library, Kotlin builds the engine; the switch's
                // write below then starts the first drain.
                PhotosBackup.shared.refresh()
            }
            try? await PhotoBackupSurface.shared.setEnabled(enabled: wanted)
            PhotoBackupRefresh.schedule(backupOn: wanted)
        }
    }

    func setIncludeVideos(_ wanted: Bool) {
        includeVideos = wanted
        Task {
            // What was stored: a write that did not land must not leave the switch showing on.
            let stored = try? await PhotoBackupSurface.shared.setIncludeVideos(enabled: wanted)
            includeVideos = stored?.boolValue ?? false
        }
    }

    func backupNow() {
        Task {
            busy = true
            _ = try? await PhotoBackupSurface.shared.backupNow()
            busy = false
        }
    }
}

/// Which photos are backed up: the whole library, or chosen albums. ⚠ Two modes and never both:
/// an album is a view over the same photos, so both together would upload its members twice.
struct PhotoBackupScopeView: View {
    @State private var allPhotos = true
    @State private var albums: [BackupAlbumOption] = []
    @State private var selected: Set<String> = []

    var body: some View {
        List {
            Section {
                row(String(localized: "All Photos"), String(localized: "Everything in your library, including new photos as you take them."), allPhotos) {
                    Task { try? await PhotoBackupSurface.shared.setAllPhotosScope() }
                }
                row(String(localized: "Selected albums"), String(localized: "Only the albums you choose."), !allPhotos) {
                    Task { try? await PhotoBackupSurface.shared.setAlbumScope() }
                }
            }
            if !allPhotos {
                Section {
                    if albums.isEmpty {
                        Text(String(localized: "No albums to choose from.")).foregroundStyle(.secondary)
                    }
                    ForEach(albums, id: \.id) { album in
                        Button {
                            let wanted = !selected.contains(album.id)
                            if wanted { selected.insert(album.id) } else { selected.remove(album.id) }
                            Task { try? await PhotoBackupSurface.shared.setAlbumSelected(albumId: album.id, selected: wanted) }
                        } label: {
                            HStack {
                                Text(album.name).foregroundStyle(.primary)
                                Spacer()
                                if selected.contains(album.id) {
                                    Image(systemName: "checkmark").foregroundStyle(Color.accentColor)
                                }
                            }
                        }
                    }
                } header: {
                    Text(String(localized: "Albums"))
                } footer: {
                    if selected.isEmpty {
                        Text(String(localized: "No albums selected, so nothing is being backed up."))
                    }
                }
            }
        }
        .navigationTitle(String(localized: "Photos to back up"))
        .navigationBarTitleDisplayMode(.inline)
        .task {
            for await all in PhotoBackupSurface.shared.observeIsAllPhotosScope() {
                allPhotos = all.boolValue
                albums = (try? await PhotoBackupSurface.shared.listAlbums()) ?? []
            }
        }
        .task {
            for await ids in PhotoBackupSurface.shared.observeSelectedAlbumIds() { selected = Set(ids) }
        }
    }

    private func row(_ title: String, _ subtitle: String, _ chosen: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(alignment: .top) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).foregroundStyle(.primary)
                    Text(subtitle).font(.footnote).foregroundStyle(.secondary)
                }
                Spacer()
                if chosen { Image(systemName: "checkmark").foregroundStyle(Color.accentColor) }
            }
        }
    }
}

/// The backup's status in the app's language, keyed by `BackupStatusCopy.key`. ⚠ Translation only:
/// Kotlin decided the state, and its English is the fallback for a key this table does not know.
enum PhotoBackupStatusWords {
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
            return String(localized: "Nothing new to back up · \(Int(status.alreadyInRealm)) already backed up")
        case "finished":
            let uploaded = Int(status.uploaded)
            let done = uploaded == 1
                ? String(localized: "Backed up 1 photo")
                : String(localized: "Backed up \(uploaded) photos")
            return status.alreadyInRealm > 0
                ? done + String(localized: " · \(Int(status.alreadyInRealm)) already backed up")
                : done
        case "finished_with_failures":
            let done = String(localized: "Backed up \(Int(status.uploaded)), \(Int(status.failed)) failed")
            if status.failureKind == "could_not_check" {
                return done + String(localized: ": couldn't check whether they're already backed up, will retry")
            }
            if status.failureKind == "not_enough_device_space" {
                return done + String(localized: ": not enough free space on this device")
            }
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
