package com.noahwallet.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PaymentSheetHiddenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun closesWhenHidden(keep: Boolean): Boolean {
        var closed = false
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent { CloseWhenHidden(activity, keep = { keep }) { closed = true } }
        }
        compose.waitForIdle()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED) // stopped: Home, another app, the screen off
        return closed
    }

    @Test fun aHiddenSheetCloses() = assertTrue(closesWhenHidden(keep = false))

    // A payment it submitted, or the unlock prompt over it: closing would cancel the submission or the unlock.
    @Test fun aHiddenSheetStaysWhileItMustKeepItsPlace() = assertFalse(closesWhenHidden(keep = true))
}
