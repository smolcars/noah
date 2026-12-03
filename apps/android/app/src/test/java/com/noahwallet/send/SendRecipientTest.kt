package com.noahwallet.send

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class SendRecipientTest {
    private fun model(scope: CoroutineScope, resolve: suspend (String) -> SendRecipientRoute = { route(it) },
        quote: suspend (SendPayment) -> SendQuote = { FakeSendWallet.quote }, discard: suspend (SendQuote) -> Unit = {}) =
        SendModel(controller(FakeSendWallet(), TestJournal(), scope), "regtest", resolve, quote, discard, scope)
    private fun route(destination: String) =
        SendRecipientRoute(destination, 1000, 10_000_000, 100, "old-ark", "https://example.com/callback".toHttpUrl(), "metadata")
    @Test fun modelRetainsTypedFailureArgumentsForDisplay() = runBlocking {
        val m = model(this)
        m.setRecipient("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa")
        m.acceptRecipient()
        assertEquals(SendDestinationError.NetworkMismatch("regtest", "mainnet"), m.destinationError)
        assertFalse(m.progress.recipientConfirmed)
        m.setRecipient("a@example.com")
        assertNull(m.destinationError)
    }
    @Test fun destinationAssignmentClearsEveryDerivedValueSynchronously() = runBlocking {
        val m = model(this)
        m.setRecipient("a@example.com")
        m.parsed = SendDestination("lnurl", 500.toBigDecimal())
        m.amount = "500"
        m.route = route(m.destination)
        m.comment = "old"
        m.source = SendSource.offchain
        m.setRecipient("b@example.com")
        assertNull(m.route)
        assertNull(m.quote)
        assertNull(m.payment)
        assertNull(m.parsed.destinationType)
        assertNull(m.source)
        assertEquals("", m.amount)
        assertEquals("", m.comment)
        assertFalse(m.showReview)
    }
    @Test fun lateRecipientResultCannotAttachToNewRecipient() = runBlocking {
        val gate = CompletableDeferred<Unit>(); val m = model(this, resolve = { gate.await(); route(it) })
        m.setRecipient("a@example.com")
        val job = launch { m.previewRecipient() }
        yield()
        m.setRecipient("b@example.com")
        gate.complete(Unit)
        job.join()
        assertNull(m.route)
    }
    @Test fun backgroundDuringRecipientResolutionCannotStartPreparation() = runBlocking {
        val gate = CompletableDeferred<Unit>(); var quotes = 0
        val m = model(this, resolve = { gate.await(); route(it) }, quote = { quotes++; chainQuote })
        m.amount = "1000"; m.arkBalance = 10000; m.setRecipient("a@example.com")
        val job = launch { m.acceptRecipient() }; yield(); m.discardReview(); gate.complete(Unit); job.join()
        assertEquals(0, quotes); assertNull(m.quote); assertFalse(m.showReview)
    }
    @Test fun nonLnurlCannotReusePreviouslyResolvedArkRoute() = runBlocking {
        var reviewed: SendPayment? = null
        val m = model(this, quote = { reviewed = it; FakeSendWallet.quote }); m.amount = "1000"; m.arkBalance = 10000
        m.setRecipient("a@example.com"); m.route = route(m.destination); m.parsed = SendDestination("lnurl")
        m.setRecipient("tark1pwh9vsmezqqpjy9akejayl2vvcse6he97rn40g84xrlvrlnhayuuyefrp9nse2yspqqkm2rpd")
        m.parsed = SendDestination("ark"); m.route = route("a@example.com"); m.progress = m.progress.copy(selectedRail = SendRail.ark)
        m.review(); assertEquals(m.destination, reviewed!!.destination); assertEquals("ark", reviewed.method)
    }
    @Test fun exitBackgroundRecipientResetAndCancellationDiscardLatePreparation() = runBlocking {
        for (reason in listOf("exit", "background", "recipient", "reset", "cancel")) {
            val entered = CompletableDeferred<Unit>(); val gate = CompletableDeferred<Unit>(); val discarded = mutableListOf<SendQuote>()
            val m = model(this, quote = { withContext(NonCancellable) { entered.complete(Unit); gate.await(); chainQuote } }, discard = { discarded.add(it) })
            m.amount = "1000"
            m.setRecipient("recipient")
            m.parsed = SendDestination("onchain")
            m.source = SendSource.onchain
            m.progress = m.progress.copy(selectedRail = SendRail.onchain)
            val job = launch { m.review() }; entered.await()
            when (reason) { "recipient" -> m.setRecipient("new"); "reset" -> m.reset(); "cancel" -> job.cancel(); else -> m.discardReview() }
            gate.complete(Unit); job.join()
            // withContext's prompt cancellation may drop a fake's result; live session owns that cleanup.
            if (reason != "cancel") assertEquals(listOf(chainQuote), discarded)
            assertNull(m.quote); assertNull(m.payment); assertFalse(m.showReview); assertFalse(m.busy); assertNull(m.error)
        }
    }
    @Test fun reviewingAnotherRailDropsThePreviousPayment() = runBlocking {
        val gate = CompletableDeferred<Unit>(); var calls = 0
        val m = model(this, quote = { calls++; gate.takeIf { calls > 1 }?.await(); FakeSendWallet.quote }); m.amount = "1000"; m.arkBalance = 10000
        m.setRecipient("bitcoin:bcrt1qaddr?lightning=lnbcrt1invoice")
        m.parsed = SendDestination("bip321", bip321 = mapOf("onchainAddress" to "bcrt1qaddr", "lightningInvoice" to "lnbcrt1invoice"))
        m.progress = m.progress.copy(selectedRail = SendRail.lightning); m.review(); assertEquals("lightning", m.payment!!.method)
        m.source = SendSource.offchain; m.progress = m.progress.copy(selectedRail = SendRail.onchain)
        val job = launch { m.review() }; yield()
        assertNull(m.payment)
        gate.complete(Unit); job.join(); assertEquals("onchain", m.payment!!.method)
    }
    @Test fun stalePreparationErrorDoesNotChangeNewFlow() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val m = model(this, quote = { gate.await(); error("late") })
        m.amount = "1000"
        m.setRecipient("recipient")
        m.parsed = SendDestination("onchain")
        m.source = SendSource.onchain
        m.progress = m.progress.copy(selectedRail = SendRail.onchain)
        val job = launch { m.review() }; yield(); m.reset(); gate.complete(Unit); job.join(); assertNull(m.error); assertEquals(SendStage.amount, m.stage)
    }
    @Test fun maxUsesOnlyConfirmedSourceBalance() = runBlocking {
        val m = model(this); m.maxSend(); m.source = SendSource.onchain; m.onchainBalance = 0
        assertFalse(SendSource.onchain in m.sources); m.continueStage(); assertFalse(m.progress.sourceConfirmed)
        m.onchainBalance = 2000; assertTrue(SendSource.onchain in m.sources)
    }
    @Test fun repeatPrefillHasNoTrustedRouteAndMustRevalidate() = runBlocking {
        val m = model(this); m.prefill(com.noahwallet.history.RepeatPayment("alice@example.com", "note", "SATS", "1000", 1000), "USD")
        assertEquals(SendStage.recipient, m.stage); assertNull(m.route); assertNull(m.quote); assertFalse(m.progress.recipientConfirmed)
    }
    /** A `bark` payment option (lnurl/luds#303) offers Ark, and Review pays the address its callback returns. */
    @Test fun paymentOptionAsksTheCallbackForTheArkAddress() = runBlocking {
        var reviewed: SendPayment? = null
        val asked = mutableListOf<SendArkRail>()
        val m = SendModel(controller(FakeSendWallet(), TestJournal(), this), "regtest",
            { SendRecipientRoute(it, 1000, 10_000_000, 0, null, "https://example.com/callback".toHttpUrl(), "metadata",
                arkOption = SendArkOption("second", 1000, 10_000_000)) },
            { reviewed = it; FakeSendWallet.quote }, {}, this,
            arkDestination = { rail, _, sats, _, _ -> asked += rail; SendArkDestination("tark-from-callback-$sats") })
        m.amount = "1000"; m.arkBalance = 10000
        m.setRecipient("alice@example.com"); m.acceptRecipient()
        assertEquals(listOf(SendRail.ark, SendRail.lightning), m.rails)
        m.progress = m.progress.copy(selectedRail = SendRail.ark); m.review()
        assertEquals(listOf<SendArkRail>(SendArkRail.Option("second")), asked)
        assertEquals("ark", reviewed?.method); assertEquals("tark-from-callback-1000", reviewed?.destination); assertNull(reviewed?.arkReport)
    }
    /** An option that takes a report offers Ark with a note too: its callback gets the note and what To showed, and the payment
     *  keeps the report URL. */
    @Test fun reportingOptionCarriesTheNoteOverArk() = runBlocking {
        var reviewed: SendPayment? = null
        val asked = mutableListOf<Pair<String, Map<String, String>>>()
        val m = SendModel(controller(FakeSendWallet(), TestJournal(), this), "regtest",
            { SendRecipientRoute(it, 1000, 10_000_000, 100, null, "https://example.com/callback".toHttpUrl(), "metadata", mapOf("name" to false),
                SendArkOption("second", 1000, 10_000_000, "vtxo")) },
            { reviewed = it; FakeSendWallet.quote }, {}, this, payerIdentity = { LnurlPayerIdentity("Ada", "ada@noahwallet.io") },
            arkDestination = { _, _, _, comment, payerData -> asked += comment to payerData
                SendArkDestination("tark-reported", "https://example.com/v0/lnurlp/report/token") })
        m.amount = "1000"; m.arkBalance = 10000
        m.setRecipient("alice@example.com"); m.comment = "Lunch"; m.acceptRecipient()
        assertEquals(listOf(SendRail.ark, SendRail.lightning), m.rails); assertFalse(m.noteSendsOverLightning)
        m.progress = m.progress.copy(selectedRail = SendRail.ark); m.review()
        assertEquals(listOf("Lunch" to mapOf("name" to "Ada")), asked)
        assertEquals("ark", reviewed?.method); assertEquals("tark-reported", reviewed?.destination); assertEquals("Lunch", reviewed?.comment)
        assertEquals("https://example.com/v0/lnurlp/report/token", reviewed?.arkReport); assertNull(reviewed?.payerData)
    }
    /** A note takes Ark away when nothing reports the payment, and Send says so; without a note there's nothing to say. */
    @Test fun aNoteThatTakesArkAwayIsNoticed() = runBlocking {
        val m = model(this)
        m.amount = "1000"; m.arkBalance = 10000
        m.setRecipient("alice@example.com"); m.acceptRecipient()
        assertEquals(listOf(SendRail.ark, SendRail.lightning), m.rails); assertFalse(m.noteSendsOverLightning)
        m.comment = "Lunch"
        assertFalse(SendRail.ark in m.rails); assertTrue(m.noteSendsOverLightning)
    }
    @Test fun noteTakingAddressStopsOnToBeforeReview() = runBlocking {
        var reviewed: SendPayment? = null
        val m = model(this, resolve = { SendRecipientRoute(it, 1000, 10_000_000, 10, null, "https://example.com/callback".toHttpUrl(), "metadata") },
            quote = { reviewed = it; FakeSendWallet.quote })
        m.amount = "1000"; m.arkBalance = 10000
        // Scanned or pasted from Amount: To shows the note field instead of going on to Review.
        m.importRecipient("game@example.com", stay = true)
        assertEquals(SendStage.recipient, m.stage); assertFalse(m.progress.recipientConfirmed); assertNull(reviewed)
        assertEquals(10, m.matchingRoute?.commentAllowed)
        m.comment = "Carlos"; m.continueStage()
        // The typed amount still waits for Amount's own Next, as it would have after the paste.
        assertEquals(SendStage.amount, m.stage); assertEquals("1000", m.amount); assertTrue(m.progress.recipientConfirmed); assertNull(reviewed)
        m.continueStage()
        assertEquals("Carlos", reviewed?.comment); assertTrue(m.showReview)
    }
    @Test fun aServicesRefusalIsShownInSteadOfOurGuess() = runBlocking {
        val refused = SendFailure(SendFailure.Reason.refused, "example.com: Please include a comment")
        // Refused while looking the address up: To shows the service's reason, not "check the address".
        val lookup = model(this, resolve = { throw refused }); lookup.arkBalance = 10000
        lookup.recipientFirst(); lookup.setRecipient("alice@example.com"); lookup.continueStage()
        assertEquals(SendStage.recipient, lookup.stage); assertEquals(refused.message, lookup.error)
        // Refused at the callback, when Review asks for the invoice: the same, and nothing is submitted.
        var quotes = 0
        val m = model(this, resolve = { SendRecipientRoute(it, 1000, 10_000_000, 10, null, "https://example.com/callback".toHttpUrl(), null) },
            quote = { quotes++; throw refused })
        m.amount = "1000"; m.arkBalance = 10000
        m.importRecipient("alice@example.com", stay = true); m.continueStage(); m.continueStage()
        assertEquals(1, quotes); assertEquals(refused.message, m.error); assertFalse(m.showReview); assertNull(m.controller.attempt)
        // Anything else that fails a lookup keeps the generic advice.
        val other = model(this, resolve = { throw SendFailure(SendFailure.Reason.invalid) }); other.arkBalance = 10000
        other.recipientFirst(); other.setRecipient("alice@example.com"); other.continueStage()
        assertEquals("Unable to resolve this recipient. Please check the address.", other.error)
    }
    @Test fun lnurlValidatesExactAmountNetworkAndExpiry() {
        val value = invoice()
        assertTrue(runCatching { SendRecipientService.validateInvoice(value, 1000, "regtest") }.isFailure)
        assertTrue(runCatching { SendRecipientService.validateInvoice(value, 1000, "mainnet") }.isFailure) // amountless/expired fixture
        assertNull(SendRecipientService.suggestionQuery("lnbc1anything", "example.com"))
        assertEquals("al", SendRecipientService.suggestionQuery("al", "example.com"))
    }
    @Test fun suggestionsNeverIncludeOwnAddress() {
        assertEquals(listOf("bob@example.com", "carol@example.com"),
            SendRecipientService.withoutOwnAddress(listOf("bob@example.com", "ALICE@Example.com", "carol@example.com"), "alice@example.com"))
        assertEquals(listOf("bob@example.com"), SendRecipientService.withoutOwnAddress(listOf("bob@example.com"), null))
    }
}
