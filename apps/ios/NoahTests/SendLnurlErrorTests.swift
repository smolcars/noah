import Foundation
@testable import Noah
import Testing

/// LUD-06 error responses, shared with Android through `apps/fixtures/lnurl-error-responses.json`.
@MainActor struct SendLnurlErrorTests {
    struct Input: Decodable {
        let status: Int
        let body: String
        let host: String
    }
    enum ExpectedKeys: String, CodingKey { case ok, invalid, refused }
    enum Expected: Decodable {
        case ok, invalid
        /// The message shown; nil for the generic refusal.
        case refused(String?)

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: ExpectedKeys.self)
            if container.contains(.refused) {
                self = try .refused(container.decodeNil(forKey: .refused) ? nil : container.decode(String.self, forKey: .refused))
            } else {
                self = container.contains(.ok) ? .ok : .invalid
            }
        }
    }

    @Test func matchesSharedFixture() throws {
        for item in try Fixtures.load("lnurl-error-responses", input: Input.self, expected: Expected.self) {
            let data = Data(item.input.body.utf8)
            let result = Result { try SendRecipientService.response(status: item.input.status, data: data, host: item.input.host) }
            switch item.expected {
            case .ok:
                #expect(try result.get() == data, "\(item.name)")
            case .invalid:
                #expect(throws: SendFailure.invalid, "\(item.name)") { try result.get() }
            case .refused(let message):
                #expect(throws: SendFailure.refused(message), "\(item.name)") { try result.get() }
            }
        }
    }

    @Test func theGenericRefusalIsTranslatableCopy() {
        #expect(SendFailure.refused(nil).errorDescription == "The recipient's service refused this payment.")
        #expect(SendFailure.refused("example.com: No").errorDescription == "example.com: No")
    }

    private func model(resolve: @escaping (String) async throws -> SendRecipientRoute,
                       quote: @escaping (SendPayment) async throws -> SendQuote = { .init(amount: $0.amount, fee: 0, total: $0.amount) })
        -> SendModel {
        let model = SendModel(controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
                              resolveRecipient: resolve, quotePayment: quote, discardQuote: { _ in })
        model.arkBalance = 10000
        return model
    }

    @Test func aServicesRefusalIsShownInsteadOfOurGuess() async {
        let refused = SendFailure.refused("example.com: Please include a comment")
        // Refused while looking the address up: To shows the service's reason, not "check the address".
        let lookup = model(resolve: { _ in throw refused })
        lookup.recipientFirst()
        lookup.destination = "alice@example.com"
        await lookup.continueStage()
        #expect(lookup.stage == .recipient && lookup.error == refused.errorDescription)
        // Refused at the callback, when Review asks for the invoice: the same, and nothing is submitted.
        var quotes = 0
        let callback = model(resolve: { .init(destination: $0, minMsat: 1000, maxMsat: 10_000_000, commentAllowed: 0) },
                             quote: { _ in quotes += 1; throw refused })
        callback.amount = "1000"
        callback.destination = "alice@example.com"
        await callback.acceptRecipient()
        await callback.review()
        #expect(quotes > 0 && callback.error == refused.errorDescription && !callback.showReview)
        // Anything else that fails a lookup keeps the generic advice.
        let other = model(resolve: { _ in throw SendFailure.invalid })
        other.recipientFirst()
        other.destination = "alice@example.com"
        await other.continueStage()
        #expect(other.error == "Unable to resolve this recipient. Please check the address.")
    }
}
