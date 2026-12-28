package com.noahwallet.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import com.noahwallet.send.PaymentEncoding
import com.noahwallet.send.SendDestination
import com.noahwallet.send.SendRail
import com.noahwallet.send.SendRecipientRoute
import com.noahwallet.ui.send.SendActions
import com.noahwallet.ui.send.SendFixtures
import com.noahwallet.ui.send.assertReachable
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp")
class PaymentSheetLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @After fun cleanUp() { scope.cancel() }

    private fun mount(presentation: SendPresentation, canDismiss: Boolean = true, fontScale: Float = 1f, covered: Boolean = false,
        close: () -> Unit = {}) = mount(presentation, canDismiss, fontScale, mutableStateOf(covered), close)

    private fun mount(presentation: SendPresentation, canDismiss: Boolean, fontScale: Float, covered: androidx.compose.runtime.State<Boolean>,
        close: () -> Unit) {
        compose.activityRule.scenario.onActivity { it.setContent { NoahTheme {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                PaymentSheetFrame(canDismiss, close) { dismiss ->
                    CompositionLocalProvider(LocalWalletPrivacy provides WalletPrivacy(covered.value)) {
                        WalletModalContent(cover = { Text("Locked") }) {
                            PaymentSheetContent(presentation, SendFixtures.env(), SendActions(), close = { dismiss { true } })
                        }
                    }
                }
            }
        } } }
    }

    @Test fun aDismissWhoseWorkFailsRaisesTheSheetAgainAndKeepsTheWindow() {
        var closed = false; var settled = false
        lateinit var dismiss: SheetDismiss
        compose.activityRule.scenario.onActivity { it.setContent { NoahTheme {
            PaymentSheetFrame(canDismiss = true, close = { closed = true }) { dismiss = it; Text("Result") }
        } } }
        compose.onNodeWithText("Result").assertIsDisplayed()
        compose.runOnIdle { dismiss { settled = true; false } }
        compose.waitUntil(5_000) { settled }
        compose.waitForIdle()
        compose.onNodeWithText("Result").assertIsDisplayed()
        assertFalse(closed)
        compose.runOnIdle { dismiss { true } }
        compose.waitUntil(5_000) { closed }
    }

    @Test fun aRequestWithItsOwnAmountGoesStraightToItsSummaryWithoutAnEditableRecipient() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        var closed = false
        mount(presentation, fontScale = 2f) { closed = true }
        scope.launch { model.importRecipient(SendFixtures.request(amount = 1_000)) }
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        assertEquals(PaymentSheetPhase.review, compose.runOnIdle { model.sheetPhase() })
        // Ark is recommended over on-chain; the method step never shows.
        assertEquals(SendRail.ark, compose.runOnIdle { model.progress.selectedRail })
        compose.onNodeWithTag("payment-sheet-amount").assertDoesNotExist()
        compose.onNodeWithTag("payment-sheet-change-amount").assertDoesNotExist()
        compose.onNodeWithTag("send-recipient-field").assertDoesNotExist()
        compose.assertReachable("send-hold")
        compose.assertReachable("payment-sheet-close")
        compose.onNodeWithTag("payment-sheet-close").performClick()
        compose.waitUntil(5_000) { closed }
    }

    @Test fun aShortLinkFixesTheAmountAndKeepsTheNote() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("${com.noahwallet.BuildConfig.REGTEST_SERVER_URL}/pay/maya/2100") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        compose.onNodeWithTag("payment-sheet-fixed-amount").assertIsDisplayed()
        compose.onNodeWithTag("payment-sheet-note").performTextInput("hello")
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        compose.runOnIdle {
            assertEquals(2100L, model.payment?.amount)
            assertEquals("hello", model.payment?.comment)
        }
    }

    @Test fun aLightningAddressAsksForTheAmountAndItsOptionalNoteThenSummarises() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("lightning:maya@${SendFixtures.domain}") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        compose.onNodeWithText("maya").assertIsDisplayed()
        compose.onNodeWithTag("payment-sheet-amount").performTextInput("2100")
        compose.onNodeWithTag("payment-sheet-note").performTextInput("hello chat")
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        compose.runOnIdle {
            assertEquals(2_100L, model.payment?.amount)
            assertEquals("hello chat", model.payment?.comment)
            // A note goes over Lightning: Ark can't carry it.
            assertEquals("lnurl", model.payment?.method)
        }
        compose.assertReachable("send-hold")
        compose.onNodeWithTag("payment-sheet-change-amount").performClick()
        compose.runOnIdle { assertEquals(PaymentSheetPhase.amount, model.sheetPhase()); assertNull(model.quote) }
    }

    /** A presentation whose LNURL-pay endpoint allows only [msat], and a note of [commentAllowed] characters. */
    private fun fixedPresentation(msat: Long, commentAllowed: Int,
        quote: (suspend (com.noahwallet.send.SendPayment) -> com.noahwallet.send.SendQuote)? = null): SendPresentation {
        val wallet = SendFixtures.Wallet()
        val controller = com.noahwallet.send.SendController(com.noahwallet.send.SendController.Dependencies(read = { null }, write = {},
            reservation = { it(wallet) }))
        val model = com.noahwallet.send.SendModel(controller, "regtest", { destination ->
            SendRecipientRoute(destination, msat, msat, commentAllowed, null, okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build(), null)
        }, quote ?: wallet::quote, {})
        model.arkBalance = 152_742; model.onchainBalance = 10_000
        return SendPresentation(model)
    }

    @Test fun aNoteTheEndpointRefusesCanBeAddedAndReviewedAgain() {
        val wallet = SendFixtures.Wallet()
        val presentation = fixedPresentation(10_000, 144) { payment ->
            if (payment.comment.isEmpty()) throw com.noahwallet.send.SendFailure(com.noahwallet.send.SendFailure.Reason.refused, "A note is required")
            wallet.quote(payment)
        }
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("lightning:chat@example.com") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { model.error != null && !model.busy } }
        compose.runOnIdle { assertEquals(PaymentSheetPhase.amount, model.sheetPhase()) }
        compose.onNodeWithText("A note is required").assertIsDisplayed()
        compose.onNodeWithTag("payment-sheet-note").performTextInput("hello chat")
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        compose.runOnIdle { assertEquals("hello chat", model.payment?.comment) }
    }

    @Test fun aFixedAmountWithANoteShowsTheAmountWithoutAKeypadAndAsksOnlyForTheNote() {
        val presentation = fixedPresentation(10_000, 144)
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("lightning:chat@example.com") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        compose.onNodeWithTag("payment-sheet-amount").assertDoesNotExist()
        compose.onNodeWithTag("payment-sheet-fixed-amount").assertIsDisplayed()
        compose.onNodeWithTag("payment-sheet-note").performTextInput("hello chat")
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        compose.runOnIdle { assertEquals(10L, model.payment?.amount); assertEquals("hello chat", model.payment?.comment) }
        compose.onNodeWithTag("payment-sheet-change-amount").assertDoesNotExist()
    }

    @Test fun aNoteIsStillAskedForWhenSendMarksTheFixedAmountNonEditable() {
        val presentation = fixedPresentation(10_000, 144)
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("lightning:chat@example.com") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        // What issue #482's Send-side fix does with a fixed LNURL-pay amount, like an invoice's.
        compose.runOnIdle { model.parsed = model.parsed.copy(amount = java.math.BigDecimal.TEN, isAmountEditable = false) }
        compose.runOnIdle { assertEquals(PaymentSheetPhase.amount, model.sheetPhase()) }
        compose.onNodeWithTag("payment-sheet-note").assertIsDisplayed()
    }

    @Test fun aFixedAmountWithoutANoteGoesStraightToItsSummary() {
        val presentation = fixedPresentation(21_000, 0)
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient("lightning:shop@example.com") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        compose.runOnIdle { assertEquals(21L, model.payment?.amount) }
        compose.onNodeWithTag("payment-sheet-amount").assertDoesNotExist()
        compose.assertReachable("send-hold")
    }

    @Test fun aZeroAmountStaysOnTheAmountWithItsError() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        mount(presentation)
        scope.launch { model.importRecipient(SendFixtures.onchain) }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.amount }
        compose.onNodeWithTag("payment-sheet-review").performClick()
        compose.onNodeWithText("Enter an amount greater than zero.").assertIsDisplayed()
        compose.runOnIdle { assertEquals(PaymentSheetPhase.amount, model.sheetPhase()); assertNull(model.quote) }
    }

    @Test fun anUnreadableRequestOffersOnlyClose() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        var closed = false
        mount(presentation) { closed = true }
        scope.launch { model.importRecipient("lightning:notarequest") }
        compose.waitUntil(5_000) { compose.runOnIdle { model.sheetPhase() } == PaymentSheetPhase.unavailable }
        compose.onNodeWithTag("payment-sheet-retry").assertDoesNotExist()
        compose.onNodeWithText("Close").performClick()
        compose.waitUntil(5_000) { closed }
    }

    @Test fun lockHidesTheSummaryWithoutDiscardingItAndBusyCloseIsDisabled() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        val covered = mutableStateOf(false)
        mount(presentation, false, 1f, covered) { fail("Closed while paying") }
        scope.launch { model.importRecipient(SendFixtures.request(amount = 1_000)) }
        compose.waitUntil(5_000) { compose.runOnIdle { model.showReview } }
        val quote = compose.runOnIdle { model.quote }
        compose.onNodeWithTag("payment-sheet-close").assertIsNotEnabled()
        compose.runOnIdle { covered.value = true }
        compose.onNodeWithTag("send-hold").assertDoesNotExist()
        compose.onNodeWithText("Locked").assertIsDisplayed()
        compose.runOnIdle { covered.value = false }
        compose.assertReachable("send-hold")
        compose.runOnIdle { assertSame(quote, model.quote) }
    }

    @Test fun aSiteAppendingAQueryStillReadsAsItsLnurl() {
        val lnurl = PaymentEncoding.encodeBech32("lnurl", "https://chat.example.com/lnurlp/chat".toByteArray())
        // lnurl-pay chat's Chat button: a random number so each tap is a new link. The link passes through as is; the parser drops it.
        val link = PaymentLinks.destination("lightning:$lnurl?4821")
        assertEquals("lightning:$lnurl?4821", link)
        assertEquals("lnurl", SendDestination.parse(link!!, "regtest").destinationType)
        assertEquals("chat.example.com", PaymentSheetRules.lnurlHost(SendDestination.cleaned(link)))
    }

    @Test fun recipientRules() {
        assertEquals("Chat with the room", PaymentSheetRules.description("""[["text/plain","Chat with the room"],["image/png;base64","AA"]]"""))
        assertNull(PaymentSheetRules.description("not json"))
        val callback = okhttp3.HttpUrl.Builder().scheme("https").host("example.com").build()
        assertEquals(21L, PaymentSheetRules.fixedSats(SendRecipientRoute("x", 21_000, 21_000, 0, null, callback, null)))
        assertEquals(21L, PaymentSheetRules.fixedSats(SendRecipientRoute("x", 20_001, 21_999, 0, null, callback, null)))
        assertNull(PaymentSheetRules.fixedSats(SendRecipientRoute("x", 1_000, 100_000, 0, null, callback, null)))
    }
}
