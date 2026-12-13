package com.noahwallet.send

import com.noahwallet.services.storage.ServerStateStorage
import com.noahwallet.services.storage.SettingsPreferences
import com.noahwallet.services.storage.SettingsStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/** Recipient-bound, resolve-only LNURL: the creating SDK LNURL APIs are deliberately never used. */
data class SendRecipientRoute(val destination: String, val minMsat: Long, val maxMsat: Long,
    val commentAllowed: Int, val arkAddress: String?, val callback: HttpUrl, val metadata: String?,
    /** LUD-18 fields the address asks for, each to whether it's mandatory. Empty when it asks for none. */
    val payerData: Map<String, Boolean> = emptyMap(),
    /** The `bark` payment option, when the service offers one (lnurl/luds#303). */
    val arkOption: SendArkOption? = null) {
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

    /** How Ark pays [sats] here (0: any amount): through the payment option while the amount fits it, else to the address
     *  discovery returned. Null when neither can. */
    fun arkRail(sats: Long): SendArkRail? {
        if (arkOption != null) {
            val msat = runCatching { Math.multiplyExact(sats, 1000) }.getOrNull()
            if (sats == 0L || (msat != null && msat in arkOption.minMsat..arkOption.maxMsat)) return SendArkRail.Option(arkOption.id)
        }
        return arkAddress?.let(SendArkRail::Address)
    }

    /** Whether Ark pays [sats] here through an option that takes a `vtxo` report, which carries the comment and payer data to
     *  the recipient (docs/lnurl_pay.md, "Report"). */
    fun arkReports(sats: Long) = arkRail(sats) is SendArkRail.Option && arkOption?.reportMethod == LnurlPayReport.METHOD

    /** How Ark pays [sats] with [comment], sharing [payerData]: an option that reports the payment carries both to the recipient.
     *  Otherwise a note never goes over Ark, and neither does payer data through the option, which can't tie the payment to its
     *  callback; Lightning then carries them. Null when Ark can't. The address discovery returned still takes a payment without
     *  its payer data (a known limit). */
    fun arkRail(sats: Long, comment: String, payerData: Map<String, String>): SendArkRail? = arkRail(sats)?.takeIf {
        arkReports(sats) || (comment.isEmpty() && (it !is SendArkRail.Option || payerData.isEmpty()))
    }
}

/** Where a Lightning address is paid over Ark: the address, and the report URL when the option takes a report. The URL is a
 *  capability: it, and what is reported to it, are never logged. */
data class SendArkDestination(val address: String, val report: String? = null)

/** How a Lightning address is paid over Ark. */
sealed interface SendArkRail {
    /** Through a `bark` payment option: its callback returns the address. */
    data class Option(val id: String) : SendArkRail
    /** To the address discovery returned for `ark=`, Noah's older contract. */
    data class Address(val address: String) : SendArkRail
}

/** The `bark` payment option Noah pays through (lnurl/luds#303, `apps/fixtures/lnurl-pay-options.json`), with the amount range
 *  it allows and the report method it takes, if any (anything but a string counts as none). */
data class SendArkOption(val id: String, val minMsat: Long, val maxMsat: Long, val reportMethod: String? = null) {
    companion object {
        /** The first usable `bark` entry of a pay request's `paymentOptions`, its own range narrowing the pay request's. Read
         *  leniently: a malformed entry or field counts as not offered, and anything but an array as no options. An entry naming
         *  an `operator` (Noah's extension, proposed on lnurl/luds#303) must name [serverKey], the wallet's own Ark server. */
        fun first(paymentOptions: JsonElement?, minMsat: Long, maxMsat: Long, serverKey: String? = null): SendArkOption? =
            (paymentOptions as? JsonArray)?.firstNotNullOfOrNull { option(it, minMsat, maxMsat, serverKey) }
        /** [entry] as a usable `bark` option, or null. */
        private fun option(entry: JsonElement, minMsat: Long, maxMsat: Long, serverKey: String?): SendArkOption? {
            val option = (entry as? JsonObject)?.takeIf { it.text("type") == "bark" && it.available() && it.operates(serverKey) } ?: return null
            val id = option.text("id")?.takeIf { it.isNotEmpty() } ?: return null
            val low = maxOf(minMsat, option.msat("minSendable", minMsat) ?: return null)
            val high = minOf(maxMsat, option.msat("maxSendable", maxMsat) ?: return null)
            return SendArkOption(id, low, high, option.text("reportMethod")).takeIf { low <= high }
        }
        /** No `operator`, or one equal to [serverKey] ignoring case. */
        private fun JsonObject.operates(serverKey: String?) =
            get("operator") == null || (serverKey != null && text("operator")?.equals(serverKey, ignoreCase = true) == true)
        /** `available` absent or true; anything else, malformed included, counts as unavailable. */
        private fun JsonObject.available() =
            get("available").let { it == null || (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull == true }
        private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        /** [key] in millisatoshis, [absent] when it's missing; null when it's malformed. */
        private fun JsonObject.msat(key: String, absent: Long): Long? {
            val value = get(key) ?: return absent
            return (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
        }
    }
}

/** The identity Noah can send as LUD-18 payer data: the profile's display name and the wallet's own Lightning address. */
data class LnurlPayerIdentity(val name: String? = null, val identifier: String? = null) {
    /** The saved values Noah can send, trimmed; an empty one counts as unset. */
    val fields: Map<String, String>
        get() = mapOf("name" to name, "identifier" to identifier).mapValues { it.value?.trim().orEmpty() }.filterValues { it.isNotEmpty() }
    companion object {
        fun stored(settings: SettingsStorage) = LnurlPayerIdentity(
            SettingsPreferences.state(settings.string("profile-storage"))["displayName"]?.jsonPrimitive?.contentOrNull,
            ServerStateStorage(settings).state.lightningAddress)
    }
}

/** LUD-18 payer data (`apps/fixtures/lnurl-pay-payer-data.json`). Noah sends only the fields a pay request asks for. */
object LnurlPayerData {
    /** What To's notice says Noah shares. */
    enum class Share { nameOnly, addressOnly, nameAndAddress }
    private val supported = setOf("name", "identifier")

    /** A pay request's `payerData`: each field to whether it's mandatory, read leniently: a malformed object or field counts
     *  as not asked for. */
    fun requirements(value: JsonElement?): Map<String, Boolean> = (value as? JsonObject).orEmpty().mapNotNull { (field, entry) ->
        ((entry as? JsonObject)?.get("mandatory") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull?.let { field to it }
    }.toMap()

    /** The fields to send: those asked for among [available] (the saved identity on To, what To showed at the quote). Fails
     *  when a field Noah doesn't send is mandatory, then when a mandatory field Noah sends isn't available. */
    fun build(requirements: Map<String, Boolean>, available: Map<String, String>): Map<String, String> {
        requireSend(requirements.none { (field, mandatory) -> mandatory && field !in supported }, SendFailure.Reason.payerDataUnsupported)
        requireSend(requirements.none { (field, mandatory) -> mandatory && field in supported && field !in available },
            SendFailure.Reason.payerDataMissing)
        return available.filterKeys { it in supported && it in requirements }
    }

    fun share(shared: Map<String, String>): Share? = when {
        "name" in shared && "identifier" in shared -> Share.nameAndAddress
        "name" in shared -> Share.nameOnly
        "identifier" in shared -> Share.addressOnly
        else -> null
    }

    fun json(shared: Map<String, String>) = buildJsonObject { shared.toSortedMap().forEach { (field, value) -> put(field, value) } }.toString()
}

class SendRecipientService(private val network: String, private val fetch: (suspend (HttpUrl) -> JsonObject)? = null,
    private val arkServerKey: suspend () -> String? = { null }, private val validateArk: suspend (String) -> Boolean = { false }) {
    suspend fun resolve(destination: String): SendRecipientRoute {
        val value = SendDestination.cleaned(destination).lowercase()
        val endpoint = if (SendDestination.isLightningAddress(value)) SendDestination.addressEndpoint(value)
        else PaymentEncoding.bech32(value)?.let { PaymentEncoding.bytes(it.words)?.toString(Charsets.UTF_8)?.toHttpUrlOrNull() }
        requireSend(SendDestination.allowsLnurl(endpoint))
        val serverKey = runCatching { arkServerKey() }.getOrNull()
        val request = endpoint!!.newBuilder().apply { serverKey?.let { addQueryParameter("ark", it) } }.build()
        val response = get(request, discovery = true)
        fun string(key: String) = response[key]?.jsonPrimitive?.contentOrNull
        val callback = string("callback")?.toHttpUrlOrNull()
        val min = response["minSendable"]?.jsonPrimitive?.longOrNull; val max = response["maxSendable"]?.jsonPrimitive?.longOrNull
        requireSend(string("tag") == "payRequest" && SendDestination.allowsLnurl(callback) && min != null && max != null && min >= 0 && min <= max)
        val ark = string("ark")?.takeIf { runCatching { validateArk(it) }.getOrDefault(false) }
        val metadata = (response["metadata"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return SendRecipientRoute(value, min!!, max!!, maxOf(0, response["commentAllowed"]?.jsonPrimitive?.intOrNull ?: 0), ark, callback!!, metadata,
            LnurlPayerData.requirements(response["payerData"]), SendArkOption.first(response["paymentOptions"], min, max, serverKey))
    }
    /** The Ark address to pay: discovery's own, or the one a payment option's callback returns, checked as discovery's is.
     *  An option that takes a `vtxo` report (docs/lnurl_pay.md, "Report") also gets the comment and the payer data the address
     *  asks for among [payerData], and its report URL comes back. Other options get neither: nothing would tie them to the
     *  payment. */
    suspend fun arkDestination(rail: SendArkRail, route: SendRecipientRoute, sats: Long, comment: String = "",
        payerData: Map<String, String> = emptyMap()): SendArkDestination = when (rail) {
        is SendArkRail.Address -> SendArkDestination(rail.address)
        is SendArkRail.Option -> {
            val reports = route.arkReports(sats)
            val shared = if (reports) LnurlPayerData.build(route.payerData, payerData) else emptyMap()
            val response = get(callbackUrl(route.callback, Math.multiplyExact(sats, 1000), if (reports) comment else "", shared, rail.id,
                LnurlPayReport.METHOD.takeIf { reports }))
            fun text(key: String) = (response[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            // The reply names the option it answers (lnurl/luds#303): one that names another isn't this payment's.
            requireSend(text("paymentOption") == rail.id)
            val address = text("paymentDestination") ?: throw SendFailure(SendFailure.Reason.invalid)
            requireSend(runCatching { validateArk(address) }.getOrDefault(false))
            // A report URL Noah wouldn't call back is ignored, as if the service took no report.
            SendArkDestination(address, text("report")?.toHttpUrlOrNull()?.takeIf { reports && SendDestination.allowsLnurl(it) }?.toString())
        }
    }
    /** Sends only the payer data the payment carries (what To showed), as far as this lookup still asks for it. */
    suspend fun invoice(payment: SendPayment): String {
        val route = resolve(payment.destination)
        val msat = Math.multiplyExact(payment.amount, 1000)
        requireSend(msat in route.minMsat..route.maxMsat && payment.comment.length <= route.commentAllowed)
        val url = callbackUrl(route.callback, msat, payment.comment, LnurlPayerData.build(route.payerData, payment.payerData.orEmpty()))
        val invoice = get(url)["pr"]?.jsonPrimitive?.contentOrNull ?: throw SendFailure(SendFailure.Reason.invalid)
        // LNURL-pay no longer binds the invoice's description hash to the metadata (lnurl/luds#234), so it isn't checked.
        validateInvoice(invoice, payment.amount, network)
        return invoice
    }
    /** A service may answer either request with LUD-06's `{"status": "ERROR", "reason": …}`: its reason is shown, not ours. */
    private suspend fun get(url: HttpUrl, discovery: Boolean = false): JsonObject =
        (fetch?.invoke(url) ?: fetchJSON(url, discovery)).also { response -> refusal(response, url.host)?.let { throw it } }
    companion object {
        // Only discovery carries LUD-06's inline image (up to 136,536 base64 characters).
        private const val DISCOVERY_LIMIT = 256 * 1024L
        private const val CALLBACK_LIMIT = 64 * 1024L
        /** Longest reason shown, in code points; a longer one is cut and ends with "…". */
        private const val REASON_LIMIT = 200
        /** The callback with this payment's `amount`, its note as `comment`, LUD-18 `payerdata`, its `paymentOption`
         *  (lnurl/luds#303) and the `reportMethod` Noah will report by, each only when there is one
         *  (`apps/fixtures/lnurl-pay-callback.json`). The service's own query stays as it was. The provider enforces commentAllowed. */
        @Suppress("LongParameterList") // the callback's query: each parameter but the amount is optional
        fun callbackUrl(callback: HttpUrl, msat: Long, comment: String, payerData: Map<String, String>, paymentOption: String? = null,
            reportMethod: String? = null): HttpUrl =
            callback.newBuilder()
                // Names compared decoded, so a stale `%61mount` goes too. What's kept goes back as the service wrote it.
                .encodedQuery(callback.encodedQuery?.split('&')?.filter { formName(it) !in replaced }?.joinToString("&")?.ifEmpty { null })
                .addQueryParameter("amount", msat.toString())
                .apply { if (comment.isNotEmpty()) addQueryParameter("comment", comment) }
                .apply { if (payerData.isNotEmpty()) addQueryParameter("payerdata", LnurlPayerData.json(payerData)) }
                .apply { if (paymentOption != null) addQueryParameter("paymentOption", paymentOption) }
                .apply { if (reportMethod != null) addQueryParameter("reportMethod", reportMethod) }
                .build()
        private val replaced = setOf("amount", "comment", "payerdata", "paymentOption", "reportMethod")
        /** A query pair's name as a form decoder reads it; a malformed escape is compared as written. */
        private fun formName(pair: String) = pair.substringBefore('=').let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build()
        private suspend fun fetchJSON(url: HttpUrl, discovery: Boolean): JsonObject = withContext(Dispatchers.IO) {
            http.newCall(Request.Builder().url(url).build()).execute().use { reply ->
                response(reply.code, readBody(reply.body, discovery), url.host)
            }
        }
        internal fun readBody(body: ResponseBody, discovery: Boolean): String {
            val limit = if (discovery) DISCOVERY_LIMIT else CALLBACK_LIMIT
            requireSend(body.contentLength() <= limit)
            val source = body.source()
            requireSend(!source.request(limit + 1))
            return source.readUtf8()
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
