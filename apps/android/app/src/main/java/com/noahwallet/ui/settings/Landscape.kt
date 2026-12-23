package com.noahwallet.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** A sprite that travels in a line, in scene points and points a second. [box] is its image around that point. */
internal class Rider(val image: String, val box: IntRect, val start: Offset, val speed: Offset = Offset.Zero, val scale: Float = 1f)

private val balloon = IntRect(-14, -17, 14, 15)

/**
 * The cities behind Settings' Language and Currency sheets. Their artwork is pre-rendered (landscapes.html), so a frame
 * is a few image draws, and drawing stops once a scene settles.
 */
internal enum class LandscapeCity(vararg val riders: Rider) {
    newyork(Rider("cab", IntRect(0, -10, 19, 3), Offset(411f, 203f), Offset(-46f, 0f))),
    barcelona(Rider("cable", IntRect(-8, -1, 8, 23), Offset(272f, 94.2f), Offset(-20f, 10.3f))),
    fuji(Rider("rails", IntRect(-400, 194, 206, 222), Offset.Zero),
        Rider("train", IntRect(-186, -10, 10, 1), Offset(-18f, 209f), Offset(103f, 0f))),
    seoul,
    stockholm,
    london(Rider("bus", IntRect(-37, -23, 1, 4), Offset(405f, 198f), Offset(-83f, 0f))),
    paris(Rider("balloon", balloon, Offset(201f, 125f), Offset(6f, -13f)),
        Rider("balloon", balloon, Offset(236f, 71f), Offset(6f, -13f), .78f)),
    toronto, zurich, sydney, rio, mumbai, mexico, singapore;

    companion object {
        fun language(code: String) = when (code.take(2)) {
            "es" -> barcelona; "ja" -> fuji; "ko" -> seoul; "sv" -> stockholm; else -> newyork
        }

        fun currency(code: String) = when (code) {
            "EUR" -> paris; "GBP" -> london; "CAD" -> toronto; "CHF" -> zurich; "AUD" -> sydney; "JPY" -> fuji
            "BRL" -> rio; "KRW" -> seoul; "INR" -> mumbai; "MXN" -> mexico; "SGD" -> singapore; else -> newyork
        }
    }
}

/** How far each layer has risen (0 to 1), and where everything that travels is. */
internal data class LandscapePose(val clock: Float, val back: Float = 1f, val front: Float = 1f, val sink: Float = 0f, val opacity: Float = 1f)

/** One city's decoded layers. */
internal class Landscape private constructor(val city: LandscapeCity, private val dark: Boolean, private val images: Map<String, ImageBitmap>) {
    companion object {
        /** Decodes the scene; call it off the main thread. */
        fun load(context: Context, city: LandscapeCity, dark: Boolean): Landscape {
            // Hardware bitmaps already live on the GPU, so the first frame doesn't upload them.
            val options = BitmapFactory.Options().apply { if (Build.VERSION.SDK_INT >= 26) inPreferredConfig = Bitmap.Config.HARDWARE }
            return Landscape(city, dark, files(city, dark).mapValues { (_, name) ->
                context.assets.open("$name.webp").use { checkNotNull(BitmapFactory.decodeStream(it, null, options)) }.asImageBitmap()
            })
        }

        /** The artwork file for each layer. */
        fun files(city: LandscapeCity, dark: Boolean): Map<String, String> {
            val layers = listOf("glints", "${city.name}_far", "${city.name}_near", "${city.name}_water") + city.riders.map { it.image } +
                if (city == LandscapeCity.stockholm) listOf("ferry") else emptyList()
            val sky = if (dark) "sky_dark" else if (city == LandscapeCity.seoul) "sky_seoul" else "sky"
            return layers.associateWith { if (dark) "${it}_dark" else it } + mapOf("sky" to sky, "ship" to "ship")
        }
    }

    /** Draws in 400 × 252 scene points with the waterline at 222; [margin] is the open water left of the scene. */
    fun draw(scope: DrawScope, margin: Float, pose: LandscapePose) = with(scope) {
        val back = pose.opacity * pose.back
        val front = pose.opacity * pose.front
        clipRect(-margin, 0f, 400f, 222f) {
            image("sky", scenery, back)
            translate(top = pose.sink + (1 - pose.back) * 205) { image("${city.name}_far", scenery, back) }
            translate(top = pose.sink + (1 - pose.front) * 160) {
                image("${city.name}_near", scenery, front)
                // The train passes behind the shore.
                clipRect(-margin, 0f, if (city == LandscapeCity.fuji) 206f else 400f, 222f) {
                    for (rider in city.riders) translate(rider.start.x + rider.speed.x * pose.clock, rider.start.y + rider.speed.y * pose.clock) {
                        scale(rider.scale, Offset.Zero) { image(rider.image, rider.box, front) }
                    }
                }
            }
            weather(pose.clock, front)
        }
        water(pose.clock, back)
        // A pane in a desktop-sized window can be wider than the art: its open water continues mirrored, stretched to fill.
        if (margin > 400) scale(-((margin - 400) / 800).coerceAtLeast(1f), 1f, Offset(-400f, 0f)) { water(pose.clock, back) }
        if (city == LandscapeCity.stockholm) translate(381 - 55 * pose.clock) { image("ferry", IntRect(0, 204, 58, 231), back) }
        translate(-30 - margin + 63 * pose.clock, 238 + 1.1f * sin(4 * pose.clock)) {
            rotate(1.26f * sin(5 * pose.clock), Offset.Zero) { image("ship", IntRect(-50, -52, 40, 14), back) }
        }
    }

    private fun DrawScope.water(clock: Float, alpha: Float) {
        image("${city.name}_water", IntRect(-400, 222, 400, 252), alpha)
        translate(4 * sin(2 * clock)) { image("glints", IntRect(-410, 222, 410, 252), alpha) }
    }

    private fun DrawScope.image(name: String, box: IntRect, alpha: Float) {
        drawImage(images.getValue(name), dstOffset = IntOffset(box.left, box.top), dstSize = IntSize(box.width, box.height), alpha = alpha)
    }

    private fun DrawScope.weather(clock: Float, alpha: Float) {
        when (city) {
            LandscapeCity.fuji -> drift(clock, alpha, petals)
            LandscapeCity.seoul -> drift(clock, alpha, leaves)
            LandscapeCity.london -> {
                val rain = Path()
                repeat(80) {
                    val x = 178 + 225 * noise(it, 0)
                    val y = (220 * noise(it, 1) + 190 * clock) % 220
                    rain.moveTo(x, y); rain.lineTo(x - 2, y + 9)
                }
                drawPath(rain, if (dark) Color(0xFFE4ECFF) else Color(0xFF657DA9), .35f * alpha, Stroke(.6f))
            }
            LandscapeCity.zurich -> repeat(80) {
                val center = Offset(178 + 225 * noise(it, 0) + 6 * sin(clock + it), (220 * noise(it, 1) + 36 * clock) % 220)
                drawCircle(if (dark) Color.White else Color(0xFF7CA8DB), 1.3f, center, .65f * alpha)
            }
            else -> birds(clock, alpha)
        }
    }

    /** Petals or leaves, which thin out over the title. */
    private fun DrawScope.drift(clock: Float, alpha: Float, colors: List<Color>) {
        repeat(54) {
            val x = 161 + 300 * noise(it, 0) - 28 * clock + 13 * sin(3 * clock + it)
            val y = (210 * noise(it, 1) + clock * (42 + 30 * noise(it, 2))) % 234 - 12
            val opacity = ((x - 190) / 32 + (abs(y - 124) - 50) / 24).coerceIn(0f, 1f)
            if (opacity == 0f) return@repeat
            val radius = Offset(1.05f + 1.7f * noise(it, 3), .36f + abs(cos(it + 4 * clock)))
            translate(x, y) {
                rotate(Math.toDegrees(it + 3.0 * clock).toFloat(), Offset.Zero) {
                    drawOval(colors[it % colors.size], -radius, Rect(-radius, radius).size, opacity * alpha)
                }
            }
        }
    }

    private fun DrawScope.birds(clock: Float, alpha: Float) {
        val color = if (dark) Color(0xFFEEFAFF) else Color(0xFF3F5569)
        repeat(6) {
            val wing = 3.8f * cos(7 * clock + 3 * it)
            val bird = Path().apply { moveTo(-6f, wing); quadraticTo(-2f, -1f, 0f, 1f); quadraticTo(2f, -2f, 6f, wing - 1) }
            translate(135 + 35 * clock + 74 * noise(it, 0), 36 + 48 * noise(it, 1) + 6 * sin(2 * clock + it)) {
                rotate(13.75f * sin(clock + it), Offset.Zero) {
                    scale(.48f + .41f * noise(it, 2), Offset.Zero) { drawPath(bird, color, alpha, Stroke(1.3f)) }
                }
            }
        }
    }
}

private val scenery = IntRect(120, 0, 400, 222)
private val petals = listOf(Color(0xFFD26989), Color(0xFFF593A3), Color(0xFFFFC4D2), Color(0xFFFFE0E3))
private val leaves = listOf(Color(0xFFBA3125), Color(0xFFE25621), Color(0xFFFF9525), Color(0xFFFFCC4D))

/** The same scattered value for an index on every frame. */
private fun noise(index: Int, channel: Int): Float {
    val value = sin(index * 12.9898 + channel * 78.233) * 43758.5453
    return (value - floor(value)).toFloat()
}
