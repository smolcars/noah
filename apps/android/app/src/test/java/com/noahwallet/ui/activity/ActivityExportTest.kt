package com.noahwallet.ui.activity

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.noahwallet.ui.NoahTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ActivityExportTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** See ActivitySearchTest.settle. */
    private fun settle(frames: Int = 90) {
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame(); ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
        }
        compose.waitForIdle()
    }

    @Test fun cancelStopsAnExportWhoseFileIsReadyBeforeTheSheetIsGone() =
        assertStopped { compose.onNodeWithText("Cancel").performClick() }

    @Test fun aTapOutsideStopsAnExportWhoseFileIsReadyWhileTheSheetCloses() =
        assertStopped { compose.onNodeWithContentDescription("Close sheet").performSemanticsAction(SemanticsActions.OnClick) }

    @Test fun backStopsAnExportWhoseFileIsReadyWhileTheSheetCloses() =
        assertStopped { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }

    private fun assertStopped(close: () -> Unit) {
        val file = CompletableDeferred<Unit>()
        var shared = false
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NoahTheme {
                ExportSheet(ActivityFixtures.ui("everyday"), rememberActivityState(), ActivityActions(export = { file.await(); shared = true; null })) {}
            }
        }
        settle()
        compose.onNodeWithTag("activity-export-confirm").performClick()
        settle()
        compose.onNodeWithText("Exporting…").assertExists()
        close()
        settle(frames = 4)
        compose.onNodeWithTag("activity-export-sheet").assertExists()
        file.complete(Unit)
        settle()
        assertFalse(shared)
    }
}
