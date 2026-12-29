import StoreKit
import SwiftUI
import TenshuSdk

// Buying a plan on iOS (docs/proposals/commerce-store-link-out.md P5). StoreKit shows Apple's sheet and signs the
// transaction; commerce decides. The Kotlin `StorePlans` (ControlSurface.storePlans()) says what this account may
// buy and hands the signed transaction over.
//
// ⚠⚠ Nothing here grants a plan. The plan the app shows is the synced one, which follows commerce's verification:
// StoreKit's "purchased" is never taken as the answer.

/// Hands App Store transactions to commerce, from every place one can arrive.
enum StoreTransactions {
    /// What commerce said: "verified" | "refused" | "signInRequired" | "retry" (`storeVerifyKey`).
    ///
    /// ⚠ The transaction is finished only on commerce's last word. One left unfinished comes back through
    /// `Transaction.updates` at the next launch, which is the retry for a purchase made while commerce was out of reach.
    @discardableResult
    static func handOver(_ result: VerificationResult<StoreKit.Transaction>) async -> String {
        let key = (try? await ControlSurface.shared.storePlans().verify(signedTransaction: result.jwsRepresentation)) ?? "retry"
        if key == "verified" || key == "refused" {
            await result.unsafePayloadValue.finish()
        }
        return key
    }

    /// Renewals, and purchases that complete outside the sheet (Ask to Buy, a bank's approval, the App Store's own
    /// page). Started once, for the life of the app.
    static func observe() {
        guard observer == nil else { return }
        observer = Task.detached(priority: .background) {
            for await result in StoreKit.Transaction.updates {
                await handOver(result)
            }
        }
    }

    private static var observer: Task<Void, Never>?
}

@MainActor
final class StorePlansModel: ObservableObject {
    struct Offer: Identifiable {
        let id: String
        let planKey: String
        let product: Product

        var title: String {
            switch planKey {
            case "basic": return String(localized: "Basic: 50 GB")
            case "premium": return String(localized: "Premium: 2 TB")
            default: return product.displayName
            }
        }
    }

    /// What commerce allows, before StoreKit is asked for prices.
    struct Allowed {
        var stateKey = "unavailable"
        var accountId: String?
        var offers: [(storeProductId: String, planKey: String)] = []
        var billedByApple = false
        var billedBy: String?
        var refusal: String?
        /// The period of a plan Apple does not bill, as commerce reports it.
        var period: Period?
    }

    @Published var offers: [Offer] = []
    @Published var billedByApple = false
    /// Why nothing, or something unexpected, is on offer.
    @Published var note: String?
    /// The App Store id of the purchase in flight.
    @Published var purchasing: String?
    @Published var outcome: String?
    @Published var loaded = false

    /// When the period that was paid for ends, and what happens then.
    struct Period {
        let ends: Date
        /// Whether the plan renews then; nil when that is not known.
        let renews: Bool?
        /// What the next period costs, written for the user; only for a plan that renews.
        var price: String?
    }

    /// nil unless Apple bills the plan and the App Store on this device knows the subscription.
    @Published var period: Period?

    private var accountId: String?
    private let allowed: () async -> Allowed
    private let applePeriod: (String?) async -> Period?

    init(
        allowed: @escaping () async -> Allowed = StorePlansModel.fromCommerce,
        applePeriod: @escaping (String?) async -> Period? = StorePlansModel.fromAppStore
    ) {
        self.allowed = allowed
        self.applePeriod = applePeriod
    }

    /// The running subscription of [accountId] as the App Store on this device holds it.
    ///
    /// ⚠ From the App Store and not from commerce: only Apple knows whether the user has cancelled, and commerce's
    /// `validUntil` says when our grant ends, which is not the day the user is charged again.
    static func fromAppStore(accountId: String?) async -> Period? {
        let ours = accountId.flatMap(UUID.init(uuidString:))
        for await result in StoreKit.Transaction.currentEntitlements {
            let transaction = result.unsafePayloadValue
            guard transaction.productType == .autoRenewable, let ends = transaction.expirationDate, ends > Date() else { continue }
            // One bought under another of our accounts says nothing about this account's plan.
            if let named = transaction.appAccountToken, named != ours { continue }
            let statuses = (try? await Product.products(for: [transaction.productID]).first?.subscription?.status) ?? []
            let renewal = statuses
                .first { $0.transaction.unsafePayloadValue.originalID == transaction.originalID }?
                .renewalInfo.unsafePayloadValue
            // The plan it renews into, which after a downgrade is not the one running now.
            var price: String?
            if let renewal, renewal.willAutoRenew {
                price = try? await Product.products(for: [renewal.autoRenewPreference ?? transaction.productID]).first?.displayPrice
            }
            return Period(ends: ends, renews: renewal?.willAutoRenew, price: price)
        }
        return nil
    }

    /// Commerce's price (millionths of a unit of an ISO 4217 currency) as this device writes an amount.
    static func price(micros: Int64?, currency: String?) -> String? {
        guard let micros, let currency else { return nil }
        return (Decimal(micros) / 1_000_000).formatted(.currency(code: currency))
    }

    static func fromCommerce() async -> Allowed {
        guard let snapshot = try? await ControlSurface.shared.storePlans().load() else { return Allowed(stateKey: "error") }
        return Allowed(
            stateKey: snapshot.stateKey,
            accountId: snapshot.accountId,
            offers: snapshot.offers.map { ($0.storeProductId, $0.planKey) },
            billedByApple: snapshot.billedByApple,
            billedBy: snapshot.billedBy,
            refusal: snapshot.refusal,
            period: snapshot.periodEndMs.map {
                Period(
                    ends: Date(timeIntervalSince1970: $0.doubleValue / 1000),
                    renews: snapshot.periodRenews?.boolValue,
                    price: Self.price(micros: snapshot.periodPriceMicros?.int64Value, currency: snapshot.periodCurrency)
                )
            }
        )
    }

    func load() async {
        var answer = await allowed()
        // What the App Store already holds for this account goes to commerce first: a purchase that was paid while
        // commerce could not be reached is booked here, and the answer below then no longer offers it.
        if answer.stateKey == "ready", await handOverCurrentEntitlements(for: answer.accountId) {
            answer = await allowed()
        }
        accountId = answer.accountId
        billedByApple = answer.billedByApple
        // Apple's own plan is read on the device; for one billed elsewhere only commerce knows. Never a day that has
        // passed: the plan beside it would already be another.
        let known = answer.billedByApple ? await applePeriod(answer.accountId) : answer.period
        period = known.flatMap { $0.ends > Date() ? $0 : nil }
        note = Self.note(for: answer)
        let products = (try? await Product.products(for: answer.offers.map(\.storeProductId))) ?? []
        offers = answer.offers.compactMap { offer in
            products.first { $0.id == offer.storeProductId }.map { Offer(id: offer.storeProductId, planKey: offer.planKey, product: $0) }
        }
        if note == nil, !answer.offers.isEmpty, offers.isEmpty {
            note = String(localized: "The App Store did not return the plans. Try again later.")
        }
        loaded = true
    }

    func buy(_ offer: Offer) async {
        // ⚠⚠ The purchase names our account. Without it commerce cannot tell whose it is, and a purchase that names
        // nobody goes to whoever presents it first.
        guard let accountId, let token = UUID(uuidString: accountId) else { return }
        purchasing = offer.id
        outcome = nil
        defer { purchasing = nil }
        do {
            var result = try await offer.product.purchase(options: [.appAccountToken(token)])
            // ⚠⚠ The App Store can answer a purchase with an old transaction of the same product that has already
            // run out, without showing its sheet (seen in the sandbox after a reinstall: the first tap on Subscribe
            // did nothing visible and commerce refused what it was handed). A transaction that has expired is not
            // what was just bought: it is finished, and the App Store is asked once more.
            if case .success(let verification) = result,
               let expires = verification.unsafePayloadValue.expirationDate, expires < Date() {
                await verification.unsafePayloadValue.finish()
                result = try await offer.product.purchase(options: [.appAccountToken(token)])
            }
            switch result {
            case .success(let verification):
                outcome = Self.outcome(for: await StoreTransactions.handOver(verification))
                await load()
            case .pending:
                outcome = String(localized: "Your purchase is waiting for approval. The plan is added as soon as it is approved.")
            case .userCancelled:
                break
            @unknown default:
                break
            }
        } catch {
            outcome = String(localized: "The purchase did not go through. You have not been charged.")
        }
    }

    /// Apple asks for a way to restore purchases. `AppStore.sync()` asks the user to sign in to the App Store.
    func restore() async {
        outcome = nil
        try? await AppStore.sync()
        await load()
    }

    /// True when commerce booked something it did not hold before.
    private func handOverCurrentEntitlements(for accountId: String?) async -> Bool {
        let ours = accountId.flatMap(UUID.init(uuidString:))
        var booked = false
        for await result in StoreKit.Transaction.currentEntitlements {
            // One bought under another of our accounts is that account's: commerce would refuse it here, every time.
            if let named = result.unsafePayloadValue.appAccountToken, named != ours { continue }
            if await StoreTransactions.handOver(result) == "verified" { booked = true }
        }
        return booked
    }

    private static func note(for answer: Allowed) -> String? {
        switch answer.stateKey {
        case "ready": break
        case "signInRequired": return String(localized: "Sign in again to see the plans.")
        case "unavailable": return String(localized: "Plans cannot be bought here right now.")
        default: return String(localized: "The plans could not be loaded. Check your connection and try again.")
        }
        if answer.refusal == "subscribed_under_another_account" {
            return String(localized: "Another account on this realm already pays for a plan.")
        }
        if answer.offers.isEmpty { return answer.billedByApple ? nil : String(localized: "You already have the largest plan.") }
        // ⚠ Said before the purchase, not after: buying here ends the other subscription.
        switch answer.billedBy {
        case "Stripe", "Google":
            return String(localized: "Your current plan is billed outside the App Store. Upgrading here moves it to Apple: the old subscription ends and its unused time is refunded.")
        default:
            return nil
        }
    }

    private static func outcome(for key: String) -> String? {
        switch key {
        case "verified": return nil
        case "refused": return String(localized: "Tenshu could not add this purchase to your account. If Apple charged you, you can ask Apple for a refund.")
        case "signInRequired": return String(localized: "Sign in again to finish. Your purchase is kept and is added once you are signed in.")
        default: return String(localized: "Your purchase went through, but Tenshu could not be reached. It is added automatically once the connection is back.")
        }
    }
}

/// The "Plans" sections of the Storage screen, for a signed-in account.
struct StorePlansSections: View {
    @ObservedObject var model: StorePlansModel
    @State private var managing = false

    private static func periodLabel(_ period: StorePlansModel.Period) -> String {
        switch period.renews {
        case true?: return String(localized: "Renews on")
        case false?: return String(localized: "Ends on")
        case nil: return String(localized: "Paid until")
        }
    }

    /// The day; with the time when that is less than a day away, where the day alone says too little.
    private static func day(_ date: Date) -> String {
        date.timeIntervalSinceNow < 24 * 60 * 60
            ? date.formatted(date: .abbreviated, time: .shortened)
            : date.formatted(date: .long, time: .omitted)
    }

    var body: some View {
        if model.billedByApple {
            Section {
                LabeledContent("Billed by", value: "Apple")
                if let period = model.period {
                    LabeledContent(Self.periodLabel(period), value: Self.day(period.ends))
                    if period.renews == true, let price = period.price {
                        LabeledContent("Next payment", value: price)
                    }
                }
                Button("Manage subscription") { managing = true }
            }
            .manageSubscriptionsSheet(isPresented: $managing)
        }
        // A plan billed elsewhere: the date alone. ⚠ No link and no word on where to change it: that would be
        // pointing at a purchase outside the app.
        else if let period = model.period {
            Section {
                LabeledContent(Self.periodLabel(period), value: Self.day(period.ends))
                if period.renews == true, let price = period.price {
                    LabeledContent("Next payment", value: price)
                }
            }
        }
        Section {
            ForEach(model.offers) { offer in
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(offer.title)
                        Text("\(offer.product.displayPrice) per month")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if model.purchasing == offer.id {
                        ProgressView()
                    } else {
                        Button(model.billedByApple ? "Upgrade" : "Subscribe") {
                            Task { await model.buy(offer) }
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(model.purchasing != nil)
                    }
                }
                .padding(.vertical, 2)
            }
            if let note = model.note {
                Text(note).font(.footnote).foregroundStyle(.secondary)
            }
            if let outcome = model.outcome {
                Text(outcome).font(.footnote)
            }
            if !model.loaded {
                ProgressView()
            }
        } header: {
            Text("Plans")
        } footer: {
            if !model.offers.isEmpty {
                // What Apple asks a subscription screen to say (guideline 3.1.2): length, price, renewal, and the terms.
                Text("Billed monthly by Apple and renewed automatically until you cancel. You can cancel at any time in your App Store subscriptions.")
            }
        }
        Section {
            Button("Restore purchases") { Task { await model.restore() } }
                .disabled(model.purchasing != nil)
            Link(destination: TermsOfUse.current) {
                Label("Terms of use", systemImage: "doc.text")
            }
            PrivacyPolicyLink()
        }
    }
}

#if DEBUG
/// `-storePlans`: the Plans sections over a fixed answer, so the screen can be looked at (and photographed for App
/// Review) without an account. Prices come from the scheme's StoreKit configuration.
struct StorePlansPreviewScreen: View {
    /// `-storePlansBilled renews|ends` draws an Apple-billed plan with its period, `elsewhere` one billed outside
    /// Apple; without it, a Free account.
    private static var billed: String? {
        let args = ProcessInfo.processInfo.arguments
        return args.firstIndex(of: "-storePlansBilled").flatMap { $0 + 1 < args.count ? args[$0 + 1] : nil }
    }

    @StateObject private var model = StorePlansModel(
        allowed: {
            StorePlansModel.Allowed(
                stateKey: "ready",
                accountId: "00000000-0000-4000-8000-000000000001",
                offers: billed == nil
                    ? [("tenshu.drive.basic.monthly", "basic"), ("tenshu.drive.premium.monthly", "premium")]
                    : [("tenshu.drive.premium.monthly", "premium")],
                billedByApple: billed != nil && billed != "elsewhere",
                billedBy: billed == "elsewhere" ? "Stripe" : nil,
                period: billed == "elsewhere"
                    ? StorePlansModel.Period(
                        ends: Date().addingTimeInterval(19 * 24 * 60 * 60), renews: true,
                        price: StorePlansModel.price(micros: 2_990_000, currency: "EUR")
                    ) : nil
            )
        },
        applePeriod: { _ in
            billed == "elsewhere" ? nil : billed.map {
                StorePlansModel.Period(
                    ends: Date().addingTimeInterval(19 * 24 * 60 * 60), renews: $0 == "renews",
                    price: StorePlansModel.price(micros: 2_990_000, currency: "EUR")
                )
            }
        }
    )

    var body: some View {
        NavigationStack {
            List {
                Section("Plan") {
                    LabeledContent("Plan", value: Self.billed == nil ? "Free" : "Basic")
                }
                StorePlansSections(model: model)
            }
            .navigationTitle("Storage")
            .task { await model.load() }
        }
    }
}
#endif
