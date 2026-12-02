import SwiftUI
import TenshuSdk

// Settings topics on iOS (control-settings-topics.md ST-4). Photos owns Settings → Models under
// route 1 (Q2), so a model topic opens Photos' own screen: from another app as a
// `tenshu-photos://open?…` URL, and from Photos' own status lines with no URL at all.
//
// ⚠⚠ A sheet over whatever is showing, not a push: a request can arrive from any tab, or before the
// connected shell exists (a launch URL), and closing the sheet puts the user back where they were.
// ⚠ Nothing here downloads or switches anything on (ST-D4). The screen shown is the one the user
// would reach through Settings, and the choice is made there.

@MainActor
final class PhotosModelsRequest: ObservableObject {
    static let shared = PhotosModelsRequest()

    struct Shown: Identifiable {
        let id = UUID()
        /// `nil` shows the Models list; otherwise that feature's screen.
        let capability: InferenceCapability?
    }

    /// What the sheet shows, or `nil`. ⚠ Held until the shell can present it, so a launch URL is
    /// not lost to the wall or the connecting screen in front of it.
    @Published var shown: Shown?

    /// Shows Models, or one feature on it. ⚠ Ignored in a build with no Models screen.
    func show(_ capability: InferenceCapability?) {
        guard PhotosSettings.modelsOffered else { return }
        shown = Shown(capability: capability)
    }

    /// A URL iOS handed the app. ⚠ Anything that is not a model topic is not for this code, and
    /// is left alone rather than treated as an error.
    func open(url: URL) {
        guard let topic = PhotosSettingsTopicsKt.photosModelsTopicFrom(url: url.absoluteString) else { return }
        show(topic.capability)
    }
}

/// Presents [PhotosModelsRequest] over the connected shell.
struct ModelsRequestSheet: ViewModifier {
    @ObservedObject private var request = PhotosModelsRequest.shared

    func body(content: Content) -> some View {
        content.sheet(item: $request.shown) { shown in
            NavigationStack {
                Group {
                    if let capability = shown.capability {
                        ModelFeatureScreen(capability: capability)
                    } else {
                        ModelsScreen()
                    }
                }
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button(PhotosWords.say("Done")) { request.shown = nil }
                            .accessibilityIdentifier("models-request-done")
                    }
                }
            }
        }
    }
}

/// The button under a status line whose reason Settings → Models can fix. Draws nothing when the
/// line has no remedy or the build has no Models screen.
struct ModelsSetupButton: View {
    let visible: Bool
    let capability: InferenceCapability?

    var body: some View {
        if visible && PhotosSettings.modelsOffered {
            Button(PhotosWords.say(PhotosSettingsTopicsKt.photosModelsButton())) {
                PhotosModelsRequest.shared.show(capability)
            }
            .font(.footnote)
            .accessibilityIdentifier("models-setup-button")
        }
    }
}
