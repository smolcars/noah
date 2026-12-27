package com.noahwallet.send

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.noahwallet.ui.QRFrameDecoder
import com.noahwallet.ui.SharedImageDecoder
import com.noahwallet.ui.keypadInput
import org.junit.Assert.*
import org.junit.Test

class SendScannerTest {
    @Test fun qrIsDecodedAtEveryCameraRotation() {
        val payload = "bitcoin:?amount=0.00001"
        val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
        val bytes = ByteArray(256 * 256) { i -> if (matrix[i % 256, i / 256]) 0 else 255.toByte() }
        for (rotation in listOf(0, 90, 180, 270)) assertEquals(payload, QRFrameDecoder.decode(bytes, 256, 256, rotation))
        assertNull(QRFrameDecoder.decode(ByteArray(16 * 16), 16, 16, 0))
    }
    @Test fun sharedScreenshotsQrIsReadInLightAndDarkMode() {
        val payload = "lightning:lnbcrt1u1pjexample"
        val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 300, 300)
        // A code off-centre in a taller screenshot, dark on light and, as dark mode draws it, light on dark.
        for ((code, page) in listOf(0xFF000000.toInt() to -1, -1 to 0xFF000000.toInt())) {
            val pixels = IntArray(720 * 1280) { page }
            for (y in 0 until 300) for (x in 0 until 300) pixels[(400 + y) * 720 + 200 + x] = if (matrix[x, y]) code else page
            assertEquals(payload, SharedImageDecoder.decode(pixels, 720, 1280))
        }
        assertNull(SharedImageDecoder.decode(IntArray(720 * 1280) { -1 }, 720, 1280))
    }
    @Test fun keypadNeverIntroducesInvalidAmountSyntax() {
        assertEquals("1", keypadInput("0", "1", false)); assertEquals("0.", keypadInput("", ".", true))
        assertEquals("1.2", keypadInput("1.2", ".", true)); assertEquals("", keypadInput("", ".", false))
        assertEquals("10", keypadInput("100", null, false)); assertEquals("100", keypadInput("100", "garbage", false))
    }
}
