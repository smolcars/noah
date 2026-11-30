package com.noahwallet.send

import android.content.Context
import android.util.AtomicFile
import com.noahwallet.BuildConfig
import com.noahwallet.services.logging.AppLog
import com.noahwallet.services.storage.WalletDataLocation
import com.noahwallet.services.wallet.WalletSession
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    fun body(vtxoIds: List<String>) = buildJsonObject { putJsonArray("vtxoIds") { vtxoIds.forEach { add(it) } } }.toString()

    /** Whether a report is worth posting again after [status] (null: no answer): after a timeout, a rate limit or a server error.
     *  Any other answer settles it: accepted, unknown (404), reported otherwise (409), or one it will never take. */
    fun retries(status: Int?) = status == null || status == 408 || status == 429 || status >= 500
}

/** Reports of paid Ark payments, kept (by [read] and [write]) until the service settles them or they expire, so one that fails is
 *  posted again on a later foreground pass. A report URL is a capability: neither it nor a reported VTXO is ever logged. */
class LnurlPayReports(private val read: () -> List<LnurlPayReports.Pending>, private val write: (List<LnurlPayReports.Pending>) -> Unit,
    /** A movement's metadata JSON; null when bark has no movement with that ID. */
    private val metadata: suspend (UInt) -> String?,
    /** Posts a report and returns the answer's HTTP status. */
    private val post: suspend (HttpUrl, String) -> Int,
    private val warn: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis) {
    @Serializable data class Pending(val url: String, val vtxoIds: List<String>, val expires: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val storage = Mutex()
    private val flushing = Mutex()

    /** A paid send's report, if it has one, posted in the background. */
    fun report(payment: SendPayment, receipt: SendReceipt) {
        if (payment.method == "ark" && payment.arkReport != null && receipt.movementID != null) scope.launch { paid(payment, receipt) }
    }

    /** A paid send's report, if it has one: the VTXOs its movement says it created for the recipient, posted at once. */
    suspend fun paid(payment: SendPayment, receipt: SendReceipt) {
        val url = payment.arkReport ?: return
        val movementID = receipt.movementID ?: return
        if (payment.method != "ark") return
        try {
            val vtxoIds = metadata(movementID)?.let(LnurlPayReport::destinationVtxos).orEmpty()
            if (vtxoIds.isEmpty()) {
                warn("""Ark payment has no destination VTXOs to report""")
                return
            }
            storage.withLock {
                val pending = read()
                if (pending.none { it.url == url }) write(pending + Pending(url, vtxoIds, now() + LnurlPayReport.LIFETIME_MS))
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            warn("""Ark payment report could not be saved""")
            return
        }
        flush()
    }

    /** Posts each pending report once. One that may still succeed stays for the next pass, until it expires. */
    suspend fun flush() {
        if (!flushing.tryLock()) return
        try {
            val pending = storage.withLock { runCatching { read() }.getOrDefault(emptyList()) }
            val settled = pending.filter { report ->
                val url = report.url.toHttpUrlOrNull()
                report.expires <= now() || url == null || !LnurlPayReport.retries(status(url, report))
            }.toSet()
            if (settled.isEmpty()) return
            // Reports saved while this pass posted stay.
            storage.withLock {
                try { write(read().filterNot { it in settled }) } catch (_: Exception) { warn("""Settled Ark payment reports could not be removed""") }
            }
        } finally { flushing.unlock() }
    }

    /** The answer's HTTP status, or null without one. */
    private suspend fun status(url: HttpUrl, report: Pending): Int? = try {
        post(url, LnurlPayReport.body(report.vtxoIds))
    } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile private var instance: LnurlPayReports? = null

        fun shared(context: Context): LnurlPayReports = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                val session = WalletSession.shared(app)
                val file = File(WalletDataLocation(app.filesDir, BuildConfig.APP_VARIANT).directory, "noah-lnurl-pay-reports.json")
                LnurlPayReports({ read(file) }, { write(file, it) }, metadata = session::movementMetadata, post = ::postReport,
                    warn = AppLog(app, "send")::w)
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

        private suspend fun postReport(url: HttpUrl, body: String): Int = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())).build()).execute().use { it.code }
        }
    }
}
