package com.noahwallet.ui.receive

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.noahwallet.history.HistoryTransaction
import com.noahwallet.services.wallet.ReceiveRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Which payments take a request off offer (docs/native-rewrite/design/send-receive.md, Tap to pay). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReceivePaidTest {
    @get:Rule val rule = createComposeRule()

    // BIP-173's example key.
    private val plain = ReceiveRequest("tark1example", "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4")
    private val payment = HistoryTransaction("onchain-wallet-a", "Onchain", 500, "2026-10-22T10:00:00Z", "incoming", source = "onchain-wallet",
        txid = "a", txHex = "010014751e76e8199196d454941c45d1b3a323f1433bd600", hasConfirmation = true)
    private var rows by mutableStateOf(emptyList<HistoryTransaction>())
    private var loaded by mutableStateOf(true)
    private var request by mutableStateOf(plain)
    private var paid: Boolean? = null

    private fun paid(change: () -> Unit): Boolean? { change(); rule.waitForIdle(); return paid }

    @Test fun anArkOrLightningPaymentSettlesItsOwnRequest() {
        rule.setContent { paid = rememberPaid(rows, loaded, request) }
        val invoice = plain.copy(amountSat = 500, lightningInvoice = "first", paymentHash = "c0ffee")
        fun received(on: String, method: String, metadata: String? = null, status: String = "successful") = listOf(HistoryTransaction("bark-1",
            "Received", 500, "2026-10-22T10:00:00Z", "incoming", receivedOn = listOf(HistoryTransaction.Destination(on, 500, method)),
            movementStatus = status, metadataJson = metadata))
        assertEquals("Ark", true, paid { rows = received("tark1example", "ark") })
        assertEquals("another Ark address", false, paid { rows = received("tark1other", "ark") })
        assertEquals("Lightning", true, paid { request = invoice; rows = received("first", "invoice", """{"payment_hash":"c0ffee"}""") })
        assertEquals("another invoice", false, paid { rows = received("other", "invoice", """{"payment_hash":"beef"}""") })
        assertEquals("not complete", false, paid { rows = received("first", "invoice", """{"payment_hash":"c0ffee"}""", "pending") })
    }

    @Test fun aPaidAmountStaysPaidThroughRestorationAndANewOneIsDue() {
        val screen = StateRestorationTester(rule)
        screen.setContent { paid = rememberPaid(rows, loaded, request) }
        assertEquals("no amount", false, paid {})
        assertEquals(false, paid { request = plain.copy(amountSat = 500, lightningInvoice = "first") })
        assertEquals(true, paid { rows = listOf(payment) })

        rows = emptyList(); loaded = false
        screen.emulateSavedInstanceStateRestore()
        assertEquals("restored before its history", true, paid {})
        assertEquals("restored with its history", true, paid { rows = listOf(payment); loaded = true })

        assertEquals("a new amount on the same address", false, paid { request = plain.copy(amountSat = 700, lightningInvoice = "second") })
        rows = emptyList(); loaded = false
        screen.emulateSavedInstanceStateRestore()
        assertEquals("the new amount, restored", false, paid { rows = listOf(payment); loaded = true })
    }
}
