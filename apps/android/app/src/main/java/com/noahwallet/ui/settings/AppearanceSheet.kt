package com.noahwallet.ui.settings

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.noahwallet.R
import com.noahwallet.localization.tr
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.Appearance
import com.noahwallet.ui.activity.BarButton
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.HomeIcons
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.onboarding.OnboardingSheet
import com.noahwallet.ui.onboarding.rememberHaptics
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppearanceSheet(model: AppModel, dismiss: () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    OnboardingSheet(dismiss, state, padded = false) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = NoahTokens.Space.xl).testTag("appearance-sheet")) {
            Row(Modifier.padding(horizontal = NoahTokens.Space.screen), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Appearance"), Modifier.weight(1f).semantics { heading() }, style = NoahTokens.Typography.sheetTitle,
                    color = LocalPalette.current.foreground)
                BarButton(HomeIcons.close, tr("Close")) { scope.launch { state.hide() }.invokeOnCompletion { dismiss() } }
            }
            AppearanceControls(model)
        }
    }
}

@Composable
private fun AppearanceControls(model: AppModel) {
    val dark = LocalPalette.current === NoahTokens.Dark
    val context = LocalContext.current
    val view = LocalView.current
    val reduceMotion = LocalReduceMotion.current
    val reveal = remember { AppearanceReveal() }
    var centre by remember { mutableStateOf(Offset.Zero) }
    var drag by remember(dark, reduceMotion) { mutableStateOf<Float?>(null) }
    DisposableEffect(reveal) { onDispose { reveal.cancel() } }
    SideEffect { reveal.shown(dark) }

    fun pick(choice: Appearance) {
        if (choice == model.appearance || reveal.running) return
        val turns = Appearance.turns(model.appearance, choice, phoneDark(context, model.appearance, dark))
        if (turns == false || reduceMotion) { model.chooseAppearance(choice); drag = null }
        else {
            // Light and Dark give the platform its mode after the reveal to avoid a uiMode stall.
            val later = choice != Appearance.automatic
            reveal.start(view, centre, dark, change = {
                model.chooseAppearance(choice, platform = !later)
                drag = null
            }) {
                if (later && model.appearance == choice) choice.applyToPlatform(context)
            }
        }
    }

    EclipseSwitch(dark, drag, Modifier.onGloballyPositioned { centre = it.boundsInWindow().center },
        onDrag = { if (!reduceMotion && !reveal.running) drag = it },
        onPick = { pick(if (it) Appearance.dark else Appearance.light) })
    AutomaticRow(model.appearance, dark, ::pick)
}

@Composable
private fun AutomaticRow(appearance: Appearance, dark: Boolean, pick: (Appearance) -> Unit) {
    var manual by rememberSaveable { mutableStateOf<Appearance?>(null) }
    val shown = if (dark) Appearance.dark else Appearance.light
    val hint = when (appearance) {
        Appearance.automatic -> if (dark) tr("Now dark · follows your phone") else tr("Now light · follows your phone")
        Appearance.light -> tr("Always light")
        Appearance.dark -> tr("Always dark")
    }
    SettingsRow(tr("Automatic"), R.drawable.ic_set_phone, sub = hint, divider = false,
        modifier = Modifier.padding(horizontal = NoahTokens.Space.screen).testTag("appearance-automatic"),
        end = RowEnd.Toggle(appearance == Appearance.automatic) {
            if (it) manual = shown
            pick(if (it) Appearance.automatic else manual ?: shown)
        })
}

/** The thumb slows near the centre. Invert that curve during a drag to keep it under the finger. */
@Composable
private fun EclipseSwitch(dark: Boolean, drag: Float?, modifier: Modifier, onDrag: (Float?) -> Unit, onPick: (Boolean) -> Unit) {
    val reduceMotion = LocalReduceMotion.current
    val end = if (dark) 0f else 1f
    val motion = remember { Animatable(end) }
    LaunchedEffect(dark, drag, reduceMotion) {
        val duration = (1_150 * abs(end - motion.value)).roundToInt()
        if (drag != null || reduceMotion || duration == 0) motion.snapTo(drag ?: end)
        else motion.animateTo(end, tween(duration, easing = LinearEasing))
    }
    val night = ImageBitmap.imageResource(R.drawable.appearance_dark)
    val day = ImageBitmap.imageResource(R.drawable.appearance_light)
    val thumb = ImageBitmap.imageResource(R.drawable.appearance_thumb)
    val label = tr("Appearance")
    val mode = if (dark) tr("Dark") else tr("Light")
    val haptics = rememberHaptics()
    val currentPick by rememberUpdatedState(onPick)
    val currentDrag by rememberUpdatedState(onDrag)
    Box(modifier.fillMaxWidth().aspectRatio(396f / 218f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) { drawEclipse(drag ?: motion.value, night, day, thumb) }
        Box(Modifier.fillMaxWidth(248f / 396f).aspectRatio(248f / 107f)
            .testTag("appearance-switch").semantics { contentDescription = label; stateDescription = mode }
            .toggleable(dark, interactionSource = null, indication = null, role = Role.Switch) { haptics.selection(); onPick(it) }
            .pointerInput(dark, reduceMotion) {
                var x = 0f
                detectHorizontalDragGestures(
                    onDragStart = { x = if (dark) 1f else -1f },
                    onDragCancel = { currentDrag(null) },
                    onDragEnd = {
                        if ((x >= 0f) != dark) { haptics.selection(); currentPick(!dark) } else currentDrag(null)
                    },
                ) { _, delta ->
                    x += delta * 248 / (60 * size.width)
                    currentDrag((1 - sign(x) * sqrt(abs(x).coerceAtMost(1f))) / 2)
                }
            })
    }
}

/**
 * The phone's own light or dark while Noah shows [shownDark] under [current]; null when Android can't say yet: from
 * API 31 Noah's own choice hides the phone's from the app, and a scheduled dark theme doesn't say whether it's on.
 */
private fun phoneDark(context: Context, current: Appearance, shownDark: Boolean): Boolean? = when {
    current == Appearance.automatic -> shownDark
    Build.VERSION.SDK_INT < 31 -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    else -> when (context.getSystemService(UiModeManager::class.java).nightMode) {
        UiModeManager.MODE_NIGHT_YES -> true; UiModeManager.MODE_NIGHT_NO -> false; else -> null
    }
}
