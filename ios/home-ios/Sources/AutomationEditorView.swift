import SwiftUI
import TenshuSdk

// The automation editor (home-and-mia-apps.md §5): one sheet for create and edit, over the shared
// `AutomationEditorViewModel`. It builds only what the routines engine runs today
// (`AutomationProgramMapper.unsupportedReason`): a time of day, and actions that switch a device or
// run another automation.
//
// ⚠⚠ What it does not build, and why nothing here offers it: location, device-event and voice
// triggers and the notify action have no engine behind them yet, and a sun trigger needs home
// coordinates no screen collects. A sun trigger or a condition made on another device is shown
// and kept through an edit. (The list never holds the other triggers: a routine with one does not
// map to an `Automation` at all, `AutomationProgramMapper.toAutomation`.)
//
// ⚠ With no device in the realm there is nothing an action could switch, so *Save* stays off and
// the Do section says why. That is the show-and-explain rule (app-store-release.md §4, 5.6): the
// editor is reachable on one phone, and it does not pretend.
struct AutomationEditorView: View {
    let automationId: String?
    /// Deletes the automation being edited; the list owns the write so its failure alert shows.
    let onDelete: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @StateObject private var model: AutomationEditorModel
    @State private var name = ""
    /// The stored name has been copied into `name` (edits only).
    @State private var prefilled = false
    @State private var confirmingDelete = false

    init(automationId: String?, onDelete: @escaping (String) -> Void) {
        self.automationId = automationId
        self.onDelete = onDelete
        _model = StateObject(wrappedValue: AutomationEditorModel(automationId: automationId))
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Name", text: $name)
                        .disabled(model.state?.ready != true)
                }
                whenSection
                if let conditions = model.state?.conditions, !conditions.isEmpty {
                    Section("Only if") {
                        ForEach(Array(conditions.enumerated()), id: \.offset) { _, condition in
                            Text(model.text.condition(condition))
                        }
                        .onDelete { offsets in offsets.sorted(by: >).forEach { model.vm.removeCondition(index: Int32($0)) } }
                    }
                }
                doSection
                if automationId != nil {
                    Section {
                        Button("Delete automation", role: .destructive) { confirmingDelete = true }
                    }
                }
            }
            .navigationTitle(automationId == nil ? "New automation" : "Edit automation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { model.vm.save() }
                        .disabled(model.state?.canSave != true)
                }
            }
        }
        .task { await model.observe() }
        // The name is typed into local state and pushed down: a field bound straight to the view
        // model's flow would rewrite the text under the cursor one hop late.
        .onChange(of: name) { typed in
            // Not before an edit's row is in: the empty field would otherwise be pushed down
            // first and then prefilled over.
            if automationId == nil || prefilled { model.vm.setName(name: typed) }
        }
        // ⚠ Up only once, for an edit's prefill. Echoing every emission back would put a stale
        // "a" over a typed "ab" whenever two edits land before the first echo.
        .onChange(of: model.state?.ready == true) { ready in
            if ready, !prefilled, automationId != nil {
                prefilled = true
                name = model.state?.name ?? ""
            }
        }
        .onChange(of: model.state?.saved == true) { if $0 { dismiss() } }
        .alert("That did not work", isPresented: failedBinding) {
            Button("OK") { model.vm.dismissSaveFailure() }
        } message: {
            Text("The automation could not be saved. Try again.")
        }
        .confirmationDialog("Delete automation", isPresented: $confirmingDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                if let automationId { onDelete(automationId) }
                dismiss()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("It is removed from all your devices and stops running.")
        }
    }

    @ViewBuilder
    private var whenSection: some View {
        Section {
            if let trigger = model.state?.trigger, !(trigger is TriggerSchedule) {
                // Made on another device with a trigger this editor does not build. Kept as it is
                // unless the user replaces it.
                Text(model.text.trigger(trigger))
                Button("Use a time of day instead") { model.setTime(minutes: AutomationEditorModel.defaultMinutes) }
            } else {
                DatePicker("Time", selection: timeBinding, displayedComponents: .hourAndMinute)
            }
        } header: {
            Text("When")
        } footer: {
            Text("Every day at this time, in this iPhone's time zone.")
        }
    }

    @ViewBuilder
    private var doSection: some View {
        let state = model.state
        let devices = model.switchableDevices
        let others = state?.otherAutomations ?? []
        Section {
            ForEach(Array((state?.actions ?? []).enumerated()), id: \.offset) { _, action in
                Text(model.text.action(action))
            }
            .onDelete { offsets in offsets.sorted(by: >).forEach { model.vm.removeAction(index: Int32($0)) } }
            if devices.isEmpty && others.isEmpty {
                Text("An action switches a device, and this home has none yet. Devices appear once a Tenshu Hub in your realm reports them. Until then an automation can't be saved.")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                Menu {
                    ForEach(devices, id: \.id) { device in
                        Button("Turn on \(device.name)") {
                            model.vm.addAction(action: ActionDeviceCommand(deviceId: device.id, turnOn: true))
                        }
                        Button("Turn off \(device.name)") {
                            model.vm.addAction(action: ActionDeviceCommand(deviceId: device.id, turnOn: false))
                        }
                    }
                    ForEach(others, id: \.id) { other in
                        Button("Run \u{201C}\(other.name)\u{201D}") {
                            model.vm.addAction(action: ActionRunAutomation(automationId: other.id))
                        }
                    }
                } label: {
                    Label("Add action", systemImage: "plus")
                }
            }
        } header: {
            Text("Do")
        } footer: {
            Text("Automations run on your Tenshu Hub, or on a computer or Android phone with Tenshu Control, not on this iPhone.")
        }
    }

    private var timeBinding: Binding<Date> {
        Binding(
            get: {
                let minutes = (model.state?.trigger as? TriggerSchedule).map { Int($0.minutesOfDay) }
                    ?? AutomationEditorModel.defaultMinutes
                return Calendar.current.date(
                    bySettingHour: minutes / 60, minute: minutes % 60, second: 0, of: Date()
                ) ?? Date()
            },
            set: { date in
                let parts = Calendar.current.dateComponents([.hour, .minute], from: date)
                model.setTime(minutes: (parts.hour ?? 0) * 60 + (parts.minute ?? 0))
            }
        )
    }

    private var failedBinding: Binding<Bool> {
        Binding(get: { model.state?.saveFailed == true }, set: { if !$0 { model.vm.dismissSaveFailure() } })
    }
}

@MainActor
final class AutomationEditorModel: ObservableObject {
    /// 20:00, the time a new automation starts on (the shared Compose editor's default).
    static let defaultMinutes = 20 * 60

    @Published var state: AutomationEditorUiState?
    let vm: AutomationEditorViewModel

    init(automationId: String?) {
        vm = HomeSurface.shared.automationEditorViewModel(automationId: automationId)
        // A new automation starts with the time the picker shows, so what is on screen is what
        // Save stores. An edit is prefilled by the view model and keeps its own trigger.
        if automationId == nil { setTime(minutes: Self.defaultMinutes) }
    }

    func observe() async { for await v in vm.uiState { state = v } }

    func setTime(minutes: Int) {
        vm.setTrigger(trigger: TriggerSchedule(minutesOfDay: Int32(minutes)))
    }

    /// The devices an action can switch: everything a Hub bridges, without the Hub and its storage,
    /// which are tiles and take no command.
    var switchableDevices: [Device] {
        (state?.devices ?? []).filter { $0.kind != .hub && $0.kind != .storage }
    }

    var text: AutomationText {
        AutomationText(
            deviceName: { [weak self] id in self?.state?.devices.first { $0.id == id }?.name },
            automationName: { [weak self] id in self?.state?.otherAutomations.first { $0.id == id }?.name }
        )
    }
}
