import SwiftUI

/// The first-use map question (`control-settings-topics.md` §7a) as a section of the place's list,
/// under the map it is about. Draws nothing once answered.
///
/// ⚠⚠ **No nudge**, the rule `MapChoiceCard` states for Fit and Timeline: two rows built by one
/// function, nothing preselected, neither recommended. *Decide later* keeps Tenshu Maps and does not
/// ask again. Nothing reaches Apple until the user picks Apple Maps.
///
/// Maps words it itself for two reasons: it only opens places, never trips or workouts, and it has no
/// Settings screen, so the way back it names is *Offline maps*.
struct MapChoiceSection: View {
    private let appName = "Maps"

    @ObservedObject private var election = MapRendererControl.shared

    var body: some View {
        if !election.choiceAsked {
            Section {
                option(
                    title: "Tenshu Maps",
                    detail: "Drawn on this device, so nobody sees which place you open. Areas without map data show a sketch.",
                    id: "map-choice-tenshu"
                ) { election.answerChoice(.mapLibre) }
                option(
                    title: "Apple Maps",
                    detail: "Covers everywhere, with a connection. Apple sees which place you open, and when.",
                    id: "map-choice-apple"
                ) { election.answerChoice(.mapKit) }
                Button("Decide later") { election.answerChoice(nil) }
                    .accessibilityIdentifier("map-choice-later")
            } header: {
                Text("Which map should \(appName) use?")
                    .textCase(nil)
            } footer: {
                Text("Only for this app. Change it any time under Offline maps.")
            }
        }
    }

    /// One of the two answers. ⚠ Both are built here so they cannot drift apart in size or weight.
    private func option(
        title: LocalizedStringKey,
        detail: LocalizedStringKey,
        id: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 2) {
                Text(title)
                Text(detail).font(.subheadline).foregroundStyle(Color.secondary)
            }
        }
        .accessibilityIdentifier(id)
    }
}
