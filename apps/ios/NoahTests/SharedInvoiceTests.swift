import Foundation
@testable import Noah
import Testing

struct SharedInvoiceTests {
    private struct Expected: Decodable {}
    private func fixture(_ prefix: String) throws -> String {
        let fixtures = try Fixtures.load("send-utils", input: SendFixtureTests.ParseInput.self, expected: Expected.self)
        return try #require(fixtures.first { $0.input.destination.hasPrefix(prefix) }?.input.destination)
    }

    @MainActor @Test func upgradeCarriesOnlyOneFreshInvoiceToTheCorrectNetwork() async throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let pending = PendingSharedInvoice(root: folder)
        let invoice = try SharedPaymentRequest(fixture("lnbc15u1"), network: "mainnet", now: .distantPast)
        let now = invoice.expires.addingTimeInterval(-1200)
        try pending.save(invoice, now: now)
        let first = try #require(await pending.load(network: "mainnet", now: now))
        #expect(first.invoice.hash == invoice.hash)
        // Interruption before Send accepts the import leaves the saved request available.
        #expect(await pending.load(network: "mainnet", now: now)?.invoice.hash == invoice.hash)
        try pending.save(invoice, now: now.addingTimeInterval(1))
        pending.acknowledge(first)
        let second = try #require(await pending.load(network: "mainnet", now: now.addingTimeInterval(2)))
        pending.acknowledge(second)
        #expect(await pending.load(network: "mainnet", now: now.addingTimeInterval(2)) == nil)
        try pending.save(invoice, now: now)
        #expect(await pending.load(network: "signet", now: now) == nil)
        try pending.save(invoice, now: now)
        #expect(await pending.load(network: "mainnet", now: now.addingTimeInterval(600)) == nil)
        try pending.save(invoice, now: invoice.expires.addingTimeInterval(-1))
        #expect(await pending.load(network: "mainnet", now: invoice.expires) == nil)
        let location = WalletDataLocation(variant: .current, documentsDirectory: folder)
        try FileManager.default.createDirectory(at: location.directory, withIntermediateDirectories: true)
        #expect(throws: SharedPaymentRequest.Failure.unavailable) { try pending.save(invoice, now: now) }
    }

    @MainActor @Test(arguments: [true, false])
    func savedInvoiceRetriesLockContentionOnlyWhileReady(stillReady: Bool) async throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let pending = PendingSharedInvoice(root: folder)
        let invoice = try SharedPaymentRequest(fixture("lnbc15u1"), network: "mainnet", now: .distantPast)
        let now = invoice.expires.addingTimeInterval(-1200)
        try pending.save(invoice, now: now)
        let lock = try WalletHandoff(root: folder).lock()
        var attempts = 0
        let saved = await pending.load(network: "mainnet", now: now) {
            attempts += 1
            if attempts == 1 { return true }
            try? lock.close()
            return stillReady
        }
        #expect(attempts == 2)
        #expect((saved != nil) == stillReady)
        #expect(await pending.load(network: "mainnet", now: now)?.data != nil)
    }

    @Test func sameInvoiceInDifferentQRFormats() throws {
        let bolt = try fixture("lnbc15u1")
        let invoice = try #require(PaymentEncoding.invoice(bolt))
        for input in [bolt, "LIGHTNING:\(bolt.uppercased())", "bitcoin:?amount=0.000015&lightning=\(bolt)"] {
            let shared = try SharedPaymentRequest(input, network: "mainnet", now: invoice.expires.addingTimeInterval(-1))
            #expect(shared.destination == bolt)
            #expect(shared.amount == 1500)
            #expect(shared.hash == invoice.hash)
        }
        #expect(throws: SharedPaymentRequest.Failure.expired) {
            try SharedPaymentRequest(bolt, network: "mainnet", now: invoice.expires)
        }
        #expect(throws: SharedPaymentRequest.Failure.unsupported) {
            try SharedPaymentRequest(bolt, network: "regtest", now: .distantPast)
        }
    }

    @MainActor @Test func revocationAtTheLastCheckDoesNotLeaveAnUncertainSend() async throws {
        let invoice = try SharedPaymentRequest(fixture("lnbc15u1"), network: "mainnet", now: .distantPast)
        let storage = SendPaymentTests.Storage()
        let budget = RecurringSubmissionBudget()
        let controller = SendPaymentController(dependencies: .init(
            prepare: { _, _ in .init(movementIDs: []) },
            pay: { _, _, _ in throw SendFailure.unresolved },
            reconcile: { _ in .uncertain }, read: { storage.attempt }, write: { try storage.write($0) },
            guardedPay: { _, _, _, check in
                budget.revoke()
                try check()
                Issue.record("Revocation must prevent the SDK call")
                throw SendFailure.unresolved
            }))
        let payment = try await SharedPaymentDraft(invoice, available: 2000).payment(sats: 1500, note: "")
        await controller.submitAndWait(payment, quote: .init(amount: 1500, fee: 83, total: 1583), recurringKey: nil) {
            try invoice.checkApproval(budget: budget, deadline: .now + .seconds(60), now: .distantPast)
        }
        #expect(controller.state == .failed)
        #expect(storage.attempt?.failed == true)
        controller.acknowledge()
        #expect(storage.attempt == nil)
    }

    @Test func requiresOneUnambiguousWholeSatoshiAmount() throws {
        let bolt = try fixture("lnbc15u1")
        for input in [try fixture("lnbc15n1"),
                      "bitcoin:?amount=0&lightning=\(bolt)",
                      "bitcoin:?amount=0.01&lightning=\(bolt)", "bitcoin:?lightning=\(bolt)&LIGHTNING=\(bolt)",
                      "bitcoin:?req-unknown=x&lightning=\(bolt)", "https://example.org/checkout"] {
            #expect(throws: SharedPaymentRequest.Failure.unsupported) {
                try SharedPaymentRequest(input, network: "mainnet", now: .distantPast)
            }
        }
    }

    @Test func shortLinkKeepsItsAmountInTheExtensionAndAfterUpgrade() throws {
        let link = "\(ServerEndpoint.baseURL(for: .current))/pay/maya/600"
        let request = try SharedPaymentRequest(link + "#ignored")
        #expect(request.handoff == link)
        let route = SendRecipientRoute(destination: request.destination, minMsat: 1000, maxMsat: 1_000_000, commentAllowed: 10)
        let draft = try SharedPaymentDraft(request, available: 2000, route: route)
        #expect(draft.fixed == 600 && draft.noteLimit == 10)
    }

    @Test func unifiedRequestsPreserveAmountAndRequiredMethod() async throws {
        let bolt = try fixture("lnbc15u1")
        let ark = try fixture("ark1")
        let chain = "1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa"
        let uri = "bitcoin:\(chain)?amount=0.000015&lightning=\(bolt)&ark=\(ark)"
        let request = try SharedPaymentRequest("noahwallet://\(uri)", network: "mainnet", now: .distantPast)
        #expect(request.destination == bolt)
        #expect(request.amount == 1500 && !request.singleUse)
        // A bubble is always from Noah, so it's paid over Ark, and only once.
        let bubble = try SharedPaymentRequest(uri, bubble: true, network: "mainnet")
        #expect(bubble.destination == ark && bubble.method == "ark" && bubble.amount == 1500 && bubble.singleUse)
        #expect(bubble.hash == request.hash)
        #expect(throws: SharedPaymentRequest.Failure.paid) { try SharedPaymentRequest.checkUnpaid(["failed", "successful"]) }
        #expect(throws: SharedPaymentRequest.Failure.pending) { try SharedPaymentRequest.checkUnpaid(["pending"]) }
        try SharedPaymentRequest.checkUnpaid(["failed", "canceled"])
        let open = try SharedPaymentRequest("bitcoin:\(chain)?ark=\(ark)", network: "mainnet")
        let draft = try SharedPaymentDraft(open, available: 2400)
        #expect(draft.needsInput)
        let payment = try await draft.payment(sats: 777, note: "")
        #expect(payment == SendPayment(destination: ark, method: "ark", amount: 777))
        let required = try SharedPaymentRequest("bitcoin:?req-ark=\(ark)&req-amount=0.000007", network: "mainnet")
        #expect(required.method == "ark")
        #expect(required.amount == 700)
        let resumed = SendDestination.parse(required.handoff, network: "mainnet")
        #expect(resumed.bip321 == ["arkAddress": ark] && resumed.amount == 700 && !resumed.isAmountEditable)
        for invalid in ["bitcoin:?req-ark=x&lightning=\(bolt)", "bitcoin:?ark=\(ark)&Ark=\(ark)",
                        "bitcoin:\(chain)", "lnurlp://example.com/a?tag=login", "alice@example.com bob@example.com"] {
            #expect(throws: SharedPaymentRequest.Failure.unsupported) {
                try SharedPaymentRequest(invalid, network: "mainnet", now: .distantPast)
            }
        }
    }

    @Test func variableInvoicesAndOffersRespectBothAmounts() async throws {
        let invoice = try SharedPaymentRequest(fixture("lnbc1p"), network: "mainnet", now: .distantPast)
        #expect(invoice.amount == nil)
        let offer = try fixture("lno1")
        let variable = try SharedPaymentRequest("lightning:\(offer)")
        let open = try SharedPaymentDraft(variable, available: 2000)
        #expect(open.needsInput)
        await #expect(throws: SendFailure.invalid) { try await open.payment(sats: 0, note: "") }
        let unified = try SharedPaymentRequest("bitcoin:?amount=0.00001&lno=\(offer)", network: "mainnet")
        #expect(throws: SendFailure.invalid) { try SharedPaymentDraft(unified, available: 2000, offerAmount: 2000) }
        let fixed = try SharedPaymentDraft(unified, available: 2000, offerAmount: 1000)
        #expect(!fixed.needsInput)
        await #expect(throws: SendFailure.invalid) { try await fixed.payment(sats: 999, note: "") }
        let payment = try await fixed.payment(sats: 1000, note: "")
        #expect(payment.method == "offer" && payment.destination == offer)
    }

    @MainActor @Test func lightningAddressBindsOneInvoiceAndChecksLimitsBeforeCallback() async throws {
        let invoice = try SendLnurlSafetyTests().invoice()
        let endpoint = SendLnurlSafetyTests.Endpoint(invoice)
        let request = try SharedPaymentRequest(" ₿Alice@example.com ")
        let fetch: SendRecipientService.Fetch = { try await endpoint.fetch($0) }
        var route = try await SendRecipientService.resolve(request.destination, session: WalletSession(variant: .regtest), fetch: fetch)
        route.minMsat = 999_001
        route.maxMsat = 1_000_999
        route.commentAllowed = 2
        let draft = try SharedPaymentDraft(request, available: 2000, route: route)
        #expect(draft.fixed == 1000 && draft.needsInput)
        await #expect(throws: SendFailure.invalid) { try await draft.payment(sats: 999, note: "", fetch: fetch) }
        await #expect(throws: SendFailure.invalid) { try await draft.payment(sats: 1000, note: "ABC", fetch: fetch) }
        let payment = try await draft.payment(sats: 1000, note: "+&", fetch: fetch)
        #expect(payment.destination == invoice && payment.method == "lightning" && payment.amount == 1000)
        let urls = await endpoint.urls
        #expect(urls.count == 2)
        #expect(urls.last?.absoluteString.contains("comment=%2B%26") == true)
        route.payerData = ["name": .init(mandatory: true)]
        #expect(throws: SendFailure.payerDataUnsupported) { try SharedPaymentDraft(request, available: 2000, route: route) }
    }

    @MainActor @Test func lnurlInvoiceOutlivesReviewButNotExpiryOrEdits() async throws {
        let invoice = try SendLnurlSafetyTests().invoice()
        let endpoint = SendLnurlSafetyTests.Endpoint(invoice)
        let fetch: SendRecipientService.Fetch = { try await endpoint.fetch($0) }
        let request = try SharedPaymentRequest("merchant@example.com")
        let route = try await SendRecipientService.resolve(request.destination, session: WalletSession(variant: .regtest), fetch: fetch)
        var draft = try SharedPaymentDraft(request, available: 2000, route: route)
        let first = try await draft.payment(sats: 1000, note: "Coffee", fetch: fetch)
        draft.previousPayment = first
        let target = try SharedPaymentRequest(first.destination)
        let later = Date.now.addingTimeInterval(121)
        try #require(target.expires > later)
        #expect(throws: SendNotSubmitted.self) {
            try target.checkApproval(budget: RecurringSubmissionBudget(), deadline: .now - .seconds(1), now: later)
        }
        let renewed = try await draft.payment(sats: 1000, note: "Coffee", now: later, fetch: fetch)
        #expect(renewed == first)
        #expect(await endpoint.urls.count == 2) // Discovery and one invoice request.
        _ = try await draft.payment(sats: 1000, note: "Tea", now: later, fetch: fetch)
        await #expect(throws: SendFailure.invalid) { try await draft.payment(sats: 1200, note: "Coffee", now: later, fetch: fetch) }
        _ = try await draft.payment(sats: 1000, note: "Coffee", now: target.expires, fetch: fetch)
        #expect(await endpoint.urls.count == 5)
    }

    @MainActor @Test func upgradeKeepsSharedLnurlOnLightningWithoutDisclosingTheProfile() async {
        let model = SendModel(controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
                              resolveRecipient: { address in
                                  SendRecipientRoute(destination: address, minMsat: 1000, maxMsat: 1000, commentAllowed: 0,
                                                     arkAddress: Fixtures.sampleArk, payerData: ["name": .init(mandatory: address.hasPrefix("required"))])
                              }, quotePayment: { .init(amount: $0.amount, fee: 0, total: $0.amount) },
                              payerIdentity: { .init(name: "Stored", identifier: nil) })
        model.arkBalance = 1000
        _ = await PaymentLinkRoute.apply("required@example.com", to: model, fromShare: true)
        #expect(model.error == SendFailure.payerDataUnsupported.errorDescription && !model.showReview)
        _ = await PaymentLinkRoute.apply("optional@example.com", to: model, fromShare: true)
        #expect(model.rails == [.lightning] && model.showReview)
        #expect(model.payment?.method == "lnurl" && model.payment?.payerData == nil)
        model.reset()
        await model.importRecipient("normal@example.com")
        #expect(model.payerShare == .nameOnly && model.rails == [.ark, .lightning])
    }

    @MainActor @Test(arguments: [false, true])
    func upgradeRequotesTheSameInvoiceUntilTheSharedPaymentChanges(cancelWhilePreparing: Bool) async throws {
        let invoice = try SendLnurlSafetyTests().invoice()
        var pending: CheckedContinuation<Void, Never>?
        var quoted: [SendPayment] = []
        let model = SendModel(controller: SendPaymentTests().make(SendPaymentTests.Backend(), SendPaymentTests.Storage()),
                              resolveRecipient: {
                                  SendRecipientRoute(destination: $0, minMsat: 1000, maxMsat: 2_000_000, commentAllowed: 0)
                              }, quotePayment: {
                                  quoted.append($0)
                                  if cancelWhilePreparing, quoted.count == 1 {
                                      await withCheckedContinuation { pending = $0 }
                                  }
                                  let fee = UInt64(quoted.count)
                                  return .init(amount: $0.amount, fee: fee, total: $0.amount + fee, resolvedInvoice: $0.method == "lnurl" ? invoice : nil)
                              })
        model.arkBalance = 3000
        _ = await PaymentLinkRoute.apply("merchant@example.com", to: model, fromShare: true)
        model.amount = "1000"
        if cancelWhilePreparing {
            let preparing = Task { await model.continueStage() }
            try await SendPaymentTests.waitUntil { pending != nil }
            model.cancelReview()
            pending?.resume()
            await preparing.value
            #expect(!model.showReview && model.quote == nil && model.payment == nil)
        } else {
            await model.continueStage()
            model.cancelReview()
        }
        await model.continueStage()
        #expect(quoted.map(\.destination) == ["merchant@example.com", invoice])
        #expect(model.quote?.resolvedInvoice == invoice && model.quote?.fee == 2 && model.payment?.method == "lnurl")
        model.cancelReview()
        model.amount = "1500"
        await model.continueStage()
        #expect(quoted.last?.method == "lnurl" && quoted.last?.amount == 1500)
    }

    @Test func lnurlRoundTripPreservesCaseAndRejectsLogin() throws {
        let url = "https://pay.example.com/Pay/CaseSensitive?Invoice=Xi"
        let encoded = PaymentEncoding.encodeBech32("lnurl", Array(url.utf8))
        let request = try SharedPaymentRequest("lnurlp://pay.example.com/Pay/CaseSensitive?Invoice=Xi")
        #expect(request.destination == encoded)
        #expect(try SharedPaymentRequest("LIGHTNING:\(encoded.uppercased())").destination == encoded)
        #expect(throws: SharedPaymentRequest.Failure.unsupported) { try SharedPaymentRequest("lnurlp://pay.example.com/auth?tag=login") }
    }
}
