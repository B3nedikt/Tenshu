import SwiftUI

/// Calendar's settings, reached from the cogwheel on the month screen. The SwiftUI twin of the
/// Compose `CalendarSettingsScreen`.
///
/// ⚠ Holds the in-app privacy policy (App Store guideline 5.1.1(i); ios/ios-release/Sources) and the
/// open-source notices (docs/oss-licences.md). Removing either breaks a store or licence obligation.
struct CalendarSettingsScreen: View {
    var body: some View {
        List {
            Section {
                PrivacyPolicyLink()
                OpenSourceLicencesLink()
            }
        }
        .navigationTitle("Settings")
        .navigationBarTitleDisplayMode(.inline)
    }
}
