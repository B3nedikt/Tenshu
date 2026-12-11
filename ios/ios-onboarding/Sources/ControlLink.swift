import Foundation

/// Where a first-party iOS app forwards the user to set up / open Tenshu Control.
///
/// Shared by every route-1 app (ADR 0022). Control is the device's proxy and key
/// custodian, so an app without it has no realm, no keys and nothing to show — the
/// forward is the whole recovery path, not a nicety.
enum Control {
    /// Custom URL scheme opened to reach Control (genesis / join a realm, then back).
    /// `openURL`'s completion reports whether ANY installed build handles it, which is
    /// how the caller learns Control is missing without asking for a permission-gated
    /// `canOpenURL` query.
    static let url = URL(string: "tenshu-control://setup")!

    /// App Store page for Tenshu Control, or nil until its product id is configured. The rule lives
    /// in `ios-storage`'s `ControlAppStore`, which every app compiles (the sync strip's standalone
    /// posture offers it too); this name stays for the onboarding screens.
    static let appStoreURL: URL? = ControlAppStore.url
}
