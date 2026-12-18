package com.noahwallet.onchain

import android.content.res.Resources
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.util.AtomicFile
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.withSave
import androidx.core.util.writeText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.noahwallet.R
import com.noahwallet.localization.tr
import com.noahwallet.localization.trPlural
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.HomeType
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.math.*

/** A snapshot, never a clock. Only Bark can unlock the exit, even at the target height. */
internal data class ExitHarbor(val scene: Scene, val confirmed: Int = 0, val total: Int = 0, val height: Long? = null, val wait: Wait? = null) {
    enum class Scene { anchor, pull, bridge, dock, transfer, receipt }

    @ConsistentCopyVisibility
    data class Wait private constructor(val start: Long, val target: Long, val tip: Long) {
        val span get() = target - start
        val elapsed get() = min(tip, target) - start
        fun added(previous: Long?) = previous?.takeIf { it in start until tip }?.let { tip - it }
        companion object {
            fun of(start: Long?, target: Long?, tip: Long): Wait? {
                if (start == null || target == null) return null
                return if (start < target && tip >= start) Wait(start, target, tip) else null
            }
        }
    }

    /** A reopened page, skipped stages or a reorg always show the latest still. */
    fun transition(old: ExitHarbor): Boolean =
        if (old.scene == Scene.pull && scene == Scene.pull) old.confirmed == 0 && confirmed > 0 else scene.ordinal == old.scene.ordinal + 1

    companion object {
        fun of(stage: ExitStage, tip: Long): ExitHarbor? {
            val scene = when (stage.phase) {
                ExitStage.Phase.lift -> Scene.anchor
                ExitStage.Phase.publish, ExitStage.Phase.mempool, ExitStage.Phase.bump, ExitStage.Phase.confirm -> Scene.pull
                ExitStage.Phase.onchain, ExitStage.Phase.wait -> Scene.bridge
                ExitStage.Phase.claimable -> Scene.dock
                ExitStage.Phase.claiming -> Scene.transfer
                ExitStage.Phase.claimed -> Scene.receipt
                ExitStage.Phase.canceled, ExitStage.Phase.spent, ExitStage.Phase.swept -> return null
            }
            val wait = if (scene == Scene.bridge) Wait.of(stage.lockedFrom, stage.claimableHeight, tip) else null
            return ExitHarbor(scene, stage.inBlocks, stage.total, stage.lastBlock, wait)
        }
    }
}

@Composable
internal fun HarborPicture(state: ExitHarbor, description: String, modifier: Modifier) {
    val dark = LocalPalette.current === NoahTokens.Dark
    val atlas = harborAtlas(dark)
    if (atlas == null) {
        Spacer(modifier.semantics { contentDescription = description })
        return
    }
    val block = state.height?.let { number(it) }
    val frame = remember(state, dark, block) { HarborFrame(atlas, dark, state, block) }
    var visible by remember { mutableStateOf(false) }
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val moving = !LocalReduceMotion.current && resumed && visible
    var previous by remember { mutableStateOf(state) }
    val seconds = harborClock(moving)
    // Capture the start before drawing the new state, otherwise the dock flashes for one frame before the bridge opens.
    val began = remember(state.scene, state.confirmed > 0, moving) {
        if (moving && state.transition(previous)) seconds.value else null
    }
    SideEffect { previous = state }
    Canvas(modifier.onVisibilityChanged { visible = it }.semantics { contentDescription = description }) {
        val elapsed = if (moving) seconds.value else 0f
        frame.draw(drawContext.canvas.nativeCanvas, size.width, size.height, elapsed, began?.let { elapsed - it } ?: 10f)
    }
}

/** Keep the drawable alive so Android's resource cache shares its bitmap between screens. */
@Composable
private fun harborAtlas(dark: Boolean): Bitmap? {
    val resources = LocalResources.current
    val id = if (dark) R.drawable.harbor_dark else R.drawable.harbor_light
    return key(id) {
        val drawable by produceState<BitmapDrawable?>(null, resources) {
            value = withContext(Dispatchers.IO) {
                try { ResourcesCompat.getDrawable(resources, id, null) as? BitmapDrawable }
                catch (_: Resources.NotFoundException) { null }
            }
        }
        drawable?.bitmap
    }
}

@Composable
private fun harborClock(moving: Boolean): State<Float> {
    val seconds = remember(moving) { mutableFloatStateOf(0f) }
    if (moving) LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        var last = start
        while (true) withFrameNanos { now ->
            if (now - last >= 40_000_000L) {
                seconds.floatValue = (now - start) / 1_000_000_000f
                last = now
            }
        }
    }
    return seconds
}

/** Logical rectangles in the shared 2× atlas. */
private enum class Part(x: Int, y: Int, val width: Int, val height: Int) {
    coast(0, 0, 900, 190),
    origin(0, 192, 420, 266),
    pier(422, 192, 310, 166),
    bow(734, 192, 136, 112),
    near(422, 360, 128, 76),
    far(552, 360, 106, 70),
    closed(666, 361, 76, 90),
    opened(743, 361, 76, 90),
    latched(820, 361, 76, 90),
    coin(736, 307, 50, 50),
    lock(790, 307, 38, 38),
    checked(830, 307, 38, 38),
    waves(0, 460, 900, 120),
    wake(0, 584, 154, 38),
    glow(164, 584, 48, 48),
    clasp(218, 584, 32, 32),
    link(258, 584, 24, 14),
    lip(298, 584, 84, 38);
    val bounds = Rect(x * 2, y * 2, (x + width) * 2, (y + height) * 2)
}

private class HarborFrame(private val atlas: Bitmap, dark: Boolean, private val state: ExitHarbor, private val block: String?) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val paper = if (dark) Color.BLACK else Color.WHITE
    private val ink = if (dark) Color.WHITE else Color.BLACK
    private val orange = Color.rgb(247, 147, 26)
    private val destination = RectF()
    private var time = 0f
    private var age = 10f
    private var bob = 0f
    private fun ease(start: Float, end: Float): Float {
        val p = ((age - start) / (end - start)).coerceIn(0f, 1f)
        return p * p * (3 - 2 * p)
    }

    private fun android.graphics.Canvas.sprite(part: Part, x: Float, y: Float, scale: Float = 1f, opacity: Float = 1f) {
        if (opacity <= 0f) return
        paint.alpha = (opacity.coerceAtMost(1f) * 255).toInt()
        destination.set(x, y, x + scale * part.width, y + scale * part.height)
        drawBitmap(atlas, part.bounds, destination, paint)
    }

    private fun android.graphics.Canvas.line(from: Offset, to: Offset, color: Int, width: Float) {
        paint.color = color
        paint.strokeWidth = width
        drawLine(from.x, from.y, to.x, to.y, paint)
    }

    private fun android.graphics.Canvas.sparks(x: Float, y: Float, p: Float) {
        if (p <= 0 || p >= 1) return
        val alpha = sin(PI.toFloat() * p)
        sprite(Part.glow, x - 48, y - 48, 2f, alpha)
        repeat(14) { i ->
            val a = i * 2.4f
            val d = 6 + p * (25 + i % 4 * 9)
            line(Offset(x + cos(a) * d, y + sin(a) * d), Offset(x + cos(a) * (d + 7), y + sin(a) * (d + 7)), if (i % 3 == 0) ink else orange, 2 * alpha)
        }
    }

    fun draw(canvas: android.graphics.Canvas, width: Float, height: Float, elapsed: Float, transition: Float) = with(canvas) {
        time = elapsed
        age = transition
        bob = sin(time * 2) * 1.7f
        val scale = min(width / 420, height / 266)
        withSave {
            translate((width - 420 * scale) / 2, (height - 266 * scale) / 2)
            scale(scale, scale)
            clipRect(0f, 0f, 420f, 266f)
            if (state.scene < ExitHarbor.Scene.bridge) haul(false) else crossing()
        }
    }

    private fun android.graphics.Canvas.crossing() {
        val fade = if (state.scene == ExitHarbor.Scene.bridge) ease(1.36f, 1.88f) else 1f
        if (fade < 1) haul(true)
        if (fade == 0f) return
        if (fade < 1) saveLayerAlpha(0f, 0f, 420f, 266f, (fade * 255).toInt())
        sail()
        if (fade < 1) restore()
    }

    private fun android.graphics.Canvas.haul(final: Boolean) {
        sprite(Part.origin, 0f, 0f)
        val lifted = if (final) ease(.42f, 1.4f) else 0f
        val pull = when {
            state.scene == ExitHarbor.Scene.anchor -> 0f
            state.confirmed > 0 || final -> 1f
            else -> ease(0f, .85f)
        }
        val x = 210 - 51 * lifted
        val y = 184 + bob - 22 * pull - 14 * ease(0f, .37f) * pull - 68 * lifted
        val top = 40 + bob
        line(Offset(122f, 49 + bob), Offset(x, top), paper, 5f)
        line(Offset(122f, 49 + bob), Offset(x, top), ink, 2.4f)
        line(Offset(155f, 101 + bob), Offset(x, top), paper, 5f)
        line(Offset(155f, 101 + bob), Offset(x, top), ink, 2.4f)
        sprite(Part.bow, 68f, 12 + bob, .88f)
        val hook = 85 + bob + (y - 104 - bob) * min(1f, pull * 3)
        line(Offset(x, top), Offset(x, hook), paper, 5f)
        line(Offset(x, top), Offset(x, hook), ink, 2f)
        withSave {
            translate(x, top)
            rotate(90f)
            sprite(Part.link, -9f, -5f, .75f)
            sprite(Part.link, hook - top - 7, -5f, .7f)
        }
        if (state.total != 1) chain(-1f, y, pull, state.confirmed > 0 || final, !final && state.confirmed > 0)
        chain(1f, y, pull, final, final)
        sprite(Part.coin, x - 25, y - 25)
    }

    private fun android.graphics.Canvas.chain(side: Float, y: Float, taut: Float, done: Boolean, breaking: Boolean) {
        val end = 210 + side * 99
        val snap = when {
            breaking -> ease(.27f, .94f)
            done -> 1f
            else -> 0f
        }
        repeat(6) { i ->
            val p = i / 5f
            val slack = 19 * (1 - taut) * sin(p * PI.toFloat())
            val u = 210 + side * (27 + p * 56 + (1 - p) * snap * 44)
            val v = (y + (220 - y) * (.22f + .63f * p) + slack) * (1 - snap) + 234 * snap
            withSave {
                translate(u, v)
                rotate(side * (atan((220 - y) / 99) + cos(p * PI.toFloat()) * (1 - taut) * .66f) * (1 - snap) * 180 / PI.toFloat())
                sprite(Part.link, -9f, -5f, .75f)
            }
        }
        if (breaking) sparks(210 + side * 55, 183f, ease(.21f, 1f))
        if (done && snap > 0) badge(end, if (side > 0 || (!breaking && state.scene == ExitHarbor.Scene.bridge)) null else block)
        else sprite(Part.clasp, end - 16, 204f)
    }

    private fun android.graphics.Canvas.badge(end: Float, text: String?) {
        val width = if (text == null) 34f else 84f
        paint.color = paper
        drawRoundRect(end - width / 2, 204f, end + width / 2, 236f, 6f, 6f, paint)
        paint.color = orange
        paint.strokeWidth = 1.6f
        paint.style = Paint.Style.STROKE
        drawRoundRect(end - width / 2, 204f, end + width / 2, 236f, 6f, 6f, paint)
        paint.style = Paint.Style.FILL
        sprite(Part.checked, end - width / 2 + 1, 208f, .64f)
        if (text != null) {
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 12f
            paint.typeface = Typeface.DEFAULT_BOLD
            paint.color = ink
            drawText(text, end + 11, 224f, paint)
        }
    }

    private fun android.graphics.Canvas.sail() {
        val waiting = state.scene == ExitHarbor.Scene.bridge
        val arriving = state.scene == ExitHarbor.Scene.dock
        val opening = if (waiting) 0f else if (arriving) ease(.18f, 1.42f) else 1f
        val through = if (waiting) 0f else if (arriving) ease(1.1f, 4.65f) else 1f
        val travel = 480 * through
        translate(-travel, 0f)
        sprite(Part.coast, 0f, 0f)
        if (travel < 380) leaf(false, opening)
        val x = 86 + 536 * through
        sprite(Part.wake, x - 85, 161 + bob, .94f, .78f + .17f * sin(time * 3))
        sprite(Part.bow, x - 68, 76 + bob)
        treasure(x)
        sprite(Part.waves, -10 + 8 * sin(time), 158 + .7f * bob, 1.024f)
        if (travel < 240) {
            sprite(Part.pier, -90f, 100f)
            leaf(true, opening)
        }
        sprite(Part.lock, 263f, 70 - 12 * opening, opacity = max(0f, 1 - opening * 3))
        if (arriving) sparks(282f, 89f, ease(0f, .9f))
    }

    private fun android.graphics.Canvas.leaf(front: Boolean, opening: Float) {
        val px = if (front) 201.16f else 360.43f
        val py = if (front) 174.57f else 113.51f
        withSave {
            rotate((if (front) -73 else 119) * opening, px, py)
            if (front) sprite(Part.near, 166f, 118f) else sprite(Part.far, 268f, 91f)
            val lights = if (state.scene == ExitHarbor.Scene.bridge) state.wait?.let { it.elapsed * 12f / it.span } ?: 0f else 12f
            // The sockets are perspective-projected on each half of the drawbridge.
            val start = if (front) 0 else 6
            for (index in start until start + 6) {
                val amount = min(1f, lights - index)
                if (amount <= 0) continue
                val x = sockets[index]
                val y = py - (x - px) * .3834f
                val r = 4.4f - (x - 214) * .008f
                sprite(Part.glow, x - 12, y - 12, .5f, amount)
                paint.color = orange
                paint.alpha = ((.25f + .75f * amount) * 255).toInt()
                drawCircle(x, y, r, paint)
            }
        }
    }

    private fun android.graphics.Canvas.treasure(x: Float) {
        val received = state.scene == ExitHarbor.Scene.receipt
        val flight = when {
            state.scene == ExitHarbor.Scene.transfer -> ease(0f, 1.6f)
            received -> 1f
            else -> 0f
        }
        val drop = if (received) ease(0f, .8f) else 0f
        val closed = if (received) ease(.65f, 1.05f) else 0f
        val chest = 749f
        sprite(Part.closed, chest - 38, 68f, opacity = 1 - min(1f, flight * 4))
        sprite(Part.opened, chest - 38, 68f, opacity = min(1f, flight * 4) * (1 - closed))
        val coinX = x + 26 + (chest - x - 26) * flight
        val coinY = 151 + bob - 76 * flight - 50 * sin(flight * PI.toFloat()) + 65 * drop
        sprite(Part.coin, coinX - 16, coinY - 16, .64f, 1 - drop)
        if (received) {
            sprite(Part.lip, chest - 37.8f, 126f, .9f, 1 - closed)
            sprite(Part.latched, chest - 38, 68f, opacity = closed)
            sparks(chest, 111f, ease(.68f, 1.72f))
        }
    }

    companion object {
        private val sockets = floatArrayOf(214.16f, 228.26f, 241.89f, 255.08f, 267.83f, 280.19f, 297.76f, 309.19f, 320.28f, 331.04f, 341.48f, 351.62f)
    }
}

@Composable
internal fun HarborWaitMeter(wait: ExitHarbor.Wait, added: Long?) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        added?.let {
            Text("↗  " + trPlural("{n} new blocks since your last visit", it), style = HomeType.small, color = palette.muted)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(12) { index ->
                val fraction = (wait.elapsed * 12f / wait.span - index).coerceIn(0f, 1f)
                Box(Modifier.weight(1f).height(7.dp).background(palette.hairline, RoundedCornerShape(2.dp))) {
                    val fill = if (fraction == 1f) palette.foreground else palette.orange
                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(fill, RoundedCornerShape(2.dp)))
                }
            }
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(tr("{n} of {total} blocks", number(wait.elapsed), number(wait.span)), style = HomeType.small, color = palette.muted)
            Text(tr("Unlocks at block {height}", number(wait.target)), style = HomeType.small, color = palette.muted)
        }
    }
}

/** The progress page is the only writer. Background wallet passes never mark a visit. */
@Composable
internal fun harborVisit(walletID: String?, id: String, wait: ExitHarbor.Wait?): Long? {
    if (wait == null || walletID.isNullOrEmpty()) return null
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    if (!resumed) return null
    val context = LocalContext.current
    val key = "$walletID/$id/${wait.start}/${wait.target}"
    var previous by remember(key) { mutableStateOf<Long?>(null) }
    var recorded by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, wait.tip) {
        val last = withContext(Dispatchers.IO) {
            HarborVisits.recordVisit(context.cacheDir, key, wait.tip)
        }
        if (!recorded) previous = last
        recorded = true
    }
    return wait.added(previous)
}

/** Display-only history is disposable. It must never affect the health of wallet settings. */
internal class HarborVisits(private val load: () -> String?, private val save: (String) -> Unit) {
    fun record(key: String, tip: Long): Long? {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()
        val history = runCatching { load()?.let { Json.decodeFromString<List<Pair<String, Long>>>(it) } }.getOrNull().orEmpty()
        val visit = hash to tip
        if (history.lastOrNull() == visit) return tip
        val previous = history.firstOrNull { it.first == hash }?.second
        val updated = history.filterNot { it.first == hash }.takeLast(63) + visit
        runCatching { save(Json.encodeToString(updated)) }
        return previous
    }

    companion object {
        // AtomicFile needs mutual exclusion if a second screen opens before the previous write completes.
        @Synchronized
        fun recordVisit(directory: File, key: String, tip: Long): Long? {
            val file = AtomicFile(File(directory, "native-exit-visits-v1.json"))
            return HarborVisits({ file.readFully().decodeToString() }, { file.writeText(it) }).record(key, tip)
        }
    }
}
