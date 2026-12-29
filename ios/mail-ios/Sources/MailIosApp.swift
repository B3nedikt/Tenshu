import SwiftUI
import TenshuSdk

// The Tenshu Mail iOS app (docs/proposals/mail-private-email-service.md §3.9, *The iOS app*).
// Native SwiftUI over the shared `:mail-shared-logic` view models, resolved through the
// `MailSurface` seam — the shape of every route-1 app (ios-proxy-architecture.md §9.3, "share view
// models + repos, native UI"); no app on iOS hosts Compose.
//
// ⚠ Mail is **born on route 1**. Provisioned → `MailLocalRuntime` runs the production proxy graph
// in this process over the shared App-Group replica; not provisioned → the shared set-up screen.
//
// ⚠⚠ A development build only: see project.yml.
@main
struct MailIosApp: App {
    init() {
        // ⚠ Here and nowhere later: BGTaskScheduler refuses a registration after launch.
        MailBackgroundCheck.register()
    }

    var body: some Scene {
        WindowGroup {
            StorageStateRoot { MailShippingRoot() }
        }
    }
}

/// Shipping shell: **route-1 in-process runtime, honest not-connected fallback**. On launch and on
/// every return to the foreground: provisioned → install the runtime; else the shared
/// *Set Up Tenshu Control* screen (ADR 0022 §Decision 6).
struct MailShippingRoot: View {
    @Environment(\.scenePhase) private var scenePhase
    @State private var provisioning: ControlProvisioning = .checking

    var body: some View {
        ControlSetUpGate(
            provisioning: provisioning,
            appName: "Mail",
            purpose: "keep your mail end-to-end encrypted and synced across your devices",
            onRecheck: { adopt() },
            setUpHere: {
                let outcome = try await MailLocalRuntime.shared.setUpStandalone()
                return SetUpHereResult(route: outcome.route)
            }
        ) {
            MailRootView(onRecheck: { adopt() })
        }
            .onAppear { adopt() }
            .onChange(of: scenePhase) { phase in
                switch phase {
                case .active: adopt()
                // D15: the next check is the system's to time; arming it is all Mail can do.
                case .background: if provisioning == .provisioned { MailBackgroundCheck.schedule() }
                default: break
                }
            }
    }

    private func adopt() {
        #if DEBUG
        // `-mailWithoutControl` (debug builds only): the screens over the not-connected surface,
        // empty, with no runtime and no account. How a simulator shows the layout without Control.
        if ProcessInfo.processInfo.arguments.contains("-mailWithoutControl") {
            provisioning = .provisioned
            return
        }
        #endif
        if MailLocalRuntime.shared.isProvisioned() {
            MailLocalRuntime.shared.install()
            provisioning = .provisioned
            return
        }
        if MailLocalRuntime.shared.hasResidualCustody() {
            // Control tore the provisioning down while we held a copy: seal it, so a persisted
            // joiner payload cannot silently resurrect the adoption.
            MailLocalRuntime.shared.deprovision()
        }
        provisioning = .absent
    }
}

/// The reachability banner above Mail.
struct MailRootView: View {
    var onRecheck: () -> Void = {}

    @StateObject private var reachability = ReachabilityModel()

    var body: some View {
        VStack(spacing: 0) {
            if reachability.reachable == false {
                // ⚠ Only a provisioned app gets here; one Control never provisioned shows the
                // set-up screen at the root instead.
                ControlNotConnectedBanner(
                    appName: "Mail",
                    purpose: "keep your mail end-to-end encrypted and synced across your devices",
                    onRecheck: onRecheck
                )
            }
            MailMain(notConnected: reachability.reachable == false)
        }
        .task { await reachability.observe() }
    }
}

/// Mail's one navigation stack (`MailHome`): Mailboxes, a mailbox with its search, a
/// conversation, and Settings. ⚠ No tab bar, as in Apple Mail: Search is the mailbox's own field
/// and Settings is reached from Mailboxes. The mailbox's view model is owned HERE, above the
/// stack: Settings' import and addresses are that view model's too.
private struct MailMain: View {
    let notConnected: Bool

    @StateObject private var mailbox = MailboxModel()
    @StateObject private var syncActivity = SyncActivityModel()

    var body: some View {
        VStack(spacing: 0) {
            RealmStorageBanner()
            MailHome(mailbox: mailbox)
                .overlay(alignment: .bottom) {
                    // ⚠ Over the screens' bottom toolbar (compose, and on iOS 26 the search field).
                    SyncActivityCapsuleSlot(
                        model: syncActivity,
                        hostProblem: notConnected,
                        showsStorageBar: true,
                        hidden: false,
                        bottomClearance: 56
                    )
                }
        }
        .syncActivityObservation(syncActivity)
        .task { await mailbox.observe() }
    }
}

/// Observes the surface's one reachability signal. `nil` until the first outcome — the banner shows
/// nothing while it waits, because "not yet known" and "not connected" are different states.
@MainActor
final class ReachabilityModel: ObservableObject {
    @Published var reachable: Bool?

    func observe() async {
        for await value in MailSurface.shared.controlReachable() {
            reachable = value?.boolValue
        }
    }
}
