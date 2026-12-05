package com.noahwallet.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.noahwallet.ui.receive.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The rendered Receive card's QR decodes cleanly to a dense payment request payload. */
class ReceiveQRTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun decode(bitmap: Bitmap): String {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))),
            mapOf(DecodeHintType.TRY_HARDER to true, DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE))).text
    }

    @Test fun densePaymentRequestCardDecodesToItsPayload() {
        val shown = ReceiveFixtures.ui("amount").copy(listening = false)
        val payload = checkNotNull(ReceiveFormats.payload(shown.format, shown.request, shown.address))
        compose.mainClock.autoAdvance = false
        compose.setContent { NoahTheme { ReceivePreviewHost(shown) } }
        // The QR draws in on the wall clock (about 1.3 s).
        compose.mainClock.advanceTimeBy(100)
        Thread.sleep(2_000)
        compose.mainClock.advanceTimeBy(500)
        val card = compose.onNodeWithTag("receive-card", useUnmergedTree = true).captureToImage().asAndroidBitmap()
        try { assertEquals(payload, decode(card)) } finally { card.recycle() }
    }
}
