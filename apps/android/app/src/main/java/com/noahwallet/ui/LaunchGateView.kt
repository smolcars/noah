package com.noahwallet.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import com.noahwallet.R
import com.noahwallet.localization.tr
import com.noahwallet.services.launch.LaunchState
import com.noahwallet.services.push.PushNotifications
import com.noahwallet.services.push.PushWork
import com.noahwallet.services.storage.PersistedWalletState
import com.noahwallet.ui.launch.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun LaunchGateView(model: AppModel) {
    val activity = LocalActivity.current as androidx.fragment.app.FragmentActivity
    WalletLockEffects(model.walletLock, activity, autoUnlock = !model.isDemoMode)
    if (model.isDemoMode) {
        androidx.compose.runtime.CompositionLocalProvider(LocalWindowChrome provides remember { WindowChrome() }) {
            LaunchWindow(LaunchRoute.app, covered = false, loading = false) { DemoModeHost(model) }
        }
        return
    }
    val state = model.launchState
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val gate = rememberPlatformGate(model, activity)
    ForegroundStart(model)
    val checking = !gate.ready && PlatformGateRules.launchResolved(state) && !model.customServerUnresponsive
    val covered = model.walletLock.locked
    val focus = LocalFocusManager.current
    LaunchedEffect(covered) { if (covered) focus.clearFocus(force = true) }
    val route = launchRoute(model, gate)
    val loading = isLaunchLoading(route, state, model.error != null)
    val showLoadingMessage = rememberDelayedLaunchLoading(loading)
    val links = androidx.lifecycle.viewmodel.compose.viewModel<PaymentLinks>()
    // The launch preview's links wait for the opened wallet, as they did behind the opening message.
    val linkStep = linkStep(if (model.showsLaunchPreview) LaunchRoute.message else route, model.walletLock.locked, checking, state,
        model.error != null, model.isWalletSuspended)
    DropIgnoredLinks(links, linkStep)
    fun unlock() { scope.launch { model.walletLock.unlock(activity) } }
    androidx.compose.runtime.CompositionLocalProvider(LocalWalletPrivacy provides WalletPrivacy(covered,
        unlock = if (covered) ::unlock else null), LocalWindowChrome provides remember { WindowChrome() }) {
        LaunchWindow(route, covered, loading) {
            LaunchRouteContent(route, model, gate, links.takeIf { linkStep == LinkStep.open }, showLoadingMessage)
        }
    }
    if (!covered) model.error?.let { message ->
        WalletAlertDialog(onDismissRequest = { model.error = null },
            title = { Text(tr("Please try again")) }, text = { Text(tr(message)) },
            confirmButton = { androidx.compose.material3.TextButton({ model.error = null }) { Text(tr("OK")) } })
    }
    if (covered) LaunchCover(model, ::unlock)
}

@Composable
private fun LaunchRouteContent(route: LaunchRoute, model: AppModel, gate: PlatformGate, links: PaymentLinks?, showLoadingMessage: Boolean) {
    when (route) {
        LaunchRoute.customServer -> NoahForm("The custom server isn't responding.") {
            if (model.switchingToDefaultServer) Text(tr("The server isn't responding; switching back…"))
            NoahButton("Use default server", enabled = !model.switchingToDefaultServer) { model.useDefaultEsploraServer() }
        }
        LaunchRoute.message -> if (!isLaunchLoading(route, model.launchState, model.error != null) || showLoadingMessage) {
            LaunchMessage(model.launchState, model.error != null, model::start, model)
        }
        LaunchRoute.loading -> if (showLoadingMessage) LaunchMessage(null, false, model::start, model)
        LaunchRoute.push -> PushNotificationsRequiredScreen(gate.requesting, gate.request)
        LaunchRoute.battery -> com.noahwallet.ui.onboarding.OnboardingFrame(null) { BatteryOptimizationScreen(model, onContinue = gate.recheck) }
        // One branch for the launch preview and the opened wallet, so the same composition carries on when the open finishes.
        LaunchRoute.app -> androidx.compose.foundation.layout.Box(if (model.showsLaunchPreview) Modifier.clearAndSetSemantics {} else Modifier) {
            NoahApp(model, links)
            // Read-only until the open's identity checks pass: this layer takes every touch.
            if (model.showsLaunchPreview) androidx.compose.foundation.layout.Box(Modifier.matchParentSize().pointerInput(Unit) {})
        }
        LaunchRoute.onboarding -> Onboarding(model)
    }
}

/** App lock follows the activity: it locks when the app leaves the screen, and the window stays secure while it's on. */
@Composable
internal fun WalletLockEffects(
    lock: com.noahwallet.ui.settings.WalletLock,
    activity: androidx.fragment.app.FragmentActivity,
    autoUnlock: Boolean = true,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(autoUnlock, lock, lifecycleState, lock.locked, lock.automaticUnlockPending, lock.authenticating) {
        if (autoUnlock && lifecycleOwner.lifecycle.currentState == Lifecycle.State.RESUMED && lock.takeAutomaticUnlock()) {
            // Device-credential fallback can pause/stop the activity. Keep its request alive across that hop.
            scope.launch { lock.unlock(activity) }
        }
    }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, activity, lock) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations) lock.stopped()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    androidx.compose.runtime.DisposableEffect(activity, lock, lock.secure) {
        lock.applySecure(activity.window)
        onDispose { }
    }
}

/**
 * The push and battery gates after launch: [ready] once the gate matches today's inputs, [resolved] once any gate has
 * been decided. [request] asks for notifications (or opens Settings); [recheck] re-reads the gate.
 */
internal class PlatformGate(val ready: Boolean, val resolved: Boolean, val gate: PlatformGateRules.Gate?, val requesting: Boolean,
    val request: () -> Unit, val recheck: () -> Unit)

@Composable
internal fun rememberPlatformGate(model: AppModel, activity: androidx.fragment.app.FragmentActivity): PlatformGate {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val state = model.launchState
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    var requesting by remember { mutableStateOf(false) }
    var permissionStatus by remember { mutableStateOf(PlatformGateRules.Permission.checking) }
    var gateRevision by remember { mutableIntStateOf(0) }
    var resolvedOnboarded by remember { mutableStateOf<Boolean?>(null) }
    var platformGate by remember { mutableStateOf<PlatformGateRules.Gate?>(null) }
    var resolvedGateInputs by remember { mutableStateOf<Triple<Boolean, PlatformGateRules.Permission, Int>?>(null) }
    val gateInputs = Triple(model.onboarded, permissionStatus, gateRevision)
    val gatesReady = resolvedGateInputs == gateInputs && platformPermissionSettled(model.onboarded, permissionStatus)
    fun refreshPermission() {
        resolvedGateInputs = null
        scope.launch {
            val status = withContext(Dispatchers.IO) { PlatformAccess.permission(context) }
            permissionStatus = status
            gateRevision++
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requesting = false; refreshPermission(); scope.launch(Dispatchers.IO) { PushWork.register(context) }
    }
    fun requestPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requesting = true; permissionRequested = true
            scope.launch {
                withContext(Dispatchers.IO) { PlatformAccess.markNotificationsAsked(context) }
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else PlatformAccess.openSettings(activity)
    }
    LaunchedEffect(model.onboarded, model.walletLock.locked, state) {
        if (model.onboarded && !model.walletLock.locked && PlatformGateRules.launchResolved(state)) {
            withContext(Dispatchers.IO) { PushNotifications.ensureChannels(context) }
            permissionStatus = withContext(Dispatchers.IO) { PlatformAccess.permission(context) }
            gateRevision++
            if (PlatformAccess.physical() && permissionStatus == PlatformGateRules.Permission.undetermined && !permissionRequested) requestPermission()
        }
    }
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshPermission()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(model.onboarded, permissionStatus, gateRevision) {
        val (onboarded, status) = model.onboarded to permissionStatus
        platformGate = withContext(Dispatchers.IO) { currentPlatformGate(context, model, onboarded, status) }
        resolvedGateInputs = gateInputs
        if (platformPermissionSettled(onboarded, status)) resolvedOnboarded = onboarded
    }
    return PlatformGate(gatesReady, resolvedOnboarded == model.onboarded, platformGate, requesting, ::requestPermission) { gateRevision++ }
}

private fun platformPermissionSettled(onboarded: Boolean, permission: PlatformGateRules.Permission) =
    !onboarded || permission != PlatformGateRules.Permission.checking

private fun currentPlatformGate(context: android.content.Context, model: AppModel, onboarded: Boolean,
    permission: PlatformGateRules.Permission): PlatformGateRules.Gate? =
    PlatformGateRules.gate(onboarded, PlatformAccess.physical(), permission, PlatformAccess.batteryEnabled(context),
        model.settings.persistedState<PersistedWalletState>(PersistedWalletState.key)?.hasSeenBatteryOptimizationPrompt == true)

/** Each time the app is in front: open the wallet if it isn't, and refresh it and sync it (with delegated maintenance) if it is. */
@Composable
internal fun ForegroundStart(model: AppModel) {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    // Arm the maintenance hold synchronously on ON_START (before HomeBanners' STARTED collector reads VTXOs).
    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START && model.open) model.services.markForegroundEntering()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // A cold launch opens here: sync once it's open, as bark's daemon did at startup before Noah stopped running it.
            model.start()?.join()
            retryFailedOpen(failed = { model.awaitsOpen }) { model.start(retry = true)?.join() }
            if (model.open) {
                model.services.markForegroundEntering()
                model.services.startServerServices()
                model.catchUpInForeground {
                    com.noahwallet.recurring.RecurringRuntime.shared(context).syncForegroundAdmission.run {
                        model.services.syncInForeground(it, entering = true)
                    }
                }
            }
        }
    }
}

internal fun launchRoute(model: AppModel, gate: PlatformGate): LaunchRoute = launchRoute(
    model.launchState, model.customServerUnresponsive, finishingRestore(model), model.showsWallet, model.open, model.onboarded, gate,
)

@Suppress("LongParameterList") // a pure decision over the launch's inputs, which LaunchLoadingTest drives one by one
internal fun launchRoute(state: LaunchState?, customServerUnresponsive: Boolean, finishingRestore: Boolean, showsWallet: Boolean, open: Boolean,
    onboarded: Boolean, gate: PlatformGate): LaunchRoute = when {
    customServerUnresponsive -> LaunchRoute.customServer
    // Stored-phrase recovery is an onboarding step, so Restoring follows it in the same host, as on iOS.
    state == LaunchState.seedWithoutWalletData -> LaunchRoute.onboarding
    !PlatformGateRules.launchResolved(state) -> LaunchRoute.message
    finishingRestore -> LaunchRoute.onboarding
    !gate.ready && !gate.resolved -> LaunchRoute.loading
    showsWallet && onboarded -> gateRoute(gate.gate)
    state == LaunchState.onboarding || (open && !onboarded) -> LaunchRoute.onboarding
    else -> LaunchRoute.message
}

/** A finished onboarding restore shows "Ready" and its balance before Home. */
private fun finishingRestore(model: AppModel) = model.holdRestoreCompletion && model.onboarded && model.step == "restoring"

private fun gateRoute(gate: PlatformGateRules.Gate?) = when (gate) {
    PlatformGateRules.Gate.push -> LaunchRoute.push
    PlatformGateRules.Gate.battery -> LaunchRoute.battery
    null -> LaunchRoute.app
}

/**
 * The window under every route: its background and bottom inset from [LocalWindowChrome], content protection while
 * [covered], and the hinge kept clear. Onboarding and its gate screens split the whole window at a fold themselves;
 * everything else keeps one pane. The wallet app applies that per screen: Home splits the window itself, other tabs keep one pane.
 */
@Composable
private fun LaunchWindow(route: LaunchRoute, covered: Boolean, loading: Boolean, content: @Composable () -> Unit) {
    val fullWindow = route in setOf(LaunchRoute.onboarding, LaunchRoute.push, LaunchRoute.battery)
    val usePalette = fullWindow || loading
    val chrome = LocalWindowChrome.current
    val insets = androidx.compose.foundation.layout.WindowInsets.safeDrawing
    val palette = com.noahwallet.ui.onboarding.noahPalette()
    val background = if (usePalette) palette.background else MaterialTheme.colorScheme.background
    val contentColor = if (usePalette) palette.foreground else MaterialTheme.colorScheme.onBackground
    androidx.compose.material3.Surface(color = background, contentColor = contentColor) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()
            .walletContentProtection(covered)
            .drawBehind {
                chrome.background?.let { drawRect(it) }
                chrome.bottom?.let {
                    val inset = insets.getBottom(this).toFloat()
                    drawRect(it, androidx.compose.ui.geometry.Offset(0f, size.height - inset), androidx.compose.ui.geometry.Size(size.width, inset))
                }
            }
            .windowInsetsPadding(insets)
            .avoidHinge(if (fullWindow || route == LaunchRoute.app) emptyList() else LocalFoldingFeatures.current)) { content() }
    }
}

/** The secure cover over a locked wallet (App lock). */
@Composable
private fun LaunchCover(model: AppModel, unlock: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = {}, properties = androidx.compose.ui.window.DialogProperties(
        dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false,
        securePolicy = androidx.compose.ui.window.SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false,
    )) {
        androidx.compose.material3.Surface(Modifier.fillMaxSize().windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.safeDrawing).avoidHinge(),
            color = com.noahwallet.ui.onboarding.noahPalette().background) {
            com.noahwallet.ui.settings.LockCover(model.walletLock.error, model.walletLock.authenticating, unlock)
        }
    }
}

internal enum class LaunchRoute { customServer, message, loading, push, battery, app, onboarding }

internal const val LAUNCH_LOADING_DELAY_MILLIS = 1_000L

/** Whether [route] is showing the transient "Opening wallet" message rather than a settled screen or error. */
internal fun isLaunchLoading(route: LaunchRoute, state: LaunchState?, openFailed: Boolean): Boolean =
    route == LaunchRoute.loading || (route == LaunchRoute.message && (state == null || (state == LaunchState.existingWallet && !openFailed)))

/** Holds the "Opening wallet" copy for [delayMillis] so fast startups show only the background, never a flash. */
@Composable
internal fun rememberDelayedLaunchLoading(loading: Boolean, delayMillis: Long = LAUNCH_LOADING_DELAY_MILLIS): Boolean {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(loading, delayMillis) {
        if (!loading) {
            visible = false
        } else {
            delay(delayMillis)
            visible = true
        }
    }
    return loading && visible
}

/**
 * A link waits out loading and an unfinished gate check. Onboarding, suspension and every decided gate then drop it, even
 * behind App lock, so it can't open once the gate clears (deep-links.md, Gates); the wallet's tabs wait for unlock.
 */
@Suppress("LongParameterList") // a pure decision over the launch's inputs, which PaymentLinksTest drives one by one
internal fun linkStep(route: LaunchRoute, locked: Boolean, checking: Boolean, state: LaunchState?, openFailed: Boolean, suspended: Boolean) = when {
    checking || isLaunchLoading(route, state, openFailed) -> LinkStep.wait
    route != LaunchRoute.app || suspended -> LinkStep.ignore
    locked -> LinkStep.wait
    else -> LinkStep.open
}

/** Modifier-only shielding preserves remember/NavDisplay state in the covered subtree. */
internal fun Modifier.walletContentProtection(covered: Boolean): Modifier =
    alpha(if (covered) 0f else 1f).then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)

@Composable
private fun LaunchMessage(state: LaunchState?, openFailed: Boolean, retry: () -> Unit, model: AppModel) {
    val message = launchMessage(state, openFailed)
    Column(
        modifier = Modifier.fillMaxSize().readableWidth().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(tr(stringResource(message.first)), style = MaterialTheme.typography.headlineMedium)
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(tr(stringResource(message.second)), textAlign = TextAlign.Center)
        }
        if (state == LaunchState.secureStorageUnavailable || (state == LaunchState.existingWallet && openFailed)) {
            val context = LocalContext.current
            androidx.compose.material3.TextButton({
                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("""Noah support""",
                    """Noah Android ${com.noahwallet.BuildConfig.VERSION_NAME} (${com.noahwallet.BuildConfig.APP_VARIANT}): """ +
                        "saved wallet data could not be safely verified after an update. Data has been kept. Please help me recover access. " +
                        """I will not share my recovery phrase."""))
            }) { Text(tr("Copy support message")) }
        }
        if (state != null) NoahButton("Try again", onClick = retry)
        if (state == LaunchState.seedWithoutWalletData || state == LaunchState.walletDataWithoutSeed) {
            DeleteWalletFallback(model)
        }
    }
}

/** The launch screen's title and message resources for [state]. */
private fun launchMessage(state: LaunchState?, openFailed: Boolean): Pair<Int, Int> = when (state) {
    null -> R.string.launch_loading to R.string.launch_loading_message
    LaunchState.existingWallet -> if (openFailed) {
        R.string.launch_open_failed to R.string.launch_open_failed_message
    } else R.string.launch_loading to R.string.launch_loading_message
    LaunchState.restoreIncomplete -> R.string.launch_restore_incomplete to R.string.launch_restore_incomplete_message
    LaunchState.onboarding -> R.string.launch_welcome to R.string.launch_onboarding_message
    LaunchState.seedWithoutWalletData -> R.string.launch_seed_found to R.string.launch_seed_found_message
    LaunchState.walletDataWithoutSeed -> R.string.launch_seed_needed to R.string.launch_seed_needed_message
    LaunchState.secureStorageUnavailable, LaunchState.invalidSeed, LaunchState.seedConflict ->
        R.string.launch_unlock to R.string.launch_unlock_message
}

/** [color] and [style] restyle the button for stored-phrase recovery (iOS's destructive body text); defaults keep the theme's. */
@Composable
internal fun DeleteWalletFallback(model: AppModel, color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified,
    style: androidx.compose.ui.text.TextStyle? = null) {
    var showingDelete by rememberSaveable { mutableStateOf(false) }
    var confirmation by rememberSaveable { mutableStateOf("") }
    val enabled = model.canDeleteRecoveryWallet
    androidx.compose.material3.TextButton({ showingDelete = true }, enabled = enabled,
        colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = color)) {
        Text(tr("Delete wallet"), style = style ?: androidx.compose.material3.LocalTextStyle.current)
    }
    if (showingDelete) WalletAlertDialog(
        onDismissRequest = { if (enabled) showingDelete = false },
        title = { Text(tr("Delete wallet")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(tr("This removes your wallet and recovery phrase from this device. Make sure you have saved your recovery phrase. Type delete to confirm."))
            androidx.compose.material3.OutlinedTextField(confirmation, { confirmation = it },
                label = { Text(com.noahwallet.ui.settings.SettingsRules.deleteWord) }, enabled = enabled, singleLine = true)
        } },
        dismissButton = { androidx.compose.material3.TextButton({ showingDelete = false }, enabled = enabled) { Text(tr("Cancel")) } },
        confirmButton = { androidx.compose.material3.TextButton({
            model.action("Couldn't delete wallet. Restart Noah and try again.") {
                model.deleteWallet(); showingDelete = false
            }
        }, enabled = enabled && com.noahwallet.ui.settings.SettingsRules.deleteConfirmed(confirmation)) { Text(tr("Delete wallet")) } },
    )
}
