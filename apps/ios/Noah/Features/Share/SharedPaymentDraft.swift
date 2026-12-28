import Foundation

/// Back keeps the resolved payment on this draft, never the wallet, quote or approval deadline.
struct SharedPaymentDraft: Sendable {
    let request: SharedPaymentRequest
    let available: UInt64
    let route: SendRecipientRoute?
    let limits: ClosedRange<UInt64>
    var previousPayment: SendPayment?
    var fixed: UInt64? { limits.lowerBound == limits.upperBound ? limits.lowerBound : nil }
    var noteLimit: Int { route?.commentAllowed ?? 0 }
    var needsInput: Bool { fixed == nil || noteLimit > 0 }

    init(_ request: SharedPaymentRequest, available: UInt64, offerAmount: UInt64? = nil, route: SendRecipientRoute? = nil) throws {
        guard (route != nil) == (request.method == "lnurl"), offerAmount == nil || request.method == "offer" else { throw SendFailure.invalid }
        self.request = request
        self.available = available
        self.route = route
        if request.method == "lnurl" {
            guard let route, route.destination == request.destination,
                  let accepted = route.acceptedSats, accepted.overlaps(SharedPaymentRequest.amounts) else { throw SendFailure.invalid }
            _ = try route.sharePayerData()
            if let amount = request.amount {
                guard accepted.contains(amount) else { throw SendFailure.invalid }
                limits = amount...amount
            } else {
                limits = accepted.clamped(to: SharedPaymentRequest.amounts)
            }
        } else if let amount = offerAmount ?? request.amount {
            guard SharedPaymentRequest.amounts.contains(amount),
                  request.amount == nil || request.amount == amount else { throw SendFailure.invalid }
            limits = amount...amount
        } else {
            limits = SharedPaymentRequest.amounts
        }
    }

    func payment(sats: UInt64, note: String, now: Date = .now, fetch: SendRecipientService.Fetch? = nil) async throws -> SendPayment {
        guard limits.contains(sats), note.utf16.count <= noteLimit else { throw SendFailure.invalid }
        var payment = SendPayment(destination: request.destination, method: request.method, amount: sats, comment: note)
        if let route {
            // A one-use LNURL invoice can outlive the review. Always re-quote it before another hold.
            if let previousPayment, previousPayment.amount == sats, previousPayment.comment == note,
               let invoice = PaymentEncoding.invoice(previousPayment.destination), invoice.expires > now {
                return previousPayment
            }
            let invoice = try await SendRecipientService.invoice(payment, route: route, fetch: fetch)
            if SendDestination.isLightningAddress(request.destination) {
                payment.repeatMetadata = try SendPayment.metadata(destination: request.destination, comment: note,
                                                                  amount: String(sats), fiatCurrency: nil)
            }
            payment.destination = invoice.lowercased()
            payment.method = "lightning"
        }
        return payment
    }
}

extension SendRecipientRoute {
    /// The extension has no profile. An upgrade handoff must not disclose one either.
    func sharePayerData() throws -> [String: String] {
        guard !payerData.values.contains(where: \.mandatory) else { throw SendFailure.payerDataUnsupported }
        return [:]
    }
}
