import SwiftUI

// Runs a view model's `followToday` while the scene is active. Keyed on the phase so returning from
// the background restarts it, and its first emission is the date right now.
private struct FollowsToday: ViewModifier {
    @Environment(\.scenePhase) private var scenePhase
    let follow: @MainActor () async -> Void

    func body(content: Content) -> some View {
        content.task(id: scenePhase) {
            if scenePhase == .active { await follow() }
        }
    }
}

extension View {
    func followsToday(_ follow: @escaping @MainActor () async -> Void) -> some View {
        modifier(FollowsToday(follow: follow))
    }
}
