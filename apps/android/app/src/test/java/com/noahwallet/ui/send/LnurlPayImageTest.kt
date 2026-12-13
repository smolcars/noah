package com.noahwallet.ui.send

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.send.SendModel
import com.noahwallet.ui.NoahTheme
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LnurlPayImageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sharedMetadataProducesBoundedSquareThumbnailsOrFallback() {
        for (case in SharedFixtures.load("lnurl-pay-images")) {
            val image = LnurlPayImage.decode(case.input.jsonPrimitive.content)
            val side = case.expected.jsonPrimitive.int
            assertEquals(case.name, side, image?.width ?: 0)
            assertEquals(case.name, side, image?.height ?: 0)
        }
    }

    private suspend fun SendModel.resolveWithPicture() {
        setRecipient("alice@example.com")
        previewRecipient()
        val picture = SharedFixtures.load("lnurl-pay-images").first { it.expected.jsonPrimitive.int > 0 }
        route = requireNotNull(matchingRoute).copy(metadata = picture.input.jsonPrimitive.content)
    }

    @Test fun thePictureBelongsOnlyToTheResolvedRecipient() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        model.recipientFirst()
        runBlocking { model.resolveWithPicture() }
        compose.setContent { NoahTheme { SendPreviewHost(presentation, SendFixtures.env()) } }

        val tag = "send-recipient-image"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("send-enlarge-recipient-image").assertDoesNotExist()
        compose.runOnIdle { model.setRecipient("bob@example.com") }
        compose.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun amountShowsThePictureBetweenToAndTheAddress() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        model.recipientFirst()
        runBlocking { model.resolveWithPicture(); model.continueStage() }
        compose.setContent { NoahTheme { SendPreviewHost(presentation, SendFixtures.env()) } }

        val tag = "send-recipient-image"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val picture = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val to = compose.onNodeWithText("to", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val address = compose.onNodeWithText("alice@example.com", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(to.right <= picture.left && picture.right <= address.left)
        compose.onNodeWithTag("send-amount-recipient").assertContentDescriptionEquals("to alice@example.com")
    }

    @Test fun enlargingThePictureKeepsTheSameReviewWithoutSubmitting() {
        val presentation = SendFixtures.presentation()
        val model = presentation.model
        runBlocking {
            model.amount = "500"
            model.continueStage()
            model.resolveWithPicture()
            model.continueStage()
        }
        val quote = requireNotNull(model.quote)
        compose.setContent { NoahTheme { SendPreviewHost(presentation, SendFixtures.env()) } }

        val enlarge = "send-enlarge-recipient-image"
        compose.waitUntil(5_000) { compose.onAllNodesWithTag(enlarge).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(enlarge).assertIsDisplayed().performClick()
        compose.onNodeWithTag("send-recipient-preview").assertIsDisplayed().assertWidthIsAtLeast(160.dp).performClick()
        compose.onNodeWithTag("send-recipient-preview").assertDoesNotExist()
        compose.onNodeWithTag("send-hold").assertIsDisplayed()
        assertSame(quote, model.quote)
        assertNull(model.controller.attempt)
    }
}
