package com.noahwallet.ui.settings

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.horizontalSlide
import com.noahwallet.ui.send.rememberAvatar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsAvatarTest {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalSharedTransitionApi::class)
    @Test
    fun refreshBadgeOverlapsTheAvatarDuringTheSlideToProfile() {
        val profile = mutableStateOf(false)
        compose.setContent {
            SharedTransitionLayout(Modifier.size(128.dp)) {
                CompositionLocalProvider(LocalAppShared provides this) {
                    AnimatedContent(profile.value, transitionSpec = { horizontalSlide(targetState, false) }, label = "page") { entered ->
                        CompositionLocalProvider(LocalEntryScope provides this) {
                            Box(Modifier.fillMaxSize()) {
                                if (entered) ProfilePictureButton("a") {}
                                else SettingsAvatar(60.dp, Modifier.meAvatar(), you = true, initial = "a")
                            }
                        }
                    }
                }
            }
        }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { profile.value = true }
        // Advance Robolectric's clock alongside Compose to pause during the shared transition.
        repeat(6) { advanceFrame() }
        compose.waitForIdle()
        val bounds = compose.onNodeWithTag("profile-picture").fetchSemanticsNode().boundsInRoot
        val diameter = with(compose.density) { bounds.width.toDp() }
        assertTrue("Expected an in-flight avatar, got $bounds", diameter > 60.dp && diameter < 84.dp)
        // Both avatars start at the top left. The badge covers this point inside the circle.
        val inset = (bounds.width * 0.75f).toInt()
        assertEquals(NoahTokens.Light.foreground, compose.onRoot().captureToImage().toPixelMap()[inset, inset])
    }

    private fun advanceFrame() {
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
    }

    private fun bluePicture(): String {
        val png = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.Blue.toArgb())
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
        return Base64.encode(png.toByteArray())
    }

    @Test fun returningScreensShowThePictureOnTheirFirstFrame() {
        val picture = bluePicture()
        val size = mutableStateOf(84)
        compose.setContent {
            CompositionLocalProvider(LocalAccountAvatar provides rememberAvatar(picture)) {
                // Recreate the destination as we pop from Profile to Settings to Home.
                key(size.value) {
                    SettingsAvatar(size.value.dp, Modifier.testTag("account"), you = true, initial = "c")
                }
            }
        }
        val node = compose.onNodeWithTag("account")
        fun centerColor(): Color {
            val pixels = node.captureToImage().toPixelMap()
            return pixels[pixels.width / 2, pixels.height / 2]
        }
        compose.waitUntil(5_000) { centerColor() == Color.Blue }
        compose.mainClock.autoAdvance = false
        for (destination in listOf(60, 30)) {
            compose.runOnIdle { size.value = destination }
            advanceFrame()
            node.assertWidthIsEqualTo(destination.dp)
            assertEquals("First frame at $destination dp", Color.Blue, centerColor())
        }
    }

    @Test fun orangeRingSurvivesPictureLoading() {
        val picture = bluePicture()
        val sizes = listOf(30, 60, 84, 168)
        compose.setContent {
            CompositionLocalProvider(LocalAccountAvatar provides rememberAvatar(picture)) {
                Column {
                    sizes.forEach { SettingsAvatar(it.dp, Modifier.testTag("avatar-$it"), you = true, initial = "a") }
                }
            }
        }
        for (size in sizes) {
            val node = compose.onNodeWithTag("avatar-$size")
            compose.waitUntil(5_000) {
                val pixels = node.captureToImage().toPixelMap()
                pixels[pixels.width / 2, pixels.height / 2] == Color.Blue
            }
            val pixels = node.captureToImage().toPixelMap()
            assertEquals("Ring at $size dp", NoahTokens.Light.orange, pixels[pixels.width / 2, 1])
        }
    }
}
