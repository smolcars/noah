package com.noahwallet.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noahwallet.BuildConfig
import com.noahwallet.api.generated.client.V0LnAddressSuggestionsClient
import com.noahwallet.api.generated.client.V0PricesClient
import com.noahwallet.api.generated.models.LightningAddressSuggestionsPayload
import com.noahwallet.send.*
import com.noahwallet.services.server.LightningIdentity
import com.noahwallet.services.server.ServerEndpoint
import com.noahwallet.services.server.value
import com.noahwallet.services.wallet.WalletConfiguration
import com.noahwallet.ui.send.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject

/**
 * Send (docs/native-rewrite/design/send-receive.md): today's SendModel and SendController behind the
 * redesigned steps. [tabBar] reports when the phone's tab bar hides (every step after Amount, back on Done).
 */
@Composable
fun SendScreen(app: AppModel, tabBar: (Boolean) -> Unit = {}, onDone: () -> Unit) {
    val context = LocalContext.current
    val presentation = viewModel<SendPresentation>(key = "send-presentation") { SendPresentation(sendModel(app, context)) }
    val model = presentation.model
    val controller = model.controller
    val scope = presentation.viewModelScope
    val focus = LocalFocusManager.current
    var scanner by rememberSaveable { mutableStateOf(false) }
    fun done() { scope.launch { controller.acknowledge(); if (!controller.locked) { presentation.motion = null; model.reset(); app.refresh() } } }
    SendInputs(app, presentation) { scanner = false }
    SendLifecycle(presentation) { scanner = false; presentation.stopTap() }
    val reduceMotion = com.noahwallet.ui.onboarding.rememberReduceMotion()
    // A review or a recurring approval on screen isn't replaced, as an OS link wouldn't.
    val taps = rememberTapReads({ app.walletLock.locked }) { if (app.openReviews.intValue == 0) presentation.tapped(it, reduceMotion) }
    val tap = presentation.tap
    LaunchedEffect(tap != null) { if (tap != null) { scanner = false; focus.clearFocus() } }
    ReviewExpiry(model)
    val refund = rememberSendProgress(presentation, app.session::movements)
    SendAutoRefresh(app, presentation)
    val estimates = rememberMethodEstimates(app, model)
    val hideBar = sendHidesBar(model)
    SideEffect { tabBar(tap != null || (hideBar && !scanner)) }
    DisposableEffect(Unit) { onDispose { tabBar(false) } }
    BackHandler(!controller.locked && !model.busy && (model.stage != SendStage.amount || model.progress.recipientConfirmed)) { model.back() }
    BackHandler(tap != null) { presentation.stopTap() }
    // Preparing or showing a review: an OS link can't replace it.
    ReviewOpen(app.openReviews, model.stage == SendStage.review)
    ReviewOpen(app.sendBusy, model.busy || model.stage == SendStage.review)
    PayingOnScreen(presentation, model.started)
    if (scanner) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().avoidHinge()) {
            SendScanner(onClose = { scanner = false }) { value -> scanner = false; scope.launch { model.importRecipient(value) } }
        }
        return
    }
    val env = sendEnv(app, presentation.tip, refund, estimates)
    val actions = SendActions(scan = { focus.clearFocus(); scanner = true }, tap = presentation::startTap.takeIf { taps }, done = ::done, leave = onDone,
        checkStatus = { scope.launch { controller.checkStatus() } }, startOver = { presentation.motion = null; model.reset() })
    com.noahwallet.ui.onboarding.OnboardingFrame(null, splitAtWindowCentre = true) {
        Box(if (tap != null) Modifier.clearAndSetSemantics { } else Modifier) { SendContent(presentation, env, actions) }
        SendTapOverlay(tap, { formatted(it, env) }, presentation::stopTap)
    }
}

/**
 * Today's automatic refresh: the status check (which reconciles a transaction and retries a pending broadcast) and,
 * for an on-chain payment, the block row's tip. Entering Send and the loop in [SendAutoRefresh] share its 30 s pacing.
 */
private suspend fun refreshSend(app: AppModel, presentation: SendPresentation) {
    val controller = presentation.model.controller
    if (controller.locked && controller.attempt?.payment?.method == "onchain")
        runCatching { app.session.chainTip() }.getOrNull()?.let { presentation.tip = it }
    controller.checkStatus()
}

/** Send's model wired to the wallet, for Send and the payment sheet alike. */
internal fun sendModel(app: AppModel, context: android.content.Context) = SendModel(SendRuntime.shared(context).controller,
    BuildConfig.APP_VARIANT, app.session::resolveSendRecipient, app.session::quoteSend, app.session::discardSend,
    offerAmount = app.session::sendOfferAmount, payerIdentity = { LnurlPayerIdentity.stored(app.settings) },
    arkDestination = app.session::sendArkDestination)

/** What Send reads from the app as it changes: balances, currency and price, a repeat or scanned payment, and suggestions. */
@Composable
internal fun SendInputs(app: AppModel, presentation: SendPresentation, closeScanner: () -> Unit) {
    val model = presentation.model
    val controller = model.controller
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) {
        model.fiatCurrency = app.preferredCurrency
        app.summary?.let { model.arkBalance = it.balance.ark.spendable.toLong(); model.onchainBalance = it.balance.onchain.confirmed.toLong() }
        runCatching { app.session.pendingSendHashes() }.getOrNull()?.let { model.pendingLightningHashes = it }
        // Within 30 s of the last automatic refresh this waits for the next one instead of skipping it, so an uncertain
        // or storage-blocked payment (with or without a transaction) is always looked at again.
        presentation.refresh.whenDue { refreshSend(app, presentation) }
    }
    LaunchedEffect(app.summary) {
        app.summary?.let { model.arkBalance = it.balance.ark.spendable.toLong(); model.onchainBalance = it.balance.onchain.confirmed.toLong() }
    }
    LaunchedEffect(app.preferredCurrency) {
        model.fiatCurrency = app.preferredCurrency
        model.btcPrice = runCatching { V0PricesClient(app.services.client).fiatPrices(JsonObject(emptyMap())).value().rates[app.preferredCurrency] }
            .getOrNull()?.takeIf { it.isFinite() && it > 0 }
    }
    LaunchedEffect(controller.state, app.repeatPayment) {
        app.repeatPayment?.let { if (!controller.locked) { model.prefill(it, app.preferredCurrency); app.repeatPayment = null } }
    }
    LaunchedEffect(controller.state, app.sendPrefill) {
        // Cleared only once the import finishes: clearing first changes this effect's key and cancels the import mid-lookup.
        app.sendPrefill?.let { prefill -> if (!controller.locked) {
            closeScanner(); model.importPayment(prefill.recipient, prefill.amountSats)
            app.sendPrefill = app.sendPrefill.takeUnless { it === prefill }
        } }
    }
    LaunchedEffect(controller.state, app.scannedDestination) {
        app.scannedDestination?.let { scanned -> if (!controller.locked) {
            // Send's own scanner would cover the request it now shows. Cleared only once the import finishes, as the prefill above.
            closeScanner(); model.reset(); model.importRecipient(scanned)
            app.scannedDestination = app.scannedDestination.takeUnless { it === scanned }
        } }
    }
    LaunchedEffect(model.destination) { suggestRecipients(app, model) }
    var previousStage by rememberSaveable { mutableStateOf(model.stage.name) }
    var previousOutcome by rememberSaveable { mutableStateOf(controller.state.name) }
    LaunchedEffect(model.stage, controller.state) {
        if (previousStage != model.stage.name || previousOutcome != controller.state.name) focus.clearFocus()
        previousStage = model.stage.name; previousOutcome = controller.state.name
    }
    // The invoice note: the amount you had typed before a recipient set its own.
    LaunchedEffect(model.amount, model.stage) { if (model.stage == SendStage.amount) presentation.typedBefore = model.sats }
}

/** The typed recipient's preview, and Noah users matching it once typing pauses. */
private suspend fun suggestRecipients(app: AppModel, model: SendModel) {
    val candidate = model.destination
    coroutineScope {
        // Like suggestions, the lookup waits for typing to pause, so no half-typed domain is asked.
        launch { delay(200); model.previewRecipient() }
        launch {
            val query = SendRecipientService.suggestionQuery(candidate, LightningIdentity.domain(BuildConfig.APP_VARIANT)) ?: return@launch
            delay(200)
            val result = runCatching {
                V0LnAddressSuggestionsClient(app.services.client).lnAddressSuggestions(LightningAddressSuggestionsPayload(query)).value().suggestions
            }.getOrDefault(emptyList())
            if (model.destination == candidate && isActive) model.suggestions = SendRecipientService.withoutOwnAddress(result,
                app.server.state.lightningAddress)
        }
    }
}

/** Pausing drops an unsent review, stopping closes the scanner, and leaving Send resets it (never mid-payment). */
@Composable
internal fun SendLifecycle(presentation: SendPresentation, closeScanner: () -> Unit) {
    val model = presentation.model
    val activity = requireNotNull(LocalActivity.current)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(model, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && !activity.isChangingConfigurations && !model.controller.locked) model.discardReview()
            if (event == Lifecycle.Event.ON_STOP && !activity.isChangingConfigurations) closeScanner()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            if (!activity.isChangingConfigurations) presentation.leave()
        }
    }
}

/** A prepared review expires with its quote: back to the recipient, with the reason. */
@Composable
internal fun ReviewExpiry(model: SendModel) {
    val quote = model.quote
    if (model.showReview && quote != null && !model.controller.locked) LaunchedEffect(quote) {
        quote.prepared?.let { prepared ->
            delay(maxOf(0, SendPrepared.lifetimeMillis - prepared.elapsed()))
            if (!model.controller.locked && model.quote == quote) {
                model.discardReview(); model.stage = if (model.isMax) SendStage.source else SendStage.recipient
                model.error = "This review expired. Review the payment again."
            }
        }
    }
}

/**
 * While Send is visible with a transaction or a Lightning send still paying, the automatic refresh repeats, at most every 30 s across entering Send,
 * leaving the tab and recreating the activity (the pacing lives in the presentation). Check status stays immediate.
 */
@Composable
internal fun SendAutoRefresh(app: AppModel, presentation: SendPresentation) {
    val controller = presentation.model.controller
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val txid = controller.attempt?.receipt?.txid
    val onchain = controller.locked && controller.attempt?.payment?.method == "onchain"
    // This attempt's Lightning send while bark is still paying it.
    val pending = controller.attempt?.pending?.paymentHash
    LaunchedEffect(pending, app.isWalletSuspended) {
        if (pending == null || app.isWalletSuspended) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // The 30 s refresh below still drives it.
            com.noahwallet.send.SendPendingWatch.run(controller) { app.session.pendingSendHashes() }
        }
    }
    val unsettled = txid != null || onchain || pending != null
    LaunchedEffect(txid, onchain, pending, app.isWalletSuspended) {
        if (!unsettled || app.isWalletSuspended) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // The block row's first tip doesn't wait: there's none to refresh yet.
            if (onchain && presentation.tip == null) runCatching { app.session.chainTip() }.getOrNull()?.let { presentation.tip = it }
            while (isActive) presentation.refresh.whenDue { refreshSend(app, presentation) }
        }
    }
}

/** Today's estimates for the method cards; the review's quote stays the authority. */
@Composable
private fun rememberMethodEstimates(app: AppModel, model: SendModel): Map<SendRail, Long> {
    var estimates by remember { mutableStateOf<Map<SendRail, Long>>(emptyMap()) }
    LaunchedEffect(model.stage, model.sats, model.destination) {
        if (model.stage != SendStage.method) return@LaunchedEffect
        val sats = model.sats.takeIf { it > 0 } ?: return@LaunchedEffect
        val request = model.parsed.bip321
        estimates = buildMap {
            for (rail in model.rails) {
                val destination = if (rail == SendRail.onchain) request?.get("onchainAddress") ?: SendDestination.cleaned(model.destination) else null
                if (rail == SendRail.onchain && model.arkBalance < sats) continue
                runCatching { app.session.estimateSendFee(rail, sats, destination) }.getOrNull()?.let { put(rail, it) }
            }
        }
    }
    return estimates
}

/** The phone's tab bar hides after Amount and while a payment runs, but not over a result you can leave. */
private fun sendHidesBar(model: SendModel): Boolean {
    val controller = model.controller
    if (!controller.locked) return model.stage != SendStage.amount
    return controller.state != SendController.State.storageBlocked &&
        !(controller.state == SendController.State.uncertain && controller.attempt?.existingLightning == null && controller.attempt?.pending == null)
}

internal fun sendEnv(app: AppModel, tip: Long?, refund: SendRefund?, estimates: Map<SendRail, Long>): SendEnv {
    val locale = java.util.Locale.forLanguageTag(app.localeIdentifier)
    val address = app.server.state.lightningAddress
    val pendingRound = app.summary?.balance?.let { balance ->
        balance.pendingRoundMessage(com.noahwallet.formatting.BitcoinAmount.format(balance.ark.pendingInRound.toLong(), app.amountUnit, locale))
    }
    return SendEnv(app.amountUnit, locale, BuildConfig.APP_VARIANT, address?.substringAfter('@', "")?.takeIf { it.isNotEmpty() },
        history = app.history.transactions, pendingRound = pendingRound,
        tip = tip, chainNeeded = WalletConfiguration.base(BuildConfig.APP_VARIANT).roundTxRequiredConfirmations.toLong(),
        refund = refund, estimates = estimates, variant = BuildConfig.APP_VARIANT)
}

internal fun keypadInput(amount: String, key: String?, decimal: Boolean): String = when {
    key == null -> amount.dropLast(1)
    key == "." -> if (decimal && '.' !in amount) amount.ifEmpty { "0" } + "." else amount
    key.length == 1 && key[0] in '0'..'9' && amount.length < 18 -> if (amount == "0") key else amount + key
    else -> amount
}

/**
 * The motion follows the controller: each milestone is recorded when the wallet actually reaches it. Returns what a
 * failed Lightning send's records show came back, null until they've been read.
 */
@Composable
internal fun rememberSendProgress(presentation: SendPresentation, movements: suspend () -> List<io.github.niteshbalusu11.bark.Movement>): SendRefund? {
    val controller = presentation.model.controller
    var refund by remember(controller.attempt?.startedAt) { mutableStateOf<SendRefund?>(null) }
    LaunchedEffect(controller.state, controller.attempt?.startedAt) {
        val attempt = controller.attempt
        refund = when {
            controller.state != SendController.State.failed -> null
            attempt?.payment?.method !in SendProgressRules.lightningMethods -> SendRefund.none
            else -> runCatching { SendProgressRules.refund(controller.state, attempt, movements()) }.getOrDefault(SendRefund.none)
        }
    }
    // One State across recompositions: the refund state above is replaced whenever the attempt changes.
    val currentRefund by rememberUpdatedState(refund)
    LaunchedEffect(presentation) {
        snapshotFlow { listOf(controller.state, controller.attempt, presentation.submitting, currentRefund) }.collect {
            val motion = presentation.motion ?: return@collect
            if (controller.state == SendController.State.ready && !presentation.submitting) { presentation.motion = null; return@collect }
            SendProgressRules.milestone(controller.state, controller.attempt, !presentation.submitting, currentRefund)?.let { milestone ->
                presentation.motion = motion.reach(milestone, SystemClock.elapsedRealtime() - motion.startedAt)
            }
        }
    }
    return refund
}

/** A recipient or amount entered, or a review being prepared: a payment someone has started on Send. */
private val SendModel.started get() = destination.isNotBlank() || amount.isNotEmpty() || busy

/** While this screen is in front and [active], automatic recurring payments wait rather than take it over (see [SendController.paying]). */
@Composable
internal fun PayingOnScreen(presentation: SendPresentation, active: Boolean) {
    val controller = presentation.model.controller
    LifecycleResumeEffect(controller, active) {
        controller.paying(presentation, active)
        onPauseOrDispose { controller.paying(presentation, false) }
    }
}

/** Configuration recreation retains only presentation; SendRuntime still owns every submission. */
internal class SendPresentation(val model: SendModel) : ViewModel() {
    /** The motion this screen's hold started; kept across recreation and pose changes so it resumes in place. */
    var motion by mutableStateOf<SendMotion?>(null)
    /** True until the submission's job returns: until then an uncertain state is still being reconciled. */
    var submitting by mutableStateOf(false)
    /** The journaled attempt this presentation submitted; a different window's result cannot close this sheet. */
    var submittedAttemptAt by mutableStateOf<Long?>(null)
    /** Whether [attempt] is this presentation's own payment (none yet, or the one it submitted), not one such as a recurring payment. */
    fun submitted(attempt: SendAttempt?) = attempt == null || submitting || attempt.startedAt == submittedAttemptAt
    /** The motion time whose haptics have already played, so a recreation never repeats them. */
    var hapticsAt = 0L
    /** The amount typed before a recipient (an invoice) set its own, for the review's note. */
    var typedBefore: Long? = null
    /** Send's automatic refresh pacing and the block row's last tip, kept across leaving the tab and recreation. */
    val refresh = SendRefresh()
    var tip by mutableStateOf<Long?>(null)

    /** Holding to send confirms exactly as today's confirm button did: once, for the reviewed quote only. */
    fun confirm(payment: SendPayment, quote: SendQuote): Boolean {
        val controller = model.controller
        if (controller.locked || !model.showReview) return false
        if (model.quote !== quote || model.payment !== payment) return false
        val job = controller.submit(payment, quote) ?: return false
        model.showReview = false
        motion = SendMotion(SendRoute.of(payment), SystemClock.elapsedRealtime())
        hapticsAt = 0L
        submitting = true
        submittedAttemptAt = null
        viewModelScope.launch { try { job.await() } catch (_: Exception) { } finally {
            submittedAttemptAt = controller.attempt?.takeIf { it.payment == payment && it.quote == quote }?.startedAt
            submitting = false
        } }
        return true
    }
    /** Tap to pay on screen: opened to wait for their phone, or by a request read while Amount or To was showing. */
    var tap by mutableStateOf<SendTap?>(null); private set
    fun startTap() { model.error = null; tap = SendTap() }
    /** Stops waiting; a request already read carries on. */
    fun stopTap() { if (tap?.readAt == null) tap = null }

    /** Imports a read [request] as a scan would, once its dots have formed the amount; null is a tag without one. */
    fun tapped(request: String?, reduceMotion: Boolean) {
        val waiting = tap
        if (waiting?.readAt != null || !model.takesRequest) return
        if (request == null) { tap = waiting?.copy(misses = waiting.misses + 1); return }
        // The same phone found again, still touching.
        val link = ServerEndpoint.shortPayment(request)
        val destination = link?.address ?: SendDestination.imported(request)
        val sameRequest = destination == model.destination && (link == null || link.sats == model.parsed.amount?.toLong())
        if (waiting == null && model.progress.recipientConfirmed && sameRequest) return
        val sats = link?.sats ?: runCatching { SendDestination.parse(destination, BuildConfig.APP_VARIANT).amount?.longValueExact() }.getOrNull()
        val shown = SystemClock.elapsedRealtime() + SendTapMotion.millis(reduceMotion)
        tap = SendTap(SystemClock.elapsedRealtime(), sats, waiting?.misses ?: 0)
        viewModelScope.launch {
            try {
                model.importRecipient(request)
                // A request Send can't take says so at once.
                if (model.error == null) delay(shown - SystemClock.elapsedRealtime())
            } finally { tap = null }
        }
    }
    private val SendModel.takesRequest get() = !busy && !controller.loading && !controller.locked &&
        (stage == SendStage.amount || stage == SendStage.recipient)

    fun leave() { stopTap(); if (!model.controller.locked) model.reset() }
    override fun onCleared() { if (!model.controller.locked) model.discardReview() }
}
