package com.noahwallet.services.nfc

import android.app.Activity
import android.content.ComponentName
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.nfc.cardemulation.HostApduService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Receive's payment request as an NFC tag, so a payer can tap this phone instead of scanning its QR
 * (docs/native-rewrite/design/send-receive.md, Tap to pay). Registered only while Receive offers it: a tag another
 * app emulates is left alone the rest of the time.
 */
object PaymentTag {
    /** What a tap reads now; null answers "nothing here". */
    @Volatile var uri: String? = null
    private val reads = MutableStateFlow<Long?>(null)

    /** When a payer's phone last read the whole request (elapsedRealtime). */
    val lastRead = reads.asStateFlow()

    /** Offers the tag while [activity] is resumed; false when this phone can't, or its NFC is off. */
    fun offer(activity: Activity): Boolean {
        val adapter = adapter(activity)?.takeIf { it.isEnabled } ?: return false
        val cards = CardEmulation.getInstance(adapter)
        val service = service(activity)
        val offered = cards.registerAidsForService(service, CardEmulation.CATEGORY_OTHER, listOf(Type4Tag.APPLICATION)) &&
            cards.setPreferredService(activity, service)
        // Two phones that both look for tags can read each other, and then the payer never reads the request.
        if (offered && Build.VERSION.SDK_INT >= 35) adapter.setDiscoveryTechnology(activity, NfcAdapter.FLAG_READER_DISABLE, NfcAdapter.FLAG_LISTEN_KEEP)
        if (!offered) withdraw(activity)
        return offered
    }

    /** Takes the tag back; call it while [activity] is still resumed. */
    fun withdraw(activity: Activity) {
        val adapter = adapter(activity) ?: return
        val cards = CardEmulation.getInstance(adapter)
        cards.unsetPreferredService(activity)
        cards.removeAidsForService(service(activity), CardEmulation.CATEGORY_OTHER)
        if (Build.VERSION.SDK_INT >= 35) adapter.resetDiscoveryTechnology(activity)
    }

    internal fun read() { reads.value = SystemClock.elapsedRealtime() }

    private fun adapter(activity: Activity) = NfcAdapter.getDefaultAdapter(activity)
        ?.takeIf { activity.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION) }
    private fun service(activity: Activity) = ComponentName(activity, PaymentTagService::class.java)
}

/** Answers a payer's phone. Android binds it when one selects the tag. */
class PaymentTagService : HostApduService() {
    private var tag: Type4Tag? = null

    override fun processCommandApdu(command: ByteArray, extras: Bundle?): ByteArray {
        if (Type4Tag.selectsApplication(command)) tag = PaymentTag.uri?.let(::Type4Tag)
        val current = tag ?: return Type4Tag.notFound
        val before = current.finished
        // One read per tap, however often the payer's phone goes over it.
        return current.respond(command).also { if (!before && current.finished) PaymentTag.read() }
    }

    override fun onDeactivated(reason: Int) { tag = null }
}
