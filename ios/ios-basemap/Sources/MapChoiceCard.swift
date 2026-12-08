import SwiftUI

/// The first-use question: which map this app should use (`control-settings-topics.md` §7a). Shown
/// under a map hero until it is answered, so the real place, trip or workout is right there to judge
/// the trade by. Draws nothing once answered.
///
/// ⚠⚠ **No nudge.** Two options of equal size and weight, nothing preselected, no recommended badge,
/// each named in its own terms. *Decide later* keeps Tenshu Maps (D1) and does not ask again.
///
/// ⚠⚠ **The Tenshu Maps copy differs from desktop's on purpose.** iOS heroes never stream tiles (the
/// streamed source cannot be built from Swift), so here nobody sees where the user looks and the map
/// works offline, but only where map data is on the device. Desktop streams, so its copy names our
/// server and says offline needs a download (T-MR-03). ⚠ If iOS ever streams, this copy becomes false.
///
/// ⚠ Per app and device-local (D3, D9): the answer lives in `MapRendererControl`, so "in this app
/// only" is the true scope. Nothing reaches Apple until the user picks Apple Maps.
struct MapChoiceCard: View {
    /// The app's short name as the user knows it, e.g. "Fit".
    let appName: String

    @ObservedObject private var election = MapRendererControl.shared

    var body: some View {
        if !election.choiceAsked {
            VStack(alignment: .leading, spacing: 12) {
                Text("Which map should \(appName) use?")
                    .font(.headline)
                option(
                    title: "Tenshu Maps",
                    benefit: "Better for your privacy.",
                    detail: "Apple never sees where you look, and nor does anyone else: the map comes from data on this device, so it works offline. Areas without map data show a simple sketch.",
                    id: "map-choice-tenshu"
                ) { election.answerChoice(.mapLibre) }
                option(
                    title: "Apple Maps",
                    benefit: "The familiar look, everywhere.",
                    detail: "Apple sees which places, trips and workouts you open, and when. Needs a connection.",
                    id: "map-choice-apple"
                ) { election.answerChoice(.mapKit) }
                Text("You can change this in Settings at any time. This applies in this app only.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                Button("Decide later") { election.answerChoice(nil) }
                    .font(.footnote)
                    .accessibilityIdentifier("map-choice-later")
            }
            .padding(16)
            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
        }
    }

    /// One of the two answers. ⚠ Both are built here so they cannot drift apart in size or weight.
    private func option(
        title: LocalizedStringKey,
        benefit: LocalizedStringKey,
        detail: LocalizedStringKey,
        id: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.subheadline.weight(.semibold))
                Text(benefit).font(.subheadline).italic()
                Text(detail).font(.footnote).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(12)
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.secondary.opacity(0.4)))
            .contentShape(RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier(id)
    }
}
