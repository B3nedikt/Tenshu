import SwiftUI
import TenshuSdk

/// Whether Photo Backup's switch can be turned on (`ios-standalone-first-launch.md` §9.11).
///
/// Photo Backup, folder Share and Share Link go through the encrypted copy on Tenshu's server, so
/// they need sync, and a storage plan only comes through Tenshu Control. ⚠⚠ **Shown and explained,
/// never hidden.** Hiding them on a phone with no Control and no plan was rejected under guideline
/// 5.6 ("features intentionally hidden during review", 2026-12-11): the reviewer's clean device is
/// exactly that phone, and the listing names the features. Share and Share Link say what they need
/// in their own sheets; Photo Backup's switch stays off with a line saying why.
///
/// ⚠ Without Control, shown only once a plan is *confirmed*: unknown hides, so it never flashes on.
/// ⚠ `canOpenControl` is read once per observation (each return to the foreground), as the storage
/// strip reads it: installing Control and coming back brings sharing back.
@MainActor
final class SyncAvailability: ObservableObject {
    static let shared = SyncAvailability()

    @Published private(set) var available = RealmStorageSurface.shared.canOpenControl()

    private var run = 0

    /// Follows the plan until the calling task is cancelled. Start it again on each foreground.
    func observe() async {
        run += 1
        let mine = run
        if RealmStorageSurface.shared.canOpenControl() {
            available = true
            return
        }
        available = false
        for await hasPlan in RealmStorageSurface.shared.observeHasPlan() {
            guard run == mine else { return }
            available = hasPlan?.boolValue == true
        }
    }
}
