package com.noahwallet.ui

import android.app.Application
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.test.platform.app.InstrumentationRegistry
import com.noahwallet.ui.settings.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Device-level recovery phrase clearing and clipboard deadline tests across real lifecycle & recreation. */
class SettingsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private lateinit var model: AppModel
    private var hosts by mutableIntStateOf(0)

    @Before fun model() {
        compose.runOnUiThread {
            model = AppModel(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
            model.walletLock.reset()
        }
    }

    private fun host(page: NavKey) {
        val generation = ++hosts
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                key(generation) { NoahTheme {
                    val stack = rememberNavBackStack(*SettingsRoutes.chain(page).toTypedArray())
                    Box(Modifier.fillMaxSize()) {
                        SettingsHost(model, stack, close = {}, myCode = {}, preview = SettingsPreview(null, null), hold = NavigationHold())
                    }
                } }
            }
        }
        compose.waitForIdle()
    }

    @Test fun phraseWordsAreAbsentUntilShownAndClearOnBackground() {
        host(SettingsDestination.Seed)
        compose.onNodeWithTag("recovery-show").assertExists()
        assertTrue(compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        lateinit var revealed: RevealedPhrase
        compose.activityRule.scenario.onActivity { revealed = ViewModelProvider(it)[RevealedPhrase::class.java] }
        val sample = "sample phrase only never use this example test word copy nothing real".split(' ')
        // Stand-in for a successful authentication in this generation (no real phrase is read).
        compose.runOnUiThread { revealed.show(sample, model.walletLock.generation) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-word-12", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("recovery-copy").assertExists()
        // Leaving Noah (a new lock generation) clears them; Show asks again.
        compose.runOnUiThread { model.walletLock.background() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("recovery-show").assertExists()
        // So does the activity stopping for real.
        compose.runOnUiThread { revealed.show(sample, model.walletLock.generation) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        assertTrue(revealed.words.isEmpty())
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
    }

    @Test fun aCopiedPhraseStillClearsAtItsDeadlineAfterRecreation() {
        val sample = "sample phrase only never use this example test word copy nothing real".split(' ')
        host(SettingsDestination.Seed)
        lateinit var revealed: RevealedPhrase
        compose.activityRule.scenario.onActivity {
            revealed = ViewModelProvider(it)[RevealedPhrase::class.java]
            revealed.show(sample, model.walletLock.generation)
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-copy").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("recovery-copy").performClick()
        compose.waitForIdle()
        val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
        fun ours() = clipboard.primaryClipDescription?.label?.startsWith("noah-recovery-") == true
        val deadline = checkNotNull(revealed.clipDeadline)
        assertTrue(ours())
        compose.activityRule.scenario.recreate()
        hosts--; host(SettingsDestination.Seed)
        assertEquals("a rotation keeps the original deadline", deadline, revealed.clipDeadline)
        assertTrue(ours())
        // Bring the deadline close: the recreated page still clears the clip on it.
        compose.runOnUiThread { revealed.clipDeadline = android.os.SystemClock.elapsedRealtime() + 300 }
        compose.waitUntil(5_000) { !ours() }
        assertNull(revealed.clipDeadline)
    }

    @Test fun recreationKeepsThePageAndTheRevealedPhraseButNeverReShowsIt() {
        val sample = "sample phrase only never use this example test word copy nothing real".split(' ')
        host(SettingsDestination.Seed)
        lateinit var revealed: RevealedPhrase
        compose.activityRule.scenario.onActivity {
            revealed = ViewModelProvider(it)[RevealedPhrase::class.java]
            revealed.show(sample, model.walletLock.generation)
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // With App lock off, FLAG_SECURE is still set while the recovery phrase is shown.
        assertFalse(model.walletLock.enabled)
        assertTrue(model.walletLock.secure)
        compose.activityRule.scenario.onActivity {
            assertTrue((it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        }
        // A fold or rotation recreates the activity: the handoff keeps walletLock.secure on without dropping a frame,
        // and the recreated window re-applies FLAG_SECURE with the words still visible.
        compose.activityRule.scenario.recreate()
        assertTrue("handoff keeps screenshot shield active across recreation", model.walletLock.secure)
        hosts--; host(SettingsDestination.Seed)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(model.walletLock.secure)
        compose.activityRule.scenario.onActivity {
            assertTrue((it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
        }
        // After leaving Noah, a recreation shows the gate, not the words.
        compose.runOnUiThread { model.walletLock.background() }
        compose.activityRule.scenario.recreate()
        host(SettingsDestination.Seed)
        compose.onNodeWithTag("recovery-show").assertExists()
        assertTrue(compose.onAllNodesWithTag("recovery-word-1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
