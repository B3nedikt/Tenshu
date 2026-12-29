import SwiftUI
import TenshuSdk

// The Automations tab (home-and-mia-apps.md §5): the rule list with a human-readable summary line
// (trigger · first action), an enable switch per row, and create / edit / delete through
// `AutomationEditorView`. Bound to `AutomationsViewModel` via `HomeSurface`.
//
// ⚠⚠ Automations never RUN on an iPhone (`RoutineExecution.NEVER`, routines-engine.md RE-D13), so
// there is no "run now" here, and the list and the editor both say where they do run.
//
// ⚠ An automation needs an action, and every action the engine runs today targets a device or
// another automation (`AutomationProgramMapper.unsupportedReason`). On a realm with no devices the
// editor opens and says so; it cannot save. Do not paper over that with a sample device.
struct AutomationsView: View {
    @StateObject private var model = AutomationsModel()
    @State private var editing: EditorTarget?
    @State private var deleting: Automation?

    var body: some View {
        Group {
            if let state = model.state, state.loaded {
                if state.automations.isEmpty {
                    VStack(spacing: 16) {
                        HomeEmptyState(
                            symbol: "sparkles",
                            title: "No automations yet",
                            message: "An automation switches your devices at a time of day. Tap New automation to set one up. Automations run on your Tenshu Hub, or on a computer or Android phone with Tenshu Control, not on this iPhone."
                        )
                        .frame(maxHeight: 280)
                        Button("New automation") { editing = .new }
                            .buttonStyle(.borderedProminent)
                        Spacer()
                    }
                } else {
                    List {
                        Section {
                            ForEach(state.automations, id: \.id) { automation in
                                AutomationRow(
                                    automation: automation,
                                    summary: model.summary(automation),
                                    onEdit: { editing = .existing(automation.id) },
                                    onSetEnabled: { model.setEnabled(automation, $0) }
                                )
                                .swipeActions {
                                    Button("Delete", role: .destructive) { deleting = automation }
                                }
                            }
                        } footer: {
                            Text("Automations run on your Tenshu Hub, or on a computer or Android phone with Tenshu Control, not on this iPhone.")
                        }
                    }
                }
            } else {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .navigationTitle("Automations")
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Button { editing = .new } label: { Label("New automation", systemImage: "plus") }
            }
        }
        .sheet(item: $editing) { target in
            AutomationEditorView(automationId: target.automationId, onDelete: { id in model.remove(id) })
        }
        .confirmationDialog("Delete automation", isPresented: deletingBinding, titleVisibility: .visible, presenting: deleting) { automation in
            Button("Delete", role: .destructive) { model.remove(automation.id) }
            Button("Cancel", role: .cancel) {}
        } message: { automation in
            Text("\u{201C}\(automation.name)\u{201D} is removed from all your devices and stops running.")
        }
        .alert("That did not work", isPresented: failedBinding) {
            Button("OK") { model.dismissFailure() }
        } message: {
            Text("The change could not be saved. Try again.")
        }
        .task { await model.observe() }
    }

    private var deletingBinding: Binding<Bool> {
        Binding(get: { deleting != nil }, set: { if !$0 { deleting = nil } })
    }

    private var failedBinding: Binding<Bool> {
        Binding(get: { model.state?.writeFailed == true }, set: { if !$0 { model.dismissFailure() } })
    }
}

/// What the editor sheet is open on.
enum EditorTarget: Identifiable {
    case new
    case existing(String)

    var automationId: String? {
        if case let .existing(id) = self { return id }
        return nil
    }

    var id: String { automationId ?? "" }
}

private struct AutomationRow: View {
    let automation: Automation
    let summary: String
    let onEdit: () -> Void
    let onSetEnabled: (Bool) -> Void

    var body: some View {
        HStack(spacing: 12) {
            Button(action: onEdit) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(automation.name).font(.body.weight(.medium))
                    Text(summary).font(.caption).foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Edit")
            // The synced `enabled` field. It moves when the write lands, so a refused change
            // snaps back instead of showing a state nothing stored.
            Toggle("On", isOn: Binding(get: { automation.enabled }, set: onSetEnabled))
                .labelsHidden()
                .accessibilityLabel(automation.name)
        }
        .padding(.vertical, 2)
    }
}

@MainActor
final class AutomationsModel: ObservableObject {
    @Published var state: AutomationsUiState?
    private let vm = HomeSurface.shared.automationsViewModel()

    func observe() async { for await v in vm.uiState { state = v } }

    func setEnabled(_ automation: Automation, _ enabled: Bool) {
        vm.setEnabled(automationId: automation.id, enabled: enabled)
    }

    func remove(_ automationId: String) { vm.removeAutomation(automationId: automationId) }

    func dismissFailure() { vm.dismissWriteFailure() }

    /// "At 22:30 · Turn on Sofa lamp": trigger, then the first action.
    func summary(_ automation: Automation) -> String {
        let text = AutomationText(
            deviceName: { [vm] id in vm.deviceName(deviceId: id) },
            automationName: { [weak self] id in self?.state?.automations.first { $0.id == id }?.name }
        )
        var parts = [text.trigger(automation.trigger)]
        if let action = automation.actions.first {
            parts.append(text.action(action))
        }
        return parts.joined(separator: " · ")
    }
}

/// The sentences an automation is described with, in the list and in the editor: the Swift twin of
/// the shared Compose summary layer (`AutomationSummaries.kt`).
struct AutomationText {
    let deviceName: (String) -> String?
    let automationName: (String) -> String?

    private func device(_ id: String) -> String {
        deviceName(id) ?? String(localized: "Unknown device")
    }

    func trigger(_ trigger: Trigger) -> String {
        switch trigger {
        case let schedule as TriggerSchedule:
            return String(localized: "At \(AutomationModelKt.formatMinutesOfDay(minutesOfDay: schedule.minutesOfDay))")
        case let sun as TriggerSun:
            let minutes = Int(abs(sun.offsetMinutes))
            switch (sun.event == .sunrise, sun.offsetMinutes) {
            case (true, 0): return String(localized: "At sunrise")
            case (false, 0): return String(localized: "At sunset")
            case (true, ..<0): return String(localized: "\(minutes) min before sunrise")
            case (false, ..<0): return String(localized: "\(minutes) min before sunset")
            case (true, _): return String(localized: "\(minutes) min after sunrise")
            case (false, _): return String(localized: "\(minutes) min after sunset")
            }
        case let geofence as TriggerGeofence:
            return geofence.direction == .arrive
                ? String(localized: "When you arrive home")
                : String(localized: "When you leave home")
        case let deviceEvent as TriggerDeviceEvent:
            return "\(device(deviceEvent.deviceId)): \(event(deviceEvent.event))"
        case let voice as TriggerVoicePhrase:
            return String(localized: "When you say \u{201C}\(voice.phrase)\u{201D}")
        default:
            return ""
        }
    }

    private func event(_ event: DeviceEventKind) -> String {
        switch event {
        case .motionDetected: return String(localized: "Motion detected")
        case .personDetected: return String(localized: "Person detected")
        case .opened: return String(localized: "Opened")
        case .closed: return String(localized: "Closed")
        default: return ""
        }
    }

    func condition(_ condition: Condition) -> String {
        switch condition {
        case let window as ConditionTimeWindow:
            let from = AutomationModelKt.formatMinutesOfDay(minutesOfDay: window.afterMinutes)
            let to = AutomationModelKt.formatMinutesOfDay(minutesOfDay: window.beforeMinutes)
            return String(localized: "Between \(from) and \(to)")
        case let presence as ConditionPresence:
            return presence.nobodyHome
                ? String(localized: "Nobody is home")
                : String(localized: "Somebody is home")
        case let deviceIs as ConditionDeviceIs:
            return deviceIs.on
                ? String(localized: "\(device(deviceIs.deviceId)) is on")
                : String(localized: "\(device(deviceIs.deviceId)) is off")
        default:
            return ""
        }
    }

    func action(_ action: Action) -> String {
        switch action {
        case let command as ActionDeviceCommand:
            return command.turnOn
                ? String(localized: "Turn on \(device(command.deviceId))")
                : String(localized: "Turn off \(device(command.deviceId))")
        case let notify as ActionNotify:
            return String(localized: "Notify: \(notify.message)")
        case let run as ActionRunAutomation:
            if let name = automationName(run.automationId) {
                return String(localized: "Run \u{201C}\(name)\u{201D}")
            }
            return String(localized: "Run another automation")
        default:
            return ""
        }
    }
}
