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
/// ⚠ Live only once a plan is *confirmed*, with or without Control: unknown reads as none, so the
/// switch never flashes on. Control being installed says nothing about a plan, and a live switch
/// on a realm without one asks for the photo library and then cannot back anything up.
@MainActor
final class SyncAvailability: ObservableObject {
    static let shared = SyncAvailability()

    @Published private(set) var available = false

    private var run = 0

    /// Follows the plan until the calling task is cancelled. Start it again on each foreground.
    func observe() async {
        run += 1
        let mine = run
        for await hasPlan in RealmStorageSurface.shared.observeHasPlan() {
            guard run == mine else { return }
            available = hasPlan?.boolValue == true
        }
    }
}
