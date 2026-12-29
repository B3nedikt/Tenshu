import SwiftUI
import TenshuSdk

/// Home's "sign in again" notice, over the view model the Compose banner binds: commerce no longer
/// accepts this device's sign-in, and without one the storage plan is not renewed.
@MainActor
final class SignInEndedModel: ObservableObject {
    @Published var visible = false
    @Published var email = ""

    private let vm = ControlSurface.shared.signInEndedViewModel()

    func observe() async {
        for await state in vm.uiState {
            visible = state.visible
            email = state.email
        }
    }

    func dismiss() { vm.onDismiss() }
}

/// Where the notice leads. ⚠ Value navigation, for `StandalonePrompt`'s reason: the notice goes as soon
/// as the user is signed in, and a destination link in a row that goes would pop its own screen.
private struct SignInEndedRoute: Hashable {}

extension View {
    /// Registers the notice's destination. Apply to Home's list, outside any condition.
    func signInEndedDestination() -> some View {
        // ⚠ Through the flow, never `SignInView` directly (see `ServicesView`).
        navigationDestination(for: SignInEndedRoute.self) { _ in TurnOnSyncFlow() }
    }
}

struct SignInEndedSection: View {
    @ObservedObject var model: SignInEndedModel

    var body: some View {
        if model.visible {
            Section {
                NavigationLink(value: SignInEndedRoute()) {
                    Label {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Sign in again")
                            Text("Your sign-in as \(model.email) has ended. Sign in again to keep your storage plan up to date. If you deleted this account, you can dismiss this.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "person.badge.key")
                    }
                }
                Button("Dismiss") { model.dismiss() }
                    .font(.footnote)
            }
        }
    }
}
