package com.noahwallet.onchain

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.noahwallet.localization.LocalizedContent
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.NoahTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Long localized labels and scaled text on the board review sheet must wrap rather than hide
 * the total leaving the on-chain wallet on a 360 dp screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OnchainReviewLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val quote = OnchainQuote(
        action = OnchainAction.board,
        walletID = "test",
        amount = 94_000,
        fee = 330,
        chainFee = 670,
        confirmed = 100_000,
        automatic = true,
        preparedBoard = BoardPrepared("prep-1", "txid-1", 154, listOf(BoardInput("deposit", 0u))),
    )

    private fun assertTotalVisible(locale: String, fontScale: Float) {
        val app = AppModel(RuntimeEnvironment.getApplication()).apply { setLanguage(locale) }
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                LocalizedContent(locale) {
                    NoahTheme {
                        CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                            OnchainReview(app, quote, onDismiss = {}, confirm = {}, cancelTitle = "No, turn off", cancel = {})
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val total = amountText(app, quote.totalLeaving)
        val node = compose.onNodeWithText(total).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("total width should be positive, got ${layout.size.width}", layout.size.width > 0)
        assertFalse("total amount must not clip or overflow", layout.hasVisualOverflow)
    }

    @Test fun swedishBoardTotalStaysVisibleAtDefaultFontScale() = assertTotalVisible("sv", 1f)

    @Test fun englishBoardTotalStaysVisibleAtLargeFontScale() = assertTotalVisible("en", 1.5f)
}
