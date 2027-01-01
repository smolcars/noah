import Foundation
@testable import Noah
import Testing

struct DemoModeTests {
    @Test func sharedDemoFixtureDecodesIntoValidBalanceAndHistory() throws {
        let data = try loadFixture()

        #expect(data.address == "noah@noahwallet.io")
        #expect(data.ownDomain == "noahwallet.io")
        #expect(data.suggestions.contains("satoshi@noahwallet.io"))
        #expect(data.avatars["noah@noahwallet.io"].flatMap(LnurlPayImage.decodeBase64) != nil)
        #expect(data.avatars["satoshi@noahwallet.io"].flatMap(LnurlPayImage.decodeBase64) != nil)
        #expect(data.balance.ark.spendable == data.arkSpendableSats)
        #expect(data.balance.onchain.confirmed == data.onchainConfirmedSats)
        #expect(data.balance.totalSats > 0)

        let rows = data.history(now: Date(timeIntervalSince1970: 1_750_000_000), currency: "USD")
        #expect(rows.count == data.transactions.count)
        #expect(rows.contains { HistoryFilter.lightning.includes($0) })
        #expect(rows.contains { HistoryFilter.ark.includes($0) })
        #expect(rows.contains { HistoryFilter.onchain.includes($0) })
        #expect(rows.first { $0.id == "demo-7" }?.paymentDescription == "Bitrefill")
        #expect(rows.first { $0.id == "demo-5" }?.paymentDescription == "Dinner split")
        #expect(rows.allSatisfy { $0.btcPrice != nil && $0.sortTimestamp != nil })
    }

    @MainActor @Test func onchainDemoSendIsIdempotentAndReconcilesPaid() throws {
        let data = try loadFixture()
        let ledger = DemoLedger(data: data, now: Date(timeIntervalSince1970: 1_750_000_000))
        let initialRows = ledger.rows.count
        let payment = SendPayment(destination: data.onchainAddress, method: "onchain", amount: 1_000, source: .onchain)
        let quote = SendQuote(amount: 1_000, fee: 420, total: 1_420)
        let first = DemoMode.receipt(payment: payment, quote: quote, movementID: 901)

        ledger.recordSent(payment: payment, receipt: first)
        ledger.recordSent(payment: payment, receipt: first)

        #expect(ledger.balance.onchain.confirmed == data.onchainConfirmedSats - 1_420)
        #expect(ledger.rows.count == initialRows + 1)

        let second = DemoMode.receipt(payment: payment, quote: quote, movementID: 902)
        #expect(first.txid != second.txid)
        ledger.recordSent(payment: payment, receipt: second)
        #expect(ledger.balance.onchain.confirmed == data.onchainConfirmedSats - 2_840)
        #expect(ledger.rows.count == initialRows + 2)

        let attempt = SendPaymentController.Attempt(payment: payment, snapshot: SendSnapshot(movementIDs: []), receipt: first)
        #expect(DemoMode.reconcile(attempt) == .paid(first))
    }

    @Test func ownDomainRecipientSupportsArkWithComment() async throws {
        let data = try loadFixture()
        let route = try await DemoMode.resolve("satoshi@noahwallet.io", data: data)
        #expect(route.arkReports(sats: 1_000))
        #expect(route.arkRail(sats: 1_000, comment: "Have some sats!", payerData: [:]) != nil)

        let external = try await DemoMode.resolve("alex@getalby.com", data: data)
        #expect(external.arkRail(sats: 1_000, comment: "", payerData: [:]) == nil)
    }

    private func loadFixture() throws -> DemoModeData {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appending(path: "assets/demo/demo-mode.json")
        return try DemoModeData.decode(Data(contentsOf: url))
    }
}
