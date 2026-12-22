package com.noahwallet.services.nfc

import android.app.Activity
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.tech.Ndef

/**
 * Reads the tags and phones held to this one while Send is in front (docs/native-rewrite/design/send-receive.md, Tap to pay:
 * paying). Android opens nothing for a tag meanwhile, and this phone can't be read as a tag itself.
 */
object TagReader {
    private const val FLAGS = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or
        NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS

    /** Gives [read] what each tag holds, on the main thread; null for one with no message, or that moved away too soon. */
    fun start(activity: Activity, read: (NdefMessage?) -> Unit) {
        // Every call can throw while Android's NFC service restarts; scanning still works then.
        runCatching {
            NfcAdapter.getDefaultAdapter(activity)?.enableReaderMode(activity, { tag ->
                // Android reads the message as it finds the tag, before it calls this.
                val message = runCatching { Ndef.get(tag)?.cachedNdefMessage }.getOrNull()
                activity.runOnUiThread { read(message) }
            }, FLAGS, null)
        }
    }

    fun stop(activity: Activity) { runCatching { NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity) } }
}
