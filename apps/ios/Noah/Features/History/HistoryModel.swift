import Foundation
import Observation

@MainActor
@Observable
final class HistoryModel {
    struct Dependencies: Sendable {
        var load: @Sendable () async throws -> [HistoryTransaction]
        var sync: @Sendable () async throws -> Void
        var changes: @Sendable () async throws -> AsyncThrowingStream<String, Error>
        var blockTime: @Sendable (String) async throws -> Date?
        /// The price on a timestamp's UTC day: nil when the server has none; throws when it can't be reached or limits us.
        var price: @Sendable (Int64, String) async throws -> Double?
        var currentPrice: @Sendable (String) async throws -> Double? = { _ in nil }
        /// Settled recurring occurrences to join by movement ID or payment hash.
        var recurring: @Sendable () async -> [HistoryMapping.RecurringLink] = { [] }
        /// The wallet's chain tip and one transaction's status: read when a pending
        /// on-chain detail opens, never polled.
        var chainTip: @Sendable () async throws -> UInt32? = { nil }
        var chainStatus: @Sendable (String) async throws -> ChainTransactionStatus? = { _ in nil }
        /// One coin by ID, spent ones included.
        var coin: @Sendable (String) async throws -> VtxoModel? = { _ in nil }
        /// A confirmed transaction's block time, for the widgets' wave (`WidgetChainDates`).
        var blockTimeRead: @Sendable (String, Date) -> Void = { _, _ in }
        /// The wallet's rows were published (how many), before enrichment.
        var rowsShown: @Sendable (Int) -> Void = { _ in }
        /// The rows, for Siri's index (`SiriIndexer`).
        var indexRows: @Sendable (_ rows: [HistoryTransaction], _ tip: UInt32?) -> Void = { _, _ in }

        static func live(session: WalletSession, client: Client, variant: AppVariant) -> Self {
            Self(
                load: { try await session.transactionHistory() },
                sync: {
                    try await session.syncArk()
                    // On-chain rows follow from the foreground pass's sync; the wallet's change stream reloads them.
                    Task { @MainActor in await ForegroundExecution.run { await AppServices.shared.syncInForeground() } }
                },
                changes: {
                    // Stream adaptation has no wallet handle; the session owns and stops the native wait.
                    let changes = try await session.stateChanges()
                    return AsyncThrowingStream { continuation in
                        let task = Task {
                            do {
                                for try await event in changes { continuation.yield(event.reason) }
                                continuation.finish()
                            } catch { continuation.finish(throwing: error) }
                        }
                        continuation.onTermination = { _ in task.cancel() }
                    }
                },
                blockTime: { txid in
                    guard let base = WalletConfiguration.effective(for: variant, endpoint: EsploraSettings().selection(for: variant).endpoint).esplora,
                          let url = URL(string: base)?.appendingPathComponent("tx").appendingPathComponent(txid) else { return nil }
                    var request = URLRequest(url: url)
                    request.timeoutInterval = 10
                    let (data, response) = try await URLSession.shared.data(for: request)
                    guard (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
                    let status = try JSONDecoder().decode(EsploraTransaction.self, from: data).status
                    return status?.confirmed == true ? status?.block_time.map(Date.init(timeIntervalSince1970:)) : nil
                },
                price: { timestamp, currency in
                    do {
                        return try await client.historicalFiatPrice(body: .json(.init(currency: currency, timestamp: timestamp))).ok.body.json.rate
                    } catch where ServerFailure.status(of: error) == 500 { return nil }
                },
                currentPrice: { currency in
                    let response = try await client.fiatPrices(body: .json(.init())).ok.body.json
                    guard let rate = response.rates.additionalProperties[currency], rate.isFinite, rate > 0 else { return nil }
                    return rate
                },
                recurring: { await RecurringExecutor.shared.historyLinks() },
                chainTip: { try await session.chainTip() },
                chainStatus: { try await session.chainTransactionStatus($0) },
                coin: { try await session.vtxo($0) },
                blockTimeRead: { WidgetChainDates.shared.record(txid: $0, at: $1) },
                rowsShown: { LaunchTiming.shared.mark(.historyShown, suffix: " (\($0) rows)") },
                indexRows: { rows, tip in
                    // Confirmed on-chain rows are dated as Siri's background reads date them (`datedTransactionHistory`).
                    let chain = Set(rows.filter { $0.source == "onchain-wallet" }.compactMap(\.txid))
                    SiriIndexer.shared.update(history: AssistantReply.datingChainRows(rows, known: WidgetChainDates.shared.stored(chain), tip: tip))
                })
        }
    }

    private(set) var transactions: [HistoryTransaction] = []
    private(set) var isLoading = true
    private(set) var isRefreshing = false
    private(set) var error: String?
    /// Counts completed history reads, so an open detail re-reads its chain status with them (no polling).
    private(set) var revision = 0
    private let dependencies: Dependencies
    private struct BlockTime { let hash: String?; let date: String; let timestamp: Double }
    private var blockTimes: [String: BlockTime] = [:]
    /// Finished days' prices, by currency and UTC day.
    private var prices: [String: Double] = [:]
    private var generation = UUID()
    private var enrichment: Task<Void, Never>?
    /// The last recurring join, applied at once so rows don't flicker on each refresh.
    private var recurringLinks: [HistoryMapping.RecurringLink] = []
    private struct Quote { let currency: String; let price: Double; let at: Date }
    private var quote: Quote?

    func awaitEnrichment() async { await enrichment?.value }

    /// The current price for today's and pending rows, cached for five minutes as on Home.
    func currentPrice(currency: String) async -> Double? {
        if let quote, quote.currency == currency, Date().timeIntervalSince(quote.at) < 300 { return quote.price }
        guard let price = try? await dependencies.currentPrice(currency), price.isFinite, price > 0 else {
            return quote?.currency == currency ? quote?.price : nil
        }
        quote = Quote(currency: currency, price: price, at: Date())
        return price
    }

    enum CoinLookup: Equatable { case found(VtxoModel), missing, failed }

    /// A coin by ID, told apart from one the wallet doesn't have and from a read that failed.
    func coin(_ id: String) async -> CoinLookup {
        do { return try await dependencies.coin(id).map(CoinLookup.found) ?? .missing } catch { return .failed }
    }

    /// One read of the chain tip and, when there's a txid, its status (Send's block row data).
    func chainState(txid: String?) async -> (tip: UInt32?, status: ChainTransactionStatus?) {
        let tip = try? await dependencies.chainTip()
        guard let txid else { return (tip, nil) }
        return (tip, try? await dependencies.chainStatus(txid))
    }
    private let log = AppLog("history")

    init(dependencies: Dependencies) { self.dependencies = dependencies }

    /// The view owns this task's lifetime. Subscribe before the initial read;
    /// the session's initial event covers commits that race with mounting.
    func observe() async {
        defer { enrichment?.cancel() }
        do {
            var resubscribe = true
            while resubscribe && !Task.isCancelled {
                resubscribe = false
                let changes = try await dependencies.changes()
                await refresh()
                for try await reason in changes {
                    guard !Task.isCancelled else { return }
                    await refresh()
                    if reason == "resyncRequired" { resubscribe = true; break }
                }
            }
        } catch {
            guard !Task.isCancelled else { return }
            await refresh()
        }
    }

    private static func unified(_ entries: [HistoryTransaction]) -> [HistoryTransaction] {
        HistoryRules.merge(entries.filter { $0.source != "onchain-wallet" },
                           onchain: entries.filter { $0.source == "onchain-wallet" })
            .sorted(by: HistoryRules.precedes)
    }

    func refresh(sync: Bool = false) async {
        let generation = UUID()
        self.generation = generation
        let previous = enrichment
        previous?.cancel()
        isRefreshing = true
        defer {
            if self.generation == generation { isRefreshing = false; isLoading = false }
        }
        do {
            if sync { try await dependencies.sync() }
            let rows = HistoryMapping.joinRecurring(try await dependencies.load(), links: recurringLinks)
            guard self.generation == generation, !Task.isCancelled else { return }
            // Restore known dates before the first sort so a refresh never moves rows back to 1970.
            let latest = rows.map(withCachedBlockTime)
            transactions = Self.unified(latest)
            isLoading = false
            error = nil
            revision += 1
            dependencies.rowsShown(transactions.count)
            // One worker bounds optional requests without holding up wallet observation.
            enrichment = Task {
                let tip = await self.index(latest, generation: generation)
                await previous?.value
                await self.enrich(latest, tip: tip, generation: generation)
            }
        } catch {
            guard self.generation == generation, !Task.isCancelled else { return }
            if error is WalletSession.SessionError {
                transactions = []
                self.error = L10n.text("Your wallet isn't ready. Please try again.")
            } else {
                self.error = L10n.text("Couldn't load transactions. Please try again.")
                // Native errors can contain destinations or full transaction IDs.
                log.w("History read failed")
            }
        }
    }

    /// Siri's index gets this refresh's rows once the chain tip, returned, dates their confirmed on-chain payments.
    private func index(_ rows: [HistoryTransaction], generation: UUID) async -> UInt32? {
        var tip: UInt32?
        if rows.contains(where: { $0.source == "onchain-wallet" }) { tip = try? await dependencies.chainTip() }
        guard self.generation == generation else { return nil }
        dependencies.indexRows(rows, tip)
        return tip
    }

    private func withCachedBlockTime(_ row: HistoryTransaction) -> HistoryTransaction {
        guard row.source == "onchain-wallet", row.hasConfirmation == true, let txid = row.txid,
              let cached = blockTimes[txid], cached.hash == row.confirmationHash else { return row }
        var dated = row
        dated.date = cached.date
        dated.dateLabel = nil
        dated.sortTimestamp = cached.timestamp
        return dated
    }

    /// Names recurring payments, then dates `rows`' confirmed on-chain transactions from their blocks, showing each as it arrives.
    private func enrich(_ rows: [HistoryTransaction], tip: UInt32?, generation: UUID) async {
        var latest = rows
        let links = await dependencies.recurring()
        guard !Task.isCancelled, self.generation == generation else { return }
        if links != recurringLinks {
            recurringLinks = links
            latest = HistoryMapping.joinRecurring(latest.map { var row = $0; row.recurring = nil; return row }, links: links)
            transactions = Self.unified(latest)
        }
        var dated = false
        for index in latest.indices {
            guard latest[index].source == "onchain-wallet", latest[index].hasConfirmation == true,
                  latest[index].sortTimestamp == nil, let txid = latest[index].txid else { continue }
            let time = try? await dependencies.blockTime(txid)
            guard !Task.isCancelled, self.generation == generation else { return }
            guard let time else { continue }
            dependencies.blockTimeRead(txid, time)
            blockTimes[txid] = BlockTime(hash: latest[index].confirmationHash, date: HistoryRules.isoDate(time),
                                         timestamp: time.timeIntervalSince1970 * 1000)
            latest[index] = withCachedBlockTime(latest[index])
            transactions = Self.unified(latest)
            dated = true
        }
        // Siri's index got estimated dates for these. The same tip still dates any whose block couldn't be read.
        if dated { dependencies.indexRows(latest, tip) }
    }

    /// A payment's price on its day, else today's; read as its detail opens. Nil without a date or any price.
    func price(for row: HistoryTransaction, currency: String) async -> Double? {
        guard row.hasDay else { return nil }
        if let price = try? await dayPrice(row, currency: currency) { return price }
        return try? await dependencies.currentPrice(currency)
    }

    /// `rows` with their prices, for the CSV export; blank where the server has none. Once it can't be reached or
    /// limits us, or after `limit`, the days still unread stay blank too, so an export always finishes.
    func priced(_ rows: [HistoryTransaction], currency: String, limit: Duration = .seconds(60)) async -> [HistoryTransaction] {
        enum Read { case day(Substring, Double?), stop }
        var seen: Set<Substring> = [], read: [Substring: Double] = [:]
        // Days already read need no request, so a refusal never blanks them.
        var days = rows.filter { seen.insert($0.day).inserted && prices[$0.priceKey(currency)] == nil && $0.hasDay }.makeIterator()
        await withTaskGroup(of: Read.self) { group in
            var reading = 0
            func readNext() {
                guard let row = days.next() else { return }
                reading += 1
                group.addTask {
                    do { return .day(row.day, try await self.dayPrice(row, currency: currency)) } catch { return .stop }
                }
            }
            group.addTask { try? await Task.sleep(for: limit); return .stop }
            // Four at once, as on Android.
            for _ in 0..<4 { readNext() }
            while reading > 0, case .day(let day, let price)? = await group.next() {
                reading -= 1
                read[day] = price
                readNext()
            }
            group.cancelAll()
        }
        return rows.map { row in
            var row = row
            row.btcPrice = read[row.day] ?? prices[row.priceKey(currency)] ?? row.btcPrice
            return row
        }
    }

    /// The price on a payment's day. Kept once that UTC day is over, when it no longer changes.
    private func dayPrice(_ row: HistoryTransaction, currency: String) async throws -> Double? {
        guard let date = row.timestamp else { return nil }
        let key = row.priceKey(currency)
        if let price = prices[key] { return price }
        guard let price = try await dependencies.price(Int64(date.timeIntervalSince1970), currency), price.isFinite, price > 0 else { return nil }
        if row.day < HistoryRules.isoDate(Date()).prefix(10) { prices[key] = price }
        return price
    }
}

private extension HistoryTransaction {
    /// The UTC day a payment's price is for.
    var day: Substring { date.prefix(10) }
    func priceKey(_ currency: String) -> String { "\(currency):\(day)" }
    /// Unconfirmed and undated on-chain rows hold 1970.
    var hasDay: Bool { (timestamp?.timeIntervalSince1970 ?? 0) > 0 }
}

/// The fields of Esplora's `/tx/:txid` that date a confirmation.
private struct EsploraTransaction: Decodable {
    struct Status: Decodable {
        var confirmed: Bool? // swiftlint:disable:this discouraged_optional_boolean - Esplora's JSON omits it
        var block_time: Double?
    }
    var status: Status?
}
