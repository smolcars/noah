package com.noahwallet.ui.settings

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.sin

private val sunlight = Color(0xFF302820)
private val moonlight = Color(0xFFFFF9F1)
private val gold = Color(0xFFFFCE88)

/** Draw in the shared artwork's 396 × 249 coordinates with (0, 0) at the centre of the track. */
internal fun DrawScope.drawEclipse(t: Float, night: ImageBitmap, day: ImageBitmap, thumb: ImageBitmap) {
    translate(center.x, center.y) {
        scale(size.width / 396f, Offset.Zero) {
            when {
                t <= .58f -> background(night)
                t >= .91f -> background(day)
                else -> {
                    val mask = Path().apply { addOval(Rect(Offset.Zero, 235 * smooth(.58f, .91f, t))) }
                    clipPath(mask, ClipOp.Difference) { background(night) }
                    clipPath(mask) { background(day) }
                }
            }
            if (t < .28f) translate(-60f) { sun(moonlight.copy(alpha = .76f * (1 - smooth(0f, .28f, t))), 5.5f, 9f, 13f, 1.5f) }
            if (t > .72f) translate(60f) {
                scale(.8f, Offset.Zero) { moon(sunlight.copy(alpha = .8f * smooth(.72f, 1f, t)), 0f, outline = true) }
            }
            val x = 1 - 2 * t
            translate(60 * x * abs(x)) {
                drawImage(thumb, dstOffset = IntOffset(-59, -47), dstSize = IntSize(118, 95))
                val closing = smooth(.23f, .43f, t)
                if (t < .43f) moon(moonlight, closing)
                if (t > .23f) eclipse(t, closing)
            }
        }
    }
}

private fun DrawScope.background(image: ImageBitmap) {
    drawImage(image, dstOffset = IntOffset(-198, -124), dstSize = IntSize(396, 249))
}

/** Clip the crescent so its cutout shows the actual glass underneath. */
private fun DrawScope.moon(color: Color, closing: Float, outline: Boolean = false) {
    val offset = 7.5f * (1 - closing)
    val disk = Path().apply { addOval(Rect(Offset.Zero, 15f)) }
    val shadow = Path().apply { addOval(Rect(Offset(offset, -offset), 13 + 2 * closing)) }
    val crescent = disk - shadow
    if (outline) drawPath(crescent, color, style = Stroke(2f)) else drawPath(crescent, color)
}

private fun DrawScope.eclipse(t: Float, closing: Float) {
    val rays = smooth(.59f, .72f, t)
    val ring = closing * (1 - rays)
    if (ring > 0f) {
        drawCircle(Brush.radialGradient(0f to Color(0xB0FFB457), .3f to Color(0xA0FFB457), .42f to Color(0x40FFAB41),
            1f to Color.Transparent, center = Offset.Zero, radius = 48f), 48f, Offset.Zero, alpha = ring)
    }
    val core = lerp(Color(0xFF181311), sunlight, rays)
    drawCircle(core, 15 - 6 * smooth(.59f, .86f, t), Offset.Zero, alpha = closing)
    if (ring > 0f) drawCircle(gold, 15f, Offset.Zero, alpha = ring, style = Stroke(1.1f))
    if (t > .43f && t < .59f) {
        val point = Offset(13f, -7.5f)
        val glint = sin((t - .43f) * Math.PI / .16).toFloat().coerceIn(0f, 1f)
        drawCircle(Brush.radialGradient(0f to Color.White, .16f to moonlight, .32f to Color(0x99FFCF83), 1f to Color.Transparent,
            center = point, radius = 12f), 12f, point, alpha = glint)
    }
    if (rays > 0f) sun(lerp(gold, sunlight, rays).copy(alpha = rays), 0f, 15f - rays, 15f + 4 * rays, 2.5f * rays)
}

private fun DrawScope.sun(color: Color, radius: Float, start: Float, end: Float, width: Float) {
    if (radius > 0f) drawCircle(color, radius, Offset.Zero, style = Stroke(width))
    repeat(8) { ray ->
        rotate(ray * 45f, Offset.Zero) { drawLine(color, Offset(start, 0f), Offset(end, 0f), width, StrokeCap.Round) }
    }
}

private fun smooth(start: Float, end: Float, value: Float): Float {
    val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3 - 2 * t)
}
