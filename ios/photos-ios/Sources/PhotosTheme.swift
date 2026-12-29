import SwiftUI

// Photos' shared presentation bits (the `FitTheme.swift` / `EmptyStateKit.swift` precedent).

/// A centred empty / error state with an optional action.
///
/// ⚠ Hand-rolled on purpose: `ContentUnavailableView` is iOS 17+ and the floor is 16.0 (PIO-D11).
/// That gotcha has cost five Mac passes across the sibling apps.
struct PhotosEmptyState: View {
    let title: String
    let systemImage: String
    var description: String? = nil
    var actionTitle: String? = nil
    var action: (() -> Void)? = nil
    /// The action cannot be taken just now (it is already running).
    var actionDisabled = false

    var body: some View {
        VStack(spacing: 10) {
            Image(systemName: systemImage)
                .font(.system(size: 44))
                .foregroundStyle(.secondary)
            Text(PhotosWords.say(title))
                .font(.title3.bold())
            if let description {
                Text(PhotosWords.say(description))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 32)
            }
            if let actionTitle, let action {
                Button(PhotosWords.say(actionTitle), action: action)
                    .buttonStyle(.bordered)
                    .disabled(actionDisabled)
                    .padding(.top, 4)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// Text colours for a grouped list, readable at WCAG AA's 4.5:1 for small text on a row and on the
/// grouped background alike.
///
/// ⚠ The system's own are not, in light appearance: on a white row `.secondary` is 3.4:1 and iOS 26's
/// blue and red are 3.5:1. In dark appearance all three pass on a pushed screen, so the system's are kept
/// there. In a sheet the rows are lighter, and the system's blue (4.3:1) and red (4.1:1) are not enough.
enum PhotosListColors {
    /// Supporting text: sizes, explanations, section headers. `.secondary`, a step darker.
    static let detail = adaptive(light: UIColor(red: 0x3C / 255, green: 0x3C / 255, blue: 0x43 / 255, alpha: 0.8), dark: .secondaryLabel)
    /// A button's words.
    static let action = adaptive(light: UIColor(red: 0, green: 0x40 / 255, blue: 0xDD / 255, alpha: 1), dark: .systemBlue, darkSheet: UIColor(red: 0x3D / 255, green: 0xA9 / 255, blue: 1, alpha: 1))
    /// The words of a button that removes something.
    static let destructive = adaptive(light: UIColor(red: 0xC4 / 255, green: 0, blue: 0x12 / 255, alpha: 1), dark: .systemRed, darkSheet: UIColor(red: 1, green: 0x69 / 255, blue: 0x61 / 255, alpha: 1))

    private static func adaptive(light: UIColor, dark: UIColor, darkSheet: UIColor? = nil) -> Color {
        Color(UIColor { traits in
            guard traits.userInterfaceStyle == .dark else { return light }
            return (traits.userInterfaceLevel == .elevated ? darkSheet ?? dark : dark).resolvedColor(with: traits)
        })
    }
}
