import Foundation
@testable import Noah
import Testing

/// LNURL-pay limits (lnurl-pay-amounts.json): limits leaving one amount lock Amount like an invoice's, a range is checked
/// on Next, and an amount outside it goes back to Amount with the limit it broke.
@MainActor struct SendLnurlLimitsTests {
    struct Input: Decodable { let minSendable: UInt64; let maxSendable: UInt64; let available: UInt64 }
    struct Expected: Decodable {
        // swiftlint:disable:next discouraged_optional_collection - null: no whole-sat amount fits
        let accepted: [UInt64]?
        let min: UInt64?
        let max: UInt64?
    }

    private static func route(_ destination: String, _ min: UInt64, _ max: UInt64) -> SendRecipientRoute {
        .init(destination: destination, minMsat: min, maxMsat: max, commentAllowed: 0)
    }

    private func model(min: UInt64, max: UInt64, note: Int = 0, reviewed: @escaping (SendPayment) -> Void = { _ in }) -> SendModel {
        let model = SendModel(
            controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
            resolveRecipient: { .init(destination: $0, minMsat: min, maxMsat: max, commentAllowed: note) },
            quotePayment: { payment in
                reviewed(payment)
                return .init(amount: payment.amount, fee: 0, total: payment.amount)
            })
        model.arkBalance = 500_000
        return model
    }

    @Test func toFieldAndPasteUseTheLinkAmountEvenForLimitErrors() async {
        let base = "\(ServerEndpoint.baseURL(for: .current))/pay/maya"
        let model = model(min: 1_000_000, max: 1_500_000)
        model.recipientFirst()
        model.destination = "\(base)/2000"
        await model.continueStage()
        #expect(SendView.errorText(model.error ?? "", model, locale: "en", format: String.init).contains("1500"))
        model.amount = "2000"
        await model.importRecipient(" \(base)/500\n")
        #expect(SendView.errorText(model.error ?? "", model, locale: "en", format: String.init).contains("1000"))
        #expect(!model.showReview)
        model.destination = " \(base)/1200\n"
        await model.continueStage()
        #expect(model.payment?.amount == 1200 && !model.parsed.isAmountEditable)
    }

    @Test func sharedLimits() throws {
        for fixture in try Fixtures.load("lnurl-pay-amounts", input: Input.self, expected: Expected.self) {
            let route = Self.route("a@example.com", fixture.input.minSendable, fixture.input.maxSendable)
            #expect(route.acceptedSats.map { [$0.lowerBound, $0.upperBound] } == fixture.expected.accepted, "\(fixture.name)")
            let shown = route.shownLimits(available: fixture.input.available)
            #expect(shown.min == fixture.expected.min && shown.max == fixture.expected.max, "\(fixture.name)")
        }
    }

    @Test func aFixedAmountLocksTheKeypadAndReplacesATypedOne() async {
        for typed in ["", "700"] {
            var reviewed: [SendPayment] = []
            let model = model(min: 21_000_000, max: 21_000_000) { reviewed.append($0) }
            model.amount = typed
            await model.importRecipient("a@example.com")
            #expect(model.showReview && model.amount == "21000" && !model.parsed.isAmountEditable, "\(typed)")
            #expect(reviewed.map(\.amount) == [21000], "\(typed)")
            // A fiat round trip would round the fixed amount, so the currency stays in sats.
            model.btcPrice = 100_000
            model.toggleCurrency()
            #expect(model.amount == "21000" && !model.useFiat, "\(typed)")
        }
    }

    @Test func aFixedAmountSurvivesToPreviewingItsNote() async {
        let model = model(min: 21_000_000, max: 21_000_000, note: 140)
        model.amount = "700"
        let typed = SendView.typedAmount(model, keeping: nil)
        await model.importRecipient("a@example.com")
        #expect(model.stage == .recipient && model.amount == "21000")
        await model.previewRecipient()
        #expect(model.parsed.amount == 21000 && !model.parsed.isAmountEditable)
        // Review's note still compares against the 700 typed.
        #expect(SendView.typedAmount(model, keeping: typed) == 700)
    }

    @Test func switchingCurrencyKeepsTheLimitError() async {
        let model = model(min: 10_000_000, max: 1_000_000_000)
        model.btcPrice = 100_000
        model.recipientFirst()
        model.destination = "a@example.com"
        await model.continueStage()
        model.amount = "500"
        await model.continueStage()
        model.toggleCurrency()
        model.toggleCurrency()
        #expect(model.amount == "500" && model.error == SendModel.amountLimitError)
    }

    actor Lookups {
        var made = 0
        func next() -> Int { made += 1; return made }
    }

    @Test func aLatePreviewKeepsWhatNextApplied() async {
        // To's lookup is still out when Next looks the recipient up itself and fixes its amount; the endpoint answered
        // To's lookup with a range.
        let lookups = Lookups()
        let model = SendModel(
            controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
            resolveRecipient: { recipient in
                guard await lookups.next() > 1 else {
                    try await Task.sleep(for: .milliseconds(50))
                    return .init(destination: recipient, minMsat: 1000, maxMsat: 100_000_000, commentAllowed: 0)
                }
                return .init(destination: recipient, minMsat: 21_000_000, maxMsat: 21_000_000, commentAllowed: 0)
            },
            quotePayment: { .init(amount: $0.amount, fee: 0, total: $0.amount) })
        model.arkBalance = 500_000
        model.recipientFirst()
        model.destination = "a@example.com"
        let preview = Task { await model.previewRecipient() }
        while await lookups.made == 0 { await Task.yield() }
        await model.continueStage()
        await preview.value
        #expect(model.matchingRoute?.acceptedSats == 21000...21000 && !model.parsed.isAmountEditable && model.amount == "21000")
    }

    @Test func anAmountTypedFirstOutsideTheLimitsGoesBackToAmount() async {
        var reviewed: [SendPayment] = []
        let model = model(min: 10_000_000, max: 100_000_000) { reviewed.append($0) }
        model.amount = "500"
        await model.continueStage()
        model.destination = "a@example.com"
        await model.continueStage()
        #expect(model.stage == .amount && model.progress.recipientConfirmed && !model.progress.amountConfirmed)
        #expect(model.amount == "500" && model.error == SendModel.amountLimitError && reviewed.isEmpty)
        // Above the maximum too; a valid amount clears the error as it's typed.
        model.amount = "200000"
        #expect(model.error == SendModel.amountLimitError)
        model.amount = "20000"
        #expect(model.error == nil)
        await model.continueStage()
        #expect(model.showReview && reviewed.map(\.amount) == [20000])
    }

    @Test func amountsNextChecksTheLimitsRecipientFirst() async {
        let model = model(min: 10_000_000, max: 100_000_000)
        model.recipientFirst()
        model.destination = "a@example.com"
        await model.continueStage()
        #expect(model.stage == .amount && model.parsed.isAmountEditable)
        model.amount = "5"
        await model.continueStage()
        #expect(model.stage == .amount && model.error == SendModel.amountLimitError && !model.progress.amountConfirmed)
    }

    @Test func aFractionOfASatoshiCannotBePaid() async {
        let model = model(min: 1500, max: 1500)
        model.recipientFirst()
        model.destination = "a@example.com"
        await model.continueStage()
        #expect(model.stage == .recipient && !model.progress.recipientConfirmed && model.error == SendModel.subSatoshiError)
    }

    @Test func reviewSendsAnAmountThatLeftTheLimitsBackToAmount() async {
        var reviewed: [SendPayment] = []
        let model = model(min: 10_000_000, max: 100_000_000) { reviewed.append($0) }
        model.destination = "a@example.com"
        model.parsed = SendDestination(destinationType: "lnurl")
        model.route = Self.route("a@example.com", 10_000_000, 100_000_000)
        model.amount = "5"
        model.progress.amountConfirmed = true
        model.progress.selectedRail = .lightning
        await model.review()
        #expect(model.stage == .amount && !model.progress.amountConfirmed && model.error == SendModel.amountLimitError)
        #expect(reviewed.isEmpty && !model.showReview)
    }
}
