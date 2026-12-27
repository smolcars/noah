package com.noahwallet.history

import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.services.AppServices
import com.noahwallet.services.server.ServerClient
import com.noahwallet.services.server.ServerFailure
import com.noahwallet.services.storage.WalletDataLocation
import com.noahwallet.services.wallet.WalletSession
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Date

class HistoryModelTest {
    private fun row(id: String = "movement-1") = HistoryTransaction(id, "Arkoor", 2100, "2026-07-15T12:00:00.000Z", "incoming", source = "ark")
    /** A confirmed on-chain payment whose date waits for its block's time. */
    private fun chain(txid: String = "tx") = row("onchain-wallet-$txid").copy(type = "Onchain", date = "1970-01-01T00:00:00.000Z", source = "onchain-wallet",
        txid = txid, hasConfirmation = true, dateLabel = "Confirmed at block 2", confirmationHeight = 2u)
    /** One payment a day, newest first; the first is yesterday's. */
    private fun days(count: Int) = List(count) {
        row("movement-$it").copy(date = HistoryRules.isoDate(Date(System.currentTimeMillis() - (it + 1) * 86_400_000L)))
    }
    private fun dependencies(rows: List<HistoryTransaction> = listOf(row())) =
        HistoryModel.Dependencies(load = { rows }, sync = {}, changes = { emptyFlow() }, blockTime = { null }, price = { _, _ -> 100000.0 })

    @Test fun everyCompletedReadMovesTheRevisionEvenWhenNothingChanged() = runBlocking {
        val model = HistoryModel(dependencies())
        model.refresh(); model.awaitEnrichment()
        val first = model.revision
        val before = model.transactions
        model.refresh(sync = true); model.awaitEnrichment()
        assertEquals(before, model.transactions)
        assertEquals(first + 1, model.revision)
        // A failed read doesn't count.
        val failing = HistoryModel(dependencies().copy(load = { error("offline") }))
        failing.refresh()
        assertEquals(0L, failing.revision)
    }

    @Test fun closedAndSuspendedWalletsClearHistory() = runBlocking {
        for (failure in listOf(WalletSession.SessionError(), AppServices.WalletSuspended())) {
            var closed = false
            val model = HistoryModel(dependencies().copy(load = { if (closed) throw failure else listOf(row()) }))
            model.refresh(); model.awaitEnrichment(); closed = true; model.refresh()
            assertTrue(model.transactions.isEmpty()); assertNotNull(model.error)
            assertFalse(model.isLoading); assertFalse(model.isRefreshing)
        }
    }
    @Test fun observationCanRestartAfterSuspensionAndClearCannotLeakTheDeletedWallet() = runBlocking {
        val events = Channel<String>(Channel.UNLIMITED)
        val reads = Channel<Unit>(Channel.UNLIMITED)
        var id = "old-wallet"
        val stalled = CompletableDeferred<Unit>()
        val model = HistoryModel(dependencies().copy(
            load = { reads.send(Unit); listOf(row(id), chain()) }, changes = { events.receiveAsFlow() },
            blockTime = { stalled.complete(Unit); awaitCancellation() }))
        val first = launch { model.observe() }
        withTimeout(2000) { reads.receive(); stalled.await() }
        first.cancelAndJoin(); model.clear()
        assertTrue(model.transactions.isEmpty())
        val resumed = launch { model.observe() }
        withTimeout(2000) { reads.receive() }
        yield(); assertEquals("old-wallet", model.transactions.first().id)
        resumed.cancelAndJoin(); model.clear(); id = "new-wallet"
        assertTrue(model.transactions.isEmpty())
        model.refresh()
        assertEquals("new-wallet", model.transactions.first().id)
        model.clear(); yield(); assertTrue(model.transactions.isEmpty())
    }

    @Test fun usesHistoricalTimestampAndCurrency() = runBlocking {
        val model = HistoryModel(dependencies().copy(price = { timestamp, currency ->
            assertEquals(1784116800, timestamp); assertEquals("EUR", currency); 85000.0
        }))
        assertEquals(85000.0, model.price(row(), "EUR"))
    }
    @Test fun missingMarketDataKeepsPayments() = runBlocking {
        val model = HistoryModel(dependencies().copy(price = { _, _ -> error("offline") }, currentPrice = { error("offline") }))
        assertNull(model.price(row(), "USD"))
        assertEquals(listOf(row()), model.priced(listOf(row()), "USD"))
    }
    @Test fun missingHistoricalRateUsesUncachedCurrentRate() = runBlocking {
        var calls = 0
        val model = HistoryModel(dependencies().copy(price = { _, _ -> null }, currentPrice = { ++calls * 100000.0 }))
        assertEquals(100000.0, model.price(row(), "USD"))
        assertEquals(200000.0, model.price(row(), "USD"))
        // An undated payment has no day to price, nor today's price.
        assertNull(model.price(chain(), "USD"))
        assertEquals(2, calls)
    }
    @Test fun quotesAreCachedByDayAndCurrencyOnceTheDayIsOver() = runBlocking {
        var calls = 0
        val model = HistoryModel(dependencies().copy(price = { _, _ -> calls++; 100000.0 }))
        val sameDay = row("movement-2").copy(date = "2026-07-15T13:00:00.000Z")
        for (payment in listOf(row(), sameDay, row())) model.price(payment, "USD")
        assertEquals(1, calls)
        model.price(row(), "EUR"); assertEquals(2, calls)
        // Today's price still moves.
        val today = row("movement-3").copy(date = HistoryRules.isoDate(Date()))
        model.price(today, "USD"); model.price(today, "USD"); assertEquals(4, calls)
    }
    @Test fun refreshesReadNoPricesAndAnOpenedPaymentReadsOne() = runBlocking {
        var calls = 0
        val rows = days(365)
        val model = HistoryModel(dependencies(rows).copy(price = { _, _ -> calls++; 100000.0 }))
        repeat(2) { model.refresh(); model.awaitEnrichment() }
        assertEquals(0, calls)
        repeat(2) { assertEquals(100000.0, model.price(model.transactions[200], "USD")) }
        assertEquals(1, calls)
    }
    @Test fun exportReadsEachDayOnceAFewAtATime() = runBlocking {
        var calls = 0; var active = 0; var peak = 0
        val rows = days(20)
        val model = HistoryModel(dependencies().copy(price = { timestamp, _ ->
            calls++; peak = maxOf(peak, ++active); delay(1); active--; timestamp.toDouble() }))
        val priced = model.priced(rows + rows + chain(), "USD")
        assertEquals((rows + rows).map { (it.timestamp!!.time / 1000).toDouble() } + null, priced.map { it.btcPrice })
        assertEquals(20, calls); assertEquals(4, peak)
        model.priced(rows, "USD"); assertEquals(20, calls)
    }
    @Test fun exportStopsReadingWhenRefusedAndStaysComplete() = runBlocking {
        var calls = 0; var current = 0
        val rows = days(365)
        val model = HistoryModel(dependencies().copy(price = { _, _ -> if (++calls > 300) error("429") else 100000.0 },
            currentPrice = { current++; 50000.0 }))
        val lines = HistoryCSV.content(model.priced(rows, "USD"), "USD").trim().lines().drop(1)
        assertEquals(365, lines.size)
        assertEquals(List(300) { "100000.0" } + List(65) { "" }, lines.map { it.split(",")[6] })
        assertTrue("$calls requests", calls <= 304)
        // Days not read stay blank, never today's price.
        assertEquals(0, current)
    }
    @Test fun aRefusalEndsTheReadsBesideIt() = runBlocking {
        var calls = 0
        val rows = days(10)
        val model = HistoryModel(dependencies().copy(price = { _, _ -> if (++calls == 4) error("429") else awaitCancellation() }))
        assertEquals(rows, withTimeout(2000) { model.priced(rows, "USD") })
        assertEquals(4, calls)
    }
    /** Neither a day the server has no price for nor a refusal costs a day its known price, or gets today's. */
    @Test fun exportKeepsKnownPricesAndLeavesTheRestBlank() = runBlocking {
        var calls = 0; var current = 0
        val rows = days(10)
        val missing = rows[1].timestamp!!.time / 1000
        val model = HistoryModel(dependencies().copy(price = { timestamp, _ -> if (++calls > 4) error("429") else if (timestamp == missing) null else 65000.0 },
            currentPrice = { current++; 50000.0 }))
        assertEquals(listOf(65000.0, null, 65000.0), model.priced(rows.take(3), "USD").map { it.btcPrice })
        assertEquals(65000.0, model.price(rows[9], "USD"))
        assertEquals(listOf(65000.0, null, 65000.0) + List(6) { null } + 65000.0, model.priced(rows, "USD").map { it.btcPrice })
        assertEquals(0, current)
    }
    /** Only a day without a price reads as one: being limited or offline must stop an export. */
    @Test fun onlyAServerErrorMeansTheDayHasNoPrice() = runBlocking {
        var status = HttpStatusCode.OK
        val engine = MockEngine {
            respond(if (status == HttpStatusCode.OK) """{"currency":"USD","time":1,"rate":65000.5}""" else "Too Many Requests", status,
                headersOf(HttpHeaders.ContentType, if (status == HttpStatusCode.OK) "application/json" else "text/plain"))
        }
        ServerClient.make("https://example.test", engine = engine).use { client ->
            val session = WalletSession("regtest", WalletDataLocation(File("unused"), "regtest"))
            val live = HistoryModel.Dependencies.live(session, client, "regtest", { false }, {})
            assertEquals(65000.5, live.price(1, "USD"))
            status = HttpStatusCode.InternalServerError; assertNull(live.price(1, "USD"))
            status = HttpStatusCode.TooManyRequests
            assertTrue(runCatching { live.price(1, "USD") }.exceptionOrNull() is ServerFailure)
        }
    }
    @Test fun staleEnrichmentCannotOverwriteNewRefresh() = runBlocking {
        val started = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Date>()
        val block = Date(1790000000000)
        val model = HistoryModel(dependencies(listOf(chain())).copy(blockTime = { if (started.complete(Unit)) finish.await() else block }))
        val old = launch { model.refresh() }; started.await()
        assertEquals(1, model.transactions.size)
        model.refresh(); model.awaitEnrichment(); finish.complete(Date(0)); old.join()
        assertEquals(block, model.transactions.single().timestamp)
    }
    @Test fun observerSubscribesBeforeReadAndStopsOnCancellation() = runBlocking {
        var subscribed = false; var stopped = false
        val reads = Channel<Unit>(Channel.UNLIMITED); val events = Channel<String>(Channel.UNLIMITED)
        val model = HistoryModel(dependencies().copy(
            changes = { flow { subscribed = true; try { emitAll(events.receiveAsFlow()) } finally { stopped = true } } },
            load = { assertTrue(subscribed); reads.send(Unit); listOf(row()) }))
        val observation = launch { model.observe() }
        withTimeout(2000) { reads.receive(); events.send("databaseChanged"); reads.receive() }
        observation.cancelAndJoin(); assertTrue(stopped); assertEquals(1, model.transactions.size)
    }
    @Test fun resyncRequiredReopensSubscription() = runBlocking {
        var subscriptions = 0
        val opened = Channel<Int>(Channel.UNLIMITED)
        val model = HistoryModel(dependencies(listOf(chain())).copy(blockTime = { awaitCancellation() }, changes = { flow {
            val number = ++subscriptions; opened.send(number)
            emit(if (number == 1) "resyncRequired" else "initial")
            awaitCancellation()
        } }))
        val observation = launch { model.observe() }
        withTimeout(2000) { assertEquals(1, opened.receive()); assertEquals(2, opened.receive()) }
        observation.cancelAndJoin()
    }
    @Test fun refreshKeepsConfirmedRowsInPlaceBeforeEnrichment() = runBlocking {
        val rows = Json.decodeFromJsonElement<List<HistoryTransaction>>(SharedFixtures.document("history-refresh"))
        val block = Date(1790000000000)
        val model = HistoryModel(dependencies(rows).copy(blockTime = { block }))
        model.refresh(); model.awaitEnrichment()
        assertEquals("onchain-wallet-aa", model.transactions.first().id)

        model.refresh()
        assertEquals("onchain-wallet-aa", model.transactions.first().id)
        assertEquals(block, model.transactions.first().timestamp)
        assertNull(model.transactions.first().dateLabel)
        model.awaitEnrichment()
    }

    @Test fun confirmedBlockTimeIsReadOnceAndMerged() = runBlocking {
        val movement = row().copy(movementKind = "onboard", txid = "tx")
        val chain = chain().copy(hasOnchainFee = true, onchainFeeSat = 42)
        var blocks = 0
        val model = HistoryModel(dependencies(listOf(movement, chain)).copy(blockTime = { blocks++; Date(1784116800000) }))
        model.refresh(); model.awaitEnrichment(); model.refresh(); model.awaitEnrichment()
        assertEquals(1, blocks)
        assertEquals(42L, model.transactions.single().onchainFeeSat)
    }
    @Test fun cancelingEnrichmentSettlesRefresh() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val model = HistoryModel(dependencies(listOf(chain())).copy(blockTime = { started.complete(Unit); awaitCancellation() }))
        val job = launch { model.refresh() }; started.await(); job.cancelAndJoin()
        assertFalse(model.isRefreshing); assertEquals(1, model.transactions.size); assertNull(model.error)
    }
    @Test fun stalledBlockTimesDoNotBlockWalletEventsOrRefreshAndPublishIncrementally() = runBlocking {
        val events = Channel<String>(Channel.UNLIMITED)
        val started = Channel<Unit>(Channel.UNLIMITED)
        val block = Date(1790000000000)
        var settled = false
        var canceled = 0
        var active = 0
        val model = HistoryModel(dependencies().copy(
            changes = { events.receiveAsFlow() },
            load = { listOf(row().copy(movementStatus = if (settled) "successful" else "pending"), chain("fast"), chain("slow")) },
            blockTime = { txid ->
                if (txid == "fast") block else {
                    active++; assertEquals(1, active); started.send(Unit)
                    try { awaitCancellation() } finally { active--; canceled++ }
                }
            }))
        val observation = launch { model.observe() }
        withTimeout(2000) {
            started.receive()
            assertFalse(model.isRefreshing); assertEquals(block, model.transactions.first { it.txid == "fast" }.timestamp)
            settled = true; events.send("databaseChanged"); started.receive()
            assertEquals("successful", model.transactions.first { it.source == "ark" }.movementStatus)
            assertFalse(model.isRefreshing); assertTrue(canceled >= 1)
        }
        observation.cancelAndJoin(); assertEquals(0, active)
    }

    @Test fun filteredCSVUsesSignedAccountingAndEscapesFields() {
        val outgoing = row().copy(direction = "outgoing", destination = "a,\"b\"\nc")
        val canceled = row("movement-2").copy(type = "Onchain", movementKind = "exit", movementStatus = "canceled")
        val csv = HistoryCSV.content(listOf(outgoing, canceled).filter(HistoryFilter.Ark::includes), "USD")
        assertTrue(csv.contains("Amount (sats)")); assertTrue(csv.contains("Outgoing,-2100"))
        assertTrue(csv.contains("\"a,\"\"b\"\"\nc\"")); assertFalse(csv.contains("movement-2"))
        assertTrue(HistoryCSV.content(listOf(canceled), "USD").contains("None,0"))
    }
    @Test fun explorerMatchesRNVariantsAndStripsOutpoint() {
        val chain = row().copy(type = "Onchain", txid = "funding:1")
        assertEquals("https://mempool.space/tx/funding", chain.explorerURL("mainnet"))
        assertEquals("https://mempool.space/signet/tx/funding", chain.explorerURL("signet"))
        assertEquals(chain.explorerURL("signet"), chain.explorerURL("regtest"))
        assertNull(chain.copy(type = "Arkoor").explorerURL("mainnet"))
    }
}
