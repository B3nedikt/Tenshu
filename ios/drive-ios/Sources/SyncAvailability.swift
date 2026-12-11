import SwiftUI
import TenshuSdk

/// Whether Drive offers what needs sync: folder Share, Share Link and Photo Backup
/// (`ios-standalone-first-launch.md` §9.11).
///
/// Each goes through the encrypted copy on Tenshu's server, so it needs sync, and a storage plan only
/// comes through Tenshu Control. On a phone with **no Control and no plan** none of them can work, so
/// they are hidden rather than offered and refused: someone who installed Drive alone (App Review,
/// guideline 4.2.3(i)) meets only features that work. With Control installed they stay, and their
/// "needs sync" messages lead into Control.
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
