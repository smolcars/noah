package com.noahwallet.ui.send

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.send.*
import com.noahwallet.ui.PaymentLinks
import com.noahwallet.ui.SendPresentation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tap to pay: what a tag's records mean to Send, and when Send takes a tap. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SendTapTest {
    private val request = "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?amount=0.000021"
    private val open = "bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22"

    @Before fun main() = Dispatchers.setMain(StandardTestDispatcher())
    @After fun reset() = Dispatchers.resetMain()

    private suspend fun TestScope.presentation(quote: suspend () -> SendQuote = { FakeSendWallet.quote }): SendPresentation {
        val sends = controller(FakeSendWallet(), TestJournal(), backgroundScope).also { it.reloadForWalletChange() }
        return SendPresentation(SendModel(sends, "regtest", { error("no lookup") }, { quote() }, {}).apply { arkBalance = 50_000; onchainBalance = 50_000 })
    }

    @Test fun readsTheSharedRecordFixtures() {
        val cases = SharedFixtures.load("nfc-records")
        assertEquals(13, cases.size)
        for (case in cases) {
            val records = case.input.jsonObject.getValue("records").jsonArray.map { it.jsonObject }.map { record ->
                fun field(name: String) = record.getValue(name).jsonPrimitive
                NdefRecord(field("tnf").int.toShort(), field("type").content.toByteArray(), ByteArray(0),
                    field("payload").content.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            }
            assertEquals(case.name, case.expected.jsonObject.getValue("request").jsonPrimitive.contentOrNull,
                NdefMessage(records.toTypedArray()).paymentRequest())
        }
    }

    @Test fun aTagReadOutsideSendIsHeldLikeALink() {
        val links = PaymentLinks()
        links.receive(Intent(NfcAdapter.ACTION_NDEF_DISCOVERED, Uri.parse(request)))
        assertEquals(request, links.pending)
    }

    @Test fun aTapShowsTheShortLinksFixedAmount() = runTest {
        val send = presentation()
        send.tapped("${com.noahwallet.BuildConfig.REGTEST_SERVER_URL}/pay/maya/600", reduceMotion = false)
        assertEquals(600L, send.tap?.sats)
        advanceUntilIdle()
    }

    @Test fun aTapShowsTheRequestThenTheStepItLedTo() = runTest {
        val send = presentation()
        send.tapped(request, reduceMotion = false)
        assertEquals(2_100L, send.tap?.sats)
        runCurrent()
        assertEquals(2_100L, send.model.sats)
        assertNotNull("the dots are still forming the amount", send.tap)
        advanceUntilIdle()
        assertNull(send.tap)
        assertNotEquals(SendStage.amount, send.model.stage)
        assertFalse("a tap never pays", send.model.controller.locked)
    }

    @Test fun aTapNeverReplacesAPaymentBeingPrepared() = runTest {
        val quote = CompletableDeferred<SendQuote>()
        val send = presentation { quote.await() }
        send.tapped(request, reduceMotion = true)
        runCurrent()
        val before = send.model.destination
        send.tapped("bitcoin:bcrt1qother", reduceMotion = true)
        runCurrent()
        assertEquals(before, send.model.destination)
        quote.cancel()
    }

    @Test fun aPhoneStillTouchingIsntReadTwice() = runTest {
        val send = presentation()
        send.tapped(open, reduceMotion = true)
        advanceUntilIdle()
        assertTrue(send.model.progress.recipientConfirmed)
        send.model.amount = "500"
        send.tapped(open, reduceMotion = true)
        assertNull(send.tap)
        assertEquals("500", send.model.amount)
    }

    @Test fun onlyTheTapScreenMentionsATagWithoutARequest() = runTest {
        val send = presentation()
        send.tapped(null, reduceMotion = true)
        assertNull(send.tap)
        send.startTap()
        send.tapped(null, reduceMotion = true)
        assertEquals(1, send.tap?.misses)
        send.stopTap()
        assertNull(send.tap)
    }
}
