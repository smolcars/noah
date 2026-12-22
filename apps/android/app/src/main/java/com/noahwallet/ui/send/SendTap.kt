package com.noahwallet.ui.send

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.noahwallet.localization.tr
import com.noahwallet.services.nfc.TagReader
import com.noahwallet.ui.PaymentLinks
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.onboarding.rememberHaptics
import com.noahwallet.ui.receive.rememberNfcOn
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

/**
 * Tap to pay on screen: waiting for their phone until [readAt] (elapsedRealtime), then their request arriving with its own [sats].
 * [misses] counts the tags read without one.
 */
data class SendTap(val readAt: Long? = null, val sats: Long? = null, val misses: Int = 0)

/** Seconds after the read. iOS's `SendTapMotion` matches. */
internal object SendTapMotion {
    const val POUR = .2f
    const val SPREAD = .7f
    const val TRAVEL = .8f
    const val AMOUNT = 1.5f
    const val AMOUNT_FADE = .2f

    /** When the screen may start to leave, the last dots gone. */
    fun millis(reduceMotion: Boolean) = if (reduceMotion) 700L else 1_750L
    fun part(value: Float, from: Float, length: Float) = ((value - from) / length).coerceIn(0f, 1f)
    /** A fixed pseudo-random value in 0..<1 for each dot. */
    fun noise(index: Int, salt: Int): Float {
        val value = sin(index * 127.1 + salt * 311.7) * 43_758.5453
        return (value - floor(value)).toFloat()
    }
}

/** The first record that is a payment request: a link Noah opens, or text that is one. Send parses it as it parses a scan. */
internal fun NdefMessage.paymentRequest(): String? = records.firstNotNullOfOrNull { record ->
    record.text()?.let { PaymentLinks.request(it) } ?: record.toUri()?.toString()?.let(PaymentLinks::destination)
}

/** A well-known Text record's words: a status byte (UTF-16 flag, language length), the language, the text. */
private fun NdefRecord.text(): String? {
    if (tnf != NdefRecord.TNF_WELL_KNOWN || !type.contentEquals(NdefRecord.RTD_TEXT) || payload.isEmpty()) return null
    val status = payload[0].toInt()
    val start = 1 + (status and 0x3F)
    if (start > payload.size) return null
    return String(payload, start, payload.size - start, if (status and 0x80 == 0) Charsets.UTF_8 else Charsets.UTF_16)
}

/**
 * Listens while this screen is in front and unlocked, through every step: a phone still touching after its request was read
 * would otherwise open Noah again. [read] gets each tag's payment request, null for one without. True while NFC is on.
 */
@Composable
internal fun rememberTapReads(locked: () -> Boolean, read: (String?) -> Unit): Boolean {
    val activity = LocalActivity.current ?: return false
    val on = rememberNfcOn(activity)
    val current by rememberUpdatedState(read)
    // The app locks as it stops, and resumes before this recomposes, so the effect asks again.
    LifecycleResumeEffect(on && !locked()) {
        val listening = on && !locked()
        if (listening) TagReader.start(activity) { message -> if (!locked()) current(message?.paymentRequest()) }
        onPauseOrDispose { if (listening) TagReader.stop(activity) }
    }
    return on
}

/** Covers Send while [tap] is on screen, and fades to the step the request led to. */
@Composable
internal fun SendTapOverlay(tap: SendTap?, amount: (Long) -> String, cancel: () -> Unit) {
    val haptics = rememberHaptics()
    LaunchedEffect(tap?.readAt) { if (tap?.readAt != null) haptics.medium() }
    LaunchedEffect(tap?.misses) { if ((tap?.misses ?: 0) > 0) haptics.error() }
    // The background covers Send at once and leaves last, so the amount never overlaps the step it led to.
    AnimatedContent(tap, transitionSpec = { (EnterTransition.None togetherWith fadeOut(tween(150, delayMillis = 100))).using(null) },
        contentKey = { it != null }, label = "tap") { shown ->
        if (shown != null) Box(Modifier.fillMaxSize().background(LocalPalette.current.background)) {
            SendTapScreen(shown, amount, cancel, Modifier.animateEnterExit(fadeIn(tween(180)), fadeOut(tween(100))))
        }
    }
}

/**
 * A field of dots listens from the top edge, where the phones touch; the request then pours in from there and its dots form
 * the amount (₿ alone when it has none).
 */
@Composable
private fun SendTapScreen(tap: SendTap, amount: (Long) -> String, cancel: () -> Unit, modifier: Modifier) {
    val palette = LocalPalette.current
    val reduceMotion = LocalReduceMotion.current
    val opened = remember { SystemClock.elapsedRealtime() }
    // Read only while drawing, so a frame never recomposes the screen.
    val now by produceState(opened, reduceMotion && tap.readAt == null) {
        while (!reduceMotion || tap.readAt != null) withFrameMillis { value = SystemClock.elapsedRealtime() }
    }
    val since = { tap.readAt?.let { (now - it) / 1_000f } ?: -1f }
    val waiting = { 1 - SendTapMotion.part(since(), 0f, .3f) }
    BoxWithConstraints(modifier.fillMaxSize().pointerInput(Unit) { }.testTag("send-tap-screen")) {
        val titleTop = maxHeight * .26f
        val figure = rememberTapFigure(tap.sats?.let(amount) ?: "₿", maxWidth - 48.dp)
        val label = figure.layout.layoutInput.text.text
        Canvas(Modifier.fillMaxSize().then(if (tap.readAt != null) Modifier.semantics { contentDescription = label } else Modifier)) {
            val scene = SendTapScene(this, palette)
            val origin = Offset(24.dp.toPx(), maxOf(44.dp.toPx(), size.height * .15f))
            if (!reduceMotion) {
                scene.field((now - opened) / 1_000f, since(), titleTop.toPx())
                scene.touch(since())
                if (tap.readAt != null) scene.pour(since(), figure, origin)
            }
            if (tap.readAt != null) {
                val shown = SendTapMotion.part(since(), if (reduceMotion) 0f else SendTapMotion.AMOUNT, SendTapMotion.AMOUNT_FADE)
                withTransform({ translate(origin.x, origin.y); scale(figure.fit, figure.fit, Offset.Zero) }) {
                    drawText(figure.layout, palette.foreground, alpha = shown)
                }
            }
        }
        SendTapTitle(missed = tap.misses > 0, Modifier.padding(horizontal = 24.dp).offset(y = titleTop).graphicsLayer {
            alpha = waiting(); translationY = 10.dp.toPx() * (1 - waiting())
        })
        if (tap.readAt == null) SendPill(tr("Cancel"), Modifier.align(Alignment.BottomCenter).padding(24.dp).fillMaxWidth().testTag("send-tap-cancel"),
            outlined = true, onClick = cancel)
    }
}

@Composable
private fun SendTapTitle(missed: Boolean, modifier: Modifier) {
    val palette = LocalPalette.current
    Column(modifier) {
        Text(tr("Hold near their phone"), Modifier.semantics { heading() }, style = NoahTokens.Typography.title, color = palette.foreground)
        Text(if (missed) tr("No payment request found. Try again.") else tr("They need Receive open."),
            Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = SendType.line,
            color = if (missed) palette.failure else palette.muted)
    }
}

/** The amount and its shape as dots, scaled down by [fit] when it's wider than the screen. */
private class TapFigure(val layout: TextLayoutResult, val fit: Float, val dots: List<Offset>)

@Composable
private fun rememberTapFigure(text: String, width: androidx.compose.ui.unit.Dp): TapFigure {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(text, width, density) {
        val layout = measurer.measure(text, SendType.amount, maxLines = 1)
        TapFigure(layout, (with(density) { width.toPx() } / layout.size.width).coerceAtMost(1f), dots(layout, density))
    }
}

/** The points of a staggered grid that fall on the text's ink. */
private fun dots(layout: TextLayoutResult, density: Density): List<Offset> {
    val image = ImageBitmap(layout.size.width, layout.size.height)
    CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(image), Size(image.width.toFloat(), image.height.toFloat())) { drawText(layout, Color.Black) }
    val pixels = image.toPixelMap()
    val step = 2.9f * density.density
    return buildList {
        for (row in 0 until (image.height / step).toInt()) for (column in 0 until (image.width / step).toInt()) {
            val at = Offset((column + if (row % 2 == 0) 0f else .5f) * step, row * step)
            if (pixels[at.x.toInt(), at.y.toInt()].alpha > .5f) add(at)
        }
    }
}

/** The Canvas's drawing, from elapsed seconds; lengths in dp. */
private class SendTapScene(private val scope: DrawScope, private val palette: NoahTokens.Palette) {
    private val dp = scope.density
    private val width = scope.size.width / dp
    private val height = scope.size.height / dp

    /** Waves roll out from the top edge; a read sends one bright ring through them, then they fade. */
    fun field(time: Float, since: Float, title: Float) {
        val fade = 1 - SendTapMotion.part(since, .5f, .8f)
        if (fade <= 0) return
        val reach = maxOf(360f, height * .85f)
        for (row in 0..(reach / 13).toInt()) for (column in 0..(width / 13).toInt()) {
            val x = 8 + column * 13f + if (row % 2 == 0) 0f else 6.5f
            val y = 9 + row * 13f
            val distance = hypot(x - width / 2, y + 10)
            val falloff = (1 - distance / reach).coerceAtLeast(0f)
            val wave = (.5f + .5f * sin(distance / 25 - time * 3.4f)).pow(5) * falloff * .75f
            val ring = if (since < 0) 0f else exp(-((distance - since * 620) / 34).pow(2)) * (1.3f - distance / 520).coerceIn(0f, 1f)
            val lift = (wave + ring).coerceAtMost(1f)
            val behindText = if (x < 330 && y > title / dp - 12 && y < title / dp + 90) .18f else 1f
            dot(x, y, .85f + lift * 3, lerp(palette.muted, palette.orange, (lift * 1.7f).coerceAtMost(1f)),
                (.13f * falloff + lift * .95f) * fade * behindText)
        }
    }

    /** Two ripples where the phones touched. */
    fun touch(since: Float) {
        if (since <= 0 || since >= .9f) return
        for (ripple in 0..1) {
            val q = since / .9f * 1.25f - ripple * .22f
            if (q <= 0 || q >= 1) continue
            val grown = 1 - (1 - q).pow(3)
            val x = (20 + grown * 150) * dp
            val y = (5 + grown * 46) * dp
            scope.drawOval(palette.orange.copy(alpha = (1 - q) * .8f), Offset(scope.size.width / 2 - x, -y), Size(x * 2, y * 2),
                style = Stroke((3 * (1 - q) + .5f) * dp))
        }
    }

    /** Their code's dots come over the top edge through a narrow waist, turn orange and settle into the amount. */
    fun pour(since: Float, figure: TapFigure, origin: Offset) {
        val fade = 1 - SendTapMotion.part(since, SendTapMotion.AMOUNT + .05f, SendTapMotion.AMOUNT_FADE)
        if (since <= SendTapMotion.POUR || fade <= 0) return
        figure.dots.forEachIndexed { index, at ->
            val q = SendTapMotion.part(since, SendTapMotion.POUR + SendTapMotion.noise(index, 1) * SendTapMotion.SPREAD, SendTapMotion.TRAVEL)
            if (q > 0) falling(index, q, (origin + at * figure.fit) / dp, figure.fit, fade)
        }
    }

    private fun falling(index: Int, q: Float, end: Offset, fit: Float, fade: Float) {
        fun noise(salt: Int) = SendTapMotion.noise(index, salt)
        val eased = if (q < .5f) 4 * q * q * q else 1 - (2 - 2 * q).pow(3) / 2
        val e = StageArt.lerp(q, eased, .75f)
        val rest = 1 - e
        val arc = sin(q * PI.toFloat())
        val middle = width / 2
        val start = Offset(middle + (noise(2) - .5f) * 200, -30 - noise(3) * 170)
        // One curve through the waist at the top edge, with a small swirl that settles.
        val waist = middle + (noise(4) - .5f) * 46
        val bend = Offset(StageArt.lerp(2 * waist - (start.x + end.x) / 2, middle, .55f), 8 - (start.y + end.y) / 2)
        val at = start * (rest * rest) + bend * (2 * e * rest) + end * (e * e)
        val warmth = (arc * 1.7f - .35f).coerceIn(0f, 1f) * (1 - SendTapMotion.part(q, .86f, .14f))
        dot(at.x + arc * 8 * sin(noise(5) * 6.3f + q * 6), at.y, StageArt.lerp(2f, 1.42f * fit, e) * (1 + arc * .12f),
            lerp(palette.foreground, palette.orange, warmth), fade)
    }

    private fun dot(x: Float, y: Float, radius: Float, color: Color, alpha: Float) =
        scope.drawCircle(color, radius * dp, Offset(x * dp, y * dp), alpha.coerceIn(0f, 1f))
}
