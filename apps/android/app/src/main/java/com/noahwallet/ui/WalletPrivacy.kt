package com.noahwallet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.noahwallet.localization.tr

internal data class WalletPrivacy(val covered: Boolean = false, val unlock: (() -> Unit)? = null)
internal val LocalWalletPrivacy = compositionLocalOf { WalletPrivacy() }

/** Dialogs have their own windows; every slot stays mounted and shields itself, even if added late. [coverColor]: what it sits on. */
@Composable
internal fun WalletModalContent(cover: @Composable () -> Unit, coverColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.surface,
    content: @Composable () -> Unit) {
    val covered = LocalWalletPrivacy.current.covered
    Box {
        Box(Modifier.walletContentProtection(covered).onPreviewKeyEvent { covered }.pointerInput(covered) {
            if (covered) awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }) { content() }
        if (covered) Box(Modifier.matchParentSize().background(coverColor), contentAlignment = Alignment.Center) { cover() }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun WalletAlertDialog(onDismissRequest: () -> Unit, confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier, dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null, title: (@Composable () -> Unit)? = null, text: (@Composable () -> Unit)? = null) {
    val privacy = LocalWalletPrivacy.current
    // Dialogs shown outside a redesigned screen still get the redesign's monochrome Material (readable text actions).
    com.noahwallet.ui.onboarding.OnboardingTheme {
        AlertDialog(onDismissRequest = { if (!privacy.covered) onDismissRequest() },
            modifier = modifier.semantics { testTagsAsResourceId = true }.windowInsetsPadding(WindowInsets.safeDrawing).avoidHinge(reserveWindow = true),
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
            confirmButton = { WalletModalContent(cover = {
                privacy.unlock?.let { TextButton(it) { Text(tr("Unlock")) } }
            }, content = confirmButton) },
            dismissButton = dismissButton?.let { { WalletModalContent(cover = {}, content = it) } },
            icon = icon?.let { { WalletModalContent(cover = {}, content = it) } },
            title = title?.let { { WalletModalContent(cover = { Text(tr("Noah is locked")) }, content = it) } },
            text = text?.let { { WalletModalContent(cover = { Text(tr("Unlock to see your wallet.")) },
                content = { Box(Modifier.verticalScroll(rememberScrollState())) { it() } }) } })
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
internal fun WalletModalBottomSheet(onDismissRequest: () -> Unit, modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    dragHandle: (@Composable () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    sheetMaxWidth: androidx.compose.ui.unit.Dp = AdaptiveLayout.readableWidth.dp,
    capAboveHorizontalFold: Boolean = true,
    scrimColor: androidx.compose.ui.graphics.Color = BottomSheetDefaults.ScrimColor,
    content: @Composable ColumnScope.() -> Unit) {
    val privacy = LocalWalletPrivacy.current
    val hinges = LocalFoldingFeatures.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val windowHeight = androidx.window.layout.WindowMetricsCalculator.getOrCreate()
        .computeCurrentWindowMetrics(requireNotNull(androidx.activity.compose.LocalActivity.current)).bounds.height()
    val horizontalFold = if (capAboveHorizontalFold) hinges.filter { it.width > it.height }.maxOfOrNull { it.bottom } else null
    // Sheets anchor to the bottom window edge; keep their entire height below a horizontal fold.
    val sheetHeight = with(density) { (windowHeight - (horizontalFold ?: 0)).coerceAtLeast(1).toDp() }
    val verticalFolds = hinges.filter { it.height > it.width }
    val dark = com.noahwallet.ui.onboarding.noahPalette() === com.noahwallet.ui.design.NoahTokens.Dark
    ModalBottomSheet(onDismissRequest = { if (!privacy.covered) onDismissRequest() },
        modifier = modifier.semantics { testTagsAsResourceId = true }.heightIn(max = sheetHeight),
        sheetMaxWidth = sheetMaxWidth, scrimColor = scrimColor,
        sheetState = sheetState, sheetGesturesEnabled = !privacy.covered, dragHandle = dragHandle?.let { handle -> {
            Box(Modifier.fillMaxWidth().heightIn(max = sheetHeight).avoidHinge(verticalFolds).steadySheetTop(),
                contentAlignment = Alignment.Center) { handle() }
        } }) {
        SheetBars(dark)
        Box(Modifier.fillMaxWidth().heightIn(max = (sheetHeight - 56.dp).coerceAtLeast(1.dp)).avoidHinge(verticalFolds)) {
            WalletModalContent(cover = {
                Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(tr("Noah is locked"))
                    privacy.unlock?.let { NoahButton("Unlock", onClick = it) }
                }
            }) { Column(Modifier.steadySheetTop(), content = content) }
        }
    }
}

/**
 * Keeps a sheet still when it's flicked up from where it rests. M3 settles a sheet that's already there with the flick's
 * speed, so it overshoots, stretches and springs back. A flick up from lower down (a partly open sheet) is the sheet's own:
 * it takes that before [SteadySheetTop] sees it.
 *
 * Drags on parts that don't scroll would reach the sheet's own draggable directly, bypassing this; scrolling nothing, this
 * hands them to the sheet through nested scroll instead, as a scrolling list's leftover drags already are.
 */
private fun Modifier.steadySheetTop() = composed {
    nestedScroll(SteadySheetTop).scrollable(rememberScrollableState { 0f }, Orientation.Vertical)
}

private object SteadySheetTop : NestedScrollConnection {
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) = Velocity(0f, available.y.coerceAtMost(0f))
}

/** The window of the dialog or sheet [this] is in; null in the activity's own window. */
private fun android.view.View.dialogWindow(): android.view.Window? =
    generateSequence(parent) { it.parent }.filterIsInstance<androidx.compose.ui.window.DialogWindowProvider>().firstOrNull()?.window

/** A sheet's window sets its bars' icons once, as it opens; they follow Noah's theme when that changes underneath (appearance.md). */
@Composable
private fun SheetBars(dark: Boolean) {
    val view = androidx.compose.ui.platform.LocalView.current
    SideEffect {
        val window = view.dialogWindow() ?: return@SideEffect
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).run {
            isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark
        }
    }
}
