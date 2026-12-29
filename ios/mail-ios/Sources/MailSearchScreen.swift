import SwiftUI
import TenshuSdk

/// What a mailbox shows while its search field is in use (`MailSearchViewModel`): this device's
/// recent searches until something is typed, then filter chips and the matches from all mail.
/// Every term must occur somewhere in a message; nothing is sent anywhere.
struct MailSearchContent: View {
    @ObservedObject var search: SearchModel
    let userFolders: [MailLabelInfo]
    /// Runs a recent search again: the field takes its text.
    let runAgain: (String) -> Void
    let open: (MailSearchResult) -> Void

    var body: some View {
        List {
            if let state = search.state {
                if state.active {
                    filters(state)
                    results(state)
                } else {
                    recent(state)
                }
            }
        }
        .listStyle(.plain)
    }

    // MARK: recent searches

    @ViewBuilder private func recent(_ state: MailSearchUiState) -> some View {
        if !state.recent.isEmpty {
            Section {
                ForEach(state.recent, id: \.self) { query in
                    Button { runAgain(query) } label: {
                        Label(query, systemImage: "clock.arrow.circlepath")
                            .foregroundStyle(.primary)
                    }
                    .swipeActions {
                        Button(role: .destructive) { search.viewModel.forgetRecent(query: query) } label: {
                            Label("Remove", systemImage: "trash")
                        }
                    }
                }
            } header: {
                HStack {
                    Text("Recent Searches")
                    Spacer()
                    Button("Clear") { search.viewModel.clearRecent() }
                        .font(.subheadline)
                        .textCase(nil)
                }
            } footer: {
                Text("Kept on this device only.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .listRowSeparator(.hidden)
            }
        }
    }

    // MARK: filters

    private func filters(_ state: MailSearchUiState) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(MailSurface.shared.searchFilters, id: \.self) { name in
                    MailFilterChip(
                        title: Self.title(name),
                        symbol: Self.symbol(name),
                        on: MailSurface.shared.isSearchFilterOn(state: state, name: name)
                    ) {
                        MailSurface.shared.toggleSearchFilter(search: search.viewModel, name: name)
                    }
                }
            }
            .padding(.horizontal)
            .padding(.vertical, 6)
        }
        .listRowInsets(EdgeInsets())
        .listRowSeparator(.hidden)
    }

    private static func title(_ name: String) -> String {
        switch name {
        case "UNREAD": return String(localized: "Unread")
        case "STARRED": return String(localized: "Starred")
        case "ATTACHMENT": return String(localized: "Has Attachment")
        default: return name
        }
    }

    private static func symbol(_ name: String) -> String {
        switch name {
        case "UNREAD": return "envelope.badge"
        case "STARRED": return "star"
        case "ATTACHMENT": return "paperclip"
        default: return "line.3.horizontal.decrease"
        }
    }

    // MARK: results

    @ViewBuilder private func results(_ state: MailSearchUiState) -> some View {
        if state.results.isEmpty && state.phase == .searching {
            Text("Searching…").foregroundStyle(.secondary)
        } else if state.results.isEmpty && state.phase == .answered {
            Text("No messages match").foregroundStyle(.secondary)
        } else {
            ForEach(state.results, id: \.conversation.key) { result in
                Button { open(result) } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        MailConversationRow(row: result.conversation)
                        Text(MailWords.folder(result.folder, userFolders: userFolders))
                            .font(.caption2).foregroundStyle(.secondary)
                    }
                }
                .buttonStyle(.plain)
            }
        }
    }
}

/// A filter that narrows the matches; filled while it is on.
struct MailFilterChip: View {
    let title: String
    let symbol: String
    let on: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Label(title, systemImage: on ? "checkmark" : symbol)
                .font(.subheadline)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .foregroundStyle(on ? Color.white : Color.primary)
                .background(Capsule().fill(on ? Color.accentColor : Color(uiColor: .secondarySystemFill)))
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}
