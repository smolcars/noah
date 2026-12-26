package com.noahwallet.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noahwallet.localization.tr
import com.noahwallet.send.SendController
import com.noahwallet.send.SendRuntime
import com.noahwallet.ui.home.HomeIcons
import com.noahwallet.ui.launch.PlatformGateRules
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.OnboardingSheet
import com.noahwallet.ui.onboarding.OnboardingTheme
import com.noahwallet.ui.send.SendPill
import com.noahwallet.ui.send.SendType
import kotlinx.coroutines.launch

/** The same launch gates, app lock and Send model, in a small Noah sheet over the calling app. */
@Composable
internal fun PaymentSheet(app: AppModel, close: () -> Unit, openApp: () -> Unit) {
    val activity = LocalActivity.current as FragmentActivity
    val links = viewModel<PaymentLinks>()
    val request = viewModel<PaymentSheetRequest>()
    val send = remember { SendRuntime.shared(activity).controller }
    val scope = rememberCoroutineScope()
    WalletLockEffects(app.walletLock, activity)
    ForegroundStart(app)
    val gate = rememberPlatformGate(app, activity)
    val route = launchRoute(app, gate)
    val step = sheetStep(app, route, gate.ready)
    DropIgnoredLinks(links, step)
    LaunchedEffect(Unit) {
        // A restored task must never replay its original intent or show an unrelated saved payment.
        if (links.pending == null && !request.accepted && !links.blocked) close()
    }
    LaunchedEffect(step, links.pending, send.loading) {
        if (step == LinkStep.open) {
            request.deliver(links, send)
            request.destination?.let { app.scannedDestination = it; request.destination = null }
        }
    }
    val canDismiss = !request.accepted || send.state != SendController.State.submitting
    val locked = app.walletLock.locked
    fun unlock() { scope.launch { app.walletLock.unlock(activity) } }
    PaymentSheetFrame(canDismiss, close) {
        CompositionLocalProvider(LocalWalletPrivacy provides WalletPrivacy(locked, ::unlock)) {
            // The lock cover takes the content's size; give it room for its message and Unlock.
            Box(Modifier.heightIn(min = if (locked) 320.dp else 0.dp)) {
                WalletModalContent(cover = { com.noahwallet.ui.settings.LockCover(app.walletLock.error, app.walletLock.authenticating, ::unlock) }) {
                    PaymentSheetBody(app, links, request, step, close, openApp)
                }
            }
        }
    }
    if (links.blocked && request.accepted && !locked) PaymentInProgress(links)
}

@Composable
private fun PaymentSheetBody(app: AppModel, links: PaymentLinks, request: PaymentSheetRequest, step: LinkStep, close: () -> Unit, openApp: () -> Unit) {
    when {
        step == LinkStep.ignore || (links.blocked && !request.accepted) -> PaymentSheetUnavailable(links.blocked, openApp)
        !request.accepted -> PaymentSheetLoading(Modifier.then(LocalSheetFloor.current).padding(horizontal = 24.dp))
        else -> {
            WalletForeground(app)
            PaymentSheetPay(app, request, close)
        }
    }
}

/** A second link while this sheet's payment is under way: it's not taken. */
@Composable
private fun PaymentInProgress(links: PaymentLinks) = WalletAlertDialog(
    onDismissRequest = { links.blocked = false },
    title = { Text(tr("Payment in progress")) }, text = { Text(tr(PaymentLinks.blockedMessage)) },
    confirmButton = { TextButton({ links.blocked = false }) { Text(tr("OK")) } },
)

/** What the launch gates make of a link: wait, open it, or set it aside (the main window's own rule). */
private fun sheetStep(app: AppModel, route: LaunchRoute, ready: Boolean): LinkStep {
    val checking = !ready && PlatformGateRules.launchResolved(app.launchState) && !app.customServerUnresponsive
    return linkStep(if (app.showsLaunchPreview) LaunchRoute.message else route, app.walletLock.locked,
        checking, app.launchState, app.error != null, app.isWalletSuspended)
}

/**
 * A short sheet sized to its content; it scrolls only when the window can't fit it (small screens, large text). Each step
 * keeps at least the tallest height the sheet has had ([LocalSheetFloor]), so it grows when a step needs more and never
 * shrinks back while open.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun PaymentSheetFrame(canDismiss: Boolean, close: () -> Unit, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val floor = remember { SheetFloor(with(density) { PAYMENT_SHEET_FLOOR.roundToPx() }) }
    val keyboard = WindowInsets.isImeVisible
    SideEffect { floor.keyboard = keyboard }
    val currentCanDismiss by rememberUpdatedState(canDismiss)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != SheetValue.Hidden || currentCanDismiss })
    BackHandler { if (canDismiss) close() }
    OnboardingTheme {
        OnboardingSheet({ if (canDismiss) close() }, sheet, padded = false) {
            val palette = LocalPalette.current
            Column(Modifier.fillMaxWidth().testTag("payment-sheet")) {
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Pay with Noah"), Modifier.weight(1f), style = SendType.section, color = palette.muted)
                    IconButton(close, enabled = canDismiss, modifier = Modifier.testTag("payment-sheet-close")) {
                        Icon(painterResource(HomeIcons.close), tr("Close"), Modifier.size(20.dp),
                            tint = if (canDismiss) palette.foreground else palette.muted)
                    }
                }
                Box(Modifier.fillMaxWidth().weight(1f, fill = false).layout { measurable, constraints ->
                    floor.room = constraints.maxHeight
                    val placeable = measurable.measure(constraints)
                    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                }.verticalScroll(rememberScrollState())) {
                    CompositionLocalProvider(LocalSheetFloor provides floor.modifier, content = content)
                }
            }
        }
    }
}

/**
 * The sheet's starting height under its title: an amount step's or a short summary's (Via, Fee, Total), so most first steps
 * fit without it changing.
 */
private val PAYMENT_SHEET_FLOOR = 392.dp

/** The tallest the sheet's content has been, in pixels; it only rises. */
@Stable
private class SheetFloor(initial: Int) {
    var height by mutableIntStateOf(initial)

    /** The room the window gives the sheet's content (a short landscape window has little). */
    var room by mutableIntStateOf(Constraints.Infinity)

    /** With the keyboard up the sheet is only its content, so the keyboard and the sheet together cover as little as they can. */
    var keyboard by mutableStateOf(false)

    /**
     * At least [height] tall, but never past [room] (the floor alone never makes the sheet scroll) nor with the [keyboard] up,
     * raising [height] to what it measures.
     */
    val modifier: Modifier = Modifier.onSizeChanged { if (it.height > height) height = it.height }
        .layout { measurable, constraints ->
            val min = if (keyboard) constraints.minHeight else minOf(height, room).coerceIn(constraints.minHeight, constraints.maxHeight)
            val placeable = measurable.measure(constraints.copy(minHeight = min))
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
}

/** The sheet's height floor for the root of each step: room past a step's own content goes above its buttons. */
internal val LocalSheetFloor = staticCompositionLocalOf<Modifier> { Modifier }

@Composable
private fun PaymentSheetUnavailable(blocked: Boolean, openApp: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.then(LocalSheetFloor.current).fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
        Text(tr(if (blocked) PaymentLinks.blockedMessage else "Noah's wallet isn't ready. Open Noah and try again."),
            Modifier.padding(top = 4.dp, bottom = 20.dp), style = SendType.body, color = palette.foreground)
        Spacer(Modifier.weight(1f))
        SendPill(tr("Open Noah to check"), Modifier.fillMaxWidth(), outlined = true, onClick = openApp)
    }
}
