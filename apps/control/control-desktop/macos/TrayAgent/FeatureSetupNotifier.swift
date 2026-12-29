// "Photos turned on features": the macOS tray side of OB-D6.
//
// photos-feature-onboarding.md §20. An app that turned features on through Control's
// `setUpFeatures` is said where the user will see it, as Android's notice does. The daemon keeps
// each app's latest setup for ten minutes and serves it on `featureSetupNotices`; this class posts
// each one it has not posted yet. Posted here because only this GUI agent holds notification
// authorization (the PendingRequestNotifier split).
//
// A notice, never a question: the yes was the press in that app. A tap raises Control (to Home)
// through PendingRequestNotifier's shared delegate; Settings → Models is where a feature is turned off.
// The app name comes from the daemon (the attested caller, through the bundled catalogue), never
// from the app. This surface owns its strings (ADR 0016).

import AppKit
import UserNotifications

struct FeatureSetupNoticeRow: Equatable {
    /// Changes with every press: the "posted already" test.
    let key: String
    /// One per app, so a second press replaces the first in Notification Center.
    let notificationId: String
    /// The app's name, or nil for a caller the daemon could not name.
    let app: String?
}

final class FeatureSetupNotifier {

    /// Keys posted by this tray process. A notice still served after a restart is posted once more,
    /// which its fixed notification id makes replace rather than stack.
    private var posted: Set<String> = []

    /// See PairingApprovalNotifier: a bare `swiftc` binary has no bundle id, so the OS calls
    /// no-op in dev and light up in the packaged `.app`.
    private let notificationsAvailable: Bool

    init() {
        self.notificationsAvailable = Bundle.main.bundleIdentifier != nil
    }

    /// Feed one successful poll. Nothing is withdrawn when a notice ages out of the feed: it is
    /// history the user may still read in Notification Center.
    func reconcile(_ notices: [FeatureSetupNoticeRow]) {
        for notice in notices where !posted.contains(notice.key) {
            posted.insert(notice.key)
            if notificationsAvailable { post(notice) }
        }
    }

    private func post(_ notice: FeatureSetupNoticeRow) {
        let content = UNMutableNotificationContent()
        content.title = notice.app.map { "\($0) turned on features" } ?? "An app turned on features"
        content.body = "They are set up on this Mac. Open Control to see them or turn them off."
        let request = UNNotificationRequest(identifier: notice.notificationId, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(request) { error in
            if let error {
                NSLog("Tenshu tray: failed to post feature setup notice: \(error.localizedDescription)")
            }
        }
    }
}
