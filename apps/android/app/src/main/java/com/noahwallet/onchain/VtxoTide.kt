package com.noahwallet.onchain

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.noahwallet.localization.tr
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.HomeType
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import kotlin.math.*

@Composable
internal fun tideColor() = if (LocalPalette.current === NoahTokens.Dark) Color(0xFFB0D4FF) else Color(0xFF174FBD)

private const val LEFT = 25f
private const val BASE = 151f

internal class TideOutput(val coin: VtxoModel, val axisX: Float)
internal class TideDot(val outputs: MutableList<TideOutput>, val point: Offset, val radius: Float)

/** Keep the time coordinate fixed. Separate close markers vertically and sample their envelope once per layout. */
internal class TidePlot(coins: List<VtxoModel>, scale: TideScale, hidden: Boolean, val width: Float) {
    val dots = mutableListOf<TideDot>()
    val heights: FloatArray

    init {
        val samples = FloatArray(width.toInt() / 2 + 1)
        val largest = maxOf(1, coins.maxOf { it.amount })
        for (coin in coins.sortedBy { it.expiry }) {
            val weight = if (hidden) .5f else sqrt(coin.amount.toFloat() / largest)
            val x = LEFT + (width - 2 * LEFT) * scale.fraction(coin)
            val output = TideOutput(coin, x)
            val radius = 3.5f + 6.5f * weight
            val ideal = 116 - weight * 87
            val nearby = dots.asReversed().asSequence().takeWhile { x - it.point.x < 26 }.toList()
            val y = position(ideal, x, radius, nearby)
            if (y == null) {
                // A full column shares its nearest marker. Taps step through all its outputs.
                nearby.minBy { hypot(x - it.point.x, ideal - it.point.y) }.outputs.add(output)
                continue
            }
            dots.add(TideDot(mutableListOf(output), Offset(x, y), radius))
            val spread = 17 + 24 * weight
            for (index in samples.indices) {
                val distance = (index * 2 - x) / spread
                val peak = (BASE - y - 6) * exp(-.5f * distance * distance)
                samples[index] = max(samples[index], peak)
            }
        }
        heights = FloatArray(samples.size) { index ->
            val window = max(0, index - 4)..min(samples.lastIndex, index + 4)
            var total = 0f
            for (sample in window) total += samples[sample]
            total / (window.last - window.first + 1)
        }
    }

    private fun position(ideal: Float, x: Float, radius: Float, nearby: List<TideDot>): Float? {
        for (step in 0..38) {
            val y = ideal + (if (step % 2 == 0) step else -step) * 3
            if (y in 18f..130f && nearby.none { hypot(x - it.point.x, y - it.point.y) < radius + it.radius + 6 }) return y
        }
        return null
    }

    fun closest(point: Offset, after: String? = null): String? {
        val dot = dots.minBy { hypot(point.x - it.point.x, (point.y - it.point.y) * .55f) }
        return dot.outputs.getOrNull(dot.outputs.indexOfFirst { it.coin.id == after } + 1)?.coin?.id
    }
}

@Composable
private fun tickLabels(scale: TideScale): List<Pair<Float, androidx.compose.ui.text.TextLayoutResult>> {
    val palette = LocalPalette.current
    val measurer = rememberTextMeasurer()
    return scale.ticks().map { blocks ->
        val n = (blocks / scale.unit).toString()
        val label = when {
            blocks == 0L -> tr("Now")
            scale.unit == 1008L -> tr("{n} wk", n)
            scale.unit == 144L -> tr("{n} d", n)
            else -> tr("{n} h", n)
        }
        blocks.toFloat() / scale.span to measurer.measure(label, HomeType.small.copy(color = palette.muted))
    }
}

@Composable
internal fun VtxoTide(coins: List<VtxoModel>, scale: TideScale, hidden: Boolean, focus: String?, selecting: Boolean, onFocus: (String?) -> Unit) {
    val palette = LocalPalette.current
    val ink = tideColor()
    val dark = palette === NoahTokens.Dark
    val description = tr("When your VTXOs expire")
    val labels = tickLabels(scale)
    var visible by remember { mutableStateOf(false) }
    val time = if (LocalReduceMotion.current || !visible) null else {
        rememberInfiniteTransition().animateFloat(0f, 20 * PI.toFloat(),
            infiniteRepeatable(tween(62832, easing = LinearEasing)))
    }
    val currentFocus by rememberUpdatedState(focus)
    val updateFocus by rememberUpdatedState(onFocus)
    BoxWithConstraints(Modifier.fillMaxWidth().height(198.dp).layout { measurable, constraints ->
        val edge = 24.dp.roundToPx()
        val child = measurable.measure(constraints.offset(horizontal = edge * 2))
        layout(constraints.maxWidth, child.height) { child.place(-edge, 0) }
    }.onVisibilityChanged { visible = it }.semantics {
        contentDescription = description
        if (!selecting) onClick {
            val next = coins.indexOfFirst { it.id == currentFocus } + 1
            onFocus(coins.getOrNull(next)?.id)
            true
        }
    }) {
        val plot = remember(coins, scale, hidden, maxWidth) { TidePlot(coins, scale, hidden, maxWidth.value.coerceAtLeast(51f)) }
        val gesture = if (selecting) Modifier else Modifier.pointerInput(plot) {
            detectTapGestures { at -> updateFocus(plot.closest(at / density, currentFocus)) }
        }.pointerInput(plot) {
            detectHorizontalDragGestures { change, _ -> updateFocus(plot.closest(change.position / density)) }
        }
        Canvas(Modifier.fillMaxSize().then(gesture)) {
            scale(density, pivot = Offset.Zero) {
                waves(plot, time?.value ?: 0f, dark, ink)
                val base = BASE + 9
                drawLine(palette.hairline, Offset(LEFT, base), Offset(plot.width - LEFT, base), 1f)
                for (i in 0..56) {
                    val x = LEFT + (plot.width - 2 * LEFT) * i / 56
                    val height = if (i % 2 == 0) 5f else 2.5f
                    drawLine(palette.muted.copy(alpha = .55f), Offset(x, base - height), Offset(x, base), .75f)
                }
                for (dot in plot.dots) marker(dot, focus, ink, palette, dark)
            }
            var end = 0f
            for ((position, text) in labels) {
                val x = (LEFT + (plot.width - 2 * LEFT) * position) * density
                val origin = min(x - text.size.width / 2, size.width - text.size.width).coerceAtLeast(0f)
                if (origin < end) continue
                drawLine(palette.muted, Offset(x, 152 * density), Offset(x, 161 * density), density)
                drawText(text, topLeft = Offset(origin, 177 * density - text.size.height / 2))
                end = origin + text.size.width + 4 * density
            }
        }
    }
}

private fun DrawScope.waves(plot: TidePlot, time: Float, dark: Boolean, tint: Color) {
    val blue = if (dark) Color(0xFF335EFF) else tint
    val light = if (dark) tint else Color(0xFF6B9EFF)
    val offset = 48 * sin(time * .6f)
    val ink = Brush.horizontalGradient(listOf(blue, light, blue, light, blue), offset - 40, plot.width + offset + 40)
    plot.heights.forEachIndexed { index, height ->
        val y = BASE - height - (index * 73) % 97 + 43
        if (y in 8f..145f) drawCircle(light, .3f + index % 7 / 12f, Offset(index * 2f, y), alpha = .37f + .24f * sin(time * 2 + index))
    }
    val path = Path()
    for (layer in 0 until 42) {
        val depth = layer / 42f
        val drift = depth * (24 + 13 * sin(time * .7f + depth * 4))
        path.reset()
        plot.heights.forEachIndexed { index, height ->
            val x = index * 2f
            val ripple = sin(x * .029f - time * .8f + depth * 6) * 6 + sin(x * .047f + time * .5f - depth * 4) * 4
            val swell = sin(x * .021f + depth * 5 + time * .5f) * 9
            val y = BASE - (height + 9 + ripple * (.45f + depth) + swell) * (1 - depth * .93f)
            if (index == 0) path.moveTo(0f, y) else path.lineTo(x - drift * sin(PI.toFloat() * x / plot.width), y)
        }
        if (layer == 0) {
            val floor = Path().apply { addPath(path); lineTo(plot.width, BASE); lineTo(0f, BASE) }
            drawPath(floor, Brush.verticalGradient(listOf(blue.copy(alpha = if (dark) .52f else .24f), blue.copy(alpha = 0f)), endY = BASE))
        }
        drawPath(path, ink, alpha = (if (dark) .86f else .68f) * (1 - depth * .86f), style = Stroke(if (layer == 0) 1.3f else .65f))
    }
}

private fun DrawScope.marker(dot: TideDot, focus: String?, tint: Color, palette: NoahTokens.Palette, dark: Boolean) {
    val output = dot.outputs.firstOrNull { it.coin.id == focus } ?: dot.outputs.first()
    val coin = output.coin
    val selected = focus == coin.id
    val alpha = if (selected || focus == null) 1f else .44f
    val point = dot.point
    val radius = dot.radius + if (selected) 1.5f else 0f
    val locked = coin.state == "Locked"
    val due = VtxoRules.group(coin) == VtxoRules.Group.expiring
    val ink = if (due) palette.orange else tint
    drawLine(ink, point, Offset(output.axisX, BASE + 9), if (selected) 2f else 1f, alpha = .65f * alpha)
    if (locked) drawCircle(palette.background, radius, point, alpha) else pearl(point, radius, ink, alpha, dark)
    if (dot.outputs.size > 1) plus(point, radius, if (locked) ink else palette.background, alpha)
    outline(dot, coin, radius, ink.copy(alpha = alpha), selected || due)
}

private fun DrawScope.plus(point: Offset, radius: Float, ink: Color, alpha: Float) {
    val horizontal = Offset(radius * .6f, 0f)
    val vertical = Offset(0f, radius * .6f)
    drawLine(ink, point - horizontal, point + horizontal, 1.4f, alpha = alpha)
    drawLine(ink, point - vertical, point + vertical, 1.4f, alpha = alpha)
}

private fun DrawScope.outline(dot: TideDot, coin: VtxoModel, radius: Float, ink: Color, highlighted: Boolean) {
    val locked = coin.state == "Locked"
    val dashed = locked || coin.inPendingRound
    if (dashed || highlighted) {
        val dash = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3f, 2f)) else null
        drawCircle(ink, if (locked) radius else radius + 4, dot.point, style = Stroke(1.6f, pathEffect = dash))
    }
}

private fun DrawScope.pearl(point: Offset, radius: Float, ink: Color, alpha: Float, dark: Boolean) {
    val glow = min(4 * radius, point.y)
    drawCircle(Brush.radialGradient(listOf(ink.copy(alpha = if (dark) .73f else .35f), ink.copy(alpha = 0f)), point, glow), glow, point, alpha)
    val pearl = if (dark) listOf(Color.White, Color.White, ink) else listOf(ink, ink, ink.copy(alpha = .68f))
    drawCircle(Brush.radialGradient(pearl, point, radius), radius, point, alpha)
}
