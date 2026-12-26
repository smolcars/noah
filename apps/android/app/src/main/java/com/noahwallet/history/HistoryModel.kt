package com.noahwallet.history

import androidx.compose.runtime.*
import com.noahwallet.api.generated.client.V0HistoricalPriceClient
import com.noahwallet.api.generated.client.V0PricesClient
import com.noahwallet.api.generated.models.HistoricalFiatPricePayload
import com.noahwallet.services.AppServices
import com.noahwallet.services.server.ServerFailure
import com.noahwallet.services.server.value
import com.noahwallet.services.wallet.WalletConfiguration
import com.noahwallet.services.wallet.WalletSession
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Date
import java.util.concurrent.TimeUnit

/** UI-scoped observation; native reads are finite counted calls owned by WalletSession. */
class HistoryModel(private val dependencies: Dependencies) {
    data class Dependencies(
        val load: suspend () -> List<HistoryTransaction>, val sync: suspend () -> Unit,
        val changes: () -> Flow<String>, val blockTime: suspend (String) -> Date?,
        /** The price on a timestamp's UTC day: null when the server has none; throws when it can't be reached or limits us. */
        val price: suspend (Long, String) -> Double?, val currentPrice: suspend (String) -> Double? = { null },
        val warn: (String) -> Unit = {},
        /** Recurring payments the journal recorded as paid, to name the rows they made. */
        val recurring: suspend () -> List<HistoryMapping.RecurringLink> = { emptyList() },
        /** The wallet's rows were published (how many), before enrichment. */
        val rowsShown: (Int) -> Unit = {},
    ) {
        companion object {
            @Suppress("LongParameterList") // the app's wiring: each of the history's sources and hooks, from AppModel
            fun live(session: WalletSession, client: HttpClient, variant: String,
                suspended: () -> Boolean, warn: (String) -> Unit,
                esploraEndpoint: () -> String? = { WalletConfiguration.base(variant).esplora },
                recurring: suspend () -> List<HistoryMapping.RecurringLink> = { emptyList() },
                rowsShown: (Int) -> Unit = {}): Dependencies {
                val explorer = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
                fun available() { if (suspended()) throw AppServices.WalletSuspended() }
                return Dependencies(
                    // Activity's pull: Ark only; on-chain rows follow the foreground pass's sync it starts after.
                    load = { available(); session.transactionHistory() }, sync = { available(); session.syncArk() },
                    changes = { flow { available(); emitAll(session.stateChanges().map { it.reason }) } },
                    blockTime = { txid ->
                        esploraEndpoint()?.let { base ->
                            suspendCancellableCoroutine { continuation ->
                                // Esplora has no wallet authentication; cancellation aborts the network request.
                                val request = Request.Builder().url(base.trimEnd('/') + "/tx/" + java.net.URLEncoder.encode(txid, "UTF-8")).build()
                                val call = explorer.newCall(request)
                                continuation.invokeOnCancellation { call.cancel() }
                                call.enqueue(object : okhttp3.Callback {
                                    override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                                        continuation.resumeWith(Result.failure(e))
                                    }
                                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                                        continuation.resumeWith(runCatching {
                                            response.use {
                                                val body = if (it.isSuccessful) Json.parseToJsonElement(it.body.string()).jsonObject else null
                                                val status = body?.get("status") as? JsonObject
                                                if ((status?.get("confirmed") as? JsonPrimitive)?.booleanOrNull == true)
                                                    (status["block_time"] as? JsonPrimitive)?.longOrNull?.let { time -> Date(time * 1000) } else null
                                            }
                                        })
                                    }
                                })
                            }
                        }
                    },
                    price = { timestamp, currency ->
                        try { V0HistoricalPriceClient(client).historicalFiatPrice(HistoricalFiatPricePayload(currency, timestamp)).value().rate }
                        catch (failure: ServerFailure) { if (failure.status == 500) null else throw failure }
                    },
                    currentPrice = { currency -> V0PricesClient(client).fiatPrices(JsonObject(emptyMap())).value().rates[currency] },
                    warn = warn, recurring = recurring, rowsShown = rowsShown,
                )
            }
        }
    }
    var transactions by mutableStateOf<List<HistoryTransaction>>(emptyList()); private set
    var isLoading by mutableStateOf(true); private set
    var isRefreshing by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    /** Counts completed reads of the wallet's history (wallet events, pull to refresh, resume), even when nothing changed. */
    var revision by mutableLongStateOf(0L); private set
    private data class BlockTime(val hash: String?, val date: String, val timestamp: Double)
    private val blockTimes = mutableMapOf<String, BlockTime>()
    /** Each day's price, by currency and UTC day; one still being read is shared by everyone who asks. */
    private val prices = mutableMapOf<String, Deferred<Double?>>()
    private var generation = 0L
    private var enrichment: Job? = null
    private val enrichmentLock = Mutex()

    fun clear() {
        generation++
        enrichment?.cancel()
        transactions = emptyList(); error = null; isLoading = true; isRefreshing = false
        blockTimes.clear(); prices.clear()
    }

    internal suspend fun awaitEnrichment() { enrichment?.join() }

    suspend fun observe() {
        try {
            do {
                var resubscribe = false
                coroutineScope {
                    val events = Channel<String>(Channel.CONFLATED)
                    val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                        try { dependencies.changes().collect { events.send(it) } }
                        finally { events.close() }
                    }
                    try {
                        refresh()
                        for (reason in events) {
                            refresh()
                            if (reason == "resyncRequired") { resubscribe = true; break }
                        }
                    } finally { enrichment?.cancel(); collector.cancelAndJoin(); events.cancel() }
                }
            } while (resubscribe && currentCoroutineContext().isActive)
            // A closed session ends its stream; clear stale history through the normal read path.
            refresh()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { refresh() }
        finally { enrichment?.cancel() }
    }

    private suspend fun <T> optional(body: suspend () -> T): T? = try { body() }
    catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
    private fun Double?.validRate() = this?.takeIf { it.isFinite() && it > 0 }

    suspend fun refresh(sync: Boolean = false) {
        val request = ++generation
        enrichment?.cancel()
        isRefreshing = true
        try {
            if (sync) dependencies.sync()
            // A recurring journal that can't be read just leaves its payments as ordinary sends.
            val rows = HistoryMapping.joinRecurring(dependencies.load(), optional { dependencies.recurring() } ?: emptyList())
            currentCoroutineContext().ensureActive()
            if (request != generation) return
            // Restore known dates before the first sort so a refresh never moves rows back to 1970.
            val latest = rows.map(::withCachedBlockTime)
            transactions = HistoryRules.unified(latest); isLoading = false; error = null; revision++
            dependencies.rowsShown(transactions.size)
            // One worker bounds optional requests; it never blocks the wallet event consumer.
            enrichment = CoroutineScope(currentCoroutineContext()).launch {
                enrichmentLock.withLock { enrich(latest, request) }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: AppServices.WalletSuspended) { unavailable(request, "Your wallet is suspended. Resume it to view transactions.") }
        catch (_: WalletSession.SessionError) { unavailable(request, "Your wallet isn't ready. Please try again.") }
        catch (_: Exception) {
            if (request != generation) return
            error = "Couldn't load transactions. Please try again."
            dependencies.warn("History read failed")
        } finally { if (request == generation) { isRefreshing = false; isLoading = false } }
    }

    /** No wallet to read: the list empties and says why, unless a newer request took over. */
    private fun unavailable(request: Long, message: String) {
        if (request != generation) return
        transactions = emptyList(); error = message
    }

    private fun withCachedBlockTime(row: HistoryTransaction): HistoryTransaction {
        if (row.source != "onchain-wallet" || row.hasConfirmation != true) return row
        val cached = blockTimes[row.txid]?.takeIf { it.hash == row.confirmationHash } ?: return row
        return row.copy(date = cached.date, dateLabel = null, sortTimestamp = cached.timestamp)
    }

    /** Dates [rows]' confirmed on-chain transactions from their blocks, showing each as it arrives. */
    private suspend fun enrich(rows: List<HistoryTransaction>, request: Long) {
        val latest = rows.toMutableList()
        for ((index, row) in rows.withIndex()) {
            val txid = row.txid?.takeIf { row.source == "onchain-wallet" && row.hasConfirmation == true && row.sortTimestamp == null } ?: continue
            val time = optional { dependencies.blockTime(txid) }
            currentCoroutineContext().ensureActive()
            if (request != generation) return
            if (time != null) {
                blockTimes[txid] = BlockTime(row.confirmationHash, HistoryRules.isoDate(time), time.time.toDouble())
                latest[index] = withCachedBlockTime(row)
                transactions = HistoryRules.unified(latest)
            }
        }
    }

    /** [row]'s price on its day, else today's; read as its detail opens. Null without a date or any price. */
    suspend fun price(row: HistoryTransaction, currency: String): Double? {
        if (!row.hasDay) return null
        return optional { dayPrice(row, currency) } ?: optional { dependencies.currentPrice(currency) }.validRate()
    }

    /**
     * [rows] with their prices, for the CSV export. A day the server has no price for gets today's, as in the detail.
     * Once the server can't be reached or limits us the days still unread stay blank, so an export always finishes.
     */
    suspend fun priced(rows: List<HistoryTransaction>, currency: String): List<HistoryTransaction> {
        val days = rows.distinctBy(HistoryTransaction::day).filter { it.hasDay }.iterator()
        val found = mutableMapOf<String, Double?>()
        var reachable = true
        withTimeoutOrNull(EXPORT_MILLIS) {
            repeat(EXPORT_READS) {
                launch {
                    while (reachable && days.hasNext()) {
                        val row = days.next()
                        try { found[row.day] = dayPrice(row, currency) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { reachable = false }
                    }
                }
            }
        }
        val today = if (found.containsValue(null)) optional { dependencies.currentPrice(currency) }.validRate() else null
        return rows.map { if (it.day in found) it.copy(btcPrice = found[it.day] ?: today) else it }
    }

    /** The price on [row]'s day. Kept once that UTC day is over, when it no longer changes; outlives a reader that leaves. */
    private suspend fun dayPrice(row: HistoryTransaction, currency: String): Double? {
        val seconds = (row.timestamp ?: return null).time / 1000
        val key = "$currency:${row.day}"
        return prices.getOrPut(key) {
            // Lazy: it starts at await, once it's in the map it may remove itself from.
            CoroutineScope(currentCoroutineContext() + Job()).async(start = CoroutineStart.LAZY) {
                var keep = false
                try {
                    dependencies.price(seconds, currency).validRate().also { keep = it != null && row.day < HistoryRules.isoDate(Date()).take(10) }
                } finally { if (!keep) prices.remove(key) }
            }
        }.await()
    }

    private companion object {
        /** An export's requests at once: OkHttp runs five per host, so one stays free for the rest of the app. */
        const val EXPORT_READS = 4
        const val EXPORT_MILLIS = 60_000L
    }
}

/** The UTC day a payment's price is for. */
private val HistoryTransaction.day get() = date.take(10)
/** Unconfirmed and undated on-chain rows hold 1970. */
private val HistoryTransaction.hasDay get() = (timestamp?.time ?: 0) > 0
