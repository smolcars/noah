import Foundation
import HTTPTypes
@testable import Noah
import OpenAPIRuntime
import Testing

@Suite(.timeLimit(.minutes(1)))
@MainActor
struct HistoryModelTests {
    private func transaction(_ id: String = "movement-1") -> HistoryTransaction {
        .init(id: id, type: "Arkoor", amount: 2100, date: "2026-07-15T12:00:00.000Z", direction: "incoming", source: "ark")
    }
    /// A confirmed on-chain payment whose date waits for its block's time.
    private func chain(_ txid: String = "tx") -> HistoryTransaction {
        .init(id: "onchain-wallet-\(txid)", type: "Onchain", amount: 21_000, date: "1970-01-01T00:00:00.000Z", direction: "incoming",
              dateLabel: "Confirmed at block 42", source: "onchain-wallet", txid: txid, hasConfirmation: true, confirmationHeight: 42)
    }
    /// One payment a day, newest first; the first is yesterday's.
    private func days(_ count: Int) -> [HistoryTransaction] {
        (0..<count).map { index in
            var row = transaction("movement-\(index)")
            row.date = HistoryRules.isoDate(Date(timeIntervalSinceNow: -86_400 * Double(index + 1)))
            return row
        }
    }
    /// Counts what the model asks the server for.
    private actor Quotes {
        var historical = 0
        var current = 0
        var active = 0
        var peak = 0
        func next() -> Double { current += 1; return Double(current) * 100_000 }
        func day() -> Double { historical += 1; return 100_000 }
        func begin() -> Int { historical += 1; active += 1; peak = max(peak, active); return historical }
        func end() { active -= 1 }
    }
    private func dependencies(_ rows: [HistoryTransaction]) -> HistoryModel.Dependencies {
        .init(load: { rows }, sync: {}, changes: { AsyncThrowingStream { $0.finish() } },
              blockTime: { _ in nil }, price: { _, _ in 100000 })
    }

    @Test func closedWalletIsRecoverable() async {
        let session = WalletSession()
        var dependencies = dependencies([])
        dependencies.load = { try await session.transactionHistory() }
        let model = HistoryModel(dependencies: dependencies)
        await model.refresh(); await model.awaitEnrichment()
        #expect(model.transactions.isEmpty)
        #expect(model.error != nil)
        #expect(!model.isLoading && !model.isRefreshing)
    }

    @Test func pricesUseHistoricalTimestampAndCurrency() async {
        var dependencies = dependencies([])
        dependencies.price = { timestamp, currency in
            #expect(timestamp == 1784116800)
            #expect(currency == "EUR")
            return 85000
        }
        #expect(await HistoryModel(dependencies: dependencies).price(for: transaction(), currency: "EUR") == 85000)
    }

    @Test func refreshKeepsConfirmedRowsInPlaceBeforeEnrichment() async throws {
        let rows = try Fixtures.decode("history-refresh", as: [HistoryTransaction].self)
        let block = Date(timeIntervalSince1970: 1_790_000_000)
        var dependencies = dependencies(rows)
        dependencies.blockTime = { _ in block }
        let model = HistoryModel(dependencies: dependencies)
        await model.refresh(); await model.awaitEnrichment()
        #expect(model.transactions.first?.id == "onchain-wallet-aa")

        await model.refresh()
        #expect(model.transactions.first?.id == "onchain-wallet-aa")
        #expect(model.transactions.first?.timestamp == block)
        #expect(model.transactions.first?.dateLabel == nil)
        await model.awaitEnrichment()
    }

    /// The block times History reads from Esplora reach the widgets' wave; one it can't read doesn't.
    @Test func blockTimesReachTheWidgetsDates() async {
        final class Reads: @unchecked Sendable { var value: [String: Date] = [:] }
        let reads = Reads()
        let block = Date(timeIntervalSince1970: 1_790_000_000)
        func chain(_ txid: String) -> HistoryTransaction {
            .init(id: "onchain-wallet-\(txid)", type: "Onchain", amount: 21_000, date: "1970-01-01T00:00:00.000Z", direction: "incoming",
                  dateLabel: "Confirmed at block 42", source: "onchain-wallet", txid: txid, balanceChangeSat: 21_000, hasConfirmation: true,
                  confirmationHeight: 42)
        }
        var dependencies = dependencies([chain("known"), chain("unknown")])
        dependencies.blockTime = { $0 == "known" ? block : nil }
        dependencies.blockTimeRead = { reads.value[$0] = $1 }
        let model = HistoryModel(dependencies: dependencies)
        await model.refresh(); await model.awaitEnrichment()
        #expect(reads.value == ["known": block])
    }

    /// Siri's index gets the wallet's rows with the chain tip that dates confirmed on-chain ones, once per refresh.
    @Test func siriIndexGetsTheRowsAndTheChainTip() async {
        final class Indexed: @unchecked Sendable { var value: [(ids: [String], tip: UInt32?)] = [] }
        let chain = HistoryTransaction(id: "onchain-wallet-aa", type: "Onchain", amount: 21_000, date: "1970-01-01T00:00:00.000Z",
                                       direction: "incoming", source: "onchain-wallet", txid: "aa", hasConfirmation: true, confirmationHeight: 42)
        for (rows, tip) in [([transaction(), chain], UInt32(1000)), ([transaction()], nil)] {
            let indexed = Indexed()
            var dependencies = dependencies(rows)
            dependencies.chainTip = { 1000 }
            dependencies.indexRows = { indexed.value.append((ids: $0.map(\.id), tip: $1)) }
            let model = HistoryModel(dependencies: dependencies)
            await model.refresh(); await model.awaitEnrichment()
            #expect(indexed.value.count == 1)
            #expect(indexed.value.first?.ids == rows.map(\.id) && indexed.value.first?.tip == tip)
        }
    }

    /// The first rows carry estimated dates; exact ones follow without another wallet read. Going offline in between
    /// leaves the rest with the first tip, which still estimates them.
    @Test func siriIndexGetsTheExactDatesOnceTheyAreRead() async {
        struct Offline: Error {}
        final class Indexed: @unchecked Sendable { var dates: [[Double?]] = [], tips: [UInt32?] = [] }
        let indexed = Indexed(), block = Date(timeIntervalSince1970: 1_700_000_000)
        let chain = ["aa", "bb"].map { (txid: String) in
            HistoryTransaction(id: "onchain-wallet-\(txid)", type: "Onchain", amount: 21_000, date: "1970-01-01T00:00:00.000Z",
                               direction: "incoming", source: "onchain-wallet", txid: txid, hasConfirmation: true, confirmationHeight: 42)
        }
        var dependencies = dependencies(chain)
        dependencies.chainTip = { if indexed.tips.isEmpty { 1000 } else { throw Offline() } }
        dependencies.blockTime = { if $0 == "aa" { block } else { throw Offline() } }
        dependencies.indexRows = { rows, tip in indexed.dates.append(rows.map(\.sortTimestamp)); indexed.tips.append(tip) }
        let model = HistoryModel(dependencies: dependencies)
        await model.refresh(); await model.awaitEnrichment()
        #expect(indexed.dates == [[nil, nil], [1_700_000_000_000, nil]])
        #expect(indexed.tips == [1000, 1000])
    }

    @Test func unavailableMarketDataDoesNotHidePayments() async {
        struct Offline: Error {}
        var dependencies = dependencies([])
        dependencies.price = { _, _ in throw Offline() }
        dependencies.currentPrice = { _ in throw Offline() }
        let model = HistoryModel(dependencies: dependencies)
        #expect(await model.price(for: transaction(), currency: "USD") == nil)
        #expect(await model.priced([transaction()], currency: "USD") == [transaction()])
    }

    @Test func missingHistoricalPriceUsesUncachedCurrentRate() async {
        let quotes = Quotes()
        var dependencies = dependencies([])
        dependencies.price = { _, _ in nil }
        dependencies.currentPrice = { _ in await quotes.next() }
        let model = HistoryModel(dependencies: dependencies)
        #expect(await model.price(for: transaction(), currency: "USD") == 100000)
        #expect(await model.price(for: transaction(), currency: "USD") == 200000)
        // An undated payment has no day to price, nor today's price.
        #expect(await model.price(for: chain(), currency: "USD") == nil)
        #expect(await quotes.current == 2)
    }

    @Test func historicalQuotesShareTheRNDayAndCurrencyCacheOnceTheDayIsOver() async {
        let quotes = Quotes()
        var later = transaction("movement-2")
        later.date = "2026-07-15T13:00:00.000Z"
        var dependencies = dependencies([])
        dependencies.price = { _, _ in await quotes.day() }
        let model = HistoryModel(dependencies: dependencies)
        for row in [transaction(), later, transaction()] { _ = await model.price(for: row, currency: "USD") }
        #expect(await quotes.historical == 1)
        _ = await model.price(for: transaction(), currency: "EUR")
        #expect(await quotes.historical == 2)
        // Today's price still moves.
        var today = transaction("movement-3")
        today.date = HistoryRules.isoDate(Date())
        for _ in 0..<2 { _ = await model.price(for: today, currency: "USD") }
        #expect(await quotes.historical == 4)
    }

    @Test func refreshesReadNoPricesAndAnOpenedPaymentReadsOne() async {
        let quotes = Quotes()
        var dependencies = dependencies(days(365))
        dependencies.price = { _, _ in await quotes.day() }
        let model = HistoryModel(dependencies: dependencies)
        for _ in 0..<2 { await model.refresh(); await model.awaitEnrichment() }
        #expect(await quotes.historical == 0)
        for _ in 0..<2 { #expect(await model.price(for: model.transactions[200], currency: "USD") == 100_000) }
        #expect(await quotes.historical == 1)
    }

    @Test func exportReadsEachDayOnceAFewAtATime() async {
        let quotes = Quotes()
        var dependencies = dependencies([])
        dependencies.price = { timestamp, _ in
            _ = await quotes.begin()
            try await Task.sleep(for: .milliseconds(5))
            await quotes.end()
            return Double(timestamp)
        }
        let model = HistoryModel(dependencies: dependencies), rows = days(20)
        let priced = await model.priced(rows + rows + [chain()], currency: "USD")
        #expect(priced.map(\.btcPrice) == (rows + rows).map { $0.timestamp.map { floor($0.timeIntervalSince1970) } } + [nil])
        #expect(await quotes.historical == 20)
        #expect(await quotes.peak == 4)
        _ = await model.priced(rows, currency: "USD")
        #expect(await quotes.historical == 20)
    }

    @Test func exportStopsReadingWhenRefusedAndStaysComplete() async {
        struct Limited: Error {}
        let quotes = Quotes()
        var dependencies = dependencies([])
        dependencies.price = { _, _ in
            guard await quotes.begin() <= 300 else { throw Limited() }
            return 100_000
        }
        dependencies.currentPrice = { _ in await quotes.next() }
        let rows = await HistoryModel(dependencies: dependencies).priced(days(365), currency: "USD")
        let prices = HistoryCSV(transactions: rows, currency: "USD").content.split(separator: "\n").dropFirst()
            .map { $0.split(separator: ",", omittingEmptySubsequences: false)[6] }
        #expect(prices.count == 365)
        #expect(prices.count { $0 == "100000.0" } == 300 && prices.count(where: \.isEmpty) == 65)
        #expect(await quotes.historical <= 304)
        #expect(await quotes.current == 0, "days not read stay blank, never today's price")
    }

    /// Neither a day the server has no price for nor a refusal costs a day its known price, or gets today's.
    @Test func exportKeepsKnownPricesAndLeavesTheRestBlank() async {
        struct Limited: Error {}
        let quotes = Quotes(), rows = days(10)
        let missing = rows[1].timestamp.map { Int64($0.timeIntervalSince1970) }
        var dependencies = dependencies([])
        dependencies.price = { timestamp, _ in
            guard await quotes.begin() <= 4 else { throw Limited() }
            return timestamp == missing ? nil : 65_000
        }
        dependencies.currentPrice = { _ in await quotes.next() }
        let model = HistoryModel(dependencies: dependencies)
        #expect(await model.priced(Array(rows.prefix(3)), currency: "USD").map(\.btcPrice) == [65_000, nil, 65_000])
        #expect(await model.price(for: rows[9], currency: "USD") == 65_000)
        #expect(await model.priced(rows, currency: "USD").map(\.btcPrice) == [65_000, nil, 65_000] + Array(repeating: nil, count: 6) + [65_000])
        #expect(await quotes.current == 0)
    }

    /// Closing the sheet or reaching the limit interrupts reads in flight.
    @Test func exportDoesNotWaitForAStalledServer() async {
        var dependencies = dependencies([])
        dependencies.price = { _, _ in try await Task.sleep(for: .seconds(600)); return 1 }
        let model = HistoryModel(dependencies: dependencies), rows = days(10)
        let limited = await model.priced(rows, currency: "USD", limit: .milliseconds(20))
        #expect(limited == rows)
        let export = Task { await model.priced(rows, currency: "USD") }
        await Task.yield()
        export.cancel()
        #expect(await export.value == rows)
    }

    /// Only a day without a price reads as one: being limited or offline must stop an export.
    @Test func onlyAServerErrorMeansTheDayHasNoPrice() async throws {
        struct Server: ClientTransport {
            let status: HTTPResponse.Status
            let type: String
            let body: String
            func send(_: HTTPRequest, body _: HTTPBody?, baseURL _: URL, operationID _: String) -> (HTTPResponse, HTTPBody?) {
                (.init(status: status, headerFields: [.contentType: type]), HTTPBody(body))
            }
        }
        func price(_ server: Server) async throws -> Double? {
            let client = Client(serverURL: try #require(URL(string: "https://example.test")), transport: server, middlewares: [ServerFailureMiddleware()])
            return try await HistoryModel.Dependencies.live(session: WalletSession(), client: client, variant: .regtest).price(1, "USD")
        }
        #expect(try await price(.init(status: .ok, type: "application/json", body: #"{"currency":"USD","time":1,"rate":65000.5}"#)) == 65000.5)
        let failure = #"{"status":"ERROR","code":"INTERNAL_SERVER_ERROR","message":"Failed","reason":"Failed"}"#
        #expect(try await price(.init(status: .internalServerError, type: "application/json", body: failure)) == nil)
        await #expect(throws: (any Error).self) { try await price(.init(status: .tooManyRequests, type: "text/plain", body: "Too Many Requests")) }
    }

    private actor Gate {
        var pending: CheckedContinuation<Date?, Never>?
        var asked = false
        var started: Bool { pending != nil }
        func first() -> Bool { defer { asked = true }; return !asked }
        func wait() async -> Date? { await withCheckedContinuation { pending = $0 } }
        func finish() { pending?.resume(returning: Date(timeIntervalSince1970: 1)); pending = nil }
    }

    @Test func olderEnrichmentCannotOverwriteNewRefresh() async {
        let gate = Gate()
        let block = Date(timeIntervalSince1970: 1_790_000_000)
        var dependencies = dependencies([chain()])
        dependencies.blockTime = { _ in await gate.first() ? await gate.wait() : block }
        let model = HistoryModel(dependencies: dependencies)
        let old = Task { await model.refresh() }
        while !(await gate.started) { await Task.yield() }
        #expect(model.transactions.count == 1) // wallet data is visible before its block time
        await model.refresh()
        await gate.finish()
        await model.awaitEnrichment()
        await old.value
        #expect(model.transactions.first?.timestamp == block)
    }

    @Test func committedChangesRefreshHistoryAndCancellationEndsObservation() async {
        actor Reads {
            var count = 0
            func next(_ transaction: HistoryTransaction) -> [HistoryTransaction] { count += 1; return [transaction] }
        }
        let reads = Reads()
        let row = transaction()
        let (stream, continuation) = AsyncThrowingStream<String, Error>.makeStream()
        var dependencies = dependencies([])
        dependencies.changes = { stream }
        dependencies.load = { await reads.next(row) }
        let model = HistoryModel(dependencies: dependencies)
        let observation = Task { await model.observe() }
        while await reads.count < 1 { await Task.yield() }
        continuation.yield("databaseChanged")
        while await reads.count < 2 { await Task.yield() }
        observation.cancel()
        await observation.value
        #expect(model.transactions.count == 1)
    }

    @Test func stalledBlockTimesDoNotBlockSettledWalletEventsAndPublishIncrementally() async {
        actor Probe {
            var reads = 0
            var active = 0
            var canceled = 0
            func load(_ rows: [HistoryTransaction]) -> [HistoryTransaction] {
                reads += 1
                var rows = rows
                rows[0].movementStatus = reads == 1 ? "pending" : "successful"
                return rows
            }
            func time(_ txid: String) async throws -> Date? {
                if txid == "fast" { return Date(timeIntervalSince1970: 1_790_000_000) }
                active += 1
                #expect(active == 1)
                defer { active -= 1; canceled += 1 }
                try await Task.sleep(for: .seconds(60))
                return nil
            }
        }
        let probe = Probe()
        let rows = [transaction(), chain("fast"), chain("slow")]
        let (stream, continuation) = AsyncThrowingStream<String, Error>.makeStream()
        var dependencies = dependencies(rows)
        dependencies.changes = { stream }
        dependencies.load = { await probe.load(rows) }
        dependencies.blockTime = { try await probe.time($0) }
        let model = HistoryModel(dependencies: dependencies)
        let observation = Task { await model.observe() }
        while await probe.active == 0 { await Task.yield() }
        #expect(!model.isRefreshing && model.transactions.first?.txid == "fast" && model.transactions.first?.dateLabel == nil)
        continuation.yield("databaseChanged")
        while !model.transactions.contains(where: { $0.movementStatus == "successful" }) { await Task.yield() }
        #expect(!model.isRefreshing)
        observation.cancel()
        await observation.value
        await model.awaitEnrichment()
        #expect(await probe.active == 0)
        #expect(await probe.canceled >= 1)
    }

    @Test func csvUsesFilteredSignedAccountingAndEscapesFields() {
        var outgoing = transaction()
        outgoing.direction = "outgoing"
        outgoing.destination = "a,\"b\"\nc"
        var canceled = transaction("movement-2")
        canceled.type = "Onchain"
        canceled.movementKind = "exit"
        canceled.movementStatus = "canceled"
        let rows = [outgoing, canceled].filter(HistoryFilter.ark.includes)
        let csv = HistoryCSV(transactions: rows, currency: "USD").content
        #expect(csv.contains("Amount (sats)"))
        #expect(csv.contains("Outgoing,-2100"))
        #expect(csv.contains("\"a,\"\"b\"\"\nc\""))
        #expect(!csv.contains("movement-2"))
        #expect(HistoryCSV(transactions: [canceled], currency: "USD").content.contains("None,0"))
    }
}
