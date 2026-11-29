package com.noahwallet.ui.receive

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noahwallet.ui.NoahTheme
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.onboarding.OnboardingFrame
import com.noahwallet.ui.onboarding.OnboardingPose
import com.noahwallet.ui.send.assertReachable
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h800dp")
class ReceiveLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(ui: ReceiveUi, fontScale: Float = 1f) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                NoahTheme {
                    CompositionLocalProvider(
                        LocalReduceMotion provides true,
                        LocalDensity provides Density(LocalDensity.current.density, fontScale),
                    ) {
                        Box(Modifier.fillMaxSize().testTag("receive-root")) {
                            OnboardingFrame(null, splitAtWindowCentre = true) { ReceiveContent(ui, ReceiveActions()) }
                        }
                    }
                }
            }
        }
        // Compose once so StyledQR records its start timestamp, then advance past its 2 s reveal window.
        shadowOf(Looper.getMainLooper()).idle()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        compose.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test fun cardSizesScaleForEachWindow() {
        assertEquals(336.dp to 284.dp, receiveCardSizes(OnboardingPose.Compact, 412.dp, 770.dp))
        assertEquals(320.dp to 224.dp, receiveCardSizes(OnboardingPose.Compact, 360.dp, 540.dp))
        assertEquals(280.dp to 228.dp, receiveCardSizes(OnboardingPose.Compact, 320.dp, 700.dp))
        assertEquals(340.dp to 284.dp, receiveCardSizes(OnboardingPose.Wide(420.dp, 420.dp), 840.dp, 800.dp))
        assertEquals(340.dp to 168.dp, receiveCardSizes(OnboardingPose.Wide(420.dp, 420.dp), 840.dp, 380.dp))
        assertEquals(336.dp to 238.dp, receiveCardSizes(OnboardingPose.Tabletop(380.dp, 400.dp), 800.dp, 840.dp))
        assertEquals(336.dp to 284.dp, receiveCardSizes(OnboardingPose.Tabletop(450.dp, 470.dp), 800.dp, 960.dp))
    }

    @Test fun compactContentIsCenteredWithLargerQrAndNoEmptyBlockRowGap() {
        show(ReceiveFixtures.ui("address").copy(listening = false))
        val density = compose.density.density
        val root = compose.onNodeWithTag("receive-root").fetchSemanticsNode().boundsInRoot
        val formats = compose.onNodeWithTag("receive-formats").fetchSemanticsNode().boundsInRoot
        val card = compose.onNodeWithTag("receive-card").fetchSemanticsNode().boundsInRoot
        val qr = compose.onNodeWithTag("receive-qr", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val amount = compose.onNodeWithTag("receive-amount-button").fetchSemanticsNode().boundsInRoot
        // QR and card match the larger 284/336 dp sizing.
        assertEquals(336f, card.width / density, 1f)
        assertEquals(284f, qr.width / density, 1f)
        assertEquals(284f, qr.height / density, 1f)
        // Without an on-chain arrival, ReceiveBlockRow takes no space (gap is phaseLine 34 dp + pills top 18 dp = 52 dp).
        assertEquals(52f, (amount.top - card.bottom) / density, 2f)
        // The card + pills block sits vertically centered between the Ways-to-pay bar and the bottom of the screen.
        val topGap = (card.top - formats.bottom) / density
        val bottomGap = (root.bottom - amount.bottom) / density
        assertEquals("topGap=$topGap bottomGap=$bottomGap", topGap, bottomGap, 2f)
        assertTrue("expected comfortable margin above card, got $topGap", topGap > 80f)
    }

    @Test
    @Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h480dp")
    fun shortWindowAtDoubleTextKeepsActionsReachable() {
        show(ReceiveFixtures.ui("amount").copy(listening = false), fontScale = 2f)
        compose.assertReachable("receive-amount-button")
        compose.assertReachable("receive-share")
    }
}
