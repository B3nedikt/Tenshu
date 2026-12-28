import SwiftUI
import TenshuSdk

// Photos' Settings (ios-on-device-inference.md §14.18, M1): behind the Library's toolbar button, and
// On-device recognition (with Models), Places and the legal entries. PIO-5's rows (sources, the album picker,
// skip-duplicates, play-videos) join this list.
//
// ⚠⚠ The Models row exists only in a build with on-device AI (`PhotosSettings.modelsOffered`). The
// screen itself is in every build since the privacy-policy row joined it (App Store guideline
// 5.1.1(i) wants the policy reachable in-app) — before that, a build without AI had no button and
// no screen, because a Settings list with nothing in it is a dead screen.
// ⚠ The Models row's words are `PhotosModelsCopy`'s. *Settings → Models* is the path the search bar's consent
// line names (`ModelsSwitchHome.THIS_APP`): renaming either row here makes that sentence wrong.

@MainActor
enum PhotosSettings {
    /// Whether this build has the Models row: the build flag, read once.
    static let modelsOffered: Bool = {
        #if DEV_HARNESS
        // `-photosModels <state>`: the screens over the fixture, in a build whose flag is off.
        if ModelsProbe.probe != nil { return true }
        #endif
        return PhotosLocalRuntime.shared.modelsScreenInThisBuild()
    }()
}

struct PhotosSettingsScreen: View {
    @State private var showModels = PhotosSettingsScreen.opensModels
    @ObservedObject private var setup = PhotosSetupModel.shared
    /// The system picker is up (*Add Photos*).
    @State private var addingPhotos = false

    private static var opensModels: Bool {
        #if DEV_HARNESS
        return ModelsProbe.opens != nil
        #else
        return false
        #endif
    }

    var body: some View {
        List {
            // Where photos come from: *Add Photos*, or Drive once it is installed.
            AddPhotosSettingsSection(picking: $addingPhotos)
            // The photo-library backup: Photos' own while Drive is not on this iPhone (§6.6).
            PhotoBackupSettingsSection()
            // The first-run sheet's rows and the models they use (`photos-feature-onboarding.md` §4, §22).
            PhotosRecognitionSection(model: setup, openModels: { showModels = true })
            // This device's two places switches (§19.9, §21).
            PlacesSettingsSection()
            // In-app privacy policy (App Store guideline 5.1.1(i)); ios/ios-release/Sources.
            PrivacyPolicyLink()
            // The open-source notices (docs/oss-licences.md). Photos shows no third-party data.
            OpenSourceLicencesLink()
        }
        .navigationTitle(PhotosWords.say(PhotosModelsCopy.shared.SETTINGS))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(isPresented: $showModels) { ModelsScreen() }
        .addPhotosFlow(picking: $addingPhotos)
        .onAppear {
            setup.observe()
            PhotosSetup.shared.refresh()
            DriveOnThisDevice.shared.refresh()
        }
    }
}

/// A list row that pushes a screen: a title, up to two lines under it, and the chevron.
/// ⚠ A `Button` with its own chevron, not a `NavigationLink`: the destination is presented by a
/// flag, so the harness can open it without a tap (`-photosModelsOpen`).
struct PushRow: View {
    let title: String
    let status: String?
    let detail: String?

    var body: some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 3) {
                Text(PhotosWords.say(title)).font(.body).foregroundStyle(.primary)
                if let status { Text(PhotosWords.say(status)).font(.subheadline).foregroundStyle(PhotosListColors.detail) }
                if let detail { Text(PhotosWords.say(detail)).font(.footnote).foregroundStyle(PhotosListColors.detail) }
            }
            // ⚠ The sentences wrap, at every text size: nothing here is one line.
            .frame(maxWidth: .infinity, alignment: .leading)
            Image(systemName: "chevron.right")
                .font(.footnote.weight(.semibold))
                .foregroundStyle(.tertiary)
                .accessibilityHidden(true)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isButton)
    }
}
