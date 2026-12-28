import SwiftUI
import TenshuSdk

// The Shared destination (full-parity UI, step B — sharing cluster), bound to the real
// `SharedScreenViewModel`. Two tabs: *My shares* (outbound link shares + Mode-B shared folders) and
// *Shared with me* (inbound realms + quarantined pending grants to accept/decline). A REDEEMED-invite
// banner opens the contact-handshake completion prompt; the resumed-redemption rows (invitee side) are
// a deferred follow-up.
struct SharedView: View {
    /// *Show in Files* (`drive-shared-placements.md` §4.2): the host opens the Files tab at the
    /// folder a share was put in, handed here as that folder's path.
    var onShowInFiles: (String) -> Void

    @StateObject private var model = SharedModel()
    /// Whether the realm has a plan: without one the tab says why it is empty (`SyncAvailability`).
    @ObservedObject private var sync = SyncAvailability.shared
    /// Read once per appearance of the tab, as Settings reads it.
    private let controlInstalled = RealmStorageSurface.shared.canOpenControl()
    @State private var tab: SharedTab = .mine
    @State private var showRedeemSheet = false

    init(onShowInFiles: @escaping (String) -> Void = { _ in }) {
        self.onShowInFiles = onShowInFiles
    }

    var body: some View {
        VStack(spacing: 0) {
            Picker("", selection: $tab) {
                Text("My Shares").tag(SharedTab.mine)
                Text("Shared with Me").tag(SharedTab.theirs)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)

            List {
                if model.state.hasRedeemedInvites { redeemedBanner }
                if tab == .mine { myShares } else { sharedWithMe }
                if !sync.available { needsSyncNote }
            }
            .listStyle(.insetGrouped)
        }
        .navigationTitle("Shared")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button {
                    showRedeemSheet = true
                } label: {
                    Label("Redeem invite", systemImage: "qrcode.viewfinder")
                }
                .accessibilityIdentifier("shared-redeem")
            }
        }
        .task { await model.observe() }
        // SL-7: a closure or an erasure learnt while this screen is open shows without leaving it.
        .task { await model.watchShareAvailability() }
        .navigationDestination(for: SharedBrowseRoute.self) { route in
            SharedBrowseView(route: route)
        }
        .navigationDestination(for: SharedFileRoute.self) { route in
            SharedFileView(route: route)
        }
        .sheet(isPresented: $showRedeemSheet) {
            RedeemInviteSheet()
        }
        .sheet(isPresented: Binding(
            get: { model.state.showAcceptPicker },
            set: { if !$0 { model.dismissAcceptPicker() } }
        )) {
            AcceptFromContactSheet(contacts: model.state.grantableContacts) { fingerprint in
                model.acceptFromContact(fingerprint)
            }
        }
        .sheet(isPresented: Binding(
            get: { model.state.promptInviteId != nil },
            set: { if !$0 { model.dismissContactPrompt() } }
        )) {
            if let inviteId = model.state.promptInviteId {
                ContactPromptSheet(inviteId: inviteId)
            }
        }
        // §6.1. The buttons clear the state; a setter here could clear it before Leave's action reads it.
        .alert(
            leaveTitle,
            isPresented: Binding(get: { model.state.pendingLeave != nil }, set: { _ in })
        ) {
            Button("Leave", role: .destructive) { model.confirmLeave() }
            Button("Cancel", role: .cancel) { model.dismissLeave() }
        } message: {
            Text("It will be removed from your devices. You'd need a new invitation to get it back.")
        }
        // SL-7 (§7.2): the folder is gone at the relay. ⚠ Only this confirmation removes this device's copy.
        .alert(
            removeTitle,
            isPresented: Binding(get: { model.state.pendingRemoval != nil }, set: { _ in })
        ) {
            Button("Remove from this device", role: .destructive) { model.confirmRemoval() }
            Button("Cancel", role: .cancel) { model.dismissRemoval() }
        } message: {
            Text("The copy of this folder on this device will be deleted. Files you saved elsewhere are kept.")
        }
        // drive-shared-placements.md §4.2: right after accepting, the choice. *Not now* loses nothing:
        // the same choice stays on the folder's row. As with Leave, only the buttons answer.
        .alert(
            addToFilesTitle,
            isPresented: Binding(get: { model.state.addToDriveOffer != nil }, set: { _ in })
        ) {
            Button("Add to Files") {
                if let offer = model.state.addToDriveOffer { model.addToFiles(offer.realmId) }
            }
            Button("Not now", role: .cancel) { model.dismissAddToFilesOffer() }
        } message: {
            Text("It will appear in your files on all your devices, read-only. You can also add it later from Shared with me.")
        }
    }

    private var addToFilesTitle: Text {
        if let name = model.state.addToDriveOffer?.name { return Text("Add \(name) to your Files?") }
        return Text("Add this shared folder to your Files?")
    }

    private var removeTitle: Text {
        if let name = model.state.pendingRemoval?.name { return Text("Remove \(name) from this device?") }
        return Text("Remove this folder from this device?")
    }

    private var leaveTitle: Text {
        if let name = model.state.pendingLeave?.name { return Text("Leave \(name)?") }
        return Text("Leave this folder?")
    }

    /// Why this tab stays empty on a realm with no plan: shown, never left for the user to guess.
    @ViewBuilder private var needsSyncNote: some View {
        Section {
        } footer: {
            if controlInstalled {
                Text("Sharing needs sync, because the people you share with get the files from an encrypted copy kept on Tenshu's server. Open Tenshu Control and set up storage.")
            } else {
                Text("Sharing needs sync, because the people you share with get the files from an encrypted copy kept on Tenshu's server. Sync is optional and comes with Tenshu Control, a free app.")
            }
        }
    }

    // A redeemed invite is waiting for the inviter to confirm (handshake §2.3).
    @ViewBuilder private var redeemedBanner: some View {
        Section {
            Button {
                model.showContactPrompt()
            } label: {
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Someone redeemed your invite")
                        Text("Tap to confirm and connect").font(.caption).foregroundStyle(.secondary)
                    }
                } icon: {
                    Image(systemName: "person.crop.circle.badge.questionmark")
                }
            }
        }
    }

    @ViewBuilder private var myShares: some View {
        if model.state.myShares.isEmpty && model.state.sharedFolders.isEmpty {
            Text("You haven't shared anything yet.").foregroundStyle(.secondary)
        } else {
            if model.state.revokeFailed {
                Section {
                    Text("Couldn't revoke this link, so it may still work. Check your connection and try again.")
                        .font(.caption)
                        .foregroundStyle(.red)
                        .accessibilityIdentifier("share-revoke-failed")
                }
            }
            if !model.state.myShares.isEmpty {
                Section("Links") {
                    ForEach(model.state.myShares, id: \.shareId) { row in
                        HStack(spacing: 8) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(row.fileName)
                                // Was `revoked ? "Revoked" : "Active"` — dead copy: the repo's
                                // `shares()` flow already filters revoked rows out
                                // (`TenshuFilesRepository.shares()`), so the row could never
                                // render "Revoked". Show the path instead, matching Android.
                                Text(row.filePath).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer(minLength: 0)
                            shareOverflowButton(row)
                        }
                        .contextMenu { shareMenu(row) }
                        // Retained as the accelerator for the destructive action only.
                        .swipeActions {
                            Button("Revoke", role: .destructive) { model.revokeShare(row.shareId) }
                        }
                    }
                }
            }
            if !model.state.sharedFolders.isEmpty {
                Section("Shared folders") {
                    ForEach(model.state.sharedFolders, id: \.sharedRealmId) { folder in
                        Label(folder.name, systemImage: "folder.fill.badge.person.crop")
                    }
                }
            }
        }
    }

    // The action set for one outbound link share — Android's `MyShareRowItem` button pair
    // (`my_shares_copy_id` / `my_shares_revoke`), rendered by both the visible overflow menu
    // and the context menu. Copy ID hands out the FRAGMENT-LESS URL: the `#k=` secret is not
    // persisted (A11), so a listed share can be identified but never re-shared from here.
    @ViewBuilder
    private func shareMenu(_ row: MyShareRow) -> some View {
        Button {
            UIPasteboard.general.string = ShareLinkUrl.companion.pathOnly(shareId: row.shareId)
        } label: {
            Label("Copy ID", systemImage: "doc.on.doc")
        }

        Divider()

        Button(role: .destructive) {
            model.revokeShare(row.shareId)
        } label: {
            Label("Revoke", systemImage: "trash")
        }
    }

    // Visible twin of the context menu — see `FilesView.overflowButton` for why the actions
    // are not left to long-press alone.
    @ViewBuilder
    private func shareOverflowButton(_ row: MyShareRow) -> some View {
        Menu {
            shareMenu(row)
        } label: {
            Image(systemName: "ellipsis")
                .foregroundStyle(.secondary)
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.borderless)
        .accessibilityIdentifier("share-overflow")
        .accessibilityLabel("Actions for \(row.fileName)")
    }

    @ViewBuilder private var sharedWithMe: some View {
        // ⚠ Says what happened on this device, and never that the files are gone everywhere.
        ForEach(model.state.endedShares, id: \.realmId) { ended in
            Section {
                VStack(alignment: .leading, spacing: 8) {
                    endedNotice(ended)
                    Button("OK") { model.dismissEndedShare(ended.realmId) }
                        .accessibilityIdentifier("shared-ended-dismiss")
                }
                .padding(.vertical, 4)
            }
        }

        if !model.state.pendingGrants.isEmpty {
            Section("Pending") {
                ForEach(model.state.pendingGrants, id: \.fingerprint) { card in
                    VStack(alignment: .leading, spacing: 8) {
                        Text(card.grantorName.isEmpty ? "Someone shared a folder with you" : "\(card.grantorName) shared a folder with you")
                        HStack {
                            Button("Accept") { model.acceptPending(card.fingerprint) }
                                .buttonStyle(.borderedProminent)
                            Button("Decline", role: .destructive) { model.declinePending(card.fingerprint) }
                                .buttonStyle(.bordered)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }

        Section("Shared with me") {
            if model.state.sharedWithMe.isEmpty {
                Text("Nothing shared with you yet.").foregroundStyle(.secondary)
            } else {
                ForEach(model.state.sharedWithMe, id: \.sharedRealmId) { realm in
                    if DriveShareSurface.shared.shareUnavailable(state: model.state, realmId: realm.sharedRealmId) {
                        // SL-7 (§7.2): the owner's account closed and the folder is gone. Its copy stays until removed.
                        VStack(alignment: .leading, spacing: 8) {
                            if let name = realm.name {
                                Text("\(name) is no longer available")
                            } else {
                                Text("This folder is no longer available")
                            }
                            Button("Remove from this device", role: .destructive) {
                                model.requestRemoval(realm.sharedRealmId)
                            }
                            .disabled(model.state.removingRealmId == realm.sharedRealmId)
                        }
                        .padding(.vertical, 4)
                    } else {
                    NavigationLink(value: SharedBrowseRoute(
                        realmId: realm.sharedRealmId,
                        parentFileId: DriveShareSurface.shared.sharedRootParentId,
                        title: realm.name ?? String(localized: "Shared folder")
                    )) {
                        VStack(alignment: .leading, spacing: 2) {
                            if let name = realm.name {
                                Label(name, systemImage: "folder.fill.badge.person.crop")
                            } else {
                                Label("Shared folder", systemImage: "folder.fill.badge.person.crop")
                            }
                            // SL-7 (§7.2): the date comes from a closure record Control verified.
                            if let date = DriveShareSurface.shared.shareClosingLabel(state: model.state, realmId: realm.sharedRealmId) {
                                Text("This folder will stop being available on \(date).")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    // §6.1: a member can always leave. Not `role: .destructive`, which animates the row away
                    // before the confirmation has been answered.
                    .swipeActions {
                        Button("Leave") { model.requestLeave(realm.sharedRealmId) }
                            .tint(.red)
                    }
                    .contextMenu {
                        Button("Leave", role: .destructive) { model.requestLeave(realm.sharedRealmId) }
                    }
                    .disabled(model.state.leavingRealmId == realm.sharedRealmId)
                    placementActions(realm)
                    }
                }
            }
        }

        Section {
            Button {
                model.showAcceptPicker()
            } label: {
                Label("Accept from a contact", systemImage: "tray.and.arrow.down")
            }
        }

        if let message = model.state.acceptMessage {
            Section { Text("Nothing shared from \(message) yet.").font(.caption).foregroundStyle(.secondary) }
        }
        if let error = model.state.leaveError {
            Section { Text("Couldn't leave the folder: \(error)").font(.caption).foregroundStyle(.red) }
        }
        if let error = model.state.removeError {
            Section { Text("Couldn't remove the folder: \(error)").font(.caption).foregroundStyle(.red) }
        }
        if let key = model.state.placementError {
            Section {
                // Tapping it is the acknowledgement; the next placement change clears it too.
                Button {
                    model.placementErrorShown()
                } label: {
                    Text("Couldn't change your Files: \(DriveShareSurface.shared.placementErrorLabel(key: key))")
                        .font(.caption)
                        .foregroundStyle(.red)
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("shared-placement-error")
            }
        }
    }

    // drive-shared-placements.md §4.2: the choice the accept alert offered, for as long as the share
    // lasts. Its own list row under the folder's: buttons inside the row's `NavigationLink` would be
    // taken by the link. ⚠ Unknown placements offer nothing: *Add* on a share already added would
    // place it twice.
    @ViewBuilder
    private func placementActions(_ realm: InboundSharedRealm) -> some View {
        if realm.placementKnown {
            let busy = model.state.placingRealmIds.contains(realm.sharedRealmId)
            let placing = busy || model.state.addWhenNamed.contains(realm.sharedRealmId)
            HStack(spacing: 16) {
                if placing {
                    Text("Adding to Files…").font(.caption).foregroundStyle(.secondary)
                } else if let placement = realm.placement {
                    Button("Show in Files") { onShowInFiles(placement.parentPath) }
                        .accessibilityIdentifier("shared-show-in-files")
                    Button("Remove from Files") { model.removeFromFiles(realm.sharedRealmId) }
                        .disabled(busy)
                        .accessibilityIdentifier("shared-remove-from-files")
                } else {
                    Button("Add to Files") { model.addToFiles(realm.sharedRealmId) }
                        .disabled(busy)
                        .accessibilityIdentifier("shared-add-to-files")
                }
            }
            .font(.subheadline)
            // Two buttons in one row: without it the row is one tap target that fires both.
            .buttonStyle(.borderless)
            .listRowSeparator(.hidden, edges: .top)
        }
    }

    // ⚠ Says what happened on this device, and never that the files are gone everywhere.
    @ViewBuilder private func endedNotice(_ ended: EndedShareModel) -> some View {
        let name = DriveShareSurface.shared.endedShareName(share: ended)
        if DriveShareSurface.shared.endedShareWasStopped(share: ended) {
            if let name {
                Text("\(name) is no longer shared with you. Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
            } else {
                Text("This folder is no longer shared with you. Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
            }
        } else if DriveShareSurface.shared.endedShareWasLeft(share: ended) {
            if let name {
                Text("You left \(name). Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
            } else {
                Text("You left this folder. Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
            }
        } else if let name {
            Text("You no longer have access to \(name). Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
        } else {
            Text("You no longer have access to this folder. Tenshu removed its copy from this device. Files you saved elsewhere aren't affected.")
        }
    }
}

enum SharedTab { case mine, theirs }

// Accept-a-grant picker (GR-4): pick a connected contact to pull a waiting grant from.
struct AcceptFromContactSheet: View {
    let contacts: [ContactModel]
    var onAccept: (String) -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if contacts.isEmpty {
                    Text("No connected contacts yet.").foregroundStyle(.secondary)
                } else {
                    ForEach(contacts, id: \.personId) { contact in
                        Button {
                            onAccept(contact.fingerprint)
                            dismiss()
                        } label: {
                            Label(contact.displayName, systemImage: "person.crop.circle")
                        }
                    }
                }
            }
            .navigationTitle("Accept a Folder")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
            }
        }
    }
}

@MainActor
final class SharedModel: ObservableObject {
    @Published var state: SharedScreenUiState

    private let vm: SharedScreenViewModel

    init() {
        let vm = DriveShareSurface.shared.sharedWithMe()
        self.vm = vm
        self.state = vm.uiState.value
    }

    func observe() async {
        for await s in vm.uiState { state = s }
    }

    func watchShareAvailability() async {
        try? await vm.watchShareAvailability()
    }

    func revokeShare(_ shareId: String) { vm.onRevokeShareClicked(shareId: shareId) }
    func acceptPending(_ fingerprint: String) { vm.onAcceptPendingGrant(grantorFingerprint: fingerprint) }
    func declinePending(_ fingerprint: String) { vm.onDeclinePendingGrant(grantorFingerprint: fingerprint) }
    func showAcceptPicker() { vm.onAcceptFromContactClicked() }
    func dismissAcceptPicker() { vm.onAcceptPickerDismissed() }
    func acceptFromContact(_ fingerprint: String) { vm.onAcceptFromContact(grantorFingerprint: fingerprint) }
    func showContactPrompt() { vm.onContactPromptBannerClicked() }
    func dismissContactPrompt() { vm.onContactPromptDismissed() }
    func dismissEndedShare(_ realmId: String) { vm.onEndedShareDismissed(realmId: realmId) }
    func requestLeave(_ realmId: String) { vm.onLeaveRequested(realmId: realmId) }
    func confirmLeave() { vm.onLeaveConfirmed() }
    func dismissLeave() { vm.onLeaveDismissed() }
    func requestRemoval(_ realmId: String) { vm.onRemoveFromDeviceRequested(realmId: realmId) }
    func confirmRemoval() { vm.onRemoveFromDeviceConfirmed() }
    func dismissRemoval() { vm.onRemoveFromDeviceDismissed() }
    func addToFiles(_ realmId: String) { vm.onAddToMyDrive(realmId: realmId) }
    func dismissAddToFilesOffer() { vm.onAddToDriveOfferDismissed() }
    func removeFromFiles(_ realmId: String) { vm.onRemoveFromMyDrive(realmId: realmId) }
    func placementErrorShown() { vm.onPlacementErrorShown() }
}
