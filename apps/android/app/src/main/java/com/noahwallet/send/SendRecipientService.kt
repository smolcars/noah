package com.noahwallet.send

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Recipient-bound, resolve-only LNURL: the creating SDK LNURL APIs are deliberately never used. */
data class SendRecipientRoute(val destination: String, val minMsat: Long, val maxMsat: Long,
    val commentAllowed: Int, val arkAddress: String?, val callback: HttpUrl, val metadata: String?) {
    /** The whole satoshis it accepts (Noah never pays a fraction of one), or null when none fits between its limits. */
    val acceptedSats: LongRange? get() {
        val low = maxOf(1, minMsat / 1000 + if (minMsat % 1000 == 0L) 0 else 1); val high = maxMsat / 1000
        return if (low <= high) low..high else null
    }
    /** The limits Amount shows, minimum to maximum: a minimum above 1 sat, and a maximum below [available] (Amount already stops
     *  more than that). Neither for a fixed amount, which Amount shows as set by the request. */
    fun shownLimits(available: Long): Pair<Long?, Long?> {
        val accepted = acceptedSats?.takeIf { it.first < it.last } ?: return null to null
        return accepted.first.takeIf { minMsat > 1000 } to accepted.last.takeIf { it < available }
    }
}
class SendRecipientService(private val network: String, private val warn: (String) -> Unit = {},
    private val fetch: suspend (HttpUrl) -> JsonObject = ::fetchJSON,
    private val arkServerKey: suspend () -> String? = { null }, private val validateArk: suspend (String) -> Boolean = { false }) {
    suspend fun resolve(destination: String): SendRecipientRoute {
        val value = SendDestination.cleaned(destination).lowercase()
        val endpoint = if (SendDestination.isLightningAddress(value)) SendDestination.addressEndpoint(value)
        else PaymentEncoding.bech32(value)?.let { PaymentEncoding.bytes(it.words)?.toString(Charsets.UTF_8)?.toHttpUrlOrNull() }
        requireSend(SendDestination.allowsLnurl(endpoint))
        val request = endpoint!!.newBuilder().apply { runCatching { arkServerKey() }.getOrNull()?.let { addQueryParameter("ark", it) } }.build()
        val response = get(request)
        fun string(key: String) = response[key]?.jsonPrimitive?.contentOrNull
        val callback = string("callback")?.toHttpUrlOrNull()
        val min = response["minSendable"]?.jsonPrimitive?.longOrNull; val max = response["maxSendable"]?.jsonPrimitive?.longOrNull
        requireSend(string("tag") == "payRequest" && SendDestination.allowsLnurl(callback) && min != null && max != null && min >= 0 && min <= max)
        val ark = string("ark")?.takeIf { runCatching { validateArk(it) }.getOrDefault(false) }
        return SendRecipientRoute(value, min!!, max!!, maxOf(0, response["commentAllowed"]?.jsonPrimitive?.intOrNull ?: 0), ark, callback!!, string("metadata"))
    }
    suspend fun invoice(payment: SendPayment): String {
        val route = resolve(payment.destination)
        val msat = Math.multiplyExact(payment.amount, 1000)
        requireSend(msat in route.minMsat..route.maxMsat && payment.comment.length <= route.commentAllowed)
        val url = route.callback.newBuilder().removeAllQueryParameters("amount").removeAllQueryParameters("comment")
            .addQueryParameter("amount", msat.toString()).addQueryParameter("comment", payment.comment).build()
        val invoice = get(url)["pr"]?.jsonPrimitive?.contentOrNull ?: throw SendFailure(SendFailure.Reason.invalid)
        validateInvoice(invoice, payment.amount, network)
        val decoded = PaymentEncoding.invoice(invoice)!!
        if (route.metadata != null && decoded.descriptionHash != PaymentEncoding.hex(PaymentEncoding.sha256(route.metadata.toByteArray())))
            warn("LNURL invoice description hash does not commit to endpoint metadata")
        return invoice
    }
    /** A service may answer either request with LUD-06's `{"status": "ERROR", "reason": …}`: its reason is shown, not ours. */
    private suspend fun get(url: HttpUrl): JsonObject = fetch(url).also { response -> refusal(response, url.host)?.let { throw it } }
    companion object {
        /** Longest reason shown, in code points; a longer one is cut and ends with "…". */
        private const val REASON_LIMIT = 200
        private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
        private suspend fun fetchJSON(url: HttpUrl): JsonObject = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(url).build()).execute().use { reply ->
                val source = reply.body.source()
                source.request(65537); requireSend(source.buffer.size <= 65536)
                response(reply.code, source.readUtf8(), url.host)
            }
        }
        /** A response's JSON object. Anything but 200 is refused with the service's error when its body is one (LUD-06 allows
         *  either status), and fails otherwise. */
        fun response(code: Int, body: String, host: String): JsonObject {
            val json = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            json?.let { refusal(it, host) }?.let { throw it }
            if (code != 200 || json == null) throw SendFailure(SendFailure.Reason.invalid)
            return json
        }
        /** LUD-06's error response as a failure that shows its reason, prefixed by the [host] that gave it: the words are the
         *  service's, never Noah's. Control and format characters and line breaks become spaces, and a long reason is cut. */
        fun refusal(response: JsonObject, host: String): SendFailure? {
            val status = (response["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (!status.equals("error", ignoreCase = true)) return null
            val raw = (response["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val points = raw.codePoints().map { if (Character.getType(it) in hidden) ' '.code else it }.toArray()
            val reason = String(points, 0, points.size).split(' ').filter(String::isNotEmpty).joinToString(" ")
            if (reason.isEmpty()) return SendFailure(SendFailure.Reason.refused)
            val count = reason.codePointCount(0, reason.length)
            val shown = if (count <= REASON_LIMIT) reason else reason.substring(0, reason.offsetByCodePoints(0, REASON_LIMIT)).trimEnd() + "…"
            return SendFailure(SendFailure.Reason.refused, "$host: $shown")
        }
        private val hidden = setOf(Character.CONTROL, Character.FORMAT, Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR).map(Byte::toInt).toSet()
        fun validateInvoice(value: String, amount: Long, network: String) {
            val parsed = SendDestination.parse(value, network); val invoice = PaymentEncoding.invoice(value)
            requireSend(parsed.destinationType == "lightning" && parsed.error == null && invoice?.sats?.compareTo(amount.toBigDecimal()) == 0)
            requireSend(invoice!!.expires > System.currentTimeMillis() / 1000, SendFailure.Reason.expired)
        }
        fun suggestionQuery(destination: String, domain: String): String? {
            val value = SendDestination.cleaned(destination).lowercase(); val parts = value.split('@'); val username = parts.first()
            if (parts.size !in 1..2 || username.length < 2 || !Regex("^[a-z0-9_.-]+$").matches(username)) return null
            if (parts.size == 1) {
                if (username.length > 32 || !username.first().isLetter() || listOf("bc1", "tb1", "bcrt1", "lnbc", "lntb", "lnbcrt", "ark", "tark",
                        "lno").any(username::startsWith)) return null
            } else if (!domain.startsWith(parts[1])) return null
            return value
        }
        fun withoutOwnAddress(suggestions: List<String>, own: String?) = suggestions.filterNot { it.equals(own, ignoreCase = true) }
    }
}
