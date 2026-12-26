package com.noahwallet.ui.activity

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.noahwallet.ui.NoahTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** A past payment's price arrives after its detail opened: into the line kept for it, and only its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ActivityDetailPriceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Moves Robolectric's still clock with the frames, as in [ActivitySearchTest]: the detail's opening ticks on it. */
    private fun settle() {
        repeat(90) {
            Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame(); ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
        }
        compose.waitForIdle()
    }

    @Test fun thePriceArrivesWithoutMovingAnything() {
        val id = "movement-6"
        var ui by mutableStateOf(ActivityFixtures.ui("everyday").copy(pastPrices = emptyMap()))
        compose.mainClock.autoAdvance = false
        compose.setContent { NoahTheme { ActivityPreviewHost(ui, rememberActivityState().apply { selected = id }) } }
        settle()
        fun top() = compose.onNodeWithText("Details").getUnclippedBoundsInRoot().top
        val before = top()
        // Another payment's price, however late, never shows here; nor does today's.
        compose.runOnUiThread { ui = ui.copy(pastPrices = mapOf("movement-2" to 100_000.0)) }
        settle()
        compose.onNodeWithText("at the time", substring = true).assertDoesNotExist()
        compose.runOnUiThread { ui = ui.copy(pastPrices = ui.pastPrices + (id to 110_500.0)) }
        settle()
        compose.onNodeWithText("$11.05 at the time").assertExists()
        assertEquals(before, top())
    }
}
