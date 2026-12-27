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

    func pay(budget: RecurringSubmissionBudget) async throws -> SendReceipt {
        try await Self.withWallet(permit) { session in
            try await session.withOpenWallet { try await $0.wallet.sync() }
            try checkApproval(budget)
            guard try await session.quoteSend(invoice.payment) == quote else { throw SendFailure.feeChanged }
            return try await submit(budget: budget)
        }
    }

    private func checkApproval(_ budget: RecurringSubmissionBudget) throws {
        guard ContinuousClock.now < deadline, Date() < invoice.expires else { throw SendNotSubmitted(reason: .expired) }
        try RecurringSubmissionBudget.$current.withValue(budget) { try BackgroundExecution.checkActive() }
    }

    @MainActor private func submit(budget: RecurringSubmissionBudget) async throws -> SendReceipt {
        let controller = SendPaymentController(dependencies: .live())
        guard !controller.locked else { throw SharedInvoice.Failure.pending }
        await controller.submitAndWait(invoice.payment, quote: quote, recurringKey: nil) {
            try checkApproval(budget)
        }
        switch controller.state {
        case .succeeded(let receipt) where receipt.isProven(for: invoice.payment, knownHash: invoice.hash):
            controller.acknowledge()
            return receipt
        case .alreadyPaid:
            controller.acknowledge()
            throw SharedInvoice.Failure.paid
        case .failed:
            controller.acknowledge()
            throw SendFailure.constructionFailed
        default:
            // Leave uncertain submissions in the normal journal for Send to reconcile.
            throw SharedInvoice.Failure.pending
        }
    }

    private static func withWallet<T: Sendable>(_ permit: WalletHandoff.Permit,
                                                work: @escaping @Sendable (WalletSession) async throws -> T) async throws -> T {
        guard let root = SharedWallet.container else { throw SharedInvoice.Failure.unavailable }
        let handoff = WalletHandoff(root: root)
        let lock = try handoff.lock()
        defer { try? lock.close() }
        let session = WalletSession.shared
        let location = session.location
        guard try handoff.read() == permit, !location.restorePending, location.databaseExists,
              !FileManager.default.fileExists(atPath: location.restoreSettings.path),
              !FileManager.default.fileExists(atPath: location.deletionMarker.path),
              case .found(let mnemonic) = KeychainPassword.mnemonic(for: .current).read() else { throw SharedInvoice.Failure.unavailable }
        guard try SendPaymentController.Dependencies.live().read() == nil else { throw SharedInvoice.Failure.pending }
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
        return try await session.withBackgroundAccess {
            try await session.openExisting(mnemonic: mnemonic, appVersion: version)
            return try await work(session)
        }
    }
}
