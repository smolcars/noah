import Foundation
@testable import Noah
import Testing

struct DemoModeTests {
    @Test func sharedDemoFixtureDecodesIntoValidBalanceAndHistory() throws {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appending(path: "assets/demo/demo-mode.json")
        let data = try DemoModeData.decode(Data(contentsOf: url))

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
}
