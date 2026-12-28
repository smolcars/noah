import Foundation
import Observation

@MainActor @Observable final class SendModel {
    static let amountRange: ClosedRange<UInt64> = 1...2_100_000_000_000_000
    static let zeroAmountError = "Enter an amount greater than zero."
    /// Amount shows it with the limit the amount broke (SendView); this is the text without one.
    static let amountLimitError = "Enter an amount this recipient accepts."
    static let subSatoshiError = "This recipient asks for a fraction of a satoshi, which can't be sent."
    var amount = "" {
        // Only Next asks for an amount; a valid one answers it. Other errors (an invalid paste) stay.
        didSet {
            if errorSource == Self.zeroAmountError, Self.amountRange.contains(sats) { errorSource = nil }
            if errorSource == Self.amountLimitError, acceptsAmount { errorSource = nil }
        }
    }
    var destination = "" {
        didSet {
            guard destination != oldValue else { return }
            recipientRevision += 1
            linkAmount = nil
            sharedRecipient = false
            sharedInvoice = nil
            keypadAfterNote = false
            if parsed.amount != nil { amount = ""; progress.amountConfirmed = false }
            parsed = SendDestination()
            route = nil
            comment = ""
            suggestions = []
            error = nil
            resolvingRecipient = false
            progress.recipientConfirmed = false
            progress.railConfirmed = false
            progress.selectedRail = nil
            progress.rails = []
            progress.selectedRailAvailable = nil
            if !isMax { progress.sourceConfirmed = false; source = nil }
            discardReview()
            payment = nil
            showReview = false
        }
    }
    private(set) var linkAmount: UInt64?
    private var recipientRevision = 0
    /// A request carried through upgrade keeps the extension's LNURL policy until the recipient changes.
    private var sharedRecipient = false
    private var sharedInvoice: (payment: SendPayment, invoice: String)?
    /// Stopped on To for a note after Amount's paste or scan: To's Next then keeps the keypad's turn, as the paste would have.
    private var keypadAfterNote = false
    private var reviewGeneration = 0
    var comment = ""
    var useFiat = false
    var btcPrice: Double?
    var fiatCurrency = "USD"
    var stage: SendStage = .amount
    var progress = SendProgress()
    var parsed = SendDestination()
    var route: SendRecipientRoute? {
        // Read once per lookup: To's notice, its error and the payment's payer data all come from this.
        didSet {
            payerDataResult = route.map { found in
                Result { try sharedRecipient ? found.sharePayerData() : LnurlPayerData.build(found.payerData, available: payerIdentity().fields) }
            }
        }
    }
    /// The LUD-18 payer data this Lightning address will be sent, or why it can't be paid.
    private var payerDataResult: Result<[String: String], any Error>?
    var source: SendSource?
    var pendingLightningHashes: Set<String> = []
    /// When Send last checked a payment's status by itself, on entry or every 30 s while a
    /// receipt shows. Both share it, so leaving and returning to Send doesn't add a check;
    /// "Check payment status" stays immediate.
    private(set) var lastAutomaticCheck: Date?
    var arkBalance: UInt64 = 0
    var onchainBalance: UInt64 = 0
    var onchainTotal: UInt64 = 0
    var suggestions: [String] = []
    var destinationError: SendDestinationError?
    private var errorSource: String?
    var error: String? {
        get { destinationError?.message(locale: "en") ?? errorSource }
        set { destinationError = nil; errorSource = newValue }
    }
    var busy = false
    var resolvingRecipient = false
    var quote: SendQuote?
    var payment: SendPayment?
    var showReview = false
    /// Send's camera, a cover over every step.
    var scanning = false
    /// Tap to pay is on screen (`SendTapView`).
    var tap: SendTap?
    let controller: SendPaymentController
    private let session: WalletSession
    private let resolveRecipient: (String) async throws -> SendRecipientRoute
    private let quotePayment: (SendPayment) async throws -> SendQuote
    private let discardQuote: (SendQuote) async -> Void
    /// The amount a BOLT12 offer fixes, or nil; the quote checks it again.
    private let offerAmount: (String) async throws -> UInt64?
    /// What Noah can send as LUD-18 payer data; the quote reads it again when it calls the address's callback.
    private let payerIdentity: () -> LnurlPayerIdentity
    /// Where to pay a Lightning address over Ark, for an amount in sats, a note and the payer data To showed.
    private let arkDestination: (SendArkRail, SendRecipientRoute, UInt64, String, [String: String]) async throws -> SendArkDestination
    init(session: WalletSession = .shared, controller: SendPaymentController = .shared,
         resolveRecipient: ((String) async throws -> SendRecipientRoute)? = nil,
         quotePayment: ((SendPayment) async throws -> SendQuote)? = nil,
         discardQuote: ((SendQuote) async -> Void)? = nil,
         offerAmount: ((String) async throws -> UInt64?)? = nil,
         payerIdentity: (() -> LnurlPayerIdentity)? = nil,
         arkDestination: ((SendArkRail, SendRecipientRoute, UInt64, String, [String: String]) async throws -> SendArkDestination)? = nil) {
        self.session = session
        self.controller = controller
        self.resolveRecipient = resolveRecipient ?? { try await SendRecipientService.resolve($0, session: session) }
        self.quotePayment = quotePayment ?? { try await session.quoteSendOnceOpen($0) }
        self.discardQuote = discardQuote ?? { await session.discardSend($0) }
        self.offerAmount = offerAmount ?? { try await session.sendOfferAmount($0) }
        self.payerIdentity = payerIdentity ?? { .stored() }
        self.arkDestination = arkDestination ?? {
            try await SendRecipientService.arkDestination($0, route: $1, sats: $2, comment: $3, payerData: $4, session: session)
        }
    }
    var isMax: Bool { progress.entry == .max }
    var sats: UInt64 {
        if isMax { return SendFlow.maxBalance(source: source, onchain: onchainBalance, offchain: arkBalance) }
        if useFiat, let btcPrice {
            return UInt64(max(0, FiatCurrency.fiatToSats(Double(amount) ?? .nan, btcPrice: btcPrice)))
        }
        return UInt64(amount) ?? 0
    }
    var matchingRoute: SendRecipientRoute? {
        guard parsed.destinationType == "lnurl", let route,
              route.destination == SendDestination.cleaned(destination).lowercased() else { return nil }
        return route
    }
    /// Whether an LNURL-pay recipient's limits take this amount; true for every other recipient.
    var acceptsAmount: Bool {
        guard let route = matchingRoute else { return true }
        return route.acceptedSats?.contains(sats) == true
    }
    /// What To's notice says Noah will share with this Lightning address (LUD-18); nil when it asks for nothing Noah has
    /// saved, or for something Noah can't send.
    var payerShare: LnurlPayerData.Share? {
        guard matchingRoute != nil, let shared = try? payerDataResult?.get() else { return nil }
        return LnurlPayerData.Share(shared)
    }
    /// Why this Lightning address can't be paid: it requires payer data Noah can't send.
    private var payerDataFailure: SendFailure? {
        guard matchingRoute != nil, case .failure(let failure) = payerDataResult else { return nil }
        return failure as? SendFailure
    }
    /// What To showed this Lightning address will be sent.
    private var sharedPayerData: [String: String] { (try? payerDataResult?.get()) ?? [:] }
    var rails: [SendRail] {
        if sharedRecipient, parsed.destinationType == "lnurl" { return [.lightning] }
        if parsed.destinationType == "lnurl", matchingRoute?.arkRail(sats: sats, comment: comment, payerData: sharedPayerData) != nil {
            return [.ark, .lightning]
        }
        return SendFlow.rails(type: parsed.destinationType, request: parsed.bip321)
    }
    /// The note takes Ark away: Ark pays without it, but only an option that reports the payment carries a note.
    var noteSendsOverLightning: Bool {
        guard !sharedRecipient, !comment.isEmpty, parsed.destinationType == "lnurl", let route = matchingRoute else { return false }
        return route.arkRail(sats: sats, comment: "", payerData: sharedPayerData) != nil
            && route.arkRail(sats: sats, comment: comment, payerData: sharedPayerData) == nil
    }
    var availability: [String: Bool] {
        let invoice = parsed.bip321?["lightningInvoice"] ?? destination
        let pending = PaymentEncoding.invoice(invoice)?.hash.map { pendingLightningHashes.contains($0) } ?? false
        return [
            "ark": sats > 0 && arkBalance >= sats, "lightning": sats > 0 && (arkBalance >= sats || pending || parsed.destinationType == "lnurl"),
            "onchain": isMax || (sats > 0 && (arkBalance >= sats || onchainBalance >= sats)),
        ]
    }
    var sources: [SendSource] {
        SendSource.allCases.filter {
            let balance = $0 == .offchain ? arkBalance : onchainBalance
            return isMax ? balance > 0 : sats > 0 && balance >= sats
        }
    }
    func load() async {
        do {
            // A link can open Send while the wallet reopens. Keep the last balance until then.
            let balance = try await session.summary()?.balance
            arkBalance = balance?.ark.spendable ?? arkBalance
            onchainBalance = balance?.onchain.confirmed ?? onchainBalance
            onchainTotal = balance?.onchain.total ?? onchainTotal
        } catch { self.error = "Unable to read available balances." }
        pendingLightningHashes = (try? await session.pendingSendLightningHashes()) ?? []
        if untilAutomaticCheck() == .zero { await automaticStatusCheck() }
    }

    /// How long until the next automatic status check is due.
    func untilAutomaticCheck(at now: Date = Date()) -> Duration {
        guard let last = lastAutomaticCheck else { return .zero }
        let remaining = SendReceiptRefresh.interval - now.timeIntervalSince(last)
        return remaining > 0 ? .seconds(remaining) : .zero
    }

    /// The entry check on the shared clock: now when it's due, otherwise once the 30 s window
    /// passes, so a skipped check is late, never lost (an uncertain Lightning or Ark payment
    /// has no periodic check to make it up).
    func entryStatusCheck(now: () -> Date = Date.init,
                          sleep: (Duration) async throws -> Void = { try await Task.sleep(for: $0) }) async {
        let wait = untilAutomaticCheck(at: now())
        if wait > .zero { do { try await sleep(wait) } catch { return } }
        // The periodic check may have run meanwhile.
        guard untilAutomaticCheck(at: now()) == .zero else { return }
        await automaticStatusCheck(at: now())
    }

    /// Today's status check, run automatically; recorded when there's an attempt to check.
    func automaticStatusCheck(at now: Date = Date()) async {
        if controller.attempt != nil || controller.state == .storageBlocked { lastAutomaticCheck = now }
        await controller.checkStatus()
    }
    /// This attempt's Lightning send while bark is still paying it.
    var pendingHash: String? { controller.attempt?.pending?.paymentHash }

    /// While Send shows a payment bark is still paying; the 30 s automatic check still drives it.
    func watchPending() async {
        await SendPendingWatch.run(controller: controller) { [session] in try await session.pendingSendLightningHashes() }
    }
    func maxSend() {
        guard !controller.locked else { return }
        discardReview()
        progress = SendProgress(entry: .max)
        error = nil
        source = nil
        parsed = SendDestination()
        destination = ""
        quote = nil
        stage = .source
    }
    func recipientFirst() {
        progress.entry = .recipientFirst
        stage = .recipient
    }
    /// Amount's Next: an empty amount with no recipient yet goes on to To, recipient-first (send-receive.md).
    func nextFromAmount() async {
        if amount.isEmpty && !progress.recipientConfirmed { recipientFirst() } else { await continueStage() }
    }
    func previewRecipient() async {
        let candidate = destination
        let revision = recipientRevision
        let preview = SendDestination.parse(candidate)
        // One already looked up keeps what To made of it, such as a fixed amount.
        guard preview.destinationType == "lnurl", matchingRoute == nil else {
            resolvingRecipient = false
            return
        }
        // The note field needs the type as well as the route.
        parsed = preview
        resolvingRecipient = true
        defer { if revision == recipientRevision { resolvingRecipient = false } }
        let resolved = try? await resolveRecipient(SendDestination.cleaned(candidate).lowercased())
        guard !Task.isCancelled, revision == recipientRevision else { return }
        // Next may have looked the recipient up meanwhile; what it applied (a fixed amount, say) stands, and a later lookup
        // can't add payer data To didn't show.
        if matchingRoute == nil { route = resolved }
    }
    /// `keepingKeypad`: a recipient without its own amount leaves the amount unconfirmed, even
    /// one confirmed by an earlier Next, so Amount comes next with whatever is typed.
    /// An offer that fixes its amount behaves like an invoice with one. False: stop here, superseded or unresolved.
    private func applyOfferAmount() async -> Bool {
        let revision = recipientRevision
        do {
            let fixed = try await offerAmount(SendDestination.cleaned(destination))
            guard revision == recipientRevision else { return false }
            if let fixed { parsed.amount = Decimal(fixed); parsed.isAmountEditable = false }
            return true
        } catch {
            guard revision == recipientRevision else { return false }
            self.error = "Unable to resolve this recipient. Please check the address."
            return false
        }
    }

    /// An LNURL-pay recipient, looked up unless the preview already has: one whose limits leave a single whole-sat
    /// amount behaves like an invoice with one. False: stop here, superseded, unresolved or unpayable.
    private func applyLnurlRoute() async -> Bool {
        if matchingRoute == nil {
            let revision = recipientRevision
            do {
                let resolved = try await resolveRecipient(SendDestination.cleaned(destination).lowercased())
                guard revision == recipientRevision else { return false }
                route = resolved
                guard matchingRoute != nil else { throw SendFailure.invalid }
            } catch {
                guard revision == recipientRevision else { return false }
                self.error = Self.lookupError(error)
                return false
            }
        }
        guard let accepted = matchingRoute?.acceptedSats else {
            error = Self.subSatoshiError
            return false
        }
        if let linkAmount, !accepted.contains(linkAmount) {
            error = Self.amountLimitError
            return false
        }
        if linkAmount != nil || accepted.lowerBound == accepted.upperBound {
            parsed.amount = Decimal(linkAmount ?? accepted.lowerBound)
            parsed.isAmountEditable = false
        }
        return true
    }

    func acceptRecipient(keepingKeypad fromKeypad: Bool = false) async {
        guard !busy, !controller.locked else { return }
        applyShortLink()
        let keepingKeypad = fromKeypad || keypadAfterNote
        busy = true
        error = nil
        defer { busy = false }
        let previousFixedAmount = parsed.amount
        parsed = SendDestination.parse(destination)
        if previousFixedAmount != nil && parsed.amount == nil {
            amount = ""
            progress.amountConfirmed = false
        }
        progress.recipientConfirmed = false
        progress.railConfirmed = false
        guard let type = parsed.destinationType, parsed.error == nil else {
            error = "Enter a valid Bitcoin, Lightning, or Ark destination."
            destinationError = parsed.error
            return
        }
        if isMax && (!SendFlow.canMax(type: type, request: parsed.bip321) || parsed.amount != nil) {
            error = "MAX requires an on-chain address without a fixed amount."
            return
        }
        if type == "offer", await !applyOfferAmount() { return }
        let resolvingNow = type == "lnurl" && matchingRoute == nil
        if type == "lnurl", await !applyLnurlRoute() { return }
        if let fixed = parsed.amount {
            // swiftlint:disable:next legacy_objc_type - Decimal converts to an integer only through NSDecimalNumber
            let number = NSDecimalNumber(decimal: fixed)
            guard fixed <= 2_100_000_000_000_000, fixed == Decimal(number.uint64Value) else {
                error = "The invoice must request whole satoshis."
                return
            }
            amount = String(number.uint64Value)
            useFiat = false
            progress.amountConfirmed = true
        }
        if type == "lnurl", !lnurlAccepted(resolvingNow: resolvingNow, keepingKeypad: keepingKeypad) { return }
        progress.recipientConfirmed = true
        keypadAfterNote = false
        if keepingKeypad { progress.amountConfirmed = parsed.amount != nil } else if sats > 0 { progress.amountConfirmed = true }
        // An amount typed first that this recipient doesn't accept goes back to Amount, kept for editing.
        let outsideLimits = progress.amountConfirmed && !acceptsAmount
        if outsideLimits { progress.amountConfirmed = false }
        progress.selectedRail = isMax ? .onchain : SendFlow.recommend(rails, availability: availability)
        await advance()
        if outsideLimits { error = Self.amountLimitError }
    }
    /// A looked-up Lightning address ready to pay. False when To stays: with an error while the address requires payer data
    /// Noah can't send, or after a lookup To hasn't shown yet (`resolvingNow`: a scan, paste or tapped result) that takes a
    /// note or will be sent payer data.
    private func lnurlAccepted(resolvingNow: Bool, keepingKeypad: Bool) -> Bool {
        let failure = payerDataFailure
        if let failure { error = failure.errorDescription }
        let unseen = resolvingNow && (((matchingRoute?.commentAllowed ?? 0) > 0 && comment.isEmpty) || payerShare != nil)
        guard failure != nil || unseen else { return true }
        keypadAfterNote = keepingKeypad
        stage = .recipient
        return false
    }
    func advance() async {
        error = nil
        progress.rails = rails
        progress.sourceOptions = sources
        if !progress.railConfirmed && !isMax {
            progress.selectedRail = SendFlow.recommend(rails, availability: availability)
        }
        progress.selectedRailAvailable = progress.selectedRail.map { availability[$0.rawValue] ?? false }
        if let selected = source, !sources.contains(selected) {
            source = nil
            progress.sourceConfirmed = false
        }
        if sources.count == 1 && source == nil { source = sources[0] }
        stage = progress.next
        if stage == .review { await review() }
    }
    func continueStage() async {
        guard !busy, !controller.locked else { return }
        switch stage {
        case .amount:
            guard Self.amountRange.contains(sats) else {
                error = Self.zeroAmountError
                return
            }
            guard acceptsAmount else {
                error = Self.amountLimitError
                return
            }
            progress.amountConfirmed = true
        case .recipient:
            await acceptRecipient()
            return
        case .method:
            guard let selected = progress.selectedRail, availability[selected.rawValue] == true else {
                error = "Insufficient funds for this payment method."
                return
            }
            progress.railConfirmed = true
        case .source:
            guard let source, sources.contains(source) else {
                error = "Choose a balance with sufficient funds."
                return
            }
            progress.sourceConfirmed = true
            if isMax { progress.selectedRail = .onchain }
        case .review: break
        }
        await advance()
    }
    func review() async {
        discardReview()
        busy = true
        let generation = reviewGeneration, revision = recipientRevision
        defer { busy = false }
        do {
            guard let rail = progress.selectedRail else { throw SendFailure.invalid }
            // One amount throughout: in fiat, sats follow the price, which can move while the callback answers.
            let amountSats = sats
            var method = parsed.destinationType ?? ""
            var target = SendDestination.cleaned(destination)
            var arkReport: String?
            if method == "lnurl" { target = target.lowercased() }
            if let request = parsed.bip321 {
                guard let selected = SendFlow.method(rail: rail, request: request) else { throw SendFailure.invalid }
                method = selected
                guard let key = SendDestination.requestKeys[selected], let value = request[key] else { throw SendFailure.invalid }
                target = value
            }
            if method == "lnurl", let ark = try await lnurlArkDestination(rail: rail, sats: amountSats) {
                method = "ark"
                target = ark.address
                arkReport = ark.report
            }
            // A BIP-321 invoice may carry an amount even when its URI does not.
            if method == "lightning", let fixed = PaymentEncoding.invoice(target)?.sats, fixed > 0,
               fixed != Decimal(amountSats) {
                throw SendFailure.invalid
            }
            var payment = SendPayment(
                destination: target, method: method, amount: amountSats, source: rail == .onchain ? source : nil, max: isMax,
                comment: comment)
            payment.arkReport = arkReport
            // The quote sends only what To showed.
            if method == "lnurl", let shared = try payerDataResult?.get(), !shared.isEmpty { payment.payerData = shared }
            if parsed.destinationType == "lnurl", SendDestination.isLightningAddress(destination) {
                payment.repeatMetadata = try SendPayment.metadata(
                    destination: destination, comment: comment, amount: amount,
                    fiatCurrency: useFiat ? fiatCurrency : nil)
            }
            try SendMaxValidation.available(payment)
            let reviewed = try await quoteForReview(payment)
            // Back can dismiss Review while a one-use callback is in flight. Keep only its invoice for the same recipient.
            if sharedRecipient, revision == recipientRevision, let invoice = reviewed.resolvedInvoice { sharedInvoice = (payment, invoice) }
            guard !Task.isCancelled, generation == reviewGeneration else {
                await discardQuote(reviewed)
                return
            }
            quote = reviewed
            self.payment = payment
            showReview = true
        } catch is OutsideLimits {
            guard !Task.isCancelled, generation == reviewGeneration else { return }
            progress.amountConfirmed = false
            stage = .amount
            self.error = Self.amountLimitError
        } catch {
            guard !Task.isCancelled, generation == reviewGeneration else { return }
            self.error =
                (error as? SendFailure)?.errorDescription
                    ?? "Unable to prepare this payment. Check the destination and available funds."
            stage = .recipient
        }
    }
    /// After Back, re-quote the same invoice without invoking a one-use callback again.
    /// Only the invoice survives, never a fee, approval, or wallet reservation.
    private func quoteForReview(_ payment: SendPayment) async throws -> SendQuote {
        guard sharedRecipient, payment.method == "lnurl", let saved = sharedInvoice,
              saved.payment.destination == payment.destination, saved.payment.amount == payment.amount, saved.payment.comment == payment.comment,
              let invoice = PaymentEncoding.invoice(saved.invoice), invoice.expires > .now
        else { return try await quotePayment(payment) }
        try SendRecipientService.validateInvoice(saved.invoice, amount: payment.amount)
        var resolved = payment
        resolved.method = "lightning"
        resolved.destination = saved.invoice
        var fresh = try await quotePayment(resolved)
        fresh.resolvedInvoice = saved.invoice
        return fresh
    }

    private struct OutsideLimits: Error {}
    /// Where an LNURL-pay recipient is paid on the Ark rail, else nil to pay its invoice: a note, and payer data a payment
    /// option can't carry, go only through an option that reports the payment. Throws when the amount or note doesn't fit the
    /// recipient's limits.
    private func lnurlArkDestination(rail: SendRail, sats: UInt64) async throws -> SendArkDestination? {
        guard let route = matchingRoute else { throw SendFailure.invalid }
        // A fiat amount can drift out of the limits Amount checked.
        guard route.acceptedSats?.contains(sats) == true else { throw OutsideLimits() }
        let (msat, overflow) = sats.multipliedReportingOverflow(by: 1000)
        guard !overflow, msat >= route.minMsat, msat <= route.maxMsat,
              comment.utf16.count <= route.commentAllowed
        else { throw SendFailure.invalid }
        guard rail == .ark, let ark = route.arkRail(sats: sats, comment: comment, payerData: sharedPayerData) else { return nil }
        // As on Lightning, the callback gets only what To showed.
        let shared = try route.arkReports(sats: sats) ? payerDataResult?.get() ?? [:] : [:]
        return try await arkDestination(ark, route, sats, comment, shared)
    }
    /// A service that refused says why; anything else is the recipient's lookup failing.
    static func lookupError(_ error: Error) -> String {
        if let failure = error as? SendFailure, case .refused = failure, let message = failure.errorDescription { return message }
        return "Unable to resolve this recipient. Please check the address."
    }
    func discardReview() {
        reviewGeneration += 1
        if let quote { Task { await discardQuote(quote) } }
        quote = nil
    }
    func reset() {
        guard !controller.locked else { return }
        discardReview()
        amount = ""
        destination = ""
        comment = ""
        useFiat = false
        parsed = SendDestination()
        route = nil
        progress = SendProgress()
        source = nil
        stage = .amount
        showReview = false
        quote = nil
        payment = nil
        error = nil
    }
    /// Consume only when editable; the normal recipient step validates and chooses rails again.
    func consumeRepeatPayment(_ pending: inout RepeatPayment?, currency: String) {
        guard let repeatPayment = pending, !controller.locked, !busy else { return }
        pending = nil
        reset()
        destination = repeatPayment.destination
        let prefill = repeatPayment.prefill(preferredCurrency: currency)
        amount = prefill.amountInput
        useFiat = prefill.amountMode == "FIAT"
        fiatCurrency = currency
        comment = repeatPayment.comment
        progress = SendProgress(entry: .recipientFirst)
        stage = .recipient
    }

    func toggleCurrency() {
        // A fixed amount stays in sats: a fiat round trip could round it away from what the request asks for.
        guard parsed.isAmountEditable, let btcPrice else { return }
        let sats = sats
        // The currency first, so amount's didSet checks the converted text in it.
        useFiat.toggle()
        if sats == 0 {
            amount = ""
        } else {
            let converted =
                useFiat ? FiatCurrency.satsToFiat(Int64(sats), btcPrice: btcPrice, currency: fiatCurrency) : String(sats)
            // Leave empty when the amount rounds to zero (e.g. 1 sat -> "0.00") so typing doesn't append to "0.00".
            amount = (Double(converted) ?? 0) == 0 ? "" : converted
        }
    }
}

extension SendModel {
    /// Show the recipient while editing, but keep the full URL in To until Next.
    var recipientAddress: String { ServerEndpoint.shortPayment(destination)?.address ?? destination }

    private func applyShortLink() {
        guard let link = ServerEndpoint.shortPayment(destination) else { return }
        let fromShare = sharedRecipient
        destination = link.address
        linkAmount = link.sats
        sharedRecipient = fromShare
    }

    /// A scanned or pasted recipient. From Amount it's checked there: a request with its own
    /// amount fills both and goes on to Method or Review, one without keeps the keypad's turn
    /// (with any amount typed) and shows the recipient, and one that isn't a destination keeps
    /// today's error on Amount.
    func importRecipient(_ value: String, fromShare: Bool = false) async {
        destination = SendDestination.imported(value)
        linkAmount = nil
        sharedRecipient = fromShare
        let fromAmount = stage == .amount
        if fromAmount { progress.entry = .recipientFirst } else { stage = .recipient }
        await acceptRecipient(keepingKeypad: fromAmount)
    }
}
