import Foundation
@testable import Noah
import Testing

struct SendAmountTests {
    struct Input: Decodable { let amount: String }
    struct Expected: Decodable { let valid: Bool; let sats: String? }

    @Test func untrustedURIAmountsMatchSharedSafetyVectors() throws {
        let fixtures = try Fixtures.load("send-amount-safety", input: Input.self, expected: Expected.self)
        #expect(fixtures.count == 108)
        for fixture in fixtures {
            let encoded = try #require(fixture.input.amount.addingPercentEncoding(withAllowedCharacters: .alphanumerics))
            let parsed = SendDestination.parse("bitcoin:1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa?amount=\(encoded)", network: "mainnet")
            #expect((parsed.destinationType != nil) == fixture.expected.valid, "\(fixture.name)")
            #expect((parsed.error == nil) == fixture.expected.valid, "\(fixture.name)")
            #expect(parsed.amount == fixture.expected.sats.flatMap { Decimal(string: $0) }, "\(fixture.name)")
            #expect(parsed.isAmountEditable == (parsed.amount == nil), "\(fixture.name)")
            #expect(SendDestination.parse("bitcoin:?amount=\(encoded)", network: "mainnet").destinationType == nil)
        }
    }

    @MainActor @Test func togglingCurrencyLeavesZeroEmptyForTyping() {
        let model = SendModel(
            controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
            resolveRecipient: { _ in .init(destination: "", minMsat: 0, maxMsat: 0, commentAllowed: 0) },
            quotePayment: { .init(amount: $0.amount, fee: 0, total: $0.amount) })
        model.btcPrice = 100_000
        model.fiatCurrency = "EUR"
        // Empty BTC -> fiat stays empty (not "0.00"), so typing a digit starts cleanly.
        model.toggleCurrency()
        #expect(model.useFiat && model.amount.isEmpty)
        // Explicit "0" or sub-cent sats rounding to "0.00" also stay empty.
        model.useFiat = false
        model.amount = "0"
        model.toggleCurrency()
        #expect(model.amount.isEmpty)
        model.useFiat = false
        model.amount = "1"
        model.toggleCurrency()
        #expect(model.amount.isEmpty)
        // Zero fiat -> BTC stays empty too.
        model.amount = "0.00"
        model.toggleCurrency()
        #expect(!model.useFiat && model.amount.isEmpty)
        // Non-zero amounts still convert both ways.
        model.amount = "2800"
        model.toggleCurrency()
        #expect(model.amount == "2.80")
        model.toggleCurrency()
        #expect(model.amount == "2800")
    }
}
