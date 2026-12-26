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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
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
        !request.accepted -> PaymentSheetLoading(Modifier.padding(horizontal = 24.dp))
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

/** A short sheet sized to its content; it scrolls only when the window can't fit it (small screens, large text). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PaymentSheetFrame(canDismiss: Boolean, close: () -> Unit, content: @Composable () -> Unit) {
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
                Box(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) { content() }
            }
        }
    }
}

@Composable
private fun PaymentSheetUnavailable(blocked: Boolean, openApp: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
        Text(tr(if (blocked) PaymentLinks.blockedMessage else "Noah's wallet isn't ready. Open Noah and try again."),
            Modifier.padding(top = 4.dp, bottom = 20.dp), style = SendType.body, color = palette.foreground)
        SendPill(tr("Open Noah to check"), Modifier.fillMaxWidth(), outlined = true, onClick = openApp)
    }
}
