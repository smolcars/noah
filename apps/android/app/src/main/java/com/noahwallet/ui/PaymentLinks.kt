package com.noahwallet.ui

import android.content.Intent
import android.nfc.NfcAdapter
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.IntState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.noahwallet.send.SendController
import com.noahwallet.send.SendDestination
import com.noahwallet.services.server.ServerEndpoint
import kotlinx.coroutines.launch

/**
 * OS deep links (docs/native-rewrite/deep-links.md): a `bitcoin:`, `lightning:`, `lnurlp:` or `noahwallet:` link, or the
 * payment request in text another app shares with Noah, takes a scanned code's path into Send. It's held here, in memory only:
 * a fold or rotation keeps it, process death drops it. Never log it.
 */
class PaymentLinks : ViewModel() {
    var pending by mutableStateOf<String?>(null); private set
    /** A widget's Home, Receive, Scan or Send (widgets.md, Opening the app from a widget), held and gated like a link. */
    var route by mutableStateOf<WidgetRoute?>(null); private set
    /** A "Payment received" notification's payment, held and gated like a widget route. */
    var payment by mutableStateOf<com.noahwallet.history.PaymentTap?>(null); private set
    /** A recent recipient's launcher shortcut or an assistant's Pay ([PayRoute]), held and gated like a link. */
    var pay by mutableStateOf<PayRoute?>(null); private set
    /** A payment, review or approval was in progress when the last link came. */
    var blocked by mutableStateOf(false)
    /** A shared image's QR code is being read ([readImage]): the sheet waits for it. */
    var readingImage by mutableStateOf(false); private set
    /** The shared image held no payment request: like such text, it just opens Noah. */
    var imageWithoutRequest by mutableStateOf(false); private set
    /** A link is held, or a shared image is still being read for one. */
    val linkComing get() = pending != null || readingImage

    /**
     * Reads a shared image's QR code here, not in the activity, so a rotation doesn't lose it. [decode]: its text, if any.
     * [openAppWithoutRequest]: an image without a request sets [imageWithoutRequest]; otherwise it's just dropped.
     */
    fun readImage(openAppWithoutRequest: Boolean, decode: suspend () -> String?) {
        readingImage = true
        viewModelScope.launch {
            val link = decode()?.let(::shared)
            if (link != null) pending = link else if (openAppWithoutRequest) imageWithoutRequest = true
            readingImage = false
        }
    }

    /** [savedState]: an activity restored from saved state took its intent when it was first created. */
    fun receive(intent: Intent, savedState: Bundle? = null) {
        // Recents relaunches a finished task with the intent that first opened it.
        if (savedState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val link = when (intent.action) {
            // A tag held to the phone outside Send, whose own screen reads tags itself (TagReader).
            Intent.ACTION_VIEW, NfcAdapter.ACTION_NDEF_DISCOVERED -> intent.dataString?.let(::destination)
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(::shared)
            else -> null
        }
        if (link != null) pending = link
        else PayRoute.of(intent)?.let { pay = it } ?: WidgetRoute.of(intent)?.let { route = it }
        com.noahwallet.history.PaymentTap.of(intent)?.let { payment = it }
    }

    fun drop() { pending = null; route = null; payment = null; pay = null }

    /**
     * Opens Activity on the notification's [payment] once Send has read its saved payment, then forgets it. Like a
     * widget's Home, it leaves the app where it is while Send is preparing, reviewing or holding a payment, or a
     * recurring approval is on screen: leaving Send would discard its review.
     */
    fun deliverPayment(send: SendController, sendBusy: IntState, approvals: IntState, open: (com.noahwallet.history.PaymentTap) -> Unit) {
        val next = payment ?: return
        if (send.loading) return
        payment = null
        if (WidgetRoute.target(WidgetRoute.home, sendBusy = send.locked || sendBusy.intValue > 0, approvalOpen = approvals.intValue > 0) != null) open(next)
    }

    /**
     * Opens the widget's [route] once Send has read its saved payment, then forgets it. Nothing is left, discarded or
     * replaced ([WidgetRoute.target]): Send preparing or showing a review on screen ([sendBusy]) or holding a payment,
     * and a recurring approval on screen ([approvals]), keep their place. Nothing pays from a widget.
     */
    fun deliverRoute(send: SendController, sendBusy: IntState, approvals: IntState, open: (WidgetRoute) -> Unit) {
        val next = route ?: return
        if (send.loading) return
        route = null
        WidgetRoute.target(next, sendBusy = send.locked || sendBusy.intValue > 0, approvalOpen = approvals.intValue > 0)?.let(open)
    }

    /**
     * Gives the link to [scan] once Send has read its saved payment. A payment in flight, or any Send review or recurring
     * approval open in [reviews] ([ReviewOpen]), rejects it before anything moves: the screen and payment stay as they are.
     */
    fun deliver(send: SendController, reviews: IntState, scan: (String) -> Unit) {
        val link = pending ?: return
        if (send.loading) return
        pending = null
        if (send.locked || reviews.intValue > 0) blocked = true else scan(link)
    }

    /** Gives [pay] to [open] once Send has read its saved payment, under [deliver]'s rule: nothing in flight or in review moves. */
    fun deliverPay(send: SendController, reviews: IntState, open: (PayRoute) -> Unit) {
        val next = pay ?: return
        if (send.loading) return
        pay = null
        if (send.locked || reviews.intValue > 0) blocked = true else open(next)
    }

    companion object {
        val schemes = setOf("bitcoin", "lightning", "lnurlp", "noahwallet")
        private val paymentSchemes = setOf("bitcoin", "lightning", "lnurlp")
        private val schemeRegex = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")
        const val blockedMessage = "Finish the current payment before opening another payment request."

        /** Settings' probe for Android's Always choice ([com.noahwallet.ui.settings.LightningLinks]): never a payment. */
        const val defaultCheck = "lightning:noah-default-check"

        /**
         * Extracts the payment request from an OS deep link (`bitcoin:`, `lightning:`, `lnurlp:`, `noahwallet:` or `/pay#…`).
         * `noahwallet:` unwraps any payment request a payment processor hands over (with or without `//`, and with
         * `bitcoin:` restored when `noahwallet:` replaced it before `?`); an empty one just opens Noah.
         */
        fun destination(raw: String): String? = if (raw.equals(defaultCheck, ignoreCase = true)) null else when (schemeOf(raw)) {
            in paymentSchemes -> raw
            "noahwallet" -> unwrap(raw)
            "https", "http" -> if (ServerEndpoint.shortPayment(raw) != null) raw else {
                raw.substringAfter('#', "").takeIf { raw.substringBefore('#').endsWith("/pay") && schemeOf(it) == "bitcoin" }
            }
            else -> null
        }

        /**
         * The payment request in text another app shared with Noah: the first `bitcoin:`, `lightning:`, `lnurlp:`,
         * `noahwallet:` or `/pay#…` link in it, else its first word that is a request on any network (an invoice, offer, LNURL, Lightning
         * address, Ark or Bitcoin address). Send parses it as it parses a scan, so a request for another network says so there.
         * A BOLT12 offer split across lines (`+` then whitespace, which BOLT 12 lets readers drop) stays one word.
         * Null when there's none: Noah just opens.
         */
        fun shared(text: String): String? {
            // Lazily: trimming stops once SHARED_WORDS words are found.
            val words = words(text).asSequence().map(::trimEdges).filter(String::isNotEmpty).take(SHARED_WORDS).toList()
            return words.firstNotNullOfOrNull { word -> schemeOf(word)?.let { destination(word) } }
                ?: words.firstOrNull { word -> schemeOf(word) == null && isRequest(word) }
        }
        /**
         * The text's words, read to [SHARED_CHARS]: a word the limit cuts is dropped, as its prefix could be another request.
         * Only an offer's words are joined across `+` and whitespace, so a `+` list item stays a word of its own.
         */
        private fun words(text: String): List<String> {
            val cut = text.length > SHARED_CHARS && !text[SHARED_CHARS - 1].isWhitespace() && !text[SHARED_CHARS].isWhitespace()
            val words = text.take(SHARED_CHARS).split(whitespace).filter(String::isNotEmpty).let { if (cut) it.dropLast(1) else it }
            // An offer's parts collect in one builder, so a long `+` chain is joined in one pass.
            val joined = mutableListOf<String>()
            var offer: StringBuilder? = null
            for (word in words) {
                val parts = offer
                when {
                    parts != null -> { parts.append(word); if (!word.endsWith('+')) { joined += parts.toString(); offer = null } }
                    word.endsWith('+') && isOfferStart(word) -> offer = StringBuilder(word)
                    else -> joined += word
                }
            }
            offer?.let { joined += it.toString() }
            return joined
        }
        /** A word an offer starts: `lno1…`, bare or wrapped as a link carries it (`lightning:`, `noahwallet:` or both). */
        private fun isOfferStart(word: String): Boolean {
            var w = trimEdges(word)
            if (schemeOf(w) == "noahwallet") w = w.drop("noahwallet:".length).removePrefix("//")
            if (schemeOf(w) == "lightning") w = w.drop("lightning:".length)
            return w.startsWith("lno1", ignoreCase = true)
        }
        /**
         * The word without the quotes, sentence punctuation and brackets around it. A bracket goes only when it wraps the word or
         * has no partner in it, so a URI's own `(…)` stays whole. Linear in the word: the brackets are counted once and the
         * counts follow the edges inward, so a word of 20,000 brackets costs one pass, not one per bracket.
         */
        private fun trimEdges(word: String): String {
            val brackets = Brackets(word)
            var start = 0; var end = word.length
            while (start < end) {
                val first = word[start]; val last = word[end - 1]
                val (front, back) = brackets.trim(first, last, end - start) ?: when {
                    first in PUNCTUATION -> 1 to 0
                    last in PUNCTUATION -> 0 to 1
                    else -> break
                }
                start += front; end -= back
            }
            return word.substring(start, end)
        }
        /** The brackets left in a word as its edges move inward, counted once. */
        private class Brackets(word: String) {
            private val counts = HashMap<Char, Int>().apply { for (c in word) if (c in closers || c in openers) merge(c, 1, Int::plus) }
            private fun count(c: Char) = counts[c] ?: 0
            private fun drop(c: Char) { counts[c] = count(c) - 1 }
            /** How many characters to trim from the front and back: a wrapping pair, or one bracket without a partner; else null. */
            fun trim(first: Char, last: Char, length: Int): Pair<Int, Int>? {
                val closer = closers[first]; val opener = openers[last]
                return when {
                    closer != null && last == closer && length > 1 -> { drop(first); drop(last); 1 to 1 }
                    closer != null && count(first) > count(closer) -> { drop(first); 1 to 0 }
                    opener != null && count(last) > count(opener) -> { drop(last); 0 to 1 }
                    else -> null
                }
            }
        }
        /** [text] when all of it is a payment request, as an NFC tag's text is. */
        fun request(text: String): String? = text.trim().let { destination(it) ?: it.takeIf(::isRequest) }
        /** A request on some network: it parses as one on mainnet, or is refused only for being another network's. */
        private fun isRequest(word: String) = SendDestination.parse(word, "mainnet")
            .let { it.destinationType != null || it.error is com.noahwallet.send.SendDestinationError.NetworkMismatch }
        /** How much shared text is read: far more than any payment request, so a long message is never parsed whole. */
        private const val SHARED_CHARS = 20_000
        private const val SHARED_WORDS = 200
        private val whitespace = Regex("\\s+")
        /** Quotes and sentence punctuation around a request, never part of one. */
        private const val PUNCTUATION = "\"'“”‘’,.;!?"
        private val closers = mapOf('(' to ')', '[' to ']', '{' to '}', '<' to '>')
        private val openers = closers.entries.associate { (open, close) -> close to open }

        private fun unwrap(raw: String): String? {
            val trimmed = raw.drop("noahwallet:".length).removePrefix("//").trim()
            if (trimmed.isEmpty() || trimmed.all { it == '/' }) return null
            if (ServerEndpoint.shortPayment(trimmed) != null) return trimmed
            val inner = schemeOf(trimmed)
            if (inner != null) return if (inner in paymentSchemes) trimmed else null
            val query = trimmed.indexOf('?')
            return if (query >= 0 && isBitcoinQuery(trimmed.substring(0, query))) "bitcoin:$trimmed" else trimmed
        }

        private fun isBitcoinQuery(address: String) = address.isEmpty() || com.noahwallet.send.PaymentEncoding.bitcoinNetwork(address) != null

        /** The lowercased RFC 3986 scheme before `:`, or null when [value] doesn't start with one. */
        private fun schemeOf(value: String): String? {
            val colon = value.indexOf(':')
            if (colon <= 0) return null
            val head = value.substring(0, colon)
            return if (schemeRegex.matches(head)) head.lowercase() else null
        }
    }
}

/** Reviews in either activity prevent a new payment link from replacing the current approval. */
internal object PaymentReviews {
    // Shared by the main window and the browser's payment sheet, just like SendRuntime's controller.
    val count = androidx.compose.runtime.mutableIntStateOf(0)
}

/** Holds [count] up while [open]: a Send review or recurring approval that an OS link mustn't replace. */
@Composable
internal fun ReviewOpen(count: MutableIntState, open: Boolean) {
    if (open) DisposableEffect(count) { count.intValue++; onDispose { count.intValue-- } }
}

/** What a held link does at the launch gate. */
enum class LinkStep { wait, open, ignore }

/** Drops a held link or widget route when the launch gate ignores it, including one that arrives while a gate is showing. */
@Composable
internal fun DropIgnoredLinks(links: PaymentLinks, step: LinkStep) {
    androidx.compose.runtime.LaunchedEffect(step, links.pending, links.route, links.payment, links.pay) { if (step == LinkStep.ignore) links.drop() }
}

/** The widget's routes: `com.noahwallet.<variant>://widget/<route>`, sent as an explicit intent's data. */
enum class WidgetRoute {
    home, receive, scan, send;

    companion object {
        fun of(intent: Intent, variant: String = com.noahwallet.BuildConfig.APP_VARIANT): WidgetRoute? {
            val data = intent.data ?: return null
            if (intent.action != Intent.ACTION_VIEW || data.scheme != "com.noahwallet.$variant" || data.host != "widget") return null
            return entries.firstOrNull { "/${it.name}" == data.path }
        }

        /**
         * Where [route] goes, or null to leave the app where it is (widgets.md, Opening the app from a widget). Nothing
         * moves under a recurring approval. While Send is preparing, reviewing or holding a payment, Send and Scan open
         * the Send tab as it is (no scanner, no new request) and Home and Receive stay put.
         */
        fun target(route: WidgetRoute, sendBusy: Boolean, approvalOpen: Boolean): WidgetRoute? = when {
            approvalOpen -> null
            !sendBusy -> route
            route == scan || route == send -> send
            else -> null
        }
    }
}

/**
 * Send filled in (voice-assistants.md): `com.noahwallet.<variant>://pay?to=<recipient>&amount=<sats>`, sent as an
 * explicit intent's data by a recent recipient's launcher shortcut or an assistant's Pay. Send stops at its review at
 * the latest; nothing pays until the user holds to send.
 */
data class PayRoute(val recipient: String, val amountSats: Long? = null) {
    fun uri(variant: String = com.noahwallet.BuildConfig.APP_VARIANT): android.net.Uri = android.net.Uri.Builder()
        .scheme("com.noahwallet.$variant").authority("pay").appendQueryParameter("to", recipient)
        .apply { amountSats?.let { appendQueryParameter("amount", it.toString()) } }.build()

    companion object {
        fun of(intent: Intent, variant: String = com.noahwallet.BuildConfig.APP_VARIANT): PayRoute? {
            val data = intent.data ?: return null
            if (intent.action != Intent.ACTION_VIEW || data.scheme != "com.noahwallet.$variant" || data.host != "pay") return null
            val recipient = data.getQueryParameter("to")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return PayRoute(recipient, data.getQueryParameter("amount")?.toLongOrNull()?.takeIf { it > 0 })
        }
    }
}

/** Opens [uri] in [com.noahwallet.MainActivity] the way a widget tap does: the app keeps its place (singleTask, no task reset). */
fun routeIntent(context: android.content.Context, uri: android.net.Uri): Intent =
    Intent(Intent.ACTION_VIEW, uri, context, com.noahwallet.MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
