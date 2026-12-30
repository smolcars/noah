import Foundation
import Observation

struct SendPayment: Codable, Equatable, Sendable {
    var destination: String
    var method: String
    var amount: UInt64
    var source: SendSource?
    var max = false
    var comment = ""
    var repeatMetadata: String?
    /// LUD-18 payer data the payer agreed to send: what To showed, or the saved identity for a recurring payment.
    var payerData: [String: String]? // swiftlint:disable:this discouraged_optional_collection - persisted send journal field; older records lack it
    /// Where an Ark payment through a `bark` option reports the VTXOs it created (docs/lnurl_pay.md, "Report"). Journaled
    /// before paying; a capability, never logged.
    var arkReport: String?

    static func metadata(destination: String, comment: String, amount: String, fiatCurrency: String?) throws -> String {
        var details: [String: Any] = [
            "version": 1, "destination": SendDestination.cleaned(destination).lowercased(), "comment": comment,
            "amount_mode": fiatCurrency == nil ? "sats" : "fiat", "amount_value": amount,
        ]
        if let fiatCurrency { details["fiat_currency"] = fiatCurrency }
        return try String(json: JSONSerialization.data(withJSONObject: ["noah": ["repeat_payment": details]]))
    }
}
struct SendQuote: Codable, Sendable, Equatable {
    var amount: UInt64
    var fee: UInt64
    var total: UInt64
    var feeRate: UInt64?
    var approximate = false
    // swiftlint:disable:next discouraged_optional_collection - persisted send journal fields; older records lack them
    var vtxoIDs: [String]?
    var walletIdentity: SendWalletIdentity?
    var checkpoint: SendLightningCheckpoint?
    var resolvedInvoice: String?
    var prepared: SendPreparedTransaction?
    var recipientIsEstimated: Bool { vtxoIDs?.isEmpty == false }
    var recipientDescription: String { recipientIsEstimated ? "Recipient receives about \(amount) sats" : "\(amount) sats" }
    static let recipientEstimateExplanation = "Fee is an estimate set when sent. It comes out of this total."
    static let feeEstimateExplanation = "Fee is an estimate set when sent. It can rise if more coins are needed."
}
struct SendReceipt: Codable, Equatable, Sendable {
    static let broadcastPendingMessage = "Submitted, awaiting broadcast. Noah will keep retrying the broadcast. Do not send this payment again."
    static let submittedMessage = "Submitted. Refresh to check network status. Do not send this payment again."
    static let uncertainMessage = "Noah has not confirmed the final outcome. Do not pay again. Checking status will never submit another payment."

    var amount: UInt64
    var txid: String?
    var paymentHash: String?
    var movementID: UInt32?
    // swiftlint:disable discouraged_optional_boolean - persisted send journal fields; older records lack them
    var amountIsEstimated: Bool?
    var amountIsPending: Bool?
    // swiftlint:enable discouraged_optional_boolean
    var status: Status?
    var fee: UInt64?
    var proof: Proof?
    // swiftlint:disable:next discouraged_optional_boolean - persisted send journal fields; older records lack them
    var broadcastRetryPending: Bool?
    var confirmedConflictTxid: String?
    var chainStatus: ChainTransactionStatus?
    // Lookup failures are display state, never durable payment evidence.
    var chainStatusError: String?
    /// The VTXOs a paid Ark payment created for the recipient, read from its movement while the wallet that paid was open,
    /// for its report (docs/lnurl_pay.md, "Report"). Nil without a report URL.
    var reportVtxoIDs: [String]? // swiftlint:disable:this discouraged_optional_collection - persisted send journal field; older records lack it
    private enum CodingKeys: String, CodingKey {
        case amount, txid, paymentHash, movementID, amountIsEstimated, amountIsPending, status, fee, proof
        case broadcastRetryPending, confirmedConflictTxid, chainStatus, reportVtxoIDs
    }
    // swiftlint:disable:next raw_value_for_camel_cased_codable_enum - case names are the wire strings; SwiftFormat strips equal raw values
    enum Proof: String, Codable, Sendable { case preparedTxid, submitReturnedTxid, actualMovement, submitReturnedArkSuccess }
    enum Status: String, Codable, Sendable { case submitted, confirmed, unlocated, conflicted }
    var isUnresolved: Bool { status == .unlocated || status == .conflicted }
    var conflictDescription: String? {
        confirmedConflictTxid
            .map { "This transaction cannot confirm on the current chain: a confirmed different transaction (\($0)) spends one of its inputs." }
    }
    var amountDescription: String {
        amountIsPending == true ? "Recipient amount pending" : "\(amountIsEstimated == true ? "About " : "")\(amount) sats"
    }
    var isSubmitted: Bool { txid != nil && status != .confirmed }
    func isProven(for payment: SendPayment, knownHash: String? = nil, alreadyPaid: Bool = false) -> Bool {
        switch proof {
        case .submitReturnedArkSuccess:
            return payment.method == "ark" && amount > 0 && amount == payment.amount
                && txid == nil && paymentHash == nil && amountIsPending != true
        case .preparedTxid:
            return payment.method == "onchain" && payment.source == .onchain && txid?.isEmpty == false
                && amount > 0 && (payment.max || amount == payment.amount)
        case .submitReturnedTxid:
            return payment.method == "onchain" && txid?.isEmpty == false
                && (amount > 0 || (payment.max && payment.source == .offchain && amountIsPending == true))
                && (payment.max || amount == payment.amount)
        case .actualMovement:
            return ["lightning", "offer", "lnurl"].contains(payment.method)
                && txid == nil && paymentHash?.isEmpty == false && movementID != nil
                // An amountless invoice's already-paid receipt has no numbers it can prove (SendReconciliation.alreadyPaid).
                && (fee != nil && amount > 0 || alreadyPaid && fee == nil && amount == 0)
                && (alreadyPaid || amount == payment.amount)
                && (payment.method != "lightning" || paymentHash == (knownHash ?? PaymentEncoding.invoice(payment.destination)?.hash))
        case nil: return false
        }
    }
}
struct SendWalletIdentity: Codable, Equatable, Sendable {
    var fingerprint: String
    var network: String
}

struct SendSnapshot: Codable, Sendable {
    var movementIDs: Set<UInt32>
    // swiftlint:disable:next discouraged_optional_collection - persisted send journal fields; older records lack them
    var bdkTxids: Set<String>?
    var resolvedInvoice: String?
    var walletIdentity: SendWalletIdentity?
    var checkpoint: SendLightningCheckpoint?
    /// Whether bark had a paid record for the invoice's hash before this attempt was submitted. A failed attempt never
    /// writes one, so it tells a retried invoice's own success from one paid before. Nil without an invoice hash, and
    /// in journals from before it was recorded.
    var invoicePaid: Bool? // swiftlint:disable:this discouraged_optional_boolean - persisted send journal fields; older records lack them
}
enum SendFailure: LocalizedError, Equatable {
    case invalid, insufficient, expired, ownAddress, feeChanged, unresolved, fundsChanged, constructionFailed, lightningInProgress, recurringStopped
    /// An LNURL service's LUD-06 error: its own words, prefixed by its host (`SendRecipientService.refusal`), or nil when it
    /// gave none.
    case refused(String?)
    case payerDataUnsupported, payerDataMissing, shareStopped
    var errorDescription: String? {
        switch self {
        case .refused(let message): message ?? "The recipient's service refused this payment."
        case .payerDataUnsupported: "This recipient requires details Noah can't share."
        case .payerDataMissing: "This recipient requires your name or Lightning address. Add it in Settings, then try again."
        case .shareStopped: "Payment not sent"
        case .recurringStopped: "Recurring payment stopped before submission. No payment was sent."
        case .lightningInProgress: "Another Lightning payment is still in progress. Try again once it completes."
        case .constructionFailed: "The transaction could not be built. No payment was submitted. Review the amount and fee."
        case .fundsChanged: "The available funds changed. Review the payment again."
        case .invalid: "Enter a valid destination and a whole-satoshi amount greater than zero."
        case .insufficient: "The selected balance cannot cover this payment and its fee."
        case .expired: "This Lightning invoice has expired. Request a new invoice."
        case .ownAddress:
            "Your Ark balance cannot be swept to this wallet's own onchain address. Use an external Bitcoin address."
        case .feeChanged: "The amount or fee changed. Review the payment again."
        case .unresolved: "This payment may have been sent. Check its status before making another payment."
        }
    }
}

/// Explicit proof that submission stopped before the SDK could record or broadcast a payment.
struct SendNotSubmitted: Error { let reason: SendFailure }
struct SendAlreadyPaid: Error { let receipt: SendReceipt }
struct SendExistingLightning: Error { let progress: SendLightningProgress }
/// Paid without waiting (async-payments.md): bark took this attempt's send and is still paying it.
struct SendLightningPending: Error { let checkpoint: SendLightningCheckpoint }
struct SendLightningProgress: Codable, Equatable, Sendable {
    var amount: UInt64
    var fee: UInt64
    var message: String { "A payment of \(amount.formatted()) sats for this invoice is already in progress. Do not pay again." }
}

/// Stored before funds can move. Weak history matches never authorize another attempt.
@MainActor @Observable final class SendPaymentController {
    enum State: Equatable, Sendable {
        case ready, submitting, uncertain
        case succeeded(SendReceipt)
        case alreadyPaid(SendReceipt)
        case failed, storageBlocked
    }
    struct Attempt: Codable, Sendable {
        var recurringAttemptID: UUID?
        var recurringOccurrenceKey: String?
        var walletIdentity: SendWalletIdentity?
        // swiftlint:disable:next discouraged_optional_boolean - persisted send journal fields; older records lack them
        var inspectionPending: Bool?
        var safetyVersion: Int? = 3
        var broadcastingTxid: String?
        var payment: SendPayment
        var snapshot: SendSnapshot
        var receipt: SendReceipt?
        var alreadyPaid: SendReceipt?
        var failed = false
        var startedAt: Date? = Date()
        var paymentHash: String?
        var quote: SendQuote?
        // swiftlint:disable:next discouraged_optional_collection - persisted send journal fields; older records lack them
        var candidates: [SendCandidate]?
        var failureMessage: String?
        var existingLightning: SendLightningProgress?
        /// This attempt's own Lightning send while bark reports it in progress. Status checks may drive it; they
        /// never pay. Cleared by every other resolution.
        var pending: SendLightningCheckpoint?
        // swiftlint:disable:next discouraged_optional_collection - persisted send journal fields; older records lack them
        var possibleTxids: [String]?

        /// Bark is paying this attempt's send and the server may still be retrying: nothing to check or override yet.
        func isPaying(at now: Date = Date()) -> Bool {
            pending != nil && now.timeIntervalSince(startedAt ?? .distantPast) < SendLightningSubmission.overdueAfter
        }
    }
    struct Dependencies {
        var prepare: @Sendable (SendPayment, SendQuote) async throws -> SendSnapshot
        var pay: @Sendable (SendPayment, SendQuote, SendSnapshot) async throws -> SendReceipt
        var reconcile: @Sendable (Attempt) async throws -> Resolution
        var read: () throws -> Attempt?
        var write: (Attempt?) throws -> Void
        var identity: (() throws -> SendWalletIdentity)?
        var discard: @Sendable (SendQuote) async -> Void = { _ in }
        var withReservation: @Sendable (@escaping @MainActor @Sendable () async -> Void) async throws -> Void = { await $0() }
        var auditOverride: (SendOverrideAudit) throws -> Void = { _ in }
        var withRecurringReservation: (@Sendable (@escaping @MainActor @Sendable () async -> Void) async throws -> Void)?
        var recurringEvidence: ((Attempt, Int, Int, State, String?) throws -> Void)?
        var guardedPay: (@Sendable (SendPayment, SendQuote, SendSnapshot, @escaping @Sendable () throws -> Void) async throws -> SendReceipt)?
        /// A payment proven paid, by its submission or a later check: an Ark payment's report goes out from here. It's called
        /// before Send shows the payment as sent and should save the report before returning, as Done discards the journal.
        var paid: @Sendable (SendPayment, SendReceipt) -> Void = { _, _ in }
    }
    enum Resolution: Sendable, Equatable {
        case uncertain
        case paid(SendReceipt)
        case alreadyPaid(SendReceipt)
        case candidates([SendCandidate])
        case inProgress(SendLightningProgress)
        case pending(SendLightningCheckpoint)
        case possibleTransactions([String])
        case failed
    }
    static let shared = SendPaymentController(dependencies: .live())
    private let dependencies: Dependencies
    @ObservationIgnored private var payers: Set<String> = []
    /// Someone is making a payment on a screen in front. An automatic recurring payment waits: it would take over that screen.
    var paying: Bool { !payers.isEmpty }
    func paying(_ screen: String, _ active: Bool) {
        if active { payers.insert(screen) } else { payers.remove(screen) }
    }
    private(set) var state: State = .ready
    private(set) var attempt: Attempt?
    private(set) var message: String?
    private(set) var checking = false
    private var task: Task<Void, Never>?
    var persistRecurringEvidence: ((Attempt, Int, Int, State, String?) throws -> Void)?
    private var recurringEvidenceDurable = false
    private var unboundJournal: Attempt?
    private(set) var generation = 0
    private var walletGeneration = 0
    var locked: Bool { state != .ready }
    /// A Lightning payment of Send's own (never a recurring one) that bark was still paying: what a
    /// `lightning_send_finished` push checks.
    var lightningSendPending: Bool { state == .uncertain && attempt?.pending != nil && attempt?.recurringOccurrenceKey == nil }

    init(dependencies: Dependencies) {
        self.dependencies = dependencies
        persistRecurringEvidence = dependencies.recurringEvidence
        reloadForWalletChange()
    }
    func reloadAfterSharing() {
        // A cold host may have read the extension's inspection journal mid-send.
        // Reclaim grants exclusive access to the final state, including a removed journal.
        if state != .submitting { reloadForWalletChange() }
    }
    func reloadForWalletChange() {
        loadAttempt(nil)
    }
    private func loadAttempt(_ retained: Attempt?) {
        recurringEvidenceDurable = false
        generation += 1
        walletGeneration += 1
        checking = false
        attempt = retained
        state = .ready
        message = nil
        unboundJournal = nil
        do {
            if var saved = try retained ?? dependencies.read() {
                if let identity = dependencies.identity {
                    let current = try identity()
                    guard let owner = saved.walletIdentity else {
                        // No historic identity/epoch proves ownership. Never display or drive this journal.
                        attempt = nil
                        unboundJournal = saved
                        state = .uncertain
                        message = "This legacy payment has no wallet identity. Check your history and recipient before discarding it."
                        return
                    }
                    guard owner == current else {
                        attempt = nil
                        try dependencies.write(nil)
                        return
                    }
                }
                // Retain the original read-only evidence until migration is durable.
                attempt = saved
                // Older MAX receipts used the quote as the outcome; retain identity but await actual outputs.
                if saved.payment.max, saved.payment.source == .offchain,
                   saved.receipt?.proof == .submitReturnedTxid, saved.receipt?.amountIsPending == nil {
                    saved.receipt?.amount = 0
                    saved.receipt?.fee = nil
                    saved.receipt?.amountIsPending = true
                    try dependencies.write(saved)
                }
                let old = saved.safetyVersion != 3
                let unsafeReceipt = saved.receipt.map { old || !$0.isProven(for: saved.payment, knownHash: saved.paymentHash) } ?? false
                let unsafeAlreadyPaid = saved.alreadyPaid
                    .map { old || !$0.isProven(for: saved.payment, knownHash: saved.paymentHash, alreadyPaid: true) } ?? false
                if old || unsafeReceipt || unsafeAlreadyPaid {
                    // v1 and early v2 could fabricate receipts. Their txids are evidence, never identity.
                    let txids = [unsafeReceipt ? saved.receipt?.txid : nil,
                                 unsafeAlreadyPaid ? saved.alreadyPaid?.txid : nil].compactMap(\.self)
                    if !txids.isEmpty {
                        saved.possibleTxids = Array(Set((saved.possibleTxids ?? []) + txids)).sorted()
                    }
                    if unsafeReceipt { saved.receipt = nil }
                    if unsafeAlreadyPaid { saved.alreadyPaid = nil }
                    saved.failed = false
                    saved.safetyVersion = 3
                    saved.failureMessage = "This saved payment outcome could not be verified. It may have been sent. Check history before sending again."
                    try dependencies.write(saved)
                }
                attempt = saved
                let outcome = saved.alreadyPaid.map(State.alreadyPaid)
                    ?? saved.receipt.map { $0.isUnresolved ? .uncertain : .succeeded($0) }
                    ?? (saved.failed ? .failed : .uncertain)
                message = saved.failureMessage ?? saved.receipt?.chainStatusError
                if saved.recurringOccurrenceKey != nil {
                    guard let persistRecurringEvidence else { throw SendFailure.unresolved }
                    try persistRecurringEvidence(saved, generation, walletGeneration, outcome, message)
                    recurringEvidenceDurable = true
                }
                state = outcome
                // A paid Ark payment's report again, in case Noah stopped before saving it; a saved one isn't saved twice.
                if case .succeeded(let receipt) = outcome { dependencies.paid(saved.payment, receipt) }
            }
        } catch {
            state = .storageBlocked
            message = "Unable to load saved payment status. Check your history and recipient before forgetting this attempt."
        }
    }
    func submit(_ payment: SendPayment, quote: SendQuote, recurringKey: String? = nil, beforeSubmit: (@Sendable () throws -> Void)? = nil) {
        guard state == .ready else { return }
        generation += 1
        state = .submitting
        recurringEvidenceDurable = false
        message = nil
        // This task belongs to the controller, not a sheet's cancellable .task.
        let generation = generation
        task = Task {
            let reserve = recurringKey == nil ? dependencies.withReservation : (dependencies.withRecurringReservation ?? dependencies.withReservation)
            do { try await reserve {
                guard generation == self.generation else { return }
                await self.performSubmit(payment, quote: quote, generation: generation, recurringKey: recurringKey, beforeSubmit: beforeSubmit)
            } } catch {
                if generation == self.generation {
                    await dependencies.discard(quote)
                    state = .ready
                    message = "Unable to reserve the wallet. Check payment status before sending again."
                }
            }
        }
    }
    /// Automation awaits the controller-owned task; cancelling a push cannot abandon a send.
    func submitAndWait(_ payment: SendPayment, quote: SendQuote, recurringKey: String?,
                       beforeSubmit: @escaping @Sendable () throws -> Void) async {
        guard state == .ready else { return }
        submit(payment, quote: quote, recurringKey: recurringKey, beforeSubmit: beforeSubmit)
        let submission = task
        await submission?.value
    }
    func releaseRecurring(attemptID: UUID?, expectedGeneration: Int, expectedWalletGeneration: Int, retainReceipt: Bool) {
        if generation == expectedGeneration, walletGeneration == expectedWalletGeneration, let attemptID, attempt?.recurringAttemptID == attemptID,
           !retainReceipt { acknowledge() }
    }
    private func performSubmit(_ payment: SendPayment, quote: SendQuote, generation: Int,
                               recurringKey: String?, beforeSubmit: (@Sendable () throws -> Void)?) async {
        let recurringAttemptID = recurringKey.map { _ in UUID() }
        defer { Task { await dependencies.discard(quote) } }
        do {
            let identity = try dependencies.identity?()
            // Lightning inspection errors must survive restart without granting permission to pay.
            if ["lightning", "lnurl"].contains(payment.method) {
                let pending = Attempt(
                    recurringAttemptID: recurringAttemptID,
                    recurringOccurrenceKey: recurringKey,
                    walletIdentity: identity,
                    inspectionPending: true,
                    payment: payment,
                    snapshot: .init(movementIDs: []),
                    quote: quote)
                try dependencies.write(pending)
                attempt = pending
            }
            let snapshot = try await dependencies.prepare(payment, quote)
            guard generation == self.generation else { return }
            let pending = Attempt(
                recurringAttemptID: recurringAttemptID,
                recurringOccurrenceKey: recurringKey,
                walletIdentity: identity,
                broadcastingTxid: quote.prepared?.txid,
                payment: payment,
                snapshot: snapshot,
                paymentHash: PaymentEncoding.invoice(snapshot.resolvedInvoice ?? (payment.method == "lightning" ? payment.destination : ""))?.hash,
                quote: quote)
            try dependencies.write(pending)
            attempt = pending
        } catch {
            guard generation == self.generation else { return }
            state = attempt == nil ? .ready : .uncertain
            message =
                (error as? SendFailure)?.errorDescription ?? (attempt == nil
                    ? "Unable to prepare payment. No payment was submitted."
                    : "Unable to inspect this payment. It may already be in progress. Check status before sending again.")
            return
        }
        do {
            let receipt: SendReceipt
            guard let snapshot = attempt?.snapshot else { throw SendFailure.unresolved }
            if let beforeSubmit {
                guard let guardedPay = dependencies.guardedPay else { throw SendFailure.unresolved }
                guard snapshot.checkpoint == nil else { throw SendFailure.lightningInProgress }
                receipt = try await guardedPay(payment, quote, snapshot, beforeSubmit)
            } else { receipt = try await dependencies.pay(payment, quote, snapshot) }
            guard generation == self.generation else { return }
            finish(.paid(receipt))
        } catch {
            guard generation == self.generation else { return }
            await submitFailed(error)
        }
    }
    /// A submission that threw: what its error proves, or a status check when it proves nothing.
    private func submitFailed(_ error: any Error) async {
        if let error = error as? SendLightningPending {
            finish(.pending(error.checkpoint))
        } else if let error = error as? SendExistingLightning {
            finish(.inProgress(error.progress))
        } else if let error = error as? SendAlreadyPaid {
            finish(.alreadyPaid(error.receipt))
        } else if case SendFailure.lightningInProgress? = error as? SendFailure {
            attempt?.failureMessage = SendFailure.lightningInProgress.errorDescription
            message = SendFailure.lightningInProgress.errorDescription
            finish(.uncertain)
        } else if let error = error as? SendNotSubmitted {
            attempt?.failureMessage = error.reason.errorDescription
            message = error.reason.errorDescription
            finish(.failed)
        } else {
            state = .uncertain
            checking = true
            await reconcileCurrentAttempt()
            checking = false
        }
    }
    func checkStatus() async {
        guard !checking else { return }
        if state == .storageBlocked { loadAttempt(attempt); return }
        guard let attempt else { return }
        guard state == .uncertain || attempt.receipt?.txid != nil else { return }
        let generation = generation
        checking = true
        defer { if generation == self.generation { checking = false } }
        do { try await dependencies.withReservation {
            guard generation == self.generation else { return }
            await self.reconcileCurrentAttempt()
        } } catch { if generation == self.generation { message = "Couldn't check the latest status. Showing the last known status." } }
    }
    private func reconcileCurrentAttempt() async {
        guard let attempt else { return }
        let generation = generation
        do {
            let resolution = try await dependencies.reconcile(attempt)
            guard generation == self.generation else { return }
            message = nil
            finish(resolution)
        } catch {
            guard generation == self.generation else { return }
            // A failed refresh says nothing about the last proven outcome or missing history.
            let offline = (error as? URLError)?.code == .notConnectedToInternet
            let freshness = offline ? "Couldn't check the latest status — you're offline. Showing the last known status."
                : "Couldn't check the latest status. Showing the last known status."
            message = freshness + (attempt.receipt == nil || attempt.receipt?.broadcastRetryPending == true
                ? " This payment may still complete. Do not pay again." : "")
        }
    }
    private func finish(_ resolution: Resolution) {
        guard var attempt else { return }
        attempt.safetyVersion = 3
        attempt.pending = nil
        var outcome = state
        switch resolution {
        case .pending(let checkpoint):
            attempt.pending = checkpoint
            // An offer's hash is first known from the send bark made for it.
            attempt.paymentHash = attempt.paymentHash ?? checkpoint.paymentHash
            outcome = .uncertain
        case .uncertain:
            if attempt.receipt?.txid != nil { attempt.receipt?.status = .unlocated }
            outcome = .uncertain
        case .possibleTransactions(let txids):
            attempt.possibleTxids = Array(Set((attempt.possibleTxids ?? []) + txids)).sorted()
            outcome = .uncertain
        case .inProgress(let progress):
            attempt.existingLightning = progress
            outcome = .uncertain
        case .candidates(let candidates):
            guard attempt.receipt == nil else { return }
            attempt.candidates = candidates
            outcome = .uncertain
        case .paid(var receipt):
            message = receipt.chainStatusError
            receipt.chainStatusError = nil
            attempt.receipt = receipt
            outcome = receipt.isUnresolved ? .uncertain : .succeeded(receipt)
            dependencies.paid(attempt.payment, receipt)
        case .alreadyPaid(let receipt):
            attempt.alreadyPaid = receipt
            outcome = .alreadyPaid(receipt)
        case .failed:
            guard attempt.receipt == nil else { return }
            attempt.failed = true
            outcome = .failed
        }
        self.attempt = attempt
        do { try dependencies.write(attempt) } catch {
            message = "Payment status could not be saved. Check status again after restarting Noah."
        }
        if attempt.recurringOccurrenceKey != nil, !persistRecurring(attempt, outcome) { return }
        state = outcome
    }
    /// False, with Send storage-blocked, when the recurring journal can't record this outcome.
    private func persistRecurring(_ attempt: Attempt, _ outcome: State) -> Bool {
        do {
            guard let persistRecurringEvidence else { throw SendFailure.unresolved }
            try persistRecurringEvidence(attempt, generation, walletGeneration, outcome, message)
            recurringEvidenceDurable = true
            return true
        } catch {
            recurringEvidenceDurable = false
            state = .storageBlocked
            message = "Payment status could not be saved. Check status again after restarting Noah."
            return false
        }
    }
    var canOverride: Bool {
        if unboundJournal != nil { return !checking }
        guard !checking, attempt != nil else { return false }
        if state == .uncertain || state == .storageBlocked { return attempt?.isPaying() != true }
        if case .succeeded(let receipt) = state { return receipt.broadcastRetryPending == true }
        return false
    }
    var overrideWarning: String {
        [attempt?.receipt?.conflictDescription, SendOverrideAudit.warningText].compactMap(\.self).joined(separator: "\n\n")
    }
    func startNewPaymentAfterHistoryCheck(confirmed: Bool, confirmationText: String = SendOverrideAudit.confirmationText, warningText: String? = nil) {
        guard confirmed, canOverride else { return }
        let evidence = attempt ?? unboundJournal
        do {
            try dependencies.auditOverride(.init(txid: evidence?.receipt?.txid ?? evidence?.alreadyPaid?.txid ?? evidence?.broadcastingTxid,
                                                 walletIdentity: evidence?.walletIdentity,
                                                 ownershipUnverified: evidence?.walletIdentity == nil,
                                                 candidates: evidence?.candidates, possibleTxids: evidence?.possibleTxids,
                                                 warning: warningText ?? overrideWarning, confirmation: confirmationText,
                                                 statusMessage: message))
        } catch {
            message = "Unable to save the override confirmation. Sending remains locked."
            return
        }
        clearAttempt()
    }
    func acknowledge(ifGeneration expected: Int) {
        guard generation == expected else { return }
        acknowledge()
    }
    func acknowledge() {
        switch state {
        case .succeeded(let receipt):
            guard receipt.broadcastRetryPending != true else { return }
        case .alreadyPaid, .failed: break
        default: return
        }
        clearAttempt()
    }
    private func clearAttempt() {
        guard !checking else { return }
        if let attempt, attempt.recurringOccurrenceKey != nil, !recurringEvidenceDurable {
            do {
                guard let persistRecurringEvidence else { throw SendFailure.unresolved }
                try persistRecurringEvidence(attempt, generation, walletGeneration, state, message)
                recurringEvidenceDurable = true
            } catch { message = "Unable to save payment status."; return }
        }
        do {
            try dependencies.write(nil)
            recurringEvidenceDurable = false
            attempt = nil
            unboundJournal = nil
            state = .ready
            message = nil
        } catch { message = "Unable to save payment status." }
    }
}

extension SendPaymentController.Dependencies {
    static func live(session: WalletSession = .shared, variant: AppVariant = .current, location: WalletDataLocation? = nil) -> Self {
        let location = location ?? WalletDataLocation(variant: variant)
        var dependencies = Self(
            prepare: { try await session.prepareSend($0, quote: $1) },
            pay: { try await session.submitSend($0, quote: $1, snapshot: $2) },
            reconcile: { try await session.reconcileSend($0) },
            read: {
                let file = location.directory.appending(path: "noah-send-attempt.json")
                guard FileManager.default.fileExists(atPath: file.path) else { return nil }
                return try JSONDecoder().decode(SendPaymentController.Attempt.self, from: Data(contentsOf: file))
            },
            write: { attempt in
                let file = location.directory.appending(path: "noah-send-attempt.json")
                if let attempt {
                    try JSONEncoder().encode(attempt).write(
                        to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                    var excluded = file
                    var values = URLResourceValues()
                    values.isExcludedFromBackup = true
                    try excluded.setResourceValues(values)
                } else if FileManager.default.fileExists(atPath: file.path) {
                    try FileManager.default.removeItem(at: file)
                }
            },
            identity: {
                let properties = try WalletDatabase.properties(at: location.database)
                return .init(fingerprint: properties.fingerprint, network: properties.network)
            },
            discard: { await session.discardSend($0, includingClaimed: true) },
            withReservation: { try await session.withSendReservation($0) },
            auditOverride: { try SendOverrideAudit.append($0, to: location.directory.appending(path: "noah-send-overrides.json")) },
            guardedPay: { try await session.submitSend($0, quote: $1, snapshot: $2, wait: true, beforeSubmit: $3) })
        #if !NOAH_SHARE
            dependencies.withRecurringReservation = { try await session.withSendReservation($0, exclusive: true) }
            dependencies.recurringEvidence = { attempt, generation, walletGeneration, _, message in
                try RecurringJournal(file: location.directory.appending(path: "noah-recurring-journal.json"))
                    .record(attempt, generations: .init(generation: generation, walletGeneration: walletGeneration),
                            message: message, binding: RecurringStore.binding(location: location), now: RecurringPayment.now)
            }
            dependencies.paid = { LnurlPayReports.shared.report($0, receipt: $1) }
        #endif
        return dependencies
    }
}
