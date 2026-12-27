import BarkBoltFFI
import Foundation

struct SharePayment: Sendable {
    let invoice: SharedInvoice
    let quote: SendQuote
    let permit: WalletHandoff.Permit
    let deadline: ContinuousClock.Instant

    static func review(_ invoice: SharedInvoice, permit: WalletHandoff.Permit) async throws -> Self {
        try await withWallet(permit) { session in
            try await session.withOpenWallet { handles in
                try await handles.wallet.sync()
                let request = try await handles.wallet.parsePaymentRequest(input: invoice.payment.destination)
                guard request.amountSats == invoice.payment.amount, request.options.contains(where: \.errors.isEmpty) else {
                    throw SharedInvoice.Failure.unsupported
                }
                guard !(try await handles.wallet.isInvoicePaid(paymentHash: invoice.hash)) else { throw SharedInvoice.Failure.paid }
                switch try await handles.wallet.lightningSendState(paymentHash: invoice.hash) {
                case .paid: throw SharedInvoice.Failure.paid
                case .inProgress: throw SharedInvoice.Failure.pending
                case .unknown: break
                }
            }
            let quote = try await session.quoteSend(invoice.payment)
            guard quote.checkpoint == nil, quote.amount == invoice.payment.amount,
                  quote.total >= quote.amount, quote.total - quote.amount == quote.fee else { throw SendFailure.invalid }
            return Self(invoice: invoice, quote: quote, permit: permit, deadline: .now + .seconds(120))
        }
    }

    struct Success: Sendable {
        let receipt: SendReceipt
        let acknowledged: Bool
    }

    func pay(budget: RecurringSubmissionBudget) async throws -> Success {
        try await Self.withWallet(permit) { session in
            do {
                try await session.withOpenWallet { try await $0.wallet.sync() }
                guard try await session.quoteSend(invoice.payment) == quote else { throw SendFailure.feeChanged }
            } catch let failure as SendFailure { throw failure }
            catch { throw SendNotSubmitted(reason: .shareStopped) }
            try invoice.checkApproval(budget: budget, deadline: deadline)
            return try await submit(budget: budget)
        }
    }

    @MainActor private func submit(budget: RecurringSubmissionBudget) async throws -> Success {
        let controller = SendPaymentController(dependencies: .live())
        guard !controller.locked else { throw SharedInvoice.Failure.pending }
        await controller.submitAndWait(invoice.payment, quote: quote, recurringKey: nil) {
            // iOS can dismiss us after the SDK accepts payment but before it returns.
            // Persist the request under the handoff lock, then recheck the approval.
            do { try WalletSession.shared.location.requestShareBackup() }
            catch { throw SendNotSubmitted(reason: .shareStopped) }
            try invoice.checkApproval(budget: budget, deadline: deadline)
        }
        switch controller.state {
        case .succeeded(let receipt) where receipt.isProven(for: invoice.payment, knownHash: invoice.hash):
            controller.acknowledge()
            return Success(receipt: receipt, acknowledged: !controller.locked)
        case .alreadyPaid:
            controller.acknowledge()
            throw SharedInvoice.Failure.paid
        case .ready:
            throw SendNotSubmitted(reason: .shareStopped)
        case .failed:
            let message = controller.attempt?.failureMessage ?? "Payment failed"
            controller.acknowledge()
            throw SharedInvoice.Failure.failed(message)
        default:
            // Leave uncertain submissions in the normal journal for Send to reconcile.
            throw SharedInvoice.Failure.pending
        }
    }

    private static func withWallet<T: Sendable>(_ permit: WalletHandoff.Permit,
                                                work: @escaping @Sendable (WalletSession) async throws -> T) async throws -> T {
        guard let root = SharedWallet.container else { throw SharedInvoice.Failure.unavailable }
        let handoff = WalletHandoff(root: root)
        guard let lock = try? handoff.lock() else { throw SharedInvoice.Failure.unavailable }
        defer { try? lock.close() }
        let session = WalletSession.shared
        let location = session.location
        guard (try? handoff.read()) == permit, await WalletHandoff.notificationsAllowed(),
              !location.restorePending, location.databaseExists,
              !FileManager.default.fileExists(atPath: location.restoreSettings.path),
              !FileManager.default.fileExists(atPath: location.deletionMarker.path),
              case .found(let mnemonic) = KeychainPassword.mnemonic(for: .current).read() else { throw SharedInvoice.Failure.unavailable }
        guard try SendPaymentController.Dependencies.live().read() == nil else { throw SharedInvoice.Failure.pending }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
        return try await session.withBackgroundAccess {
            do { try await session.openExisting(mnemonic: mnemonic, appVersion: version) }
            catch { throw SharedInvoice.Failure.unavailable }
            return try await work(session)
        }
    }
}
