import SwiftUI
import TenshuSdk

// Settings (proposal §11.6): connection status + an *Open Control* link. There is
// deliberately **no in-Drive unpair** — Drive rides Control's identity (§11.5) and
// does not own the pairing; removal lives in Control (App Detail → Connections,
// control-ia.md §4.3).
struct SettingsView: View {
    @Environment(\.openURL) private var openURL
    @Environment(\.dismiss) private var dismiss
    /// Photo Backup needs sync (`SyncAvailability`).
    @ObservedObject private var sync = SyncAvailability.shared
    /// ⚠ Read once: with no Control installed Drive is not "connected through" anything, and an
    /// *Open Tenshu Control* button would do nothing (`ios-standalone-first-launch.md` §9.11).
    private let controlInstalled = RealmStorageSurface.shared.canOpenControl()
    /// Whether backup is switched on. ⚠ A backup that is on keeps its live section even with no
    /// plan: it is the only place that turns it off and that says why it is paused.
    @State private var backupOn = false

    var body: some View {
        List {
            if controlInstalled {
                Section {
                    Label {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Connected through Control")
                            Text("on this device")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "checkmark.shield.fill")
                            .foregroundStyle(.green)
                    }
                } header: {
                    Text("Connection")
                } footer: {
                    Text("Drive keeps your files end-to-end encrypted through Tenshu Control. To disconnect, open Control.")
                }
            } else {
                Section {
                    Label("Saved on this iPhone", systemImage: "lock.iphone")
                } header: {
                    Text("Connection")
                } footer: {
                    Text("Your files are end-to-end encrypted on this iPhone. Add Tenshu Control, a free app, to sync them across your devices.")
                }
            }

            Section("Preferences") {
                NavigationLink {
                    SyncPreferencesView()
                } label: {
                    Label("Sync Preferences", systemImage: "arrow.triangle.2.circlepath")
                }
                // `drive-content-search.md` §22: only where Drive's own runtime holds the index.
                // ⚠ The search bar's switched-off line names this row: renaming it makes that line wrong.
                if DriveSettingsSurface.shared.documentSearchOffered() {
                    NavigationLink {
                        DocumentSearchSettingsView()
                    } label: {
                        Label("Search inside documents", systemImage: "doc.text.magnifyingglass")
                    }
                }
            }

            // P6b: photo auto-backup (Synced-Folders reframe). ⚠ Always shown: without sync the
            // switch is off and says what it needs, never left out (`SyncAvailability`).
            if sync.available || backupOn {
                PhotoBackupSection()
            } else {
                Section {
                    Toggle(isOn: .constant(false)) {
                        Label("Back up my Photos", systemImage: "photo.on.rectangle.angled")
                    }
                    .disabled(true)
                } footer: {
                    if controlInstalled {
                        Text("Photo backup needs sync, because it keeps an end-to-end encrypted copy of your photos on Tenshu's server. Open Tenshu Control and set up storage, then turn it on here.")
                    } else {
                        Text("Photo backup needs sync, because it keeps an end-to-end encrypted copy of your photos on Tenshu's server. Sync is optional and comes with Tenshu Control, a free app.")
                    }
                }
            }

            Section {
                if controlInstalled {
                    Button {
                        openURL(Control.url)
                    } label: {
                        Label("Open Tenshu Control", systemImage: "arrow.up.forward.app")
                    }
                } else if let store = ControlAppStore.url {
                    Button {
                        openURL(store)
                    } label: {
                        Label("Get Tenshu Control", systemImage: "arrow.down.app")
                    }
                }
                // In-app privacy policy (App Store guideline 5.1.1(i)); ios/ios-release/Sources. Then the
                // open-source notices (docs/oss-licences.md); Drive shows no third-party data.
                PrivacyPolicyLink()
                OpenSourceLicencesLink()
            }

            #if DEV_HARNESS
            Section("Developer") {
                Button(role: .destructive) {
                    ControlSessionStore.clearDevStub()
                } label: {
                    Label("Clear Control session (dev)", systemImage: "trash")
                }
            }
            #endif
        }
        .navigationTitle("Settings")
        .task {
            for await on in PhotoBackupSurface.shared.observeEnabled() { backupOn = on.boolValue }
        }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("Done") { dismiss() }
            }
        }
    }
}
