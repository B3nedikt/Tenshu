import BackgroundTasks
import SwiftUI
import TenshuSdk

/// D15 (`mail-private-email-service.md` §3.10): **iOS checks for mail only when the system allows.**
/// A BGAppRefreshTask, the `FitBackgroundRefresh` pattern: registered during launch (BGTaskScheduler
/// refuses later registrations), armed whenever the app goes to the background and again at the
/// start of every wake (a grant is one-shot). The OS owns the timing — it may run this rarely, late,
/// or never, and the simulator never runs it on its own. Nothing here keeps Mail awake, and nothing
/// pushes: mail that arrives between wakes is collected the next time Mail is opened or woken.
///
/// ⚠ A wake does real work only when Control has provisioned Mail: `runBackgroundCheck` installs the
/// route-1 runtime from the persisted joiner payload with no user present, then asks for one mail
/// exchange inside a protected-data window (`SharedReplicaEntries.withProtection`).
enum MailBackgroundCheck {
    /// ⚠ Must equal `BGTaskSchedulerPermittedIdentifiers` in project.yml.
    static let taskId = "app.tenshu.mail.refresh"

    /// Call during app launch.
    static func register() {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: taskId, using: nil) { task in
            guard let refresh = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            handle(task: refresh)
        }
    }

    /// Arm (or replace) the next wake. ⚠ 15 minutes is the earliest Mail asks for, not a schedule:
    /// the system decides.
    static func schedule() {
        let request = BGAppRefreshTaskRequest(identifier: taskId)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
            print("[mail-bg] check armed")
        } catch {
            // Expected on the simulator (BGTaskSchedulerErrorDomain Code=1); harmless — opening the
            // app checks for mail anyway.
            print("[mail-bg] submit failed: \(error)")
        }
    }

    private static func handle(task: BGAppRefreshTask) {
        schedule() // one-shot grants: always arm the next wake first
        let work = Task {
            let status = (try? await MailLocalRuntime.shared.runBackgroundCheck(settleSeconds: 10))
                ?? "mail-bg: check threw"
            print("[mail-bg] \(status)")
            task.setTaskCompleted(success: true)
        }
        task.expirationHandler = {
            work.cancel()
            task.setTaskCompleted(success: false)
        }
    }
}
