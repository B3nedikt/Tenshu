import SwiftUI

/// The one forward-to-Control screen, shared by every first-party route-1 iOS app
/// (ADR 0022). Shown when no Control session is present.
///
/// These are first-party apps, so this is NOT a "connect to an external thing" pairing
/// flow — that framing belongs to the third-party EPC apps. It is "set up the Tenshu
/// platform on this device": either install Control from the App Store, or open the
/// installed-but-not-set-up Control to finish setup (genesis / join a realm). On return
/// the host re-checks the shared Keychain (scenePhase → active) and forwards into the
/// app. No QR and no SAS in the first-party path.
///
/// ⚠ The caller supplies `appName` + `purpose` rather than the view guessing: the copy
/// has to name what THIS app loses without Control ("keep your files encrypted and
/// synced" vs "record and sync your workouts"), and a generic sentence would be true of
/// nothing in particular.
///
/// ⚠⚠ Localisation: every sentence here must reach `Text` as a **literal** (a
/// `LocalizedStringKey`), never as a `String`. `Text(cond ? "a" : "b")` types the ternary as
/// `String` and renders it verbatim, which is how this screen stayed English under German.
/// Branch on `Text`, not on the string. `purpose` is a `LocalizedStringResource` for the same
/// reason: its translation lives in each host app's `Localizable.xcstrings` (this file is
/// compiled into every app target, so `.main` is the host's bundle), and the German template
/// takes it as a whole clause ("…, um %2$@.") — so a host's purpose is translated as an
/// infinitive clause ending in "zu …".
struct ConnectToControlView: View {
    /// The host app's display name, e.g. "Drive".
    let appName: String
    /// One clause completing "<appName> uses Tenshu Control to …", e.g.
    /// "keep your files end-to-end encrypted and synced across your devices". Pass a literal:
    /// it is the catalogue key the host app translates.
    let purpose: LocalizedStringResource
    /// Re-read provisioning after the user returns (host decides what that means).
    var onRecheck: () -> Void
    /// DEV_HARNESS-only affordance to fake provisioning. Nil = no dev row.
    var devStub: (() -> Void)? = nil
    /// `ios-standalone-first-launch.md` §4.4: set this phone up in the app itself, with no Control.
    /// Given, the screen is the first-run chooser (start here, or go to Control to join or restore);
    /// nil, it is the forward-to-Control screen alone.
    var setUpHere: (() async throws -> SetUpHereResult)? = nil

    @Environment(\.openURL) private var openURL
    @State private var controlMissing = false
    @State private var setUp: SetUpState = .idle

    /// The chooser's own state. Where it lands next is the host's recheck, on the bridge.
    private enum SetUpState: Equatable {
        case idle, running, waiting, locked, removing, failed
    }

    /// Control is missing AND we cannot offer the Store — the honest dead-end.
    /// ⚠ Distinguished from `controlMissing` alone so we never render a "Get" button
    /// that opens a broken page (see `Control.appStoreURL`).
    private var storeUnavailable: Bool { controlMissing && Control.appStoreURL == nil }

    var body: some View {
        if let setUpHere {
            chooser(setUpHere)
        } else {
            forwardToControl
        }
    }

    // MARK: - Layout

    /// Both screens' container: the content fills the height when it fits and scrolls when it does
    /// not (large Dynamic Type, a small phone in landscape). On iPad the column stays readable
    /// instead of stretching the button across the screen.
    private func page<Content: View>(@ViewBuilder _ content: @escaping () -> Content) -> some View {
        GeometryReader { geo in
            ScrollView {
                VStack(spacing: 20, content: content)
                    .padding()
                    .frame(maxWidth: 480, minHeight: geo.size.height)
                    .frame(maxWidth: .infinity)
            }
        }
    }

    // MARK: - The first-run chooser (§4.4)

    private func chooser(_ setUpHere: @escaping () async throws -> SetUpHereResult) -> some View {
        page {
            Spacer(minLength: 0)

            Image(systemName: "lock.shield")
                .font(.system(size: 64))
                .foregroundStyle(Color.accentColor)

            Text("Welcome to \(appName)")
                .font(.title.bold())
                .multilineTextAlignment(.center)

            Text("Your data stays end-to-end encrypted on this iPhone. Add Tenshu Control at any time to sync and back it up.")
                .font(.body)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)

            setUpStatus

            Button {
                run(setUpHere)
            } label: {
                Group {
                    if setUp == .running {
                        ProgressView()
                    } else {
                        Text("Start Using \(appName)")
                    }
                }
                .font(.headline)
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(setUp == .running)

            Spacer(minLength: 0)

            // ⚠⚠ Never removed once seen: a row that vanishes when tapped reads as a dead control
            // (guideline 2.1) or a hidden feature (5.6). With Control missing and no store link (its
            // App Store id unset) the button gives way to a line saying what it needs.
            VStack(spacing: 4) {
                Text("Already use Tenshu on another device, or have a recovery phrase?")
                    .font(.footnote)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.secondary)
                if storeUnavailable {
                    Text("That needs Tenshu Control, a free app, which isn’t on this iPhone yet.")
                        .font(.footnote)
                        .multilineTextAlignment(.center)
                        .foregroundStyle(.secondary)
                } else {
                    Button {
                        openControl()
                    } label: {
                        (controlMissing ? Text("Get Tenshu Control") : Text("Open Tenshu Control"))
                            .frame(minHeight: 44)
                            .contentShape(Rectangle())
                    }
                    .font(.footnote.weight(.semibold))
                    .disabled(setUp == .running)
                }
            }

            #if DEV_HARNESS
            if let devStub { devStubControls(devStub) }
            #endif
        }
    }

    /// One line for a setup that did not land. Each case its own literal (see the type's note).
    @ViewBuilder private var setUpStatus: some View {
        switch setUp {
        case .idle, .running:
            EmptyView()
        case .waiting:
            Label("Another Tenshu app is setting up this iPhone. Try again in a moment.", systemImage: "hourglass")
                .statusLine()
        case .locked:
            Label("Tenshu is locked on this iPhone. Unlock it in Tenshu Control.", systemImage: "lock")
                .statusLine()
        case .removing:
            Label("Tenshu is being removed from this iPhone. Finish in Tenshu Control.", systemImage: "trash")
                .statusLine()
        case .failed:
            Label("\(appName) couldn’t be set up. Try again.", systemImage: "exclamationmark.triangle")
                .statusLine()
        }
    }

    private func run(_ setUpHere: @escaping () async throws -> SetUpHereResult) {
        guard setUp != .running else { return }
        setUp = .running
        Task { @MainActor in
            let result: SetUpHereResult
            do {
                result = try await setUpHere()
            } catch {
                print("[standalone] \(appName): setup threw \(error)")
                setUp = .failed
                return
            }
            print("[standalone] \(appName): \(result.route)")
            switch result.route {
            case "ready":
                setUp = .idle
                onRecheck()
            case "wait":
                setUp = .waiting
            case "locked":
                setUp = .locked
            case "removing":
                setUp = .removing
            default:
                setUp = .failed
            }
        }
    }

    // MARK: - Forward to Control (ADR 0022)

    private var forwardToControl: some View {
        page {
            Spacer(minLength: 0)

            Image(systemName: "shield.lefthalf.filled")
                .font(.system(size: 64))
                .foregroundStyle(Color.accentColor)

            Text("Set Up Tenshu Control")
                .font(.title.bold())

            explanation
                .font(.body)
                .multilineTextAlignment(.center)
                .foregroundStyle(.secondary)

            if !storeUnavailable {
                Button {
                    openControl()
                } label: {
                    (controlMissing ? Text("Get Tenshu Control") : Text("Open Tenshu Control"))
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
            }

            if storeUnavailable {
                // Control is missing and there is no store link to it (its App Store id unset):
                // say so rather than offer a button that goes nowhere.
                Label("Tenshu Control isn’t installed on this iPhone.",
                      systemImage: "exclamationmark.triangle")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            } else if controlMissing {
                Label("Tenshu Control isn’t installed on this iPhone yet.",
                      systemImage: "arrow.down.app")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }

            Spacer(minLength: 0)

            #if DEV_HARNESS
            if let devStub { devStubControls(devStub) }
            #endif
        }
    }

    /// The body sentence. Two literals, one per state, so each is its own catalogue key.
    private var explanation: Text {
        let clause = String(localized: purpose)
        return controlMissing
            ? Text("\(appName) uses Tenshu Control to \(clause). Get Control from the App Store, then come back to \(appName).")
            : Text("\(appName) uses Tenshu Control to \(clause). Set it up on this iPhone to continue.")
    }

    private func openControl() {
        // Once we know Control isn't installed, the button becomes a straight App Store
        // hand-off — no point re-trying the deep link.
        if controlMissing {
            if let store = Control.appStoreURL { openURL(store) }
            return
        }
        openURL(Control.url) { accepted in
            // Not accepted → no Control build handles the scheme (not installed): flip to
            // the "Get Tenshu Control" / App Store variant.
            // Accepted → on return, scenePhase→active re-checks automatically.
            controlMissing = !accepted
        }
    }

    #if DEV_HARNESS
    /// Lets the forward-to-Control flow be exercised on a simulator with no Control build.
    /// Never compiled into a shipping scheme.
    private func devStubControls(_ stub: @escaping () -> Void) -> some View {
        VStack(spacing: 8) {
            Divider()
            Text("Developer")
                .font(.caption2.smallCaps())
                .foregroundStyle(.tertiary)
            Button("Simulate Control set-up") {
                stub()
                onRecheck()
            }
            .font(.footnote)
        }
        .padding(.bottom, 8)
    }
    #endif
}

private extension View {
    func statusLine() -> some View {
        self.font(.footnote)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
    }
}
