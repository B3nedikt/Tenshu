import SwiftUI
import TenshuSdk

// Settings: only what does something today. ⚠⚠ No placeholder rows: a row that names a feature
// and does nothing reads to App Review as a hidden feature (guideline 5.6,
// docs/how-to/app-store-release.md §4). A setting gets its row when its machinery ships.
struct MiaSettingsView: View {
    var body: some View {
        List {
            // AV-1 (IN-D11). ⚠ Where speech cannot be recognised on this device the mic in Chat is
            // drawn switched off, and this line is the same reason.
            VStack(alignment: .leading, spacing: 4) {
                Text("Speaking to Mia").font(.body.weight(.medium))
                Text(MiaSurface.shared.canDictate ? MiaCopy.speechOnDevice : MiaCopy.speechUnavailable)
                    .font(.subheadline).foregroundStyle(.secondary)
            }
            .padding(.vertical, 4)
            // Mia keeps no data of its own: said here too, for whoever skipped the intro.
            VStack(alignment: .leading, spacing: 4) {
                Text("What Mia reads").font(.body.weight(.medium))
                Text(MiaCopy.readsOtherApps)
                    .font(.subheadline).foregroundStyle(.secondary)
            }
            .padding(.vertical, 4)
            // In-app privacy policy (App Store guideline 5.1.1(i); ios/ios-release/Sources), then the
            // open-source notices (docs/oss-licences.md).
            Section {
                PrivacyPolicyLink()
                OpenSourceLicencesLink()
            }
        }
        .navigationTitle("Settings")
    }
}

/// Sentences shown in more than one place, so the two never drift apart.
enum MiaCopy {
    static let speechOnDevice: LocalizedStringKey =
        "Your words are turned into text on this device. Nothing is recorded and no audio is sent anywhere."
    static let speechUnavailable: LocalizedStringKey =
        "This device can't recognise speech without sending the audio away, so the microphone is switched off. Typing works exactly the same."
    static let readsOtherApps: LocalizedStringKey =
        "Mia keeps no data of its own. It answers from what your other Tenshu apps keep on this device, such as Tenshu Calendar. With none of them installed, there is nothing for Mia to find yet."
}
