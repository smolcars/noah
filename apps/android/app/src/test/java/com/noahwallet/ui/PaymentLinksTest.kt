package com.noahwallet.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.compose.runtime.mutableIntStateOf
import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.send.*
import com.noahwallet.services.launch.LaunchState
import com.noahwallet.services.server.ServerEndpoint
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** OS deep links (deep-links.md): the scheme filter, the launch gate, Send's in-progress block and the apply-once rule. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PaymentLinksTest {
    /** Receives links as MainActivity does: the launch intent unless restored, and every new intent. */
    class Host : ComponentActivity() {
        val links: PaymentLinks by viewModels()
        override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); links.receive(intent, savedInstanceState) }
        override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); links.receive(intent) }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private fun view(link: String) = Intent(Intent.ACTION_VIEW, Uri.parse(link))
    private fun send(saved: SendAttempt? = null) = runBlocking {
        FakeSendWallet().let { wallet -> controller(wallet, TestJournal().apply { attempt = saved?.copy(walletIdentity = wallet.owner) }, scope) }
            .also { it.reloadForWalletChange() }
    }
    /** NoahApp's delivery: what reached the scan route. */
    private class Delivery { val scanned = mutableListOf<String>() }
    private fun PaymentLinks.deliver(send: SendController, into: Delivery) = deliver(send, mutableIntStateOf(0)) { into.scanned += it }
    /** LaunchGateView drops on ignore and hands an open link to NoahApp. */
    private fun PaymentLinks.gate(step: LinkStep, send: SendController, into: Delivery) {
        if (step == LinkStep.ignore) drop()
        if (step == LinkStep.open) deliver(send, into)
    }
    private val wallet = LaunchState.existingWallet

    @Test fun aSharedImagesRequestIsHeldAndOnlyAFreshSheetOpensNoahWithoutOne() {
        val links = PaymentLinks()
        fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        // Reaching a sheet kept alive (its unlock prompt, or its payment): no request leaves it as it is.
        links.readImage(openAppWithoutRequest = false) { "a photo of a cat" }
        idle(); assertNull(links.pending); assertFalse(links.imageWithoutRequest); assertFalse(links.readingImage)
        // A fresh sheet opens Noah instead, as shared text without a request does.
        links.readImage(openAppWithoutRequest = true) { null }
        idle(); assertTrue(links.imageWithoutRequest)
        // A request is held like a link, to be taken once the sheet can (after unlocking).
        val request = "bitcoin:bcrt1qe3aalczxgnag2uchzavrvku3as28p85ep6ty0s"
        links.readImage(openAppWithoutRequest = false) { request }
        assertTrue("the sheet waits while it's read", links.linkComing)
        idle(); assertEquals(request, links.pending)
    }

    @Test fun everySchemeAndItsUppercaseReachTheScanRouteVerbatim() {
        val ready = send()
        // Today's parser vectors, lnurlp:// included (HTTPS, so the regtest stack can't serve one live).
        val vectors = SharedFixtures.load("send-destination-native").map { it.input.jsonObject }
            .filter { it.getValue("network").jsonPrimitive.content == "regtest" }.map { it.getValue("destination").jsonPrimitive.content }
            .filter { it == it.trim() && it.substringBefore(':').lowercase() in PaymentLinks.schemes }.distinct()
        assertTrue(vectors.map { it.substringBefore(':') }.toSet().containsAll(listOf("bitcoin", "lightning", "lnurlp", "LNURLP")))
        val lnurl =
            "LNURL1DP68GURN8GHJ7UM9WFMXJCM99E3K7MF0V9CXJ0M385EKVCENXC6R2C35XVUKXEFCV5MKVV34X5EKZD3EV56NYD3HXQURZEPEXEJXXEPNXSCRVWFNV9NXZCN9XQ6XYEFHVGCXXC" +
                "MYXYMNSERXFQ5FNS"
        val uppercase =
            mapOf("BITCOIN:BCRT1Q5MQ29KAQ9KQ660M3EEPQY8PKV7JHEFD69KLC22?amount=0.0001" to "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?amount=0.0001",
                "LIGHTNING:$lnurl" to "lightning:${lnurl.lowercase()}", "LNURLP://example.com/pay" to "lnurlp://example.com/pay")
        for (link in vectors + uppercase.keys) {
            val links = PaymentLinks(); val delivery = Delivery()
            links.receive(view(link))
            links.deliver(ready, delivery)
            assertEquals(link, listOf(link), delivery.scanned)
            assertNull(link, links.pending)
        }
        // Send parses the uppercase forms as it parses a scanned lowercase code.
        for ((upper, lower) in uppercase) {
            val expected = SendDestination.parse(lower, "regtest").destinationType
            assertNotNull(lower, expected)
            assertEquals(upper, expected, SendDestination.parse(upper, "regtest").destinationType)
        }
        // Withdraw, auth, empty noahwallet and every other scheme or action stay out.
        val links = PaymentLinks()
        for (other in listOf("lnurlw://example.com/w", "keyauth://example.com/k", "lnurlc://example.com/c", "https://example.com/pay",
            "com.noahwallet.regtest://send", "noahwallet:", "noahwallet://", "noahwallet:///", "noahwallet:lnurlw://example.com/w",
            "noahwallet:keyauth://example.com/k", "noahwallet:https://example.com/pay"))
            links.receive(view(other))
        links.receive(Intent(Intent.ACTION_SEND, Uri.parse("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22")))
        links.receive(Intent(Intent.ACTION_SEND, Uri.parse("noahwallet:alice@example.com")))
        assertNull(links.pending)
    }

    @Test fun shortPaymentLinks() {
        for (case in SharedFixtures.load("short-payment-links")) {
            val url = case.input.jsonObject.getValue("url").jsonPrimitive.content
            if (url.startsWith("noahwallet:")) {
                val local = url.replace("https://signet.noahwallet.io", com.noahwallet.BuildConfig.REGTEST_SERVER_URL)
                val expected = local.removePrefix("noahwallet:").takeIf { "address" in case.expected.jsonObject }
                assertEquals(case.name, expected, PaymentLinks.destination(local))
                continue
            }
            val link = ServerEndpoint.shortPayment(url, "signet")
            assertEquals(case.name, case.expected.jsonObject["address"]?.jsonPrimitive?.contentOrNull, link?.address)
            assertEquals(case.name, case.expected.jsonObject["sats"]?.jsonPrimitive?.longOrNull, link?.sats)
        }
    }

    /** apps/fixtures/payment-links.json: scheme extraction and `noahwallet:` unwrapping, shared with iOS. */
    @Test fun matchesSharedPaymentLinkFixturesAndParsesUnwrappedRequests() {
        val ready = send()
        val cases = SharedFixtures.load("payment-links")
        assertEquals(43, cases.size)
        for (case in cases) {
            val url = case.input.jsonObject.getValue("url").jsonPrimitive.content
            val expected = case.expected.jsonObject["destination"]?.jsonPrimitive?.contentOrNull
            assertEquals(case.name, expected, PaymentLinks.destination(url))
            val links = PaymentLinks(); val delivery = Delivery()
            links.receive(view(url))
            links.deliver(ready, delivery)
            assertEquals(case.name, listOfNotNull(expected), delivery.scanned)
            assertNull(case.name, links.pending)
            if (expected != null && "mainnet" !in case.name) {
                val parsed = SendDestination.parse(expected, "regtest")
                assertNotNull(case.name, parsed.destinationType)
                assertNull(case.name, parsed.error)
            }
        }
        // Mainnet address with scheme substitution still surfaces network mismatch on regtest.
        val mainnet = requireNotNull(PaymentLinks.destination("noahwallet:bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4?amount=0.0001"))
        assertTrue(SendDestination.parse(mainnet, "regtest").error is SendDestinationError.InvalidMethods)
        // An empty noahwallet: link arriving while another link is held does not clear the held link.
        val held = PaymentLinks()
        held.receive(view("noahwallet:alice@example.com"))
        held.receive(view("noahwallet://"))
        assertEquals("alice@example.com", held.pending)
    }

    private fun share(text: String?) = Intent(Intent.ACTION_SEND).setType("text/plain").apply { text?.let { putExtra(Intent.EXTRA_TEXT, it) } }

    @Test fun sharedTextOpensThePaymentRequestInItAsALinkDoes() {
        val ready = send()
        val invoice = decoderInvoice()
        val address = "bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22"
        val cases = mapOf(
            // Just the request, as Notes or a wallet's Share gives it.
            "lightning:$invoice" to "lightning:$invoice",
            invoice to invoice,
            "  $address\n" to address,
            // In a sentence or a quote: the punctuation around it isn't part of it.
            "Pay me: lightning:$invoice please" to "lightning:$invoice",
            "Here's my invoice\n\n$invoice\n\nThanks!" to invoice,
            "Tip me at \"alice@example.com\"." to "alice@example.com",
            "Send to ($address), thanks" to address,
            // A link wins over an earlier bare word, and noahwallet: unwraps as a link does.
            "alice@example.com or bitcoin:$address?amount=0.001" to "bitcoin:$address?amount=0.001",
            "noahwallet:alice@example.com" to "alice@example.com",
            // Another network's request still opens Send, which says so as a scan would.
            "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4" to "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
        )
        for ((text, expected) in cases) {
            assertEquals(text, expected, PaymentLinks.shared(text))
            val links = PaymentLinks(); val delivery = Delivery()
            links.receive(share(text))
            links.deliver(ready, delivery)
            assertEquals(text, listOf(expected), delivery.scanned)
        }
        // send-utils vectors: a testnet invoice is no network's of Noah's, yet still opens Send for its network error; a BOLT12
        // offer split across lines with `+` (BOLT 12's continuation) stays whole, bare or wrapped.
        val vectors = SharedFixtures.load("send-utils").associate { it.name to it.input.jsonObject["destination"]?.jsonPrimitive?.contentOrNull }
        val testnet = requireNotNull(vectors["destination 5"]); val split = requireNotNull(vectors["destination 11"])
        assertTrue(split.contains("+ \n"))
        val joined = split.replace(Regex("\\+\\s+"), "+")
        assertEquals(testnet, PaymentLinks.shared("Pay $testnet"))
        assertTrue(SendDestination.parse(testnet, "regtest").error is SendDestinationError.NetworkMismatch)
        assertEquals(joined, PaymentLinks.shared("Offer:\n$split\nThanks"))
        assertEquals("lightning:$joined", PaymentLinks.shared("lightning:$split"))
        assertEquals("lightning:$joined", PaymentLinks.shared("noahwallet:lightning:$split"))
        assertEquals(joined, PaymentLinks.shared("noahwallet://$split"))
        assertEquals("offer", SendDestination.parse(joined, "mainnet").destinationType)
        // Only an offer joins across `+`: a Markdown `+` list item stays its own word, so its link still wins.
        assertEquals("bitcoin:$address", PaymentLinks.shared("alice@example.com\n+ bitcoin:$address"))
        // A URI's own brackets stay; brackets that wrap it, or have no partner in it, go.
        val bracketed = "lnurlp://example.com/pay/(alice)"
        assertEquals(bracketed, PaymentLinks.shared(bracketed))
        assertEquals(bracketed, PaymentLinks.shared("Pay here ($bracketed)."))
        assertEquals("alice@example.com", PaymentLinks.shared("[alice@example.com]"))
        assertEquals("alice@example.com", PaymentLinks.shared("alice@example.com)"))
        // A word the 20,000-character limit cuts is dropped: its prefix could be another recipient. A whole one is read.
        assertNull(PaymentLinks.shared(" ".repeat(19_983) + "alice@example.com.evil"))
        assertEquals("alice@example.com", PaymentLinks.shared(" ".repeat(19_983) + "alice@example.com"))
        assertEquals("alice@example.com", PaymentLinks.shared(" ".repeat(19_983) + "alice@example.com and more"))
        assertEquals("alice@example.com", PaymentLinks.shared(" ".repeat(19_982) + "alice@example.com more"))
        // No request: nothing is held, and Noah just opens. Unsupported schemes are no request, as in a link.
        for (text in listOf("", "   ", "See you at 12:30 on https://example.com", "lnurlw:LNURL1DP68GURN8GHJ7", "lnbc1notaninvoice")) {
            assertNull(text, PaymentLinks.shared(text))
            assertNull(text, PaymentLinks().apply { receive(share(text)) }.pending)
        }
        // A share without a request, or without text, never clears a held link.
        val held = PaymentLinks()
        held.receive(view("lightning:$invoice"))
        held.receive(share("nothing to pay here"))
        held.receive(share(null))
        assertEquals("lightning:$invoice", held.pending)
    }

    @Test fun sharedTextIsReadWithinItsLimitsAndCheaply() {
        val invoice = decoderInvoice()
        // 200 words are read: a request as the 200th is found, as the 201st it isn't. Words that trim to nothing don't count.
        assertEquals(invoice, PaymentLinks.shared("word ".repeat(199) + invoice))
        assertNull(PaymentLinks.shared("word ".repeat(200) + invoice))
        assertEquals(invoice, PaymentLinks.shared("... ".repeat(300) + invoice))
        // Mixed wrappers trim from both edges; an email-style <link> unwraps; rich text (a Spanned extra) reads as text.
        assertEquals("alice@example.com", PaymentLinks.shared("\"(alice@example.com).\""))
        assertEquals("lightning:$invoice", PaymentLinks.shared("<lightning:$invoice>"))
        val spanned = android.text.SpannableString("Pay lightning:$invoice")
        assertEquals("lightning:$invoice",
            PaymentLinks().apply { receive(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, spanned)) }.pending)
        // Hostile shapes a sharing app could send stay linear in the 20,000 characters read: a word of brackets, brackets
        // wrapping a request, and a long `+` chain after an offer's start. (Trimming one character at a time used to rescan.)
        val started = System.nanoTime()
        assertNull(PaymentLinks.shared("(".repeat(20_000)))
        assertNull(PaymentLinks.shared(")".repeat(20_000)))
        assertEquals("alice@example.com", PaymentLinks.shared("(".repeat(9_000) + "alice@example.com" + ")".repeat(9_000)))
        PaymentLinks.shared("lno1qq+ " + "q+ ".repeat(6_000))
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 1_000_000_000L)
    }

    @Test fun sharedTextIsGatedAndAppliedOnceLikeALink() {
        val invoice = decoderInvoice()
        // Behind a gate (no wallet), a shared request is dropped like a link.
        val gated = PaymentLinks(); val nothing = Delivery()
        gated.receive(share(invoice))
        gated.gate(LinkStep.ignore, send(), nothing)
        assertTrue(nothing.scanned.isEmpty()); assertNull(gated.pending)
        // A payment in flight blocks it before anything moves.
        val locked = PaymentLinks(); val blocked = Delivery()
        locked.receive(share(invoice))
        locked.deliver(send(SendAttempt(payment = SendPayment(invoice, "lightning", 1000))), blocked)
        assertTrue(blocked.scanned.isEmpty()); assertTrue(locked.blocked)
        // A restored activity never takes its share again.
        val restored = PaymentLinks()
        restored.receive(share(invoice), Bundle())
        assertNull(restored.pending)
    }

    @Test fun aLinkIsHeldWhileLockedAndAppliedAfterUnlock() {
        val link = "lightning:lnurlp://example.com/pay"
        val links = PaymentLinks(); val delivery = Delivery()
        links.receive(view(link))
        // Loading, a gate check that hasn't finished (even over a gate it may clear), then App lock over the wallet's tabs.
        val ready = send()
        for (step in listOf(linkStep(LaunchRoute.loading, false, false, null, false, false), linkStep(LaunchRoute.message, false, false, null, false, false),
            linkStep(LaunchRoute.message, true, false, wallet, false, false), linkStep(LaunchRoute.push, true, true, wallet, false, false),
            linkStep(LaunchRoute.app, true, true, wallet, false, false), linkStep(LaunchRoute.app, true, false, wallet, false, false))) {
            assertEquals(LinkStep.wait, step)
            links.gate(step, ready, delivery)
        }
        assertEquals(link, links.pending)
        links.gate(linkStep(LaunchRoute.app, false, false, wallet, false, false), ready, delivery)
        assertEquals(listOf(link), delivery.scanned)
    }

    @Test fun aLinkIsIgnoredWithNoWalletOrBehindAGate() {
        // Decided when it arrives, App lock or not.
        for (locked in listOf(false, true)) {
            val ignored = listOf(
                linkStep(LaunchRoute.onboarding, locked, false, LaunchState.onboarding, false, false),
                linkStep(LaunchRoute.onboarding, locked, false, LaunchState.seedWithoutWalletData, false, false),
                linkStep(LaunchRoute.push, locked, false, wallet, false, false),
                linkStep(LaunchRoute.battery, locked, false, wallet, false, false),
                linkStep(LaunchRoute.customServer, locked, false, wallet, false, false),
                linkStep(LaunchRoute.app, locked, false, wallet, false, suspended = true),
                linkStep(LaunchRoute.message, locked, false, wallet, openFailed = true, false),
            ) + listOf(LaunchState.walletDataWithoutSeed, LaunchState.secureStorageUnavailable, LaunchState.restoreIncomplete,
                LaunchState.invalidSeed, LaunchState.seedConflict).map { linkStep(LaunchRoute.message, locked, false, it, false, false) }
            assertEquals("locked $locked", List(ignored.size) { LinkStep.ignore }, ignored)
        }
        // A link behind the notifications gate with App lock up; the user grants notifications in Settings, returns
        // (the gate re-checks), the gate is gone and they unlock: the link was dropped when it came, so nothing opens.
        val links = PaymentLinks(); val delivery = Delivery(); val ready = send()
        links.receive(view("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22"))
        for (step in listOf(linkStep(LaunchRoute.push, true, false, wallet, false, false), linkStep(LaunchRoute.push, true, true, wallet, false, false),
            linkStep(LaunchRoute.app, true, false, wallet, false, false), linkStep(LaunchRoute.app, false, false, wallet, false, false)))
            links.gate(step, ready, delivery)
        assertNull(links.pending)
        assertEquals(emptyList<String>(), delivery.scanned)
    }

    @Test fun anUnfinishedNotificationsCheckHoldsTheLinkUntilItDecides() {
        // A physical device re-checks notifications on every resume; until it finishes, NoahApp never gets the link.
        val ready = send()
        for (gate in listOf(LaunchRoute.push, LaunchRoute.app)) {
            val links = PaymentLinks(); val delivery = Delivery()
            links.receive(view("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22"))
            for (route in listOf(LaunchRoute.loading, LaunchRoute.app, LaunchRoute.push)) {
                assertEquals(LinkStep.wait, linkStep(route, false, true, wallet, false, false))
                links.gate(linkStep(route, false, true, wallet, false, false), ready, delivery)
            }
            assertEquals(emptyList<String>(), delivery.scanned)
            links.gate(linkStep(gate, false, false, wallet, false, false), ready, delivery)
            assertEquals(if (gate == LaunchRoute.app) 1 else 0, delivery.scanned.size)
            assertNull(links.pending)
        }
    }

    @Test fun aPaymentInFlightBlocksTheLink() {
        val link = "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?amount=0.0001"
        val links = PaymentLinks(); val delivery = Delivery()
        links.receive(view(link))
        // Send hasn't read its saved payment yet: the link waits rather than guessing.
        val unread = send().apply { invalidateForWalletChange() }
        assertTrue(unread.loading)
        links.deliver(unread, delivery)
        assertEquals(link, links.pending)
        val inFlight = send(SendAttempt(payment = arkPayment))
        assertTrue(inFlight.locked && !inFlight.loading)
        links.deliver(inFlight, delivery)
        assertTrue(links.blocked)
        assertEquals(emptyList<String>(), delivery.scanned)
        assertNull("a blocked link isn't applied later", links.pending)
        assertEquals("Finish the current payment before opening another payment request.", PaymentLinks.blockedMessage)
        // A journal Send couldn't read is a lock with its message, not loading: it blocks too.
        val unreadable = SendController(SendController.Dependencies(read = { error("disk") }, write = {}, reservation = { it(FakeSendWallet()) }), scope)
        runBlocking { unreadable.reloadForWalletChange() }
        assertTrue(unreadable.locked && !unreadable.loading)
        links.blocked = false; links.receive(view(link))
        links.deliver(unreadable, delivery)
        assertTrue(links.blocked)
        assertEquals(emptyList<String>(), delivery.scanned)
    }

    @Test fun aLinkIsAppliedOnceAcrossRecreationAndRestore() {
        val cold = "lightning:lnurlp://example.com/cold"
        val warm = "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22"
        val ready = send(); val delivery = Delivery()
        val activity = Robolectric.buildActivity(Host::class.java, view(cold)).setup()
        activity.get().links.deliver(ready, delivery)
        assertEquals(listOf(cold), delivery.scanned)
        // A rotation or fold re-creates the activity with the same intent: nothing to apply again.
        activity.recreate()
        assertNull(activity.get().links.pending)
        // A warm link survives a rotation before it's applied (held in memory), then goes once.
        activity.newIntent(view(warm))
        activity.recreate()
        assertEquals(warm, activity.get().links.pending)
        activity.get().links.deliver(ready, delivery)
        activity.recreate()
        activity.get().links.deliver(ready, delivery)
        assertEquals(listOf(cold, warm), delivery.scanned)
        // Process death: the system re-delivers the first intent with the saved state, and memory is gone.
        val saved = Bundle().also { activity.saveInstanceState(it) }
        val restored = Robolectric.buildActivity(Host::class.java, view(cold)).setup(saved)
        assertNull(restored.get().links.pending)
        // Recents relaunches a finished task with its first intent and no saved state.
        val recents = Robolectric.buildActivity(Host::class.java, view(cold).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).setup()
        assertNull(recents.get().links.pending)
        // A link opened after the restore still arrives.
        restored.newIntent(view(warm))
        assertEquals(warm, restored.get().links.pending)
    }

    private fun tapped(data: String) = Intent().putExtra(com.noahwallet.history.PaymentTap.EXTRA, data)
    private val arkData = """{"notification_type":"ark_payment_received","vtxo_ids":["aa:0"]}"""

    @Test fun aPaymentNotificationOpensActivityOnceAndNeverOverSend() {
        val opened = mutableListOf<com.noahwallet.history.PaymentTap>()
        val expected = com.noahwallet.history.PaymentTap(vtxoIds = listOf("aa:0"))
        val idle = mutableIntStateOf(0)
        val links = PaymentLinks()
        links.receive(tapped("{}"))
        assertNull("a notification without a payment opens the app as before", links.payment)
        links.receive(tapped(arkData))
        // Send hasn't read its saved payment yet: the tap waits.
        links.deliverPayment(send().apply { invalidateForWalletChange() }, idle, idle) { opened += it }
        assertEquals(expected, links.payment)
        links.deliverPayment(send(), idle, idle) { opened += it }
        links.deliverPayment(send(), idle, idle) { opened += it }
        assertEquals(listOf(expected), opened)
        // A payment in flight, Send preparing or reviewing, or a recurring approval: the app stays where it is.
        for ((controller, busy, approvals) in listOf(Triple(send(SendAttempt(payment = arkPayment)), 0, 0), Triple(send(), 1, 0), Triple(send(), 0, 1))) {
            links.receive(tapped(arkData))
            links.deliverPayment(controller, mutableIntStateOf(busy), mutableIntStateOf(approvals)) { opened += it }
            assertNull(links.payment)
        }
        assertEquals(listOf(expected), opened)
        // Behind a gate it's dropped.
        links.receive(tapped(arkData)); links.drop()
        assertNull(links.payment)
    }

    @Test fun aPaymentNotificationIsTakenOnceAcrossRecreationAndRestore() {
        val activity = Robolectric.buildActivity(Host::class.java, tapped(arkData)).setup()
        assertNotNull(activity.get().links.payment)
        activity.get().links.deliverPayment(send(), mutableIntStateOf(0), mutableIntStateOf(0)) {}
        activity.recreate()
        assertNull("a rotation doesn't open it again", activity.get().links.payment)
        val saved = Bundle().also { activity.saveInstanceState(it) }
        assertNull(Robolectric.buildActivity(Host::class.java, tapped(arkData)).setup(saved).get().links.payment)
        assertNull(Robolectric.buildActivity(Host::class.java, tapped(arkData).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).setup()
            .get().links.payment)
    }

    /** The widget's explicit intent: the same URI iOS opens, as the data of an intent to MainActivity. */
    private fun widget(route: String, variant: String = "regtest") =
        Intent(Intent.ACTION_VIEW, Uri.parse("com.noahwallet.$variant://widget/$route")).setClassName("com.noahwallet.regtest", "com.noahwallet.MainActivity")
    private fun PaymentLinks.route(send: SendController, sendBusy: Int = 0, approvals: Int = 0): List<WidgetRoute> =
        mutableListOf<WidgetRoute>().also { opened -> deliverRoute(send, mutableIntStateOf(sendBusy), mutableIntStateOf(approvals)) { opened += it } }

    @Test fun widgetRoutesAreTheirOwnAndNeverPaymentLinks() {
        for (route in WidgetRoute.entries) {
            val links = PaymentLinks()
            links.receive(widget(route.name))
            assertEquals(route, links.route); assertNull(links.pending)
            assertEquals(listOf(route), links.route(send()))
            assertNull(links.route)
        }
        // Another variant's scheme, another host or path, or another action stays out.
        val links = PaymentLinks()
        for (other in listOf(widget("home", "mainnet"), widget("pay"), Intent(Intent.ACTION_VIEW, Uri.parse("com.noahwallet.regtest://send")),
            Intent(Intent.ACTION_VIEW, Uri.parse("com.noahwallet.regtest://widget/home/extra")),
            Intent(Intent.ACTION_MAIN, Uri.parse("com.noahwallet.regtest://widget/home"))))
            links.receive(other)
        assertNull(links.route); assertNull(links.pending)
    }

    @Test fun aWidgetRouteIsHeldWhileLockedAndIgnoredWithNoWallet() {
        val ready = send()
        val held = PaymentLinks()
        held.receive(widget("receive"))
        // Locked over the wallet's tabs: NoahApp doesn't get the links, so the route waits.
        assertEquals(LinkStep.wait, linkStep(LaunchRoute.app, true, false, wallet, false, false))
        assertEquals(WidgetRoute.receive, held.route)
        assertEquals(LinkStep.open, linkStep(LaunchRoute.app, false, false, wallet, false, false))
        assertEquals(listOf(WidgetRoute.receive), held.route(ready))
        // Onboarding (no wallet) or a gate drops it when it arrives, as LaunchGateView does for links.
        val ignored = PaymentLinks()
        ignored.receive(widget("send"))
        if (linkStep(LaunchRoute.onboarding, true, false, LaunchState.onboarding, false, false) == LinkStep.ignore) ignored.drop()
        assertNull(ignored.route)
        assertEquals(emptyList<WidgetRoute>(), ignored.route(ready))
    }

    /**
     * Widget routes never discard or replace a payment, review or approval (widgets.md, Opening the app from a widget,
     * as iOS's `WidgetRoute.tab`). Under a recurring approval nothing moves. While Send is preparing, reviewing or holding
     * a payment (a cold launch with an unresolved saved one included), Send and Scan open the Send tab as it is and Home
     * and Receive leave the app where it is. Each route is used up either way.
     */
    @Test fun aWidgetRouteNeverLeavesAPaymentReviewOrApproval() {
        // Send hasn't read its saved payment yet: the route waits.
        val links = PaymentLinks()
        links.receive(widget("scan"))
        assertEquals(emptyList<WidgetRoute>(), links.route(send().apply { invalidateForWalletChange() }))
        assertEquals(WidgetRoute.scan, links.route)
        val saved = send(SendAttempt(payment = arkPayment))
        assertTrue(saved.locked && !saved.loading)
        val toSend = mapOf(WidgetRoute.home to null, WidgetRoute.receive to null, WidgetRoute.scan to WidgetRoute.send, WidgetRoute.send to WidgetRoute.send)
        for (route in WidgetRoute.entries) {
            for ((label, opened) in listOf(
                "unresolved saved payment" to { links.receive(widget(route.name)); links.route(saved) },
                "Send preparing or reviewing" to { links.receive(widget(route.name)); links.route(send(), sendBusy = 1) },
            )) {
                assertEquals("$route, $label", listOfNotNull(toSend.getValue(route)), opened())
                assertNull("$route, $label: used up", links.route)
            }
            // A recurring approval on screen: nothing moves, whatever Send is doing.
            for (send in listOf(send(), saved)) {
                links.receive(widget(route.name))
                assertEquals("$route under an approval", emptyList<WidgetRoute>(), links.route(send, approvals = 1))
                assertNull(links.route)
            }
            // Nothing under way: it goes where it says.
            links.receive(widget(route.name))
            assertEquals(listOf(route), links.route(send()))
        }
        assertFalse("a widget route never shows the payment-link block", links.blocked)
    }

    @Test fun aWidgetRouteIsAppliedOnceAcrossRecreationAndRestore() {
        val ready = send()
        val activity = Robolectric.buildActivity(Host::class.java, widget("send")).setup()
        assertEquals(listOf(WidgetRoute.send), activity.get().links.route(ready))
        activity.recreate()
        assertNull(activity.get().links.route)
        // Warm: held through a fold before it's applied, then once.
        activity.newIntent(widget("receive"))
        activity.recreate()
        assertEquals(listOf(WidgetRoute.receive), activity.get().links.route(ready))
        activity.recreate()
        assertEquals(emptyList<WidgetRoute>(), activity.get().links.route(ready))
        // Process restore and Recents never repeat it.
        val saved = Bundle().also { activity.saveInstanceState(it) }
        assertNull(Robolectric.buildActivity(Host::class.java, widget("send")).setup(saved).get().links.route)
        assertNull(Robolectric.buildActivity(Host::class.java, widget("send").addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).setup().get().links.route)
    }

    /** A recent recipient's shortcut or an assistant's Pay, as [routeIntent] sends it. */
    private fun pay(route: PayRoute) = routeIntent(org.robolectric.RuntimeEnvironment.getApplication(), route.uri())
    private fun PaymentLinks.pay(send: SendController, reviews: Int = 0): List<PayRoute> =
        mutableListOf<PayRoute>().also { opened -> deliverPay(send, mutableIntStateOf(reviews)) { opened += it } }

    @Test fun aPayRouteCarriesAnyRecipientAndIsNeverAWidgetRouteOrLink() {
        val request = "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?amount=0.0001&ark=tark1x+y"
        for (route in listOf(PayRoute("sam@noahwallet.com", 21_000), PayRoute(request), PayRoute("lnbcrt1u1p5abc", null))) {
            val links = PaymentLinks()
            links.receive(pay(route))
            assertEquals(route, links.pay); assertNull(links.route); assertNull(links.pending)
            assertEquals(listOf(route), links.pay(send()))
            assertNull("used up", links.pay)
        }
        assertEquals("com.noahwallet.regtest://pay?to=sam%40noahwallet.com&amount=21000", PayRoute("sam@noahwallet.com", 21_000).uri().toString())
        // Another variant, no recipient, a widget's host or another action stays out; a bad amount is dropped, not the route.
        val links = PaymentLinks()
        for (other in listOf(view("com.noahwallet.mainnet://pay?to=sam%40noahwallet.com"), view("com.noahwallet.regtest://pay?amount=5"),
            view("com.noahwallet.regtest://pay?to=%20"), view("com.noahwallet.regtest://widget/pay?to=sam%40noahwallet.com"),
            Intent(Intent.ACTION_MAIN, Uri.parse("com.noahwallet.regtest://pay?to=sam%40noahwallet.com"))))
            links.receive(other)
        assertNull(links.pay); assertNull(links.route); assertNull(links.pending)
        for (amount in listOf("0", "-5", "lots")) {
            links.receive(view("com.noahwallet.regtest://pay?to=sam%40noahwallet.com&amount=$amount"))
            assertEquals(amount, PayRoute("sam@noahwallet.com"), links.pay)
        }
    }

    /** Gated like a payment link (deep-links.md): held through App lock, dropped behind a gate, blocked by a payment or review. */
    @Test fun aPayRouteIsGatedLikeALink() {
        val route = PayRoute("sam@noahwallet.com", 21_000)
        val held = PaymentLinks()
        held.receive(pay(route))
        assertEquals(LinkStep.wait, linkStep(LaunchRoute.app, true, false, wallet, false, false))
        assertEquals(route, held.pay)
        assertEquals(listOf(route), held.pay(send()))
        val ignored = PaymentLinks()
        ignored.receive(pay(route))
        if (linkStep(LaunchRoute.onboarding, true, false, LaunchState.onboarding, false, false) == LinkStep.ignore) ignored.drop()
        assertNull(ignored.pay)
        // Send still reading its saved payment: it waits. A payment in flight or a review on screen: blocked, never applied.
        val links = PaymentLinks()
        links.receive(pay(route))
        assertEquals(emptyList<PayRoute>(), links.pay(send().apply { invalidateForWalletChange() }))
        assertEquals(route, links.pay)
        assertEquals(emptyList<PayRoute>(), links.pay(send(SendAttempt(payment = arkPayment))))
        assertTrue(links.blocked); assertNull(links.pay)
        links.blocked = false; links.receive(pay(route))
        assertEquals(emptyList<PayRoute>(), links.pay(send(), reviews = 1))
        assertTrue(links.blocked); assertNull(links.pay)
    }

    @Test fun aPayRouteOpensAsAWidgetTapDoes() {
        val intent = pay(PayRoute("sam@noahwallet.com"))
        assertEquals("com.noahwallet.MainActivity", intent.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP, intent.flags)
        // Applied once across recreation, never again from Recents or a restore.
        val ready = send()
        val activity = Robolectric.buildActivity(Host::class.java, intent).setup()
        activity.recreate()
        assertEquals(listOf(PayRoute("sam@noahwallet.com")), activity.get().links.pay(ready))
        activity.recreate()
        assertNull(activity.get().links.pay)
        assertNull(Robolectric.buildActivity(Host::class.java, Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)).setup().get().links.pay)
    }
}
