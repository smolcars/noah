import BarkBoltFFI
import Foundation

struct SharePayment: Sendable {
    let recipient: SharedPaymentRequest
    let target: SharedPaymentRequest
    let payment: SendPayment
    let quote: SendQuote
    let permit: WalletHandoff.Permit
    let deadline: ContinuousClock.Instant

    static func draft(_ request: SharedPaymentRequest, permit: WalletHandoff.Permit) async throws -> SharedPaymentDraft {
        try await withWallet(permit) { session in
            let balance = try await session.withOpenWallet { handles in
                try await handles.wallet.sync()
                try await checkUnpaid(request, handles.wallet)
                return try await handles.wallet.balance().spendableSats
            }
            try Task.checkCancellation()
            var route: SendRecipientRoute?
            var fixed: UInt64?
            if request.method == "lnurl" {
                do { route = try await SendRecipientService.resolve(request.destination, session: session) }
                catch let error as SendFailure { throw error }
                catch { throw SharedPaymentRequest.Failure.failed("Unable to resolve this recipient. Please check the address.") }
            } else if request.method == "offer" {
                fixed = try await session.withOpenWallet { handles in
                    guard let offer = try? await handles.wallet.parsePaymentRequest(input: request.destination),
                          offer.defaultOption != nil else { throw SharedPaymentRequest.Failure.unsupported }
                    return offer.amountSats
                }
            }
            return try SharedPaymentDraft(request, available: balance, offerAmount: fixed, route: route)
        }
    }

    static func review(_ draft: SharedPaymentDraft, sats: UInt64, note: String, permit: WalletHandoff.Permit) async throws -> Self {
        try await withWallet(permit) { session in
            try Task.checkCancellation()
            if draft.route != nil {
                // Don't consume an LNURL callback for an amount the balance can't cover with fees.
                try await session.withOpenWallet { handles in
                    let estimate = try await handles.wallet.estimateLightningSendFee(amountSats: sats)
                    guard estimate.grossAmountSats <= draft.available else { throw SendFailure.insufficient }
                }
                try Task.checkCancellation()
            }
            let payment = try await draft.payment(sats: sats, note: note)
            try Task.checkCancellation()
            let target = try SharedPaymentRequest(payment.destination)
            guard payment.method == target.method else { throw SendFailure.invalid }
            if let hash = target.hash { try await checkInvoice(target, hash: hash, session: session) }
            let quote = try await session.quoteSend(payment)
            guard quote.checkpoint == nil, quote.amount == payment.amount,
                  quote.total >= quote.amount, quote.total - quote.amount == quote.fee else { throw SendFailure.invalid }
            return Self(recipient: draft.request, target: target, payment: payment, quote: quote,
                        permit: permit, deadline: .now + .seconds(120))
        }
    }

    private static func checkInvoice(_ target: SharedPaymentRequest, hash: String, session: WalletSession) async throws {
        try await session.withOpenWallet { handles in
            let request = try await handles.wallet.parsePaymentRequest(input: target.destination)
            guard request.amountSats == target.amount, request.options.contains(where: \.errors.isEmpty) else {
                throw SharedPaymentRequest.Failure.unsupported
            }
            try await checkUnpaid(hash: hash, handles.wallet)
        }
    }

    private static func checkUnpaid(hash: String, _ wallet: Wallet) async throws {
        guard !(try await wallet.isInvoicePaid(paymentHash: hash)) else { throw SharedPaymentRequest.Failure.paid }
        switch try await wallet.lightningSendState(paymentHash: hash) {
        case .paid: throw SharedPaymentRequest.Failure.paid
        case .inProgress: throw SharedPaymentRequest.Failure.pending
        case .unknown: break
        }
    }

    /// Ark lets you pay an address again, and a bubble's invoice may have been paid instead.
    private static func checkUnpaid(_ request: SharedPaymentRequest, _ wallet: Wallet) async throws {
        guard request.singleUse else { return }
        let payments = try await wallet.historyByPaymentMethod(paymentMethodType: "ark", paymentMethodValue: request.destination)
        try SharedPaymentRequest.checkUnpaid(payments.map(\.status))
        if let hash = request.hash { try await checkUnpaid(hash: hash, wallet) }
    }

    struct Success: Sendable {
        let receipt: SendReceipt
        let acknowledged: Bool
    }

    func pay(budget: RecurringSubmissionBudget) async throws -> Success {
        try await Self.withWallet(permit) { session in
            do {
                try await session.withOpenWallet { handles in
                    try await handles.wallet.sync()
                    try await Self.checkUnpaid(recipient, handles.wallet)
                }
                guard try await session.quoteSend(payment) == quote else { throw SendFailure.feeChanged }
            } catch let failure as SendFailure { throw failure }
            catch let failure as SharedPaymentRequest.Failure { throw failure }
            catch { throw SendNotSubmitted(reason: .shareStopped) }
            try target.checkApproval(budget: budget, deadline: deadline)
            return try await submit(budget: budget)
        }
    }

    @MainActor private func submit(budget: RecurringSubmissionBudget) async throws -> Success {
        let controller = SendPaymentController(dependencies: .live())
        guard !controller.locked else { throw SharedPaymentRequest.Failure.pending }
        await controller.submitAndWait(payment, quote: quote, recurringKey: nil) {
            // iOS can dismiss us after the SDK accepts payment but before it returns.
            // Persist the request under the handoff lock, then recheck the approval.
            do { try WalletSession.shared.location.requestShareBackup() }
            catch { throw SendNotSubmitted(reason: .shareStopped) }
            try target.checkApproval(budget: budget, deadline: deadline)
        }
        switch controller.state {
        case .succeeded(let receipt) where receipt.isProven(for: payment, knownHash: target.hash):
            controller.acknowledge()
            return Success(receipt: receipt, acknowledged: !controller.locked)
        case .alreadyPaid:
            controller.acknowledge()
            throw SharedPaymentRequest.Failure.paid
        case .ready:
            throw SendNotSubmitted(reason: .shareStopped)
        case .failed:
            let message = controller.attempt?.failureMessage ?? "Payment failed"
            controller.acknowledge()
            throw SharedPaymentRequest.Failure.failed(message)
        default:
            // Leave uncertain submissions in the normal journal for Send to reconcile.
            throw SharedPaymentRequest.Failure.pending
        }
    }

    static func withWallet<T: Sendable>(_ permit: WalletHandoff.Permit, sending: Bool = true,
                                        work: @escaping @Sendable (WalletSession) async throws -> T) async throws -> T {
        guard let root = SharedWallet.container else { throw SharedPaymentRequest.Failure.unavailable }
        let handoff = WalletHandoff(root: root)
        guard let lock = try? handoff.lock() else { throw SharedPaymentRequest.Failure.unavailable }
        defer { try? lock.close() }
        let session = WalletSession.shared
        let location = session.location
        guard (try? handoff.read()) == permit, await WalletHandoff.notificationsAllowed(),
              !location.restorePending, location.databaseExists,
              !FileManager.default.fileExists(atPath: location.restoreSettings.path),
              !FileManager.default.fileExists(atPath: location.deletionMarker.path),
              case .found(let mnemonic) = KeychainPassword.mnemonic(for: .current).read() else { throw SharedPaymentRequest.Failure.unavailable }
        guard try !sending || SendPaymentController.Dependencies.live().read() == nil else { throw SharedPaymentRequest.Failure.pending }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
        return try await session.withBackgroundAccess {
            do { try await session.openExisting(mnemonic: mnemonic, appVersion: version) }
            catch { throw SharedPaymentRequest.Failure.unavailable }
            return try await work(session)
        }
    }
}
