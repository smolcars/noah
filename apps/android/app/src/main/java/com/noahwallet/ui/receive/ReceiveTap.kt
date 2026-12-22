package com.noahwallet.ui.receive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.nfc.NfcAdapter
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noahwallet.send.PaymentEncoding
import com.noahwallet.services.nfc.PaymentTag
import com.noahwallet.services.wallet.ReceiveRequest
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.StyledQRModel
import com.noahwallet.ui.home.rememberElapsed
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.onboarding.rememberHaptics
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Offers [request] (null for none) as an NFC tag while this screen is in front, until its invoice expires.
 * Behind App lock Receive stays composed, so its request is withheld while [locked].
 * True while a tap would read it.
 */
@Composable
internal fun rememberPaymentTag(request: ReceiveRequest?, locked: () -> Boolean): Boolean {
    val activity = LocalActivity.current ?: return false
    val uri = rememberUnexpired(request.takeIf { !locked() })?.let { ReceiveFormats.payload(ReceiveFormat.request, it, null) }
    var offered by remember { mutableStateOf(false) }
    // Both effects ask [locked] again: the app locks as it stops, and resumes before this recomposes.
    // Apart from the registration below, which an edited amount leaves in place.
    LifecycleResumeEffect(uri) {
        PaymentTag.uri = uri.takeIf { !locked() }
        onPauseOrDispose { PaymentTag.uri = null }
    }
    LifecycleResumeEffect(uri != null, rememberNfcOn(activity)) {
        offered = uri != null && !locked() && PaymentTag.offer(activity)
        onPauseOrDispose {
            if (offered) PaymentTag.withdraw(activity)
            offered = false
        }
    }
    return offered
}

/** Whether NFC is on, as it's switched: Quick Settings does that without pausing the screen. */
@Composable
internal fun rememberNfcOn(context: Context): Boolean {
    fun on() = runCatching { NfcAdapter.getDefaultAdapter(context)?.isEnabled }.getOrNull() == true
    var on by remember { mutableStateOf(on()) }
    DisposableEffect(context) {
        val switched = object : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) { on = on() } }
        // Exported because the NFC service isn't the system user; only the system can send this broadcast.
        ContextCompat.registerReceiver(context, switched, IntentFilter(NfcAdapter.ACTION_ADAPTER_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(switched) }
    }
    return on
}

/** [request] until its invoice expires. */
@Composable
private fun rememberUnexpired(request: ReceiveRequest?): ReceiveRequest? {
    val expires = remember(request) { request?.lightningInvoice?.let(PaymentEncoding::invoice)?.expires ?: Long.MAX_VALUE }
    fun live() = System.currentTimeMillis() / 1_000 < expires
    var unexpired by remember(request) { mutableStateOf(live()) }
    LaunchedEffect(request) {
        while (unexpired && expires < Long.MAX_VALUE) { delay(1_000); unexpired = live() }
    }
    return request.takeIf { unexpired }
}

/** The request crossing to the payer's phone: its QR's dots leave over the card's top edge, then the code draws back in. */
internal object ReceiveTap {
    const val OUT = 1_400L
    const val END = 2_000L

    /** How far a dot in row [y] (0 to 1) has travelled [t] ms in: the rows nearest the payer leave first. */
    fun travel(y: Float, stray: Float, t: Long): Float = ((t - 600 * y - 150 * stray) / 650f).coerceIn(0f, 1f)

    /** A dot's scale as the code draws back in from its centre; [r] is its distance from there (0 to 1). */
    fun back(r: Float, t: Long): Float = ((t - OUT - 350 * r) / 250f).coerceIn(0f, 1f)
}

/**
 * Milliseconds into the crossing that a read at [tappedAt] started, or null when none is playing: under Reduce Motion,
 * and once the payment's own [arrival] takes the card.
 * A light buzz marks the read itself, not a card that appears after it.
 */
@Composable
internal fun rememberCrossing(tappedAt: Long?, arrival: ReceiveArrival?): Long? {
    val haptics = rememberHaptics()
    LaunchedEffect(tappedAt) { if (tappedAt != null && SystemClock.elapsedRealtime() - tappedAt < 300) haptics.light() }
    return rememberElapsed(tappedAt.takeIf { !LocalReduceMotion.current }, ReceiveTap.END).takeIf { it < ReceiveTap.END && arrival == null }
}

/** [elapsed] ms into the crossing (null for none), the dots of [face]'s QR, which fills this canvas. */
@Composable
internal fun ReceiveTapDots(face: CardFace, elapsed: Long?, modifier: Modifier) {
    val t = elapsed ?: return
    val payload = face.payload?.takeIf { !face.unavailable } ?: return
    val model = remember(payload) { StyledQRModel.encode(payload, ReceiveFormats.correction(payload)) } ?: return
    val dots = remember(model) { (0 until model.size * model.size).map { it / model.size to it % model.size }.filter { (r, c) -> model.dot(r, c) } }
    Canvas(modifier) {
        val m = size.width / model.size
        for ((i, dot) in dots.withIndex()) {
            val from = Offset((dot.second + .5f) * m, (dot.first + .5f) * m)
            val stray = (i * 37 % 101) / 101f
            val p = ReceiveTap.travel(from.y / size.height, stray, t)
            if (p < 1f) {
                val e = p * p * (3 - 2 * p)
                // Drawn in to a narrow stream at the top edge, above which the payer's phone is.
                val x = from.x + (size.width * (.42f + .16f * stray) - from.x) * e
                val y = from.y + (-size.height * .3f - from.y) * e * e
                drawCircle(lerp(NoahTokens.Light.qrInk, NoahTokens.Light.orange, sin(p * PI.toFloat() / 2)), .44f * m, Offset(x, y),
                    alpha = ((1 - p) * 4).coerceAtMost(1f))
            }
            val back = ReceiveTap.back(hypot(from.x - center.x, from.y - center.y) / hypot(center.x, center.y), t)
            if (back > 0f) drawCircle(NoahTokens.Light.qrInk, .44f * m * back, from)
        }
    }
}
