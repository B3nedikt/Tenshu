import SwiftUI

// The one-time intro flow (home-and-mia-apps.md §4, M5): three pages, every step skippable.
// ⚠⚠ Each page says only what this build does (guideline 5.6): no widget, no Siri phrase, no
// setting that is not in Settings. The middle page is the one a new user needs most: Mia
// creates nothing, so alone it has nothing to find.
struct OnboardingView: View {
    @Binding var onboarded: Bool
    @State private var step = 0

    var body: some View {
        VStack {
            HStack {
                Spacer()
                if step < 2 {
                    Button("Skip") { onboarded = true }
                }
            }
            .padding(.horizontal, 24)
            .padding(.top, 8)

            Spacer()
            Image(systemName: symbol)
                .font(.system(size: 52))
                .foregroundStyle(.tint)
            Text(title)
                .font(.title.weight(.semibold))
                .padding(.top, 20)
            Text(body_)
                .font(.body)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)
                .padding(.top, 8)
            Spacer()

            HStack {
                if step > 0 {
                    Button("Back") { step -= 1 }
                }
                Spacer()
                if step < 2 {
                    Button("Next") { step += 1 }
                        .buttonStyle(.borderedProminent)
                } else {
                    Button("Get started") { onboarded = true }
                        .buttonStyle(.borderedProminent)
                }
            }
            .padding(24)
        }
    }

    private var symbol: String {
        switch step {
        case 0: return "bubble.left.and.text.bubble.right"
        case 1: return "square.stack.3d.up"
        default: return "checkmark.circle"
        }
    }

    private var title: LocalizedStringKey {
        switch step {
        case 0: return "Meet Mia"
        case 1: return "Mia reads your Tenshu apps"
        default: return "All set"
        }
    }

    private var body_: LocalizedStringKey {
        switch step {
        // ⚠ Reads only: Mia on iPhone offers no action.
        case 0: return "Ask a question about your own data, and Mia shows you what it found. Mia only reads. It never changes anything."
        case 1: return MiaCopy.readsOtherApps
        default: return "Type your question in Chat. It is answered on this device and is not sent to a server or an AI service."
        }
    }
}
