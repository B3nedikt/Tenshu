import StoreKit
import SwiftUI
import TenshuSdk

// The plan step of Start fresh (docs/proposals/onboarding-low-friction.md, Screen 4.1b): shown once the realm
// exists, before "You're set up". The account comes first, because only an account has a plan: signed out, the
// step asks for it and says what it costs; signed in, it shows the plan the account holds and what commerce says
// it may still buy through the App Store (`StorePlansModel`). An account with nothing to buy passes the step.
//
// ⚠⚠ A step, never a gate: there is always a way past.
// ⚠⚠ A purchase is a tap on this page, and its result is shown on this page. Bought from anywhere else (after a
// sign-in, behind a navigation), a refusal had nowhere to be said.

/// The prices shown before anybody is signed in, and the fixed answer a DEBUG preview draws.
@MainActor
final class OnboardingPlans: ObservableObject {
    struct Paid: Identifiable {
        let id: String
        let planKey: String
        /// The App Store's own price text.
        let price: String
    }

    /// ⚠ Empty until the App Store answers. A price is only ever the App Store's.
    @Published var paid: [Paid]

    private static let sold = [("tenshu.drive.basic.monthly", "basic"), ("tenshu.drive.premium.monthly", "premium")]

    init(paid: [Paid] = []) {
        self.paid = paid
    }

    func loadPrices() async {
        guard paid.isEmpty else { return }
        let found = (try? await Product.products(for: Self.sold.map(\.0))) ?? []
        paid = Self.sold.compactMap { id, planKey in
            found.first { $0.id == id }.map { Paid(id: id, planKey: planKey, price: $0.displayPrice) }
        }
    }
}

struct OnboardingPlanStep: View {
    @ObservedObject var plans: OnboardingPlans
    let onSignIn: () -> Void
    let onSkip: () -> Void
    /// DEBUG only: the plan key to draw the step for ("none" is signed out), over `plans.paid` as the offers.
    var preview: String? = nil
    @StateObject private var services = ServicesModel()
    @StateObject private var store = StorePlansModel()
    /// The plan the offers were first shown beside; a different one later means the user has chosen.
    @State private var shownBeside: String?

    private var signedIn: Bool { preview.map { $0 != "none" } ?? (services.accountEmail != nil) }
    private var planKey: String { preview ?? services.planKey }
    private var busy: Bool { store.purchasing != nil }

    private struct Row: Identifiable {
        let id: String
        let planKey: String
        let price: String
        let buy: () -> Void
    }

    private var rows: [Row] {
        if preview != nil {
            return plans.paid.filter { $0.planKey != planKey }.map { Row(id: $0.id, planKey: $0.planKey, price: $0.price, buy: {}) }
        }
        return store.offers.map { offer in
            Row(id: offer.id, planKey: offer.planKey, price: offer.product.displayPrice) {
                Task { await store.buy(offer) }
            }
        }
    }

    var body: some View {
        VStack(spacing: 0) {
            if !signedIn {
                account
            } else if preview == nil && !store.loaded {
                ProgressView()
            } else {
                offers
            }
        }
        .task { await plans.loadPrices() }
        .task { await services.observe() }
        .task(id: services.accountEmail) {
            if preview == nil, services.accountEmail != nil {
                await store.load()
                // Nothing to buy and nothing to say about it: the account is on the highest plan.
                if store.offers.isEmpty, store.note == nil { onSkip() }
            }
        }
        .onChange(of: services.planKey) { key in
            guard preview == nil, key != "none" else { return }
            // A different plan than the one the offers were shown beside: bought here, so the step is done.
            if let shown = shownBeside, shown != key { onSkip() } else { shownBeside = key }
        }
        .onAppear { if services.planKey != "none" { shownBeside = services.planKey } }
    }

    @ViewBuilder private var account: some View {
        Text("Create your free account")
            .font(.onboardingHeadline)
            .multilineTextAlignment(.center)
        vGap(16)
        Text("A Tenshu account gives you 5 GB of encrypted storage for free, so your devices can sync.")
            .font(.body)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
        if let lowest = plans.paid.first {
            vGap(8)
            Text("More storage starts at \(lowest.price) per month.")
                .font(.body)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        vGap(24)
        Button("Sign in or create account", action: onSignIn)
            .buttonStyle(PrimaryButtonStyle())
        vGap(24)
        Text("Without an account, everything stays on this device. You can add one later.")
            .font(.footnote)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
        vGap(4)
        Button("Not now", action: onSkip)
            .buttonStyle(LinkButtonStyle())
    }

    @ViewBuilder private var offers: some View {
        Text("Choose a plan")
            .font(.onboardingHeadline)
            .multilineTextAlignment(.center)
        vGap(16)
        Text("Your plan is the encrypted storage your devices sync through. You can change it any time.")
            .font(.body)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
        vGap(24)

        if planKey != "none" {
            PlanCard(name: Self.name(planKey), detail: Self.detail(planKey), price: nil, action: nil, highlighted: true, disabled: false) {}
        }
        ForEach(rows) { row in
            vGap(12)
            PlanCard(
                name: Self.name(row.planKey),
                detail: Self.detail(row.planKey),
                price: String(localized: "\(row.price) per month"),
                action: String(localized: "Subscribe"),
                highlighted: false,
                disabled: busy,
                onTap: row.buy
            )
        }
        if !rows.isEmpty {
            vGap(12)
            // What Apple asks a subscription offer to say (guideline 3.1.2): length, price, renewal, the terms.
            Text("Billed monthly by Apple and renewed automatically until you cancel. You can cancel at any time in your App Store subscriptions.")
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            vGap(8)
            HStack(spacing: 24) {
                Link(destination: TermsOfUse.current) { Text("Terms of use") }
                PrivacyPolicyLink()
            }
            .font(.footnote)
        }
        if busy {
            vGap(12)
            ProgressView()
        }
        // Why nothing is offered, or what became of a purchase: said here, where it was asked for.
        if let said = store.outcome ?? store.note {
            vGap(12)
            Text(said)
                .font(.footnote)
                .multilineTextAlignment(.center)
        }

        vGap(24)
        Button(planKey == "none" ? String(localized: "Not now") : String(localized: "Continue with \(Self.name(planKey))"), action: onSkip)
            .buttonStyle(LinkButtonStyle())
            .disabled(busy)
    }

    private static func name(_ planKey: String) -> String {
        switch planKey {
        case "premium": return "Premium"
        case "basic": return "Basic"
        default: return "Free"
        }
    }

    private static func detail(_ planKey: String) -> String {
        switch planKey {
        case "premium": return String(localized: "2 TB of synced, encrypted storage.")
        case "basic": return String(localized: "50 GB of synced, encrypted storage.")
        default: return String(localized: "5 GB of synced, encrypted storage. Free forever.")
        }
    }
}

private struct PlanCard: View {
    let name: String
    let detail: String
    let price: String?
    /// nil draws the card as the plan the account holds: marked, with nothing to tap.
    let action: String?
    let highlighted: Bool
    let disabled: Bool
    let onTap: () -> Void

    var body: some View {
        HStack(alignment: .center, spacing: 12) {
            VStack(alignment: .leading, spacing: 4) {
                Text(verbatim: name).font(.headline)
                Text(detail)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if let price {
                    Text(price).font(.footnote.weight(.medium))
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if let action {
                Button(action, action: onTap).buttonStyle(.borderedProminent)
            } else {
                Text("Your plan")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(OnboardingColors.primary)
            }
        }
        .disabled(disabled)
        .padding(16)
        .background(
            RoundedRectangle(cornerRadius: 16)
                .fill(highlighted ? OnboardingColors.primary.opacity(0.08) : Color.clear)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(OnboardingColors.primary.opacity(highlighted ? 0.6 : 0.25), lineWidth: 1)
        )
    }
}
