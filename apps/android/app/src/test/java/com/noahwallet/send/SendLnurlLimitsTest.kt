package com.noahwallet.send

import com.noahwallet.fixtures.SharedFixtures
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

/** LNURL-pay limits (lnurl-pay-amounts.json): limits leaving one amount lock Amount like an invoice's, a range is checked on Next, and an
 *  amount outside it goes back to Amount with the limit it broke. */
class SendLnurlLimitsTest {
    private val amountLimit = "Enter an amount this recipient accepts."
    private fun route(destination: String, min: Long, max: Long, note: Int = 0) =
        SendRecipientRoute(destination, min, max, note, null, "https://example.com/callback".toHttpUrl(), null)
    private fun model(scope: CoroutineScope, min: Long, max: Long, reviewed: MutableList<SendPayment> = mutableListOf(), note: Int = 0) =
        SendModel(controller(FakeSendWallet(), TestJournal(), scope), "regtest", { route(it, min, max, note) },
            { reviewed.add(it); SendQuote(it.amount, 0, it.amount) }, {}, scope).apply { arkBalance = 500_000 }

    @Test fun toFieldAndPasteUseTheLinkAmountEvenForLimitErrors() = runBlocking {
        val base = "${com.noahwallet.BuildConfig.REGTEST_SERVER_URL}/pay/maya"
        val m = model(this, 1_000_000, 1_500_000)
        m.recipientFirst()
        m.setRecipient("$base/2000")
        m.continueStage()
        assertEquals(false to 1500L, m.brokenLimit)
        m.amount = "2000"
        m.importRecipient(" $base/500\n")
        assertEquals(true to 1000L, m.brokenLimit)
        assertFalse(m.showReview)
        m.setRecipient(" $base/1200\n")
        m.continueStage()
        assertEquals(1200L, m.payment?.amount)
        assertFalse(m.parsed.isAmountEditable)
    }

    @Test fun sharedLimits() {
        for (case in SharedFixtures.load("lnurl-pay-amounts")) {
            val input = case.input.jsonObject; val expected = case.expected.jsonObject
            val route = route("a@example.com", input.getValue("minSendable").jsonPrimitive.long, input.getValue("maxSendable").jsonPrimitive.long)
            val accepted = (expected["accepted"] as? JsonArray)?.let { it[0].jsonPrimitive.long..it[1].jsonPrimitive.long }
            assertEquals(case.name, accepted, route.acceptedSats)
            assertEquals(case.name, expected["min"]?.jsonPrimitive?.longOrNull to expected["max"]?.jsonPrimitive?.longOrNull,
                route.shownLimits(input.getValue("available").jsonPrimitive.long))
        }
    }

    @Test fun aFixedAmountLocksTheKeypadAndReplacesATypedOne() = runBlocking {
        for (typed in listOf("", "700")) {
            val reviewed = mutableListOf<SendPayment>()
            val m = model(this, 21_000_000, 21_000_000, reviewed)
            m.amount = typed
            m.importRecipient("a@example.com", stay = true)
            assertTrue(typed, m.showReview); assertEquals(typed, "21000", m.amount); assertFalse(typed, m.parsed.isAmountEditable)
            assertEquals(typed, listOf(21_000L), reviewed.map { it.amount })
            // A fiat round trip would round the fixed amount, so the currency stays in sats.
            m.btcPrice = 100_000.0; m.toggleCurrency()
            assertEquals(typed, "21000", m.amount); assertFalse(typed, m.useFiat)
        }
    }

    @Test fun aFixedAmountSurvivesToPreviewingItsNote() = runBlocking {
        val m = model(this, 21_000_000, 21_000_000, note = 140)
        m.amount = "700"
        m.importRecipient("a@example.com", stay = true)
        assertEquals(SendStage.recipient, m.stage); assertEquals("21000", m.amount)
        m.previewRecipient()
        assertEquals(21_000L.toBigDecimal(), m.parsed.amount); assertFalse(m.parsed.isAmountEditable)
    }

    @Test fun switchingCurrencyKeepsTheLimitError() = runBlocking {
        val m = model(this, 10_000_000, 1_000_000_000).apply { btcPrice = 100_000.0 }
        m.recipientFirst(); m.setRecipient("a@example.com"); m.continueStage()
        m.amount = "500"; m.continueStage()
        m.toggleCurrency(); m.toggleCurrency()
        assertEquals("500", m.amount); assertEquals(amountLimit, m.error)
    }

    @Test fun aLatePreviewKeepsWhatNextApplied() = runBlocking {
        // To's lookup is still out when Next looks the recipient up itself and fixes its amount; the endpoint answered
        // To's lookup with a range.
        val gate = CompletableDeferred<Unit>(); var lookups = 0
        val m = SendModel(controller(FakeSendWallet(), TestJournal(), this), "regtest", {
            if (++lookups == 1) { gate.await(); route(it, 1000, 100_000_000) } else route(it, 21_000_000, 21_000_000)
        }, { SendQuote(it.amount, 0, it.amount) }, {}, this).apply { arkBalance = 500_000 }
        m.recipientFirst(); m.setRecipient("a@example.com")
        val preview = launch { m.previewRecipient() }
        yield()
        m.continueStage()
        gate.complete(Unit); preview.join()
        assertEquals(21_000L..21_000L, m.matchingRoute?.acceptedSats); assertFalse(m.parsed.isAmountEditable); assertEquals("21000", m.amount)
    }

    @Test fun anAmountTypedFirstOutsideTheLimitsGoesBackToAmount() = runBlocking {
        val reviewed = mutableListOf<SendPayment>()
        val m = model(this, 10_000_000, 100_000_000, reviewed)
        m.amount = "500"; m.continueStage()
        m.setRecipient("a@example.com"); m.continueStage()
        assertEquals(SendStage.amount, m.stage); assertTrue(m.progress.recipientConfirmed); assertFalse(m.progress.amountConfirmed)
        assertEquals("500", m.amount); assertEquals(amountLimit, m.error); assertEquals(true to 10_000L, m.brokenLimit); assertTrue(reviewed.isEmpty())
        // Above the maximum too; a valid amount clears the error as it's typed.
        m.amount = "200000"
        assertEquals(amountLimit, m.error); assertEquals(false to 100_000L, m.brokenLimit)
        m.amount = "20000"
        assertNull(m.error); assertNull(m.brokenLimit)
        m.continueStage()
        assertTrue(m.showReview); assertEquals(listOf(20_000L), reviewed.map { it.amount })
    }

    @Test fun amountsNextChecksTheLimitsRecipientFirst() = runBlocking {
        val m = model(this, 10_000_000, 100_000_000)
        m.recipientFirst(); m.setRecipient("a@example.com"); m.continueStage()
        assertEquals(SendStage.amount, m.stage); assertTrue(m.parsed.isAmountEditable)
        m.amount = "5"; m.continueStage()
        assertEquals(SendStage.amount, m.stage); assertEquals(amountLimit, m.error); assertFalse(m.progress.amountConfirmed)
    }

    @Test fun aFractionOfASatoshiCannotBePaid() = runBlocking {
        val m = model(this, 1500, 1500)
        m.recipientFirst(); m.setRecipient("a@example.com"); m.continueStage()
        assertEquals(SendStage.recipient, m.stage); assertFalse(m.progress.recipientConfirmed)
        assertEquals("This recipient asks for a fraction of a satoshi, which can't be sent.", m.error)
    }

    @Test fun reviewSendsAnAmountThatLeftTheLimitsBackToAmount() = runBlocking {
        val reviewed = mutableListOf<SendPayment>()
        val m = model(this, 10_000_000, 100_000_000, reviewed)
        m.setRecipient("a@example.com"); m.parsed = SendDestination("lnurl"); m.route = route("a@example.com", 10_000_000, 100_000_000)
        m.amount = "5"; m.progress = m.progress.copy(amountConfirmed = true, selectedRail = SendRail.lightning)
        m.review()
        assertEquals(SendStage.amount, m.stage); assertFalse(m.progress.amountConfirmed); assertEquals(amountLimit, m.error)
        assertTrue(reviewed.isEmpty()); assertFalse(m.showReview)
    }
}
