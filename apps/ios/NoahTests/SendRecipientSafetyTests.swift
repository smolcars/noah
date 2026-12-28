import Foundation
@testable import Noah
import Testing

@MainActor struct SendRecipientSafetyTests {
    private func freshController() -> SendPaymentController {
        SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage())
    }
    let quote = SendQuote(amount: 1000, fee: 208, total: 1208, feeRate: 1, approximate: true)
    @Test func scannedArkAfterLightningRouteNeverRedirects() async {
        // RN Ark decoder fixture re-encoded with the testnet HRP; never submitted to the SDK.
        let ark = "tark1pwh9vsmezqqpjy9akejayl2vvcse6he97rn40g84xrlvrlnhayuuyefrp9nse2yspqqkm2rpd"
        var reviewed: SendPayment?
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { recipient in
                .init(
                    destination: recipient, minMsat: 1000, maxMsat: 1_000_000_000,
                    commentAllowed: 100,
                    arkAddress: "A-ark-route")
            },
            quotePayment: { payment in
                reviewed = payment
                return .init(amount: payment.amount, fee: 0, total: payment.amount)
            })
        model.amount = "1000"
        model.arkBalance = 10000
        model.destination = "alice@example.com"
        await model.acceptRecipient()
        #expect(model.matchingRoute?.arkAddress == "A-ark-route")
        model.comment = "old recipient's note"
        await model.importRecipient(ark)
        #expect(model.route == nil)
        #expect(model.comment.isEmpty)
        #expect(reviewed?.destination == ark)
        #expect(reviewed?.method == "ark")
        // Even an accidentally reintroduced route must not substitute for a non-LNURL recipient.
        model.route = .init(
            destination: "alice@example.com", minMsat: 0, maxMsat: .max, commentAllowed: 100,
            arkAddress: "A-ark-route")
        await model.review()
        #expect(reviewed?.destination == ark)
    }

    @Test func everyDestinationAssignmentInvalidatesSynchronously() {
        let model = SendModel(controller: freshController())
        model.destination = "a@example.com"
        model.parsed = .init(destinationType: "lnurl", amount: 500)
        model.amount = "500"
        model.route = .init(
            destination: model.destination, minMsat: 0, maxMsat: .max, commentAllowed: 1,
            arkAddress: "old")
        model.payment = .init(destination: "old", method: "ark", amount: 500)
        model.quote = quote
        model.showReview = true
        model.progress.recipientConfirmed = true
        model.progress.railConfirmed = true
        model.source = .offchain
        model.destination = "b@example.com" // Same setter for typing, paste, scan and repeat prefill.
        #expect(model.route == nil && model.payment == nil && model.quote == nil)
        #expect(model.parsed.destinationType == nil && model.source == nil)
        #expect(model.amount.isEmpty && !model.showReview)
        #expect(!model.progress.recipientConfirmed && !model.progress.railConfirmed)
    }

    @Test func lateRecipientResolutionCannotRestoreStaleRoute() async {
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { recipient in
                try await Task.sleep(for: .milliseconds(25))
                return .init(
                    destination: recipient, minMsat: 0, maxMsat: .max, commentAllowed: 0,
                    arkAddress: "old")
            })
        model.destination = "a@example.com"
        let pending = Task { await model.previewRecipient() }
        await Task.yield()
        model.destination = "b@example.com"
        await pending.value
        #expect(model.route == nil)
    }

    @Test(arguments: ["discard", "recipient", "reset", "cancel"])
    func latePreparationIsDiscarded(reason: String) async throws {
        var completion: CheckedContinuation<SendQuote, any Error>?
        var discarded: [SendQuote] = []
        let model = SendModel(controller: freshController(), quotePayment: { _ in
            try await withCheckedThrowingContinuation { completion = $0 }
        }, discardQuote: { discarded.append($0) })
        model.amount = "1000"
        model.destination = SendSafetyTests().address
        model.parsed = .init(destinationType: "onchain")
        model.progress.selectedRail = .onchain
        model.source = .onchain
        let pending = Task { await model.review() }
        try await SendPaymentTests.waitUntil { completion != nil }
        #expect(model.busy && model.quote == nil)
        switch reason {
        case "recipient": model.destination = "another recipient"
        case "reset": model.reset()
        case "cancel": pending.cancel()
        default:
            // SendView uses this same path for exit, backgrounding and review dismissal.
            model.showReview = false
            model.discardReview()
        }
        let reviewed = SendPreparedTests.quote
        completion?.resume(returning: reviewed)
        await pending.value
        #expect(discarded == [reviewed])
        #expect(model.quote == nil && model.payment == nil && !model.showReview && !model.busy)
        #expect(model.error == nil)
    }

    @Test func latePreparationErrorDoesNotChangeExitedFlow() async throws {
        var completion: CheckedContinuation<SendQuote, any Error>?
        let model = SendModel(controller: freshController(), quotePayment: { _ in
            try await withCheckedThrowingContinuation { completion = $0 }
        })
        model.amount = "1000"
        model.destination = SendSafetyTests().address
        model.parsed = .init(destinationType: "onchain")
        model.progress.selectedRail = .onchain
        model.source = .onchain
        let pending = Task { await model.review() }
        try await SendPaymentTests.waitUntil { completion != nil }
        model.reset()
        completion?.resume(throwing: SendFailure.insufficient)
        await pending.value
        #expect(model.stage == .amount && model.error == nil && !model.showReview && !model.busy)
    }

    /// A `bark` payment option (lnurl/luds#303) offers Ark, and Review pays the address its callback returns.
    @Test func paymentOptionAsksTheCallbackForTheArkAddress() async {
        var reviewed: SendPayment?
        var asked: [SendArkRail] = []
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { recipient in
                var route = SendRecipientRoute(destination: recipient, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 0)
                route.arkOption = .init(id: "second", minMsat: 1000, maxMsat: 1_000_000_000)
                return route
            },
            quotePayment: { payment in
                reviewed = payment
                return .init(amount: payment.amount, fee: 0, total: payment.amount)
            },
            arkDestination: { rail, _, sats, _, _ in
                asked.append(rail)
                return .init(address: "tark-from-callback-\(sats)")
            })
        model.amount = "1000"
        model.arkBalance = 10000
        model.destination = "alice@example.com"
        await model.acceptRecipient()
        #expect(model.rails == [.ark, .lightning])
        model.progress.selectedRail = .ark
        await model.review()
        #expect(asked == [.option("second")])
        #expect(reviewed?.method == "ark" && reviewed?.destination == "tark-from-callback-1000" && reviewed?.arkReport == nil)
    }

    /// An option that takes a report offers Ark with a note too: its callback gets the note and what To showed, and the payment
    /// keeps the report URL.
    @Test func reportingOptionCarriesTheNoteOverArk() async {
        var reviewed: SendPayment?
        var asked: [String] = []
        var shared: [String: String] = [:]
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { recipient in
                var route = SendRecipientRoute(destination: recipient, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 100,
                                               payerData: ["name": .init(mandatory: false)])
                route.arkOption = .init(id: "second", minMsat: 1000, maxMsat: 1_000_000_000, reportMethod: "vtxo")
                return route
            },
            quotePayment: { payment in
                reviewed = payment
                return .init(amount: payment.amount, fee: 0, total: payment.amount)
            },
            payerIdentity: { .init(name: "Ada", identifier: "ada@noahwallet.io") },
            arkDestination: { _, _, _, comment, payerData in
                asked.append(comment)
                shared = payerData
                return .init(address: "tark-reported", report: "https://example.com/v0/lnurlp/report/token")
            })
        model.amount = "1000"
        model.arkBalance = 10000
        model.destination = "alice@example.com"
        model.comment = "Lunch"
        await model.acceptRecipient()
        #expect(model.rails == [.ark, .lightning] && !model.noteSendsOverLightning)
        model.progress.selectedRail = .ark
        await model.review()
        #expect(asked == ["Lunch"] && shared == ["name": "Ada"])
        #expect(reviewed?.method == "ark" && reviewed?.destination == "tark-reported" && reviewed?.comment == "Lunch")
        #expect(reviewed?.arkReport == "https://example.com/v0/lnurlp/report/token" && reviewed?.payerData == nil)
    }

    /// A note takes Ark away when nothing reports the payment, and Send says so; without a note there's nothing to say.
    @Test func aNoteThatTakesArkAwayIsNoticed() async {
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { recipient in
                SendRecipientRoute(destination: recipient, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 100, arkAddress: "old-ark")
            },
            quotePayment: { payment in .init(amount: payment.amount, fee: 0, total: payment.amount) })
        model.amount = "1000"
        model.arkBalance = 10000
        model.destination = "alice@example.com"
        await model.acceptRecipient()
        #expect(model.rails == [.ark, .lightning] && !model.noteSendsOverLightning)
        model.comment = "Lunch"
        #expect(!model.rails.contains(.ark) && model.noteSendsOverLightning)
    }

    @Test func shortLinkKeepsTheAmountThroughThePayerNotice() async throws {
        let model = SendModel(controller: freshController(), resolveRecipient: {
            .init(destination: $0, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 10, payerData: ["name": .init(mandatory: false)])
        }, quotePayment: { .init(amount: $0.amount, fee: 0, total: $0.amount) }, payerIdentity: { .init(name: "Maya") })
        model.arkBalance = 10000
        let url = "\(ServerEndpoint.baseURL(for: .current))/pay/slark/600"
        let request = try #require(PaymentLinkRoute.destination(for: "noahwallet:" + url))
        #expect(await QRScanRoute.apply(request, to: model))
        #expect(model.payerShare == .nameOnly && model.stage == .recipient && !model.parsed.isAmountEditable)
        model.comment = "hi"
        await model.continueStage()
        #expect(model.payment?.amount == 600 && model.payment?.payerData == ["name": "Maya"])
        #expect(model.payment?.comment == "hi")
    }

    @Test func noteTakingAddressStopsOnToBeforeReview() async {
        var reviewed: SendPayment?
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { .init(destination: $0, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 10) },
            quotePayment: { payment in
                reviewed = payment
                return .init(amount: payment.amount, fee: 0, total: payment.amount)
            })
        model.amount = "1000"
        model.arkBalance = 10000
        // Scanned or pasted from Amount: To shows the note field instead of going on to Review.
        await model.importRecipient("game@example.com")
        #expect(model.stage == .recipient && !model.progress.recipientConfirmed && reviewed == nil)
        #expect(model.matchingRoute?.commentAllowed == 10)
        model.comment = "Carlos"
        // The typed amount still waits for Amount's own Next, as it would have after the paste.
        await model.continueStage()
        #expect(model.stage == .amount && model.amount == "1000" && model.progress.recipientConfirmed && reviewed == nil)
        await model.continueStage()
        #expect(reviewed?.comment == "Carlos" && model.showReview)
    }

    @Test func previewOffersTheNoteWhileTyping() async {
        let model = SendModel(
            controller: freshController(),
            resolveRecipient: { .init(destination: $0, minMsat: 1000, maxMsat: 1_000_000_000, commentAllowed: 10) })
        model.destination = "game@example.com"
        await model.previewRecipient()
        #expect(model.matchingRoute?.commentAllowed == 10)
    }

    @Test func onchainMaxRequiresConfirmedCoins() async {
        let model = SendModel(controller: freshController())
        model.onchainBalance = 0
        model.onchainTotal = 24900
        model.maxSend()
        model.source = .onchain
        #expect(!model.sources.contains(.onchain))
        await model.continueStage()
        #expect(model.error == "Choose a balance with sufficient funds.")
        #expect(!model.progress.sourceConfirmed && !model.showReview)
        model.onchainBalance = 2000
        #expect(model.sources.contains(.onchain))
    }
}
