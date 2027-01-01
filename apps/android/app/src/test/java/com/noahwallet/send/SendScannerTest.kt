package com.noahwallet.send

import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.noahwallet.ui.QRFrameDecoder
import com.noahwallet.ui.SharedImageDecoder
import com.noahwallet.ui.keypadInput
import org.junit.Assert.*
import org.junit.Test

class SendScannerTest {
    @Test fun normalAndInvertedQrAreDecodedAtEveryCameraRotation() {
        val payload = "bitcoin:?amount=0.00001"
        val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 256, 256)
        val normal = ByteArray(256 * 256) { i -> if (matrix[i % 256, i / 256]) 16 else 235.toByte() }
        val inverted = ByteArray(normal.size) { i -> normal[i].toInt().inv().toByte() }
        for (rotation in listOf(0, 90, 180, 270)) {
            assertEquals(payload, QRFrameDecoder.decode(normal, 256, 256, rotation))
            assertEquals(payload, QRFrameDecoder.decode(inverted, 256, 256, rotation))
        }
        assertNull(QRFrameDecoder.decode(ByteArray(16 * 16), 16, 16, 0))
    }
    @Test fun sharedScreenshotsQrIsReadInLightAndDarkMode() {
        val payload = "lightning:lnbcrt1u1pjexample"
        val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 300, 300)
        // A code off-centre in a taller screenshot, dark on light and, as dark mode draws it, light on dark.
        val black = 0xFF000000.toInt(); val white = -1
        assertEquals(payload, SharedImageDecoder.decode(screenshot(matrix, code = black, page = white), 720, 1280))
        assertEquals(payload, SharedImageDecoder.decode(screenshot(matrix, code = white, page = black), 720, 1280))
        assertNull(SharedImageDecoder.decode(IntArray(720 * 1280) { white }, 720, 1280))
        // A web QR saved with a transparent background: light modules and the page are transparent black (ARGB 0).
        assertEquals(payload, SharedImageDecoder.decode(screenshot(matrix, code = black, page = 0), 720, 1280))
        // And a light-on-dark one: white modules on transparent black.
        assertEquals(payload, SharedImageDecoder.decode(screenshot(matrix, code = white, page = 0), 720, 1280))
    }

    /** A 720 x 1280 screenshot of [page] colour with [matrix] drawn in [code] colour at (200, 400). */
    private fun screenshot(matrix: com.google.zxing.common.BitMatrix, code: Int, page: Int) = IntArray(720 * 1280) { i ->
        val x = i % 720 - 200; val y = i / 720 - 400
        if (x in 0 until matrix.width && y in 0 until matrix.height && matrix[x, y]) code else page
    }
    @Test fun keypadNeverIntroducesInvalidAmountSyntax() {
        assertEquals("1", keypadInput("0", "1", false)); assertEquals("0.", keypadInput("", ".", true))
        assertEquals("1.2", keypadInput("1.2", ".", true)); assertEquals("", keypadInput("", ".", false))
        assertEquals("10", keypadInput("100", null, false)); assertEquals("100", keypadInput("100", "garbage", false))
    }
}
