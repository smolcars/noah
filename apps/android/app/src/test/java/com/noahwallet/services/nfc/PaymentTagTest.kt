package com.noahwallet.services.nfc

import android.nfc.NdefMessage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Reads the tag as a payer's phone does (NFC Forum Type 4 Tag, NDEF detection then read). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PaymentTagTest {
    private val service = Robolectric.buildService(PaymentTagService::class.java).get()
    private val short = "bitcoin:bcrt1qexample?ark=tark1example"
    // An invoice with a full-length note: several reads and a long NDEF record.
    private val long = "bitcoin:bcrt1qexample?amount=0.000021&lightning=lnbcrt21u1${"q".repeat(1_700)}&ark=tark1example"

    private fun send(command: String) = service.processCommandApdu(command.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), null)
    private fun ByteArray.status() = takeLast(2).joinToString("") { "%02X".format(it) }
    private fun ok(command: String) = send(command).also { assertEquals(command, "9000", it.status()) }.dropLast(2).toByteArray()
    private fun ByteArray.number(at: Int) = (this[at].toInt() and 0xFF) * 256 + (this[at + 1].toInt() and 0xFF)

    private fun read(select: String = "00A4040007D276000085010100", between: () -> Unit = {}): String {
        ok(select)
        ok("00A4000C02E103")
        val capabilities = ok("00B000000F")
        assertEquals(15, capabilities.number(0))
        val most = capabilities.number(3)
        ok("00A4000C02" + "%04X".format(capabilities.number(9)))
        val length = ok("00B0000002").number(0)
        assertTrue(length + 2 <= capabilities.number(11))
        between()
        var message = ByteArray(0)
        while (message.size < length) message += ok("00B0%04X%02X".format(message.size + 2, minOf(most, length - message.size)))
        return NdefMessage(message).records.single().toUri().toString()
    }

    @Test fun aPayerReadsTheExactRequest() {
        for (uri in listOf(short, long)) {
            PaymentTag.uri = uri
            assertEquals(uri, read())
            assertEquals(uri, read(select = "00A4040007D2760000850101"))
        }
    }

    @Test fun nothingIsReadOnceTheRequestIsWithdrawn() {
        PaymentTag.uri = short
        read()
        service.onDeactivated(0)
        PaymentTag.uri = null
        assertEquals("6A82", send("00A4040007D276000085010100").status())
        assertEquals("6A82", send("00A4000C02E104").status())
    }

    @Test fun aRequestWithdrawnMidReadStopsThere() {
        PaymentTag.uri = long
        ok("00A4040007D276000085010100"); ok("00A4000C02E104"); ok("00B0000002")
        PaymentTag.uri = null
        assertEquals("6A82", send("00B00002FF").status())
        PaymentTag.uri = short
        assertEquals("a new request needs a new tap", "6A82", send("00B00002FF").status())
    }

    @Test fun aRequestThatChangesMidReadNeverMixes() {
        PaymentTag.uri = long
        assertEquals(long, read { PaymentTag.uri = short })
        assertEquals(short, read())
    }

    @Test fun onlyAWholeReadCountsAsATap() {
        PaymentTag.uri = long
        val before = PaymentTag.lastRead.value
        ok("00A4040007D276000085010100"); ok("00A4000C02E104"); ok("00B0000002"); ok("00B00002FF")
        // The file's last byte alone.
        ok("00B0%04X01".format(NdefMessage(android.nfc.NdefRecord.createUri(long)).toByteArray().size + 1))
        assertEquals(before, PaymentTag.lastRead.value)
        android.os.SystemClock.setCurrentTimeMillis(android.os.SystemClock.uptimeMillis() + 1_000)
        read()
        assertNotEquals(before, PaymentTag.lastRead.value)
    }

    @Test fun badCommandsAreRefused() {
        PaymentTag.uri = short
        assertEquals("6A82", send("00A4040007A0000000031010").status())
        ok("00A4040007D276000085010100")
        assertEquals("no file selected", "6A82", send("00B0000002").status())
        ok("00A4000C02E104")
        assertEquals("past the end", "6B00", send("00B07FFF01").status())
        assertEquals("writing", "6D00", send("00D6000002FFFF").status())
        assertEquals("empty", "6D00", send("").status())
    }

    @org.junit.After fun clear() { PaymentTag.uri = null }
}
