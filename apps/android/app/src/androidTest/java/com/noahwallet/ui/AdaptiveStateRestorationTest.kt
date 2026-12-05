package com.noahwallet.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.noahwallet.send.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AdaptiveStateRestorationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun recoverySurfaceIsSecureBeforeAndAfterActivityRecreation() {
        val app = AppModel(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
        val nav = com.noahwallet.ui.settings.SettingsNav(null, {}, {}, {}, {})
        fun mount(activity: ComponentActivity) { activity.setContent { NoahTheme { com.noahwallet.ui.onboarding.OnboardingFrame(null) {
            com.noahwallet.ui.settings.RecoveryPhrasePage(app, nav)
        } } } }
        compose.activityRule.scenario.onActivity(::mount)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0) }
        compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity(::mount)
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0) }
        // No screenshots or semantic dumps: the device may hold its disposable wallet phrase.
    }

    @Test fun restoreInputSurvivesRecreationAndBackground() {
        val app = AppModel(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
        lateinit var presentation: RecoveryPhrasePresentation
        fun mount(activity: ComponentActivity) {
            activity.setContent { NoahTheme { RestoreWalletScreen(app) } }
        }
        compose.activityRule.scenario.onActivity(::mount)
        compose.onNodeWithTag("restore-word-1").assertExists()
        compose.activityRule.scenario.onActivity { activity ->
            fun word(view: android.view.View): RecoveryWordEditText? = when (view) {
                is RecoveryWordEditText -> view
                is android.view.ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { word(view.getChildAt(it)) }
                else -> null
            }
            checkNotNull(word(activity.window.decorView)).setText("layout")
        }
        compose.activityRule.scenario.onActivity { presentation = ViewModelProvider(it)[RecoveryPhrasePresentation::class.java] }
        compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity {
            assertSame(presentation, ViewModelProvider(it)[RecoveryPhrasePresentation::class.java]); mount(it)
        }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("layout", presentation.input.words[0]) }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        assertEquals("layout", presentation.input.words[0])
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.runOnIdle { assertEquals("layout", presentation.input.words[0]) }
        // Only a public synthetic non-phrase input is used; never capture this surface.
    }

    /** The activity's Send presentation, created around [draft] so the screen reviews and submits it. */
    private fun presentation(activity: ComponentActivity, draft: SendModel) = ViewModelProvider(activity, object : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return SendPresentation(draft) as T
        }
    })["send-presentation", SendPresentation::class.java]

    @Test fun actualSendRetainsReviewSubmissionAndReceiptAcrossActivityRecreation() {
        val gate = CompletableDeferred<Unit>()
        val owner = SendIdentity("adaptive-test", "regtest")
        val quote = SendQuote(500, 0, 500, walletIdentity = owner)
        var calls = 0
        val wallet = object : SendWallet {
            override suspend fun identity() = owner
            override suspend fun quote(payment: SendPayment) = quote
            override suspend fun prepare(payment: SendPayment, quote: SendQuote) = SendSnapshot(walletIdentity = owner)
            override suspend fun pay(payment: SendPayment, quote: SendQuote, snapshot: SendSnapshot): SendReceipt {
                calls++; gate.await()
                return SendReceipt(500, proof = SendReceipt.Proof.submitReturnedArkSuccess)
            }
            override suspend fun reconcile(attempt: SendAttempt) = SendResolution.Uncertain
            override suspend fun discard(quote: SendQuote, includingClaimed: Boolean) = Unit
            override suspend fun discardAll() = Unit
        }
        val controller = SendController(SendController.Dependencies(read = { null }, write = {}, reservation = { it(wallet) }))
        val draft = SendModel(controller, "regtest", { error("Not used") }, { quote }, {})
        lateinit var presentation: SendPresentation
        val app = AppModel(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
        compose.activityRule.scenario.onActivity { activity ->
            presentation = presentation(activity, draft)
            activity.setContent { NoahTheme { SendScreen(app) {} } }
        }
        compose.runOnIdle {
            draft.setRecipient("layout-ark-recipient"); draft.amount = "500"; draft.comment = "Retained note"
            draft.parsed = SendDestination("ark"); draft.progress = SendProgress(selectedRail = SendRail.ark)
            // Review is now a step rather than a sheet over any step.
            draft.stage = SendStage.review
        }
        runBlocking(Dispatchers.Main) { draft.review() }
        compose.onNodeWithTag("send-hold").assertIsDisplayed()
        fun recreate(rotate: Boolean = false) = recreate(presentation, app, rotate)
        recreate(rotate = true)
        compose.onNodeWithTag("send-hold").assertIsDisplayed()
        compose.runOnIdle { assertEquals("500", draft.amount); assertEquals("Retained note", draft.comment) }
        // Hold to send for 0.8 s: the same submission the old Confirm button made.
        compose.onNodeWithTag("send-hold").performScrollTo().performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.onRoot().performTouchInput { up() }
        compose.waitUntil { calls == 1 }
        recreate(rotate = true)
        compose.runOnIdle { assertTrue(controller.locked); assertEquals(1, calls) }
        gate.complete(Unit)
        compose.waitUntil { controller.state == SendController.State.succeeded }
        recreate()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Sent", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertEquals(1, calls); assertEquals(500L, controller.attempt?.receipt?.amount) }
    }

    /** Recreates the activity (rotating it, if [rotate]); the same [presentation] must come back. */
    private fun recreate(presentation: SendPresentation, app: AppModel, rotate: Boolean) {
        if (rotate) {
            val previous = compose.activity
            compose.activityRule.scenario.onActivity { activity ->
                activity.requestedOrientation = if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            compose.waitUntil(5_000) { compose.activity !== previous }
        } else compose.activityRule.scenario.recreate()
        compose.activityRule.scenario.onActivity { activity ->
            assertSame(presentation, ViewModelProvider(activity)["send-presentation", SendPresentation::class.java])
            activity.setContent { NoahTheme { SendScreen(app) {} } }
        }
        compose.waitForIdle()
    }
}
