import SwiftUI

/// The two things Control owes a user whose phone a Tenshu app set up before Control was installed
/// (`ios-standalone-first-launch.md` §4.6, S4): back up the recovery phrase, and turn on sync.
///
/// ⚠ Armed once, by RG-1 (`ControlIosApp.probe`), on the launch where Control first meets an identity
/// it did not create: custody present, the App Group sentinel set by the app that created it, and
/// Control's own sentinel absent. RG-1 writes Control's own sentinel in the same breath, so a later
/// launch never arms them again.
///
/// Each row clears itself once the user has been to its screen and come back. *Hide* hides the section
/// and drops the sync row, but ⚠⚠ never the phrase: it is also the first step of turning on sync
/// (`TurnOnSyncFlow`, §4.4 v0.10), and hiding a Home section must not skip it. Forgetting this device
/// clears everything (`reset`: a new identity after it never owes these). Stored in Control's own
/// `UserDefaults`, so they go with Control and never touch the realm.
@MainActor
final class StandalonePrompts: ObservableObject {
    static let shared = StandalonePrompts()

    private static let phraseKey = "app.tenshu.control.standalone.promptPhrase"
    private static let syncKey = "app.tenshu.control.standalone.promptSync"
    private static let hiddenKey = "app.tenshu.control.standalone.promptsHidden"
    private static let acknowledgedKey = "app.tenshu.control.phraseAcknowledged"

    @Published private(set) var phrase = UserDefaults.standard.bool(forKey: phraseKey)
    @Published private(set) var sync = UserDefaults.standard.bool(forKey: syncKey)
    @Published private(set) var hidden = UserDefaults.standard.bool(forKey: hiddenKey)
    /// The user has seen this identity's recovery phrase in Control. ⚠⚠ Turn on sync's phrase step
    /// (`TurnOnSyncFlow`) is owed until this is set, **independent of `arm()`**: RG-1 notices an app's
    /// realm only on Control's first launch over it, and a Control that already ran (left on Welcome,
    /// its process killed, then an app set the phone up) cold-launches into it unnoticed.
    @Published private(set) var phraseAcknowledged = UserDefaults.standard.bool(forKey: acknowledgedKey)

    /// Whether Home shows the section.
    var any: Bool { !hidden && (phrase || sync) }

    /// RG-1's adopt branch: a Tenshu app set this phone up.
    func arm() {
        set(phrase: true, sync: true, hidden: false)
    }

    func phraseSeen() {
        acknowledgePhrase()
        set(phrase: false, sync: sync, hidden: hidden)
    }
    /// The words were on screen: Control's own genesis (*I've saved it*), or a phrase screen above.
    func acknowledgePhrase() {
        phraseAcknowledged = true
        UserDefaults.standard.set(true, forKey: Self.acknowledgedKey)
    }
    func syncSeen() { set(phrase: phrase, sync: false, hidden: hidden) }
    /// *Hide*: the section goes; a phrase still owed stays owed for Turn on sync.
    func hide() { set(phrase: phrase, sync: false, hidden: true) }
    /// This identity is gone (Forget this device): nothing is owed any more.
    func reset() {
        phraseAcknowledged = false
        UserDefaults.standard.set(false, forKey: Self.acknowledgedKey)
        set(phrase: false, sync: false, hidden: false)
    }

    private func set(phrase: Bool, sync: Bool, hidden: Bool) {
        self.phrase = phrase
        self.sync = sync
        self.hidden = hidden
        UserDefaults.standard.set(phrase, forKey: Self.phraseKey)
        UserDefaults.standard.set(sync, forKey: Self.syncKey)
        UserDefaults.standard.set(hidden, forKey: Self.hiddenKey)
    }
}

/// Where a prompt row leads.
///
/// ⚠⚠ Value navigation, registered on Home's list (`.standalonePromptDestinations()`), never a
/// `NavigationLink(destination:)` inside the row: a row's flag clears once its screen has been seen,
/// and a destination link's pushed screen belongs to its row, so the row going would pop it.
/// Cleared on the way **back** (the screen's `onDisappear`): the phrase screen asks for re-auth
/// before it shows the words, so "it appeared" is not "it was seen".
enum StandalonePrompt: Hashable {
    case phrase, sync
}

extension View {
    /// Registers the prompts' destinations. Apply to Home's list, outside any condition.
    func standalonePromptDestinations() -> some View {
        navigationDestination(for: StandalonePrompt.self) { prompt in
            switch prompt {
            case .phrase:
                PhrasePromptScreen()
            case .sync:
                ServicesView()
                    .onDisappear { StandalonePrompts.shared.syncSeen() }
            }
        }
    }
}

/// The phrase row's screen. ⚠ Cleared on the way back, and only once the words were on screen: the
/// owed phrase is also Turn on sync's first step, so opening the row and backing out must not skip it.
private struct PhrasePromptScreen: View {
    @State private var seen = false

    var body: some View {
        RecoveryPhraseScreen(onSeen: { seen = true })
            .onDisappear { if seen { StandalonePrompts.shared.phraseSeen() } }
    }
}

/// The prompts, as Home's first section. Renders nothing once both are done or hidden.
struct StandalonePromptsSection: View {
    @ObservedObject private var prompts = StandalonePrompts.shared

    var body: some View {
        if prompts.any {
            Section {
                if prompts.phrase {
                    NavigationLink(value: StandalonePrompt.phrase) {
                        Label {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Back up your recovery phrase")
                                Text("Once sync is on, it’s how you get your data back if you lose this iPhone.")
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                            }
                        } icon: {
                            Image(systemName: "key.horizontal")
                        }
                    }
                }
                if prompts.sync {
                    NavigationLink(value: StandalonePrompt.sync) {
                        Label {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("Turn on sync")
                                Text("Back up this iPhone’s data and use it on your other devices.")
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                            }
                        } icon: {
                            Image(systemName: "arrow.triangle.2.circlepath.icloud")
                        }
                    }
                }
            } header: {
                HStack {
                    Text("Finish setting up")
                    Spacer()
                    Button("Hide") { prompts.hide() }
                        .font(.footnote)
                        .textCase(nil)
                }
            }
        }
    }
}
