package com.noahwallet.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.HomeType
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.onboarding.OnboardingSheet
import com.noahwallet.ui.onboarding.rememberHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.pow

private const val sceneHeight = 212

/** Material's drag handle and its padding, which the sky shows behind. */
private const val handleHeight = 48

/** When a pick closes its sheet; each pick is a new one. */
private class Pick(val hold: Long)

/**
 * A picker under a landscape. A new pick stays open long enough to see its city; scrolling on keeps the sheet open.
 * [label] is a code's name and small detail.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LandscapeSheet(model: AppModel, dismiss: () -> Unit, title: String, line: String?, city: LandscapeCity, codes: List<String>,
    selected: String, save: (String) -> Unit, label: (String) -> Pair<String, String>) {
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val height = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    // Larger text and short windows need the scene's room.
    val scenic = LocalDensity.current.fontScale < 1.3f && height >= 480.dp
    val still = LocalReduceMotion.current || !scenic
    var pick by remember { mutableStateOf<Pick?>(null) }
    LaunchedEffect(pick) { pick?.let { delay(it.hold); state.hide(); dismiss() } }
    OnboardingSheet(dismiss, state, padded = false) {
        Box(Modifier.fillMaxWidth().then(if (scenic) Modifier.height((sceneHeight - handleHeight).dp) else Modifier)) {
            if (scenic) LandscapeScene(city, Modifier.align(Alignment.BottomCenter))
            Column(Modifier.padding(horizontal = NoahTokens.Space.screen)) {
                Text(title, Modifier.semantics { heading() }, style = NoahTokens.Typography.sheetTitle, color = palette.foreground)
                line?.let {
                    Text(it, Modifier.padding(top = 6.dp).then(if (scenic) Modifier.widthIn(max = 160.dp) else Modifier), style = HomeType.line,
                        color = palette.muted)
                }
            }
        }
        val list = rememberLazyListState(codes.indexOf(selected).coerceAtLeast(0))
        LaunchedEffect(list) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start) pick = null } }
        LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 432.dp), list,
            PaddingValues(start = NoahTokens.Space.screen, end = NoahTokens.Space.screen, top = 10.dp, bottom = NoahTokens.Space.xl)) {
            itemsIndexed(codes, { _, code -> code }) { index, code ->
                val (name, detail) = label(code)
                RadioRow(name, selected == code, detail = detail, divider = index < codes.lastIndex, modifier = Modifier.testTag("preference-$code")) {
                    haptics.selection()
                    val hold = if (code == selected || still) 260L else 1_760L
                    model.action("Couldn't save your preference.") { save(code); pick = Pick(hold) }
                }
            }
        }
    }
}

/** Raises [city] from the water, lowering the one before it. The clock is read only while drawing, so a frame never recomposes. */
@Composable
private fun LandscapeScene(city: LandscapeCity, modifier: Modifier) {
    val context = LocalContext.current
    val dark = LocalPalette.current === NoahTokens.Dark
    val reduceMotion = LocalReduceMotion.current
    val elapsed = remember { Animatable(end) }
    var scene by remember { mutableStateOf<Landscape?>(null) }
    var last by remember { mutableStateOf<Pair<Landscape, Float>?>(null) }
    LaunchedEffect(city, dark) {
        val next = withContext(Dispatchers.IO) { Landscape.load(context, city, dark) }
        val travels = !reduceMotion && scene?.city != city
        last = scene?.takeIf { travels }?.let { it to clock(elapsed.value) }
        elapsed.snapTo(if (travels) 0f else end)
        scene = next
        if (travels) elapsed.animateTo(end, tween(((if (last == null) 1_000 else 714) * end).toInt(), easing = LinearEasing))
        last = null
    }
    Canvas(modifier.fillMaxWidth().wrapContentHeight(Alignment.Bottom, unbounded = true).height(sceneHeight.dp)) {
        val scale = size.height / 252
        val margin = size.width / scale - 400
        val time = elapsed.value
        scale(scale, Offset.Zero) {
            translate(margin) {
                val delay = if (last == null) 0f else .11f
                scene?.draw(this, margin, LandscapePose(clock(time), rise(time, delay, .54f), rise(time, delay + .18f, .52f)))
                last?.takeIf { time < .26f }?.let { (scene, clock) ->
                    scene.draw(this, margin, LandscapePose(clock, sink = 280 * time, opacity = 1 - time / .26f))
                }
            }
        }
    }
}

private const val end = 3.61f

/** Travel slows to a stop after 2.65 s. */
private fun clock(elapsed: Float): Float {
    val stop = ((elapsed - 2.65f) / .96f).coerceIn(0f, 1f)
    return elapsed.coerceAtMost(2.65f) + .48f * stop * (2 - stop)
}

private fun rise(elapsed: Float, start: Float, duration: Float) = 1 - (1 - ((elapsed - start) / duration).coerceIn(0f, 1f)).pow(3)
