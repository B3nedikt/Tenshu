import Combine
import SwiftUI
import TenshuSdk
import UIKit

// The Activity tab (home-and-mia-apps.md §3): the chronological feed with a kind filter and day
// grouping. Filtering is view-local (the same events stream the shared VM exposes); rows format
// their time via Foundation from the message's epoch instant.
//
// ⚠ The feed is automation run history (`RoutineRun` receipts) only — device events have no store
// and voice has no pipeline (`SyncedHomeActivityRepository`), and the empty state says so per
// filter rather than implying a quiet home.
struct ActivityView: View {
    @StateObject private var model = ActivityModel()
    @State private var filter: ActivityKind? = nil
    @State private var clock = ActivityClock.now

    var body: some View {
        Group {
            if model.state?.loaded != true {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                let groups = groupedByDay()
                if groups.isEmpty {
                    HomeEmptyState(symbol: "clock.arrow.circlepath", title: "No activity", message: emptyMessage)
                } else {
                    List {
                        ForEach(groups, id: \.day) { group in
                            Section(group.label) {
                                ForEach(group.events, id: \.id) { event in
                                    EventRow(event: event, timeZoneId: clock.timeZoneId)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("Activity")
        .toolbar {
            Picker("Filter", selection: $filter) {
                Text("All").tag(ActivityKind?.none)
                Text("Devices").tag(ActivityKind?.some(.device))
                Text("Automations").tag(ActivityKind?.some(.automation))
                Text("Voice").tag(ActivityKind?.some(.voice))
            }
            .pickerStyle(.menu)
        }
        .onReceive(ActivityClock.changes) { _ in clock = .now }
        .task {
            clock = .now
            await model.observe()
        }
    }

    /// The same three sentences the Compose screen uses.
    private var emptyMessage: String {
        if filter == .device {
            return "Device events aren't recorded yet, so nothing from your devices appears here."
        }
        if filter == .voice {
            return "Voice isn't available yet, so nothing from Mia appears here."
        }
        return "Nothing here yet — automation runs will show up in this feed."
    }

    private struct DayGroup {
        let day: String
        let label: String
        let events: [ActivityEvent]
    }

    private func groupedByDay() -> [DayGroup] {
        let events = (model.state?.events ?? []).filter { filter == nil || $0.kind == filter }
        let calendar = Calendar.current
        let yesterday = calendar.date(byAdding: .day, value: -1, to: clock.day)
        var groups: [DayGroup] = []
        for event in events {
            let date = event.date
            let day = calendar.startOfDay(for: date)
            let key = ISO8601DateFormatter().string(from: day)
            // ⚠ Against `clock`, not `isDateInToday`: only a stored value makes SwiftUI redraw
            // these labels when the date changes under an open screen.
            let label: String = calendar.isDate(date, inSameDayAs: clock.day) ? "Today"
                : yesterday.map { calendar.isDate(date, inSameDayAs: $0) } == true ? "Yesterday"
                : date.formatted(date: .abbreviated, time: .omitted)
            if groups.last?.day == key {
                groups[groups.count - 1] = DayGroup(day: key, label: label, events: groups.last!.events + [event])
            } else {
                groups.append(DayGroup(day: key, label: label, events: [event]))
            }
        }
        return groups
    }
}

private struct EventRow: View {
    let event: ActivityEvent
    let timeZoneId: String

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: symbol).foregroundStyle(.tint).frame(width: 24)
            VStack(alignment: .leading, spacing: 2) {
                Text(event.title).font(.body.weight(.medium))
                Text(event.detail).font(.caption).foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
            Text(event.date.formatted(timeStyle))
                .font(.caption)
                .foregroundStyle(.tertiary)
        }
        .padding(.vertical, 2)
    }

    private var timeStyle: Date.FormatStyle {
        var style = Date.FormatStyle(date: .omitted, time: .shortened)
        style.timeZone = TimeZone(identifier: timeZoneId) ?? .current
        return style
    }

    private var symbol: String {
        switch event.kind {
        case .device: return "sensor"
        case .automation: return "sparkles"
        case .voice: return "bubble.left"
        default: return "circle"
        }
    }
}

// Avoids naming the ObjC-bridged type of `kotlin.time.Instant` (SKIE/K2 rename hazard):
// the epoch accessor is called on the property, so only `ActivityEvent` is spelled out.
extension ActivityEvent {
    var date: Date { Date(timeIntervalSince1970: Double(at.toEpochMilliseconds()) / 1000) }
}

/// The day and zone the feed is labelled in, re-read whenever the system says either may have moved.
private struct ActivityClock: Equatable {
    let day: Date
    let timeZoneId: String

    static var now: ActivityClock {
        NSTimeZone.resetSystemTimeZone()
        let calendar = Calendar.current
        return ActivityClock(day: calendar.startOfDay(for: Date()), timeZoneId: calendar.timeZone.identifier)
    }

    /// Delivered on main because `NSCalendarDayChanged` is posted on an arbitrary thread.
    static let changes: AnyPublisher<Void, Never> = Publishers.MergeMany(
        NotificationCenter.default.publisher(for: .NSCalendarDayChanged),
        NotificationCenter.default.publisher(for: .NSSystemTimeZoneDidChange),
        NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification),
        NotificationCenter.default.publisher(for: UIApplication.willEnterForegroundNotification)
    )
    .map { _ in () }
    .receive(on: DispatchQueue.main)
    .eraseToAnyPublisher()
}

@MainActor
final class ActivityModel: ObservableObject {
    @Published var state: ActivityUiState?
    private let vm = HomeSurface.shared.activityViewModel()

    func observe() async { for await v in vm.uiState { state = v } }
}
