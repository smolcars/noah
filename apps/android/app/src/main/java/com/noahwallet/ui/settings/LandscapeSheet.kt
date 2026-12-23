package com.noahwallet.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
    val haptics = rememberHaptics()
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val reduceMotion = LocalReduceMotion.current
    var pick by remember { mutableStateOf<Pick?>(null) }
    val scope = rememberCoroutineScope()
    // Once the sheet starts to leave, a touch on its list must not strand it halfway.
    LaunchedEffect(pick) { pick?.let { delay(it.hold); scope.launch { state.hide() }.invokeOnCompletion { dismiss() } } }
    OnboardingSheet(dismiss, state, padded = false) {
        BoxWithConstraints {
            // Larger text and short sheets (below a fold, or a phone on its side) need the scene's room.
            val scenic = LocalDensity.current.fontScale < 1.3f && maxHeight >= 420.dp
            val list = rememberLazyListState(if (scenic) codes.indexOf(selected).coerceAtLeast(0) else 0)
            LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.collect { if (it) pick = null } }
            Column {
                if (scenic) Box(Modifier.fillMaxWidth().height((sceneHeight - handleHeight).dp)) {
                    LandscapeScene(city, Modifier.align(Alignment.BottomCenter))
                    PickerTitle(title, line, Modifier.padding(horizontal = NoahTokens.Space.screen).widthIn(max = 160.dp))
                }
                LazyColumn(Modifier.weight(1f, fill = false).then(if (scenic) Modifier.heightIn(max = 432.dp) else Modifier), list,
                    PaddingValues(start = NoahTokens.Space.screen, end = NoahTokens.Space.screen, top = if (scenic) 10.dp else 0.dp,
                        bottom = NoahTokens.Space.xl)) {
                    if (!scenic) item { PickerTitle(title, line, Modifier.padding(bottom = 10.dp)) }
                    itemsIndexed(codes, { _, code -> code }) { index, code ->
                        val (name, detail) = label(code)
                        RadioRow(name, selected == code, detail = detail, divider = index < codes.lastIndex,
                            modifier = Modifier.testTag("preference-$code")) {
                            haptics.selection()
                            val hold = if (code == selected || reduceMotion || !scenic) 260L else 1_760L
                            model.action("Couldn't save your preference.") { save(code); pick = Pick(hold) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerTitle(title: String, line: String?, modifier: Modifier) {
    val palette = LocalPalette.current
    Column(modifier) {
        Text(title, Modifier.semantics { heading() }, style = NoahTokens.Typography.sheetTitle, color = palette.foreground)
        line?.let { Text(it, Modifier.padding(top = 6.dp), style = HomeType.line, color = palette.muted) }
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
    var last by remember { mutableStateOf<Pair<Landscape, LandscapePose>?>(null) }
    LaunchedEffect(city, dark) {
        val next = withContext(Dispatchers.IO) { Landscape.load(context, city, dark) }
        val travels = !reduceMotion && scene?.city != city
        last = scene?.takeIf { travels }?.let { it to pose(elapsed.value, replacing = last != null) }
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
                scene?.draw(this, margin, pose(time, replacing = last != null))
                last?.takeIf { time < .26f }?.let { (scene, pose) ->
                    scene.draw(this, margin, pose.copy(sink = 280 * time, opacity = 1 - time / .26f))
                }
            }
        }
    }
}

private const val end = 3.61f

private fun pose(elapsed: Float, replacing: Boolean): LandscapePose {
    val delay = if (replacing) .11f else 0f
    return LandscapePose(clock(elapsed), rise(elapsed, delay, .54f), rise(elapsed, delay + .18f, .52f))
}

/** Travel slows to a stop after 2.65 s. */
private fun clock(elapsed: Float): Float {
    val stop = ((elapsed - 2.65f) / .96f).coerceIn(0f, 1f)
    return elapsed.coerceAtMost(2.65f) + .48f * stop * (2 - stop)
}

private fun rise(elapsed: Float, start: Float, duration: Float) = 1 - (1 - ((elapsed - start) / duration).coerceIn(0f, 1f)).pow(3)
