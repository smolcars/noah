package com.noahwallet.ui

import android.app.Application
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.noahwallet.send.*
import com.noahwallet.ui.send.SendMilestone
import com.noahwallet.ui.send.SendMotion
import com.noahwallet.ui.send.SendRoute
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PaymentSheetSuccessTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @After fun cleanUp() { scope.cancel() }

    private fun presentation(send: SendController, owned: Boolean) = SendPresentation(SendModel(send, "regtest",
        { error("unused") }, { FakeSendWallet.quote }, {})).apply {
        // The success animation has already finished; no wall-clock wait is necessary in these tests.
        if (owned) {
            motion = SendMotion(SendRoute.ark, SystemClock.elapsedRealtime() - 20_000).reach(SendMilestone.sent, 0)
            submittedAttemptAt = send.attempt?.startedAt
        }
    }

    private fun mount(presentation: SendPresentation, close: () -> Unit) {
        // The sheet's dismiss without its animation: settle, then close if that agrees.
        val dismiss: SheetDismiss = { settle -> scope.launch { if (settle()) close() } }
        compose.activityRule.scenario.onActivity { it.setContent { NoahTheme { PaymentSheetSuccess(presentation, dismiss) } } }
        compose.waitForIdle()
    }

    @Test fun theCloseWaitsForTheStageToShowTheResult() {
        // Lightning reported sent at 1 s: its finale starts at 4.4 s, so the success shows 3.4 s later, and not again after.
        val lightning = SendMotion(SendRoute.lightning, 0).reach(SendMilestone.sent, 1_000)
        assertEquals(3_400L, PaymentSheetRules.untilResult(lightning, 1_000, reduceMotion = false))
        assertEquals(0L, PaymentSheetRules.untilResult(lightning, 5_000, reduceMotion = false))
        // The picture never runs ahead of the wallet: sent first reported at 6 s starts the lock then, so the finale is 3.25 s on.
        val slow = SendMotion(SendRoute.lightning, 0).reach(SendMilestone.sent, 6_000)
        assertEquals(3_250L, PaymentSheetRules.untilResult(slow, 6_000, reduceMotion = false))
        // Ark lands sooner.
        assertEquals(2_750L, PaymentSheetRules.untilResult(SendMotion(SendRoute.ark, 0).reach(SendMilestone.sent, 0), 0, reduceMotion = false))
    }

    @Test fun ownedSuccessAcknowledgesTheJournalAndClosesOnce() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        var closed = 0
        mount(presentation(send, owned = true)) { closed++ }
        compose.waitUntil(5_000) { closed == 1 }
        assertNull(journal.attempt); assertFalse(send.locked)
        compose.waitForIdle(); assertEquals(1, closed)
    }

    @Test fun anExistingSuccessDoesNotCloseOrAcknowledge() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        mount(presentation(send, owned = false)) { fail("An unrelated payment closed the sheet") }
        assertNotNull(journal.attempt); assertTrue(send.locked)
    }

    @Test fun anotherWindowsSuccessDoesNotCloseAnOldPresentation() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        val presentation = presentation(send, owned = true).apply { submittedAttemptAt = send.attempt!!.startedAt - 1 }
        mount(presentation) { fail("Another window's payment closed this sheet") }
        assertNotNull(journal.attempt); assertTrue(send.locked)
    }

    @Test fun journalFailureKeepsTheResultVisible() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        journal.fail = true
        mount(presentation(send, owned = true)) { fail("Journal failure closed the sheet") }
        compose.waitUntil(5_000) { send.message == "Unable to save payment status." }
        assertNotNull(journal.attempt); assertTrue(send.locked)
    }

    private fun closeWithoutDone(presentation: SendPresentation) {
        var closed = false
        compose.activityRule.scenario.onActivity { it.setContent { NoahTheme {
            PaymentSheetFrame(canDismiss = true, close = { closed = true }) { ClosingClearsOwnResult(presentation); Text("Result") }
        } } }
        compose.onNodeWithTag("payment-sheet-close").performClick()
        compose.waitUntil(5_000) { closed }
    }

    @Test fun closingOnItsOwnResultClearsItSoLaterLinksAreNotHeld() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        closeWithoutDone(presentation(send, owned = true))
        assertNull(journal.attempt); assertFalse(send.locked)
    }

    @Test fun closingLeavesAnotherWindowsResult() = runBlocking {
        val journal = TestJournal(); val send = controller(FakeSendWallet(), journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        closeWithoutDone(presentation(send, owned = false))
        assertNotNull(journal.attempt); assertTrue(send.locked)
    }

    @Test fun uncertainPaymentNeverClosesEvenWithAnOldSuccessAnimation() = runBlocking {
        val journal = TestJournal()
        val wallet = FakeSendWallet().apply { payBlock = { throw IllegalStateException("unknown") } }
        val send = controller(wallet, journal, scope)
        send.submit(arkPayment, FakeSendWallet.quote)!!.await()
        assertEquals(SendController.State.uncertain, send.state)
        mount(presentation(send, owned = true)) { fail("Uncertain payment closed the sheet") }
        assertNotNull(journal.attempt); assertTrue(send.locked)
    }
}
