import SwiftUI

/// What an app's standalone setup returned (`ios-standalone-first-launch.md` §4.4): the Kotlin
/// `StandaloneOutcome`'s `route`. A plain value so this file, compiled into every app target, needs
/// none of their SDK frameworks.
///
/// ⚠⚠ No recovery phrase (§4.4, v0.10). A realm an app creates is on this phone only, so its phrase
/// would restore nothing yet: it stays in this phone's custody, and Tenshu Control shows it as the
/// first step of turning on sync. An app's first launch goes straight into the app.
struct SetUpHereResult {
    /// `ready`, `wait`, `locked`, `removing` or `failed`.
    let route: String
}
