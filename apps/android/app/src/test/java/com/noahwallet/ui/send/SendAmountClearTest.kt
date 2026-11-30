package com.noahwallet.ui.send

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.noahwallet.send.SendStage
import com.noahwallet.ui.NoahTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Amount's Clear drops a recipient chosen first and the typed amount, so Send starts over without going back to To. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp")
class SendAmountClearTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun clearEmptiesAmountAndRecipient() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        CoroutineScope(Dispatchers.Main).launch { model.recipientFirst(); model.setRecipient(SendFixtures.ark); model.continueStage() }
        val backOnAmount = { model.stage == SendStage.amount && model.progress.recipientConfirmed }
        repeat(1_000) { if (!backOnAmount()) shadowOf(Looper.getMainLooper()).idle() }
        assertTrue("back on Amount with the recipient", backOnAmount())
        model.amount = "500"; presentation.typedBefore = 500
        compose.activityRule.scenario.onActivity { it.setContent { NoahTheme { SendPreviewHost(presentation, SendFixtures.env()) } } }

        compose.onNodeWithTag("send-clear").performClick()

        compose.runOnIdle {
            assertEquals("", model.amount)
            assertEquals("", model.destination)
            assertFalse(model.progress.recipientConfirmed)
            assertNull(presentation.typedBefore)
        }
        compose.onNodeWithTag("send-clear").assertIsNotEnabled()
    }
}
