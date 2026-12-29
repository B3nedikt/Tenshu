import SwiftUI
import TenshuSdk

// The Storage page's **Delete account** flow. It binds the SHARED `AccountDeletionViewModel` through
// `ControlSurface.accountDeletionViewModel()`, so the iPhone demands what Android and desktop demand:
// a code mailed to the account's address, an explicit acknowledgement, then the destructive button.
//
// ⚠⚠ The code is not ceremony: a session lives on a device anyone holding it can tap, and deletion
// cannot be undone, so the person deleting has to hold the inbox. No one-tap delete, by design.
// ⚠ An Apple subscription outlives the account: only its buyer can cancel it, in the App Store. The
// screen says so before the deletion and again after it.
@MainActor
final class AccountDeletionModel: ObservableObject {
    @Published var step = "explain"
    @Published var email: String? = nil
    @Published var busy = false
    @Published var resent = false
    @Published var canConfirm = false
    @Published var errorKey: String? = nil
    @Published var errorText: String? = nil
    @Published var sharedFolders = "left"

    // Field state is owned here and forwarded to the view model; observe() never writes it back,
    // which would fight the cursor on every keystroke.
    @Published var code = ""
    @Published var acknowledged = false

    private let vm: AccountDeletionViewModel?

    init() { vm = ControlSurface.shared.accountDeletionViewModel() }

    /// A fixed state for the DEBUG preview route; touches no account.
    init(previewStep: String) {
        vm = nil
        step = previewStep
        email = "you@example.com"
    }

    func observe() async {
        guard let vm else { return }
        for await state in vm.uiState {
            step = ControlSurface.shared.accountDeletionStepKey(state: state)
            email = state.email
            busy = state.busy
            resent = state.resent
            canConfirm = state.canConfirm
            errorKey = ControlSurface.shared.accountDeletionErrorKey(state: state)
            errorText = ControlSurface.shared.accountDeletionErrorText(state: state)
            sharedFolders = ControlSurface.shared.accountDeletionSharedFoldersKey(state: state)
            // The view model clears the code after a new one was sent, and after the deletion.
            if state.code.isEmpty, !code.isEmpty { code = "" }
        }
    }

    func sendCode() { vm?.onSendCode() }
    func confirm() { vm?.onConfirm() }

    func setCode(_ value: String) {
        code = String(value.filter(\.isNumber).prefix(6))
        vm?.onCodeChange(value: code)
    }

    func setAcknowledged(_ value: Bool) {
        acknowledged = value
        vm?.onAcknowledgedChange(value: value)
    }
}

struct AccountDeletionView: View {
    @StateObject private var model: AccountDeletionModel
    @FocusState private var codeFocused: Bool
    @Environment(\.dismiss) private var dismiss

    init() { _model = StateObject(wrappedValue: AccountDeletionModel()) }
    init(previewStep: String) { _model = StateObject(wrappedValue: AccountDeletionModel(previewStep: previewStep)) }

    var body: some View {
        List {
            switch model.step {
            case "explain": explain
            case "code": enterCode
            case "deleted": deleted
            default: EmptyView()
            }
        }
        .navigationTitle(AccountDeletionStrings.title)
        .navigationBarTitleDisplayMode(.inline)
        // ⚠ No way back while a request is in flight, and none after the deletion but "Done": the
        // account is already gone, and the leave pass for shared folders must not be abandoned half-way.
        .navigationBarBackButtonHidden(model.busy || model.step == "deleted")
        .task { await model.observe() }
        .onChange(of: model.step) { step in codeFocused = step == "code" }
    }

    // MARK: - What is deleted

    @ViewBuilder private var explain: some View {
        Section {
            Text(AccountDeletionStrings.heading).font(.headline)
            note(AccountDeletionStrings.deletedNow)
            note(AccountDeletionStrings.subscriptions)
            note(AccountDeletionStrings.apple)
            note(AccountDeletionStrings.syncedData)
            note(AccountDeletionStrings.sharedWithYou)
            note(AccountDeletionStrings.sharedByYou)
            note(AccountDeletionStrings.kept)
            note(AccountDeletionStrings.devices)
            Text(AccountDeletionStrings.permanent).font(.subheadline.weight(.semibold))
        }
        Section {
            errorLine
            Button(model.busy ? AccountDeletionStrings.sending : AccountDeletionStrings.sendCode) { model.sendCode() }
                .disabled(model.busy)
            Button(AccountDeletionStrings.cancel, role: .cancel) { dismiss() }
                .disabled(model.busy)
        } footer: {
            Text(AccountDeletionStrings.webHint)
        }
    }

    // MARK: - The mailed code

    @ViewBuilder private var enterCode: some View {
        Section {
            Text(sentLine)
                .font(.subheadline)
                .foregroundStyle(.secondary)
            TextField(AccountDeletionStrings.codeLabel, text: Binding(
                get: { model.code },
                set: { model.setCode($0) }))
                // Lets iOS offer the code from the Mail banner.
                .textContentType(.oneTimeCode)
                .keyboardType(.numberPad)
                .font(.system(size: 20, design: .monospaced))
                .focused($codeFocused)
            Toggle(isOn: Binding(
                get: { model.acknowledged },
                set: { model.setAcknowledged($0) })) {
                Text(AccountDeletionStrings.acknowledge).font(.subheadline)
            }
        }
        Section {
            errorLine
            // Gated in the view model too: it refuses a short code or a missing acknowledgement.
            Button(model.busy ? AccountDeletionStrings.busy : AccountDeletionStrings.confirm, role: .destructive) {
                model.confirm()
            }
            .disabled(!model.canConfirm)
            Button(AccountDeletionStrings.resend) { model.sendCode() }
                .disabled(model.busy)
            Button(AccountDeletionStrings.cancel, role: .cancel) { dismiss() }
                .disabled(model.busy)
        }
    }

    private var sentLine: String {
        guard let email = model.email else { return AccountDeletionStrings.codeSentGeneric }
        return String(format: model.resent ? AccountDeletionStrings.codeResent : AccountDeletionStrings.codeSent, email)
    }

    // MARK: - Done

    @ViewBuilder private var deleted: some View {
        Section {
            Text(AccountDeletionStrings.doneHeading).font(.headline)
            note(AccountDeletionStrings.doneBody)
            switch model.sharedFolders {
            case "someNotLeft": note(AccountDeletionStrings.sharedNotLeft)
            case "notChecked": note(AccountDeletionStrings.sharedNotChecked)
            default: EmptyView()
            }
            // Again here: this is the one charge the deletion did not stop.
            note(AccountDeletionStrings.apple)
        }
        Section {
            Button(AccountDeletionStrings.doneClose) { dismiss() }
        }
    }

    private func note(_ text: String) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(.secondary)
    }

    @ViewBuilder private var errorLine: some View {
        if let text = errorMessage {
            Text(text)
                .font(.subheadline)
                .foregroundStyle(.red)
        }
    }

    private var errorMessage: String? {
        switch model.errorKey {
        case nil: return nil
        case "code": return AccountDeletionStrings.errorCode
        case "signIn": return AccountDeletionStrings.errorSignIn
        case "signedOut": return AccountDeletionStrings.errorSignedOut
        case "message": return model.errorText ?? AccountDeletionStrings.errorUnavailable
        default: return AccountDeletionStrings.errorUnavailable
        }
    }
}

// Mirrors the CMP `account_deletion_*` resources (control-shared strings.xml), German in
// `Resources/Localizable.xcstrings`. ⚠ Through `String(localized:)` (`NSLocalizedString` for a
// format): the views show these through `Text(String)`, which is verbatim.
enum AccountDeletionStrings {
    static let title = String(localized: "Delete account")
    static let heading = String(localized: "Delete your Tenshu account?")
    static let deletedNow = String(localized: "Deleted straight away: your Tenshu account, its email address and its sign-in sessions. Every device signed in with the account is signed out of Tenshu's storage service.")
    static let subscriptions = String(localized: "Subscriptions bought on the web or in the Google Play store are cancelled immediately, so you are not charged again. The rest of the current billing period is forfeited, not refunded.")
    static let apple = String(localized: "A subscription bought through Apple's App Store can only be cancelled by you, in your Apple ID settings. Deleting your account does not cancel it.")
    static let syncedData = String(localized: "Your synced data on Tenshu's servers is end-to-end encrypted, so Tenshu cannot read it. When you delete your account, it is scheduled for permanent deletion after a 30-day grace period; once deleted, it cannot be recovered, not even by Tenshu. If you sign in again from this device within those 30 days, your files are kept.")
    static let sharedWithYou = String(localized: "Folders other people share with you: you leave them, and their copies are removed from this device. The people who shared them keep their folders.")
    static let sharedByYou = String(localized: "Folders you share with other people: they can still open them during the 30-day grace period, but soon no longer add to them, and after it they are deleted. If you sign in again from this device within those 30 days, they are kept.")
    static let kept = String(localized: "Kept: your invoices and the record that you accepted the terms. The law requires us to keep them for a fixed period (about 10 years). They no longer contain your email address.")
    static let devices = String(localized: "Not touched: your own files on your devices, such as files you downloaded or kept offline. Removing the apps removes that.")
    static let permanent = String(localized: "Deleting your account is permanent and cannot be undone.")
    static let sendCode = String(localized: "Email me a code to confirm")
    static let sending = String(localized: "Sending…")
    static let codeSent = NSLocalizedString("We've sent a code to %@. Enter it to delete the account.", comment: "Control Delete account")
    static let codeResent = NSLocalizedString("We've sent a new code to %@.", comment: "Control Delete account")
    static let codeSentGeneric = String(localized: "We've sent a code to your account's email address. Enter it to delete the account.")
    static let codeLabel = String(localized: "6-digit code")
    static let acknowledge = String(localized: "I understand that deleting my account is permanent and cannot be undone.")
    static let confirm = String(localized: "Delete my account")
    static let busy = String(localized: "Deleting…")
    static let resend = String(localized: "Send a new code")
    static let cancel = String(localized: "Cancel")
    static let doneHeading = String(localized: "Your account has been deleted.")
    static let doneBody = String(localized: "This device is signed out. Your account and email address have been erased. Synced data on our servers is scheduled for deletion after a 30-day grace period.")
    static let sharedNotLeft = String(localized: "Some folders shared with you could not be left from this device. The people who shared them may still list you until they remove you.")
    static let sharedNotChecked = String(localized: "This device could not check which shared folders you had joined, so it may not have left them. Anyone who shared a folder with you may still list you until they remove you.")
    static let doneClose = String(localized: "Done")
    static let errorCode = String(localized: "That code didn't work. Check it and try again, or send a new code.")
    static let errorSignIn = String(localized: "This device is no longer signed in to the account. Sign in again, or delete it at tenshu.app/account/delete.")
    static let errorUnavailable = String(localized: "Account deletion isn't available in this build. You can delete your account at tenshu.app/account/delete.")
    static let webHint = String(localized: "You can also delete your account without the app, at tenshu.app/account/delete.")
    static let errorSignedOut = String(localized: "This device is signed out. If you just deleted your account, the deletion went through.")
}
