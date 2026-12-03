package com.noahwallet.send

import android.content.Context
import android.util.AtomicFile
import com.noahwallet.BuildConfig
import com.noahwallet.services.logging.AppLog
import com.noahwallet.services.storage.WalletDataLocation
import io.github.niteshbalusu11.bark.Movement
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/** The payer's side of an Ark payment report (docs/lnurl_pay.md, "Report"; `apps/fixtures/lnurl-pay-report-*.json`). */
object LnurlPayReport {
    /** The method Noah reports by: the VTXOs the send created for the recipient. */
    const val METHOD = "vtxo"

    /** How long a report is worth posting: the service forgets an unmatched payment an hour after its callback. */
    const val LIFETIME_MS = 3_600_000L

    /** The most VTXOs one report names. */
    const val MAXIMUM_VTXOS = 64

    /** The longest answer read, as for LNURL lookups; a longer one counts as none. */
    const val MAXIMUM_ANSWER_BYTES = 65_536L

    /** The VTXOs an arkoor send created for the recipient, from its movement's metadata (`destination_vtxos`, bark !2907), in
     *  order and without repeats. Empty when there are none to report: missing, not all strings, or more than a report takes. */
    fun destinationVtxos(metadataJson: String): List<String> {
        val metadata = runCatching { Json.parseToJsonElement(metadataJson) }.getOrNull() as? JsonObject
        val values = metadata?.get("destination_vtxos") as? JsonArray ?: return emptyList()
        val ids = values.map { value ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotEmpty) ?: return emptyList()
        }.distinct()
        return if (ids.size > MAXIMUM_VTXOS) emptyList() else ids
    }

    /** [receipt] with the VTXOs its paid Ark payment created for the recipient, read from its movement in [movements], when the
     *  payment has a report URL. Read while the wallet that paid is open, and journaled with the receipt, so reporting never
     *  reads a wallet. */
    suspend fun withReportVtxos(receipt: SendReceipt, payment: SendPayment, movements: suspend () -> List<Movement>): SendReceipt {
        if (payment.method != "ark" || payment.arkReport == null || receipt.reportVtxoIds != null) return receipt
        val id = receipt.movementID ?: return receipt
        val metadata = try { movements().firstOrNull { it.id == id }?.metadataJson } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        val ids = metadata?.let(::destinationVtxos).orEmpty()
        return if (ids.isEmpty()) receipt else receipt.copy(reportVtxoIds = ids)
    }

    fun body(vtxoIds: List<String>) = buildJsonObject { putJsonArray("vtxoIds") { vtxoIds.forEach { add(it) } } }.toString()

    /** Whether a report is worth posting again after [answer] (null: none). Only the body counts, never the HTTP status
     *  (LUD-01): `{"status": "OK"}` and `{"status": "ERROR", ...}` settle it, anything else is no answer. */
    fun retries(answer: String?): Boolean {
        val status = (answer?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject)?.get("status") as? JsonPrimitive
        return status?.takeIf { it.isString }?.content !in setOf("""OK""", """ERROR""")
    }
}

/** Reports of paid Ark payments, kept (by [read] and [write]) until the service settles them or they expire, so one that fails is
 *  posted again on a later foreground pass. A report URL is a capability: neither it nor a reported VTXO is ever logged. */
class LnurlPayReports(private val read: () -> List<LnurlPayReports.Pending>, private val write: (List<LnurlPayReports.Pending>) -> Unit,
    /** Posts a report and returns the answer's body, at most [LnurlPayReport.MAXIMUM_ANSWER_BYTES]; null when it's longer. */
    private val post: suspend (HttpUrl, String) -> String?,
    private val warn: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis) {
    @Serializable data class Pending(val url: String, val vtxoIds: List<String>, val expires: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Held for each read and write of the saved reports, never across a post. */
    private val storage = Any()
    private val flushing = Mutex()

    /** A paid send's report, if it has one: saved before this returns, so Send shows the payment as sent only once Done can't
     *  discard the report with the journal, then posted in the background. */
    fun report(payment: SendPayment, receipt: SendReceipt) {
        if (save(payment, receipt)) scope.launch { flush() }
    }

    /** A paid send's report, if it has one, saved and posted at once. */
    suspend fun paid(payment: SendPayment, receipt: SendReceipt) {
        if (save(payment, receipt)) flush()
    }

    /** Saves a paid send's report, if it has one: the VTXOs journaled with its receipt. A report already saved isn't saved again.
     *  False without a report, or when it couldn't be saved. */
    fun save(payment: SendPayment, receipt: SendReceipt): Boolean {
        val url = payment.arkReport ?: return false
        val vtxoIds = receipt.reportVtxoIds?.takeIf { it.isNotEmpty() } ?: return false
        if (payment.method != "ark") return false
        return try {
            synchronized(storage) {
                val pending = read()
                if (pending.none { it.url == url }) write(pending + Pending(url, vtxoIds, now() + LnurlPayReport.LIFETIME_MS))
            }
            true
        } catch (_: Exception) {
            warn("""Ark payment report could not be saved""")
            false
        }
    }

    /** Posts each pending report once. One that may still succeed stays for the next pass, until it expires. */
    suspend fun flush() {
        if (!flushing.tryLock()) return
        try {
            val pending = synchronized(storage) { runCatching { read() }.getOrDefault(emptyList()) }
            val settled = pending.filter { report ->
                val url = report.url.toHttpUrlOrNull()
                report.expires <= now() || url == null || !LnurlPayReport.retries(answer(url, report))
            }.toSet()
            if (settled.isEmpty()) return
            // Reports saved while this pass posted stay.
            synchronized(storage) {
                try { write(read().filterNot { it in settled }) } catch (_: Exception) { warn("""Settled Ark payment reports could not be removed""") }
            }
        } finally { flushing.unlock() }
    }

    /** The answer's body, or null without one. */
    private suspend fun answer(url: HttpUrl, report: Pending): String? = try {
        post(url, LnurlPayReport.body(report.vtxoIds))
    } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile private var instance: LnurlPayReports? = null

        fun shared(context: Context): LnurlPayReports = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                val file = File(WalletDataLocation(app.filesDir, BuildConfig.APP_VARIANT).directory, "noah-lnurl-pay-reports.json")
                LnurlPayReports({ read(file) }, { write(file, it) }, post = ::postReport, warn = AppLog(app, "send")::w)
            }.also { instance = it }
        }

        private fun read(file: File): List<Pending> {
            if (!file.exists() && !File(file.path + ".bak").exists()) return emptyList()
            return AtomicFile(file).openRead().use { json.decodeFromString(it.readBytes().toString(Charsets.UTF_8)) }
        }

        private fun write(file: File, pending: List<Pending>) {
            val atomic = AtomicFile(file)
            if (pending.isEmpty()) {
                atomic.delete()
                return
            }
            val output = atomic.startWrite()
            var written = false
            try {
                output.write(json.encodeToString(pending).toByteArray()); atomic.finishWrite(output)
                written = true
            } finally { if (!written) atomic.failWrite(output) }
        }

        private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()

        /** The answer's body, whatever its HTTP status (LUD-01); null when it's longer than the most read. */
        private suspend fun postReport(url: HttpUrl, body: String): String? = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { response ->
                val source = response.body.source()
                source.request(LnurlPayReport.MAXIMUM_ANSWER_BYTES + 1)
                if (source.buffer.size > LnurlPayReport.MAXIMUM_ANSWER_BYTES) null else source.buffer.readUtf8()
            }
        }
    }
}
