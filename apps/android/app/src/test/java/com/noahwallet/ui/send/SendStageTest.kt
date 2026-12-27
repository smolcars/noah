package com.noahwallet.ui.send

import android.app.Application
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.noahwallet.ui.design.NoahTokens
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SendStageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recipientInitialIsCenteredInFinaleCircle() {
        val motion = SendMotion(SendRoute.lightning, 0).reach(SendMilestone.sent, 0)
        compose.setContent {
            SendStage(motion, elapsed = 60_000, who = SendWho("marcelo@walletofsatoshi.com", "m"), tip = null, confirmedAt = null,
                modifier = Modifier.size(360.dp, 270.dp))
        }
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val k = min(pixels.width / 320f, pixels.height / 230f)
        val cx = (pixels.width - 320f * k) / 2f - 20f * k + 180f * k
        val cy = (pixels.height - 230f * k) / 2f - 10f * k + 118f * k
        val points = glyphPixels(pixels, cx, cy, k)
        assertTrue("Expected initial glyph pixels inside the recipient circle", points.isNotEmpty())
        val glyphCenterX = (points.minOf { it.first } + points.maxOf { it.first }) / 2f
        val glyphCenterY = (points.minOf { it.second } + points.maxOf { it.second }) / 2f
        assertTrue("Initial horizontally off-center: glyphCenterX=$glyphCenterX, circleCenterX=$cx", abs(glyphCenterX - cx) < 6f)
        assertTrue("Initial vertically off-center: glyphCenterY=$glyphCenterY, circleCenterY=$cy", abs(glyphCenterY - cy) < 12f)
    }

    private fun glyphPixels(pixels: PixelMap, cx: Float, cy: Float, k: Float): List<Pair<Int, Int>> {
        val radius = 26f * 1.5f * k
        val checkX = cx + 19f * 1.5f * k
        val checkY = cy - 19f * 1.5f * k
        val checkRadius = 11f * 1.5f * k
        val ink = NoahTokens.Light.foreground
        fun isGlyph(x: Int, y: Int): Boolean =
            hypot(x - cx, y - cy) < radius - 2f && hypot(x - checkX, y - checkY) > checkRadius && isNear(pixels[x, y], ink)
        return (0 until pixels.height).flatMap { y -> (0 until pixels.width).filter { x -> isGlyph(x, y) }.map { x -> x to y } }
    }

    private fun isNear(a: Color, b: Color): Boolean =
        abs(a.red - b.red) < 0.2f && abs(a.green - b.green) < 0.2f && abs(a.blue - b.blue) < 0.2f
}
