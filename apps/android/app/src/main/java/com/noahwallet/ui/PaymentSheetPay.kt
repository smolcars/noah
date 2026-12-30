package com.noahwallet.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noahwallet.formatting.BitcoinAmount
import com.noahwallet.formatting.FiatCurrency
import com.noahwallet.localization.tr
import com.noahwallet.send.*
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.LocalReduceMotion
import com.noahwallet.ui.send.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The sheet's payment: Send's own model, controller, journal and effects, without its screens. The request is read at
 * once; the sheet asks only for what the request leaves open (an amount, a Lightning address's optional note), then shows
 * a one-screen summary with Hold to send.
 */
@Composable
internal fun PaymentSheetPay(app: AppModel, request: PaymentSheetRequest, dismiss: SheetDismiss, close: () -> Unit) {
    val context = LocalContext.current
    val presentation = viewModel<SendPresentation>(key = "send-presentation") { SendPresentation(sendModel(app, context)) }
    val model = presentation.model
    val controller = model.controller
    val scope = presentation.viewModelScope
    SendInputs(app, presentation) { }
    SendLifecycle(presentation) { }
    ReviewExpiry(model)
    val refund = rememberSendProgress(presentation, app.session::movements)
    if (!app.walletLock.locked) PaymentSheetSuccess(presentation, dismiss)
    ClosingClearsOwnResult(presentation)
    SendAutoRefresh(app, presentation)
    ReviewOpen(app.openReviews, model.stage == SendStage.review)
    ReviewOpen(app.sendBusy, model.busy || model.stage == SendStage.review)
    PayingOnScreen(presentation, true)
    // The result stays until the sheet is down: clearing it first would show the next step on the way.
    // Another window's payment, shown through the shared controller, is left as it is: the sheet just closes.
    fun done() = dismiss {
        val own = presentation.ownAttempt() ?: return@dismiss true
        controller.acknowledge(expected = own); (!controller.locked).also { if (it) { presentation.motion = null; model.reset() } }
    }
    // "Pay again anyway" reads the same request again, never a different one.
    val actions = SendActions(done = ::done, leave = close, checkStatus = { scope.launch { controller.checkStatus() } },
        startOver = { presentation.motion = null; model.reset(); app.scannedDestination = request.link }, leaveUnresolved = true)
    PaymentSheetContent(presentation, sendEnv(app, presentation.tip, refund, emptyMap()), actions, close)
}

/** What the sheet shows for Send's state. */
internal enum class PaymentSheetPhase { loading, amount, review, unavailable, paying }

internal fun SendModel.sheetPhase(): PaymentSheetPhase = when {
    controller.locked -> PaymentSheetPhase.paying
    showReview && quote != null && payment != null -> PaymentSheetPhase.review
    amountOpen() -> PaymentSheetPhase.amount
    error != null && !busy -> PaymentSheetPhase.unavailable
    else -> PaymentSheetPhase.loading
}

/**
 * Stopped on To after resolving a Lightning address that takes a note, or sent back there by a review that failed (the
 * endpoint can refuse the note itself): the sheet asks for it beside the amount, with the error.
 */
private fun SendModel.noteStop() = stage == SendStage.recipient && !busy && matchingRoute != null &&
    (!progress.recipientConfirmed || error != null)

/**
 * The request is read and leaves something to the payer: an amount (an amountless invoice, LNURL-pay, an address), or an
 * LNURL-pay note, which is asked for even when the endpoint fixes the amount.
 */
internal fun SendModel.amountOpen() = parsed.destinationType != null && !isMax &&
    (noteStop() || (parsed.isAmountEditable && progress.recipientConfirmed))

/** The sheet's Review: the note (if the recipient takes one) and the amount, through Send's own stages. */
internal suspend fun SendModel.submitSheetAmount() {
    if (busy || controller.locked) return
    comment = comment.trim().take(matchingRoute?.commentAllowed ?: 0)
    error = null
    when (stage) {
        // Accepts the recipient with its note; an amount not set yet is confirmed next.
        SendStage.recipient -> continueStage()
        SendStage.method, SendStage.source -> stage = SendStage.amount
        SendStage.amount, SendStage.review -> Unit
    }
    if (stage == SendStage.amount && error == null) continueStage()
}

/**
 * Steps the sheet doesn't show: a fixed LNURL-pay amount, the recommended method and, for an on-chain send both balances
 * can pay, the Ark balance.
 * A review dropped while paused (Send's rule) is prepared again once the sheet is back in front.
 */
@Composable
private fun PaymentSheetAdvance(presentation: SendPresentation) {
    val model = presentation.model
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(model.stage, model.busy, model.error, model.showReview, model.controller.locked) {
        if (model.busy || model.error != null || model.controller.locked) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // A step changes this effect's keys (stage, busy) before it suspends for a quote, so it runs in the view model's
            // scope: here, the change would cancel it. It sets busy before suspending, so the effect can't start it twice.
            presentation.viewModelScope.launch { model.advanceSheet() }
        }
    }
}

private suspend fun SendModel.advanceSheet() {
    when (stage) {
        SendStage.method -> continueStage()
        SendStage.source -> {
            if (source == null) source = sources.firstOrNull { it == SendSource.offchain } ?: sources.firstOrNull()
            continueStage()
        }
        SendStage.review -> if (!showReview) review()
        // An LNURL-pay endpoint that allows one amount (minSendable == maxSendable) leaves nothing to enter.
        SendStage.amount -> PaymentSheetRules.fixedSats(matchingRoute)?.let { amount = it.toString(); continueStage() }
        SendStage.recipient -> Unit
    }
}

/**
 * Only this sheet's confirmed payment closes it, once its journal is acknowledged and [PAYMENT_SHEET_SUCCESS_MILLIS] after its
 * success shows: after the stage's finale, so the payer sees the payment land.
 */
@Composable
internal fun PaymentSheetSuccess(presentation: SendPresentation, dismiss: SheetDismiss) {
    val controller = presentation.model.controller
    val reduceMotion = LocalReduceMotion.current
    val motion = presentation.motion
    val attempt = controller.attempt
    val eligible = !presentation.submitting && controller.state == SendController.State.succeeded &&
        motion?.ending == SendMilestone.sent && attempt != null && attempt.startedAt == presentation.submittedAttemptAt &&
        attempt.receipt?.broadcastRetryPending != true
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentDismiss by rememberUpdatedState(dismiss)
    LaunchedEffect(eligible, attempt, lifecycle) {
        if (!eligible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Eligible only with a sent motion: its stage plays its finale first.
            val elapsed = android.os.SystemClock.elapsedRealtime() - motion.startedAt
            delay(PaymentSheetRules.untilResult(motion, elapsed, reduceMotion) + PAYMENT_SHEET_SUCCESS_MILLIS)
            // Failed journal clearing keeps the result on screen, just like the normal Done button.
            currentDismiss { controller.acknowledge(expected = attempt); !controller.locked }
        }
    }
}

/**
 * Closing the sheet on its own settled result clears it from the journal, as Done does: left there, it would hold every later
 * link at "Finish the current payment". Another window's payment, or one not settled (Send's acknowledge rule), stays. A
 * result whose clearing fails keeps the sheet open, with Send's message, as Done does.
 */
@Composable
internal fun ClosingClearsOwnResult(presentation: SendPresentation) {
    val sheetClose = LocalSheetClose.current
    DisposableEffect(sheetClose, presentation) {
        sheetClose.settle = settle@{
            val own = presentation.ownAttempt() ?: return@settle true
            val controller = presentation.model.controller
            val clearable = controller.state in setOf(SendController.State.succeeded, SendController.State.alreadyPaid,
                SendController.State.failed) && own.receipt?.broadcastRetryPending != true
            controller.acknowledge(expected = own)
            !(clearable && controller.locked)
        }
        onDispose { sheetClose.settle = { true } }
    }
}

/**
 * The attempt this sheet submitted, if the shared controller still holds it. A submission reports success before it returns
 * (an on-chain receipt is still being read), and it's this sheet's only once it has: wait for that, but not for long.
 */
internal suspend fun SendPresentation.ownAttempt(): SendAttempt? {
    withTimeoutOrNull(SUBMISSION_RETURN_MILLIS) { snapshotFlow { submitting }.first { !it } }
    return model.controller.attempt?.takeIf { it.startedAt == submittedAttemptAt }
}

/** How long closing waits for a submission to return: past it, the sheet closes and leaves the result in the journal. */
private const val SUBMISSION_RETURN_MILLIS = 5_000L

/** How long a success stays in view before the sheet returns the payer to the page. */
internal const val PAYMENT_SHEET_SUCCESS_MILLIS = 1_500L

@Composable
internal fun PaymentSheetContent(presentation: SendPresentation, env: SendEnv, actions: SendActions, close: () -> Unit) {
    val model = presentation.model
    // Decoded once here, so moving between steps doesn't flash the initial before the picture.
    val shown = env.copy(recipientImage = rememberLnurlPayImage(model.matchingRoute?.metadata))
    PaymentSheetAdvance(presentation)
    // A step shorter than the sheet keeps its height; a taller one grows it at once (an animated resize slid the content up inside the sheet).
    Column(Modifier.then(LocalSheetFloor.current).fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
        when (model.sheetPhase()) {
            PaymentSheetPhase.loading -> PaymentSheetLoading(Modifier.weight(1f))
            PaymentSheetPhase.amount -> SheetAmount(presentation, shown)
            PaymentSheetPhase.review -> SheetReview(presentation, shown)
            PaymentSheetPhase.unavailable -> SheetUnavailable(presentation, close)
            PaymentSheetPhase.paying -> SheetPaying(presentation, shown, actions)
        }
    }
}

@Composable
internal fun PaymentSheetLoading(modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    Row(modifier.fillMaxWidth().padding(top = 20.dp, bottom = 36.dp).testTag("payment-sheet-loading"),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(20.dp), color = palette.foreground, strokeWidth = 2.dp)
        Text(tr("Reading payment request…"), Modifier.padding(start = 12.dp), style = SendType.body, color = palette.muted)
    }
}

private fun formatted(sats: Long, env: SendEnv) = BitcoinAmount.format(sats, env.unit, env.locale)

/** Who the payment goes to: a Lightning address, the site behind an LNURL, or the kind of request; with its description. */
@Composable
private fun SheetRecipient(model: SendModel, env: SendEnv, modifier: Modifier = Modifier, payment: SendPayment? = null) {
    val palette = LocalPalette.current
    val type = model.parsed.destinationType
    val recipient = PaymentSheetRules.recipient(model.destination, type, model.matchingRoute, env.ownDomain, payment)
    val who = PaymentSheetRules.who(model.destination, type, env.ownDomain)
    Row(modifier.fillMaxWidth().testTag("payment-sheet-recipient"), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        WhoAvatar(who.copy(image = env.recipientImage), 40.dp)
        Column(Modifier.weight(1f)) {
            Text(tr(recipient.title), style = SendType.strong, color = palette.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            recipient.detail?.let { Text(it, style = SendType.line, color = palette.muted, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun ColumnScope.SheetAmount(presentation: SendPresentation, env: SendEnv) {
    val model = presentation.model
    val palette = LocalPalette.current
    val scope = presentation.viewModelScope
    val route = model.matchingRoute
    val allowed = route?.commentAllowed ?: 0
    val focus = remember { FocusRequester() }
    val fixed = model.parsed.amount?.longValueExact() ?: PaymentSheetRules.fixedSats(route)
    LaunchedEffect(fixed) { fixed?.let { model.amount = it.toString() } }
    // The keyboard opens on an amount to enter; an optional note waits for a tap, so a fixed amount shows its Review at once.
    if (fixed == null) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun review() { if (!model.busy) scope.launch { model.submitSheetAmount() } }
    SheetRecipient(model, env, Modifier.padding(top = 4.dp))
    val sats = model.sats
    if (fixed != null) Text(formatted(fixed, env), Modifier.fillMaxWidth().padding(top = 24.dp).testTag("payment-sheet-fixed-amount"),
        style = SendType.summary, color = palette.foreground, textAlign = TextAlign.Center)
    else BasicTextField(model.amount, { typed -> model.amount = typed.filter(Char::isDigit).take(16).trimStart('0') },
        Modifier.fillMaxWidth().padding(top = 24.dp).focusRequester(focus).testTag("payment-sheet-amount"),
        enabled = !model.busy, singleLine = true, textStyle = SendType.summary.copy(color = palette.foreground, textAlign = TextAlign.Center),
        cursorBrush = SolidColor(palette.foreground),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { review() })) { field ->
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (model.amount.isEmpty()) Text("0", style = SendType.summary, color = palette.muted)
            field()
        }
    }
    val fiat = model.btcPrice?.let { FiatCurrency.display(sats, it, model.fiatCurrency, env.locale) }
    Text(listOfNotNull(if (fixed != null) tr("Amount set by payment request") else formatted(sats, env), fiat).joinToString(" · "),
        Modifier.fillMaxWidth().padding(top = 8.dp), style = SendType.line, color = palette.muted, textAlign = TextAlign.Center)
    val available = maxOf(model.arkBalance, model.onchainBalance)
    val range = limitsLine(model, env)
    Text(listOfNotNull(range, tr("{amount} available", formatted(available, env))).joinToString(" · "),
        Modifier.fillMaxWidth().padding(top = 4.dp), style = SendType.small, color = palette.muted, textAlign = TextAlign.Center)
    if (allowed > 0) BasicTextField(model.comment, { model.comment = it.take(allowed) },
        Modifier.fillMaxWidth().padding(top = 20.dp).background(palette.soft, RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("payment-sheet-note"),
        enabled = !model.busy, singleLine = true, textStyle = SendType.body.copy(color = palette.foreground), cursorBrush = SolidColor(palette.foreground),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { review() })) { field ->
        Box {
            if (model.comment.isEmpty()) Text(tr("Add a note (optional)"), style = SendType.body, color = palette.muted)
            field()
        }
    }
    RecipientNotices(model)
    model.error?.let { ErrorLine(it, model, limitError(model, env)) }
    Spacer(Modifier.weight(1f))
    SendPill(tr("Review"), Modifier.fillMaxWidth().padding(top = 20.dp).testTag("payment-sheet-review"), enabled = !model.busy, loading = model.busy) {
        review()
    }
}

@Composable
private fun ColumnScope.SheetReview(presentation: SendPresentation, env: SendEnv) {
    val model = presentation.model
    val controller = model.controller
    val context = LocalContext.current
    val palette = LocalPalette.current
    val quote = model.quote ?: return
    val payment = model.payment ?: return
    SheetRecipient(model, env, Modifier.padding(top = 4.dp), payment)
    Text(formatted(quote.amount, env), Modifier.fillMaxWidth().padding(top = 20.dp).semantics { heading() }.testTag("payment-sheet-amount-summary"),
        style = SendType.summary, color = palette.foreground, textAlign = TextAlign.Center)
    SheetFiatLine(model.btcPrice?.let { FiatCurrency.display(quote.amount, it, model.fiatCurrency, env.locale) })
    SheetSummaryRows(payment, quote, env)
    reviewNote(model, quote, env, presentation.typedBefore)?.let { Text(it, Modifier.padding(top = 8.dp), style = SendType.small, color = palette.muted) }
    controller.message?.let { ErrorLine(it) }
    Spacer(Modifier.weight(1f))
    HoldToSend(formatted(quote.amount, env), enabled = !controller.locked, sending = controller.locked, modifier = Modifier.padding(top = 20.dp)) {
        // A Lightning payment can outlast the sheet: its service starts here, while Noah is visible.
        if (presentation.confirm(payment, quote) && SendRoute.of(payment) == SendRoute.lightning)
            com.noahwallet.services.background.SendPendingService.start(context)
    }
    if (model.parsed.isAmountEditable && !model.isMax && PaymentSheetRules.fixedSats(model.matchingRoute) == null) ChangeAmount(model)
}

/** The amount in fiat; its line is held while the rate loads, so the summary under it doesn't move when the rate arrives. */
@Composable
private fun SheetFiatLine(fiat: String?) {
    val reduceMotion = LocalReduceMotion.current
    val shown by animateFloatAsState(if (fiat != null) 1f else 0f, if (reduceMotion) tween(0) else tween(200), label = "sheet-fiat")
    Text(fiat ?: " ", Modifier.fillMaxWidth().padding(top = 6.dp).graphicsLayer { alpha = shown }
        .then(if (fiat == null) Modifier.clearAndSetSemantics { } else Modifier),
        style = SendType.line, color = LocalPalette.current.muted, textAlign = TextAlign.Center)
}

/** Via, From, Note, fee and total, as Send's review lists them. */
@Composable
private fun SheetSummaryRows(payment: SendPayment, quote: SendQuote, env: SendEnv) = Column(Modifier.padding(top = 12.dp)) {
    val rail = payment.rail()
    ValueRow(tr("Via"), tr(rail.label), icon = railIcon(rail))
    payment.source?.let { ValueRow(tr("From"), tr(it.label)) }
    if (payment.comment.isNotEmpty()) ValueRow(tr("Note"), payment.comment)
    val free = quote.fee == 0L && rail == SendRail.ark
    ValueRow(tr(if (quote.approximate) "Estimated fee" else "Fee"), if (free) tr("Free") else formatted(quote.fee, env), number = !free)
    ValueRow(tr(if (quote.approximate && quote.vtxoIDs.isNullOrEmpty()) "Estimated total" else "Total"), formatted(quote.total, env),
        number = true, divider = false)
}

@Composable
private fun ChangeAmount(model: SendModel) = TextButton({
    model.discardReview(); model.progress = model.progress.copy(railConfirmed = false); model.stage = SendStage.amount
}, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("payment-sheet-change-amount")) {
    Text(tr("Change amount"), style = SendType.line, color = LocalPalette.current.foreground)
}

@Composable
private fun ColumnScope.SheetUnavailable(presentation: SendPresentation, close: () -> Unit) {
    val model = presentation.model
    val palette = LocalPalette.current
    val scope = presentation.viewModelScope
    Text(tr("Noah can't pay this request"), Modifier.padding(top = 4.dp).semantics { heading() }.testTag("payment-sheet-unavailable"),
        style = SendType.title, color = palette.foreground)
    model.error?.let { ErrorLine(it, model) }
    Spacer(Modifier.weight(1f))
    // A lookup or quote that failed can be tried again; a request Noah can't read can't.
    if (model.stage == SendStage.recipient && model.parsed.destinationType != null && model.parsed.error == null) {
        SendPill(tr("Try again"), Modifier.fillMaxWidth().padding(top = 20.dp).testTag("payment-sheet-retry")) { scope.launch { model.continueStage() } }
    }
    SendPill(tr("Close"), Modifier.fillMaxWidth().padding(top = 12.dp), outlined = true, onClick = close)
}

@Composable
private fun ColumnScope.SheetPaying(presentation: SendPresentation, env: SendEnv, actions: SendActions) {
    val model = presentation.model
    val controller = model.controller
    val palette = LocalPalette.current
    val reduceMotion = LocalReduceMotion.current
    val attempt = controller.attempt
    val receipt = attempt?.alreadyPaid ?: attempt?.receipt
    val payment = attempt?.payment ?: model.payment
    // Send's own stage, clock, phase lines and haptics (SendContent's SendingStep), at the sheet's size: the motion
    // started by Hold to send runs on the wall clock and never ahead of the wallet; without one, the ending's last frame.
    val route = payment?.let(SendRoute::of) ?: presentation.motion?.route ?: SendRoute.ark
    val live = presentation.motion?.takeIf { it.route == route }
    val waitingForBlock = receipt?.chainStatus?.kind != com.noahwallet.services.wallet.ChainStatus.Kind.confirmed
    val elapsed by rememberSendClock(live, waitingForBlock, reduceMotion)
    val ending = SendEnding.of(controller.state, attempt, env.refund, stillPaying(live, elapsed, reduceMotion, attempt))
    val motion = live ?: SendMotion(route, 0, staticMilestones(ending, receipt?.broadcastRetryPending == true))
    val started = SendTimeline.started(motion, elapsed, reduceMotion)
    MotionHaptics(presentation, live, started, elapsed)
    val amount = sentAmount(receipt, attempt, payment)
    val who = sentTo(payment, env, presentation.submitted(attempt))
    val confirmedAt = receipt?.chainStatus?.takeIf { it.kind == com.noahwallet.services.wallet.ChainStatus.Kind.confirmed }?.height
    val tip = shownTip(env.tip, confirmedAt)
    val line = sheetPhaseLine(motion, elapsed, formatted(amount, env), tip, confirmedAt, env, attempt, live != null)
    val resultShown = live == null || SendTimeline.resultShown(motion, elapsed, reduceMotion)
    val show = rememberResultReveal(resultShown, reduceMotion)
    val shown = ending.takeIf { resultShown }
    val sent = shown in setOf(SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent)
    Text(sendingTitle(shown, amount, receipt, env), Modifier.padding(top = 8.dp).testTag(if (sent) "send-success" else "send-title"),
        style = SendType.title, color = palette.foreground)
    // Send's success lines and result area point at the proof and details below them, which the sheet doesn't show: the stage
    // says it all. Every other ending keeps its line, which says what happened and what to do.
    val result = shown?.takeIf { !sent && it != SendEnding.sending }
    SheetResultLine(result?.let { resultLine(it, attempt, receipt, formatted(amount, env), who, env) }, show)
    // A success whose status couldn't be saved stays on screen (Done tries again): say why, as Send's result notes do.
    if (sent) controller.message?.let { ErrorLine(it) }
    // The stage sits in the middle of the sheet's spare room; what to do next sits at the bottom.
    Spacer(Modifier.weight(1f))
    // A stopped stage has faded to nothing, so its room goes to the result instead.
    val blank = resultShown && started.any { it.phase == SendPhase.stop }
    SheetStage(blank, line, reduceMotion) { height ->
        SendStage(motion, elapsed, who.copy(name = tr(who.name)), tip, confirmedAt,
            Modifier.fillMaxWidth().padding(top = 4.dp).height(height).testTag("send-stage"))
    }
    Spacer(Modifier.weight(1f))
    if (result != null) Column(Modifier.graphicsLayer { alpha = show.value.coerceIn(0f, 1f) }) {
        ResultArea(result, controller, attempt, receipt, env, actions)
    }
    Spacer(Modifier.height(20.dp))
    // Done's room is kept while paying, so the stage doesn't move up when it appears.
    Column(Modifier.heightIn(min = PAYMENT_SHEET_FOOT)) { SendingFoot(shown, receipt, controller, actions, show) }
}

/** Room for one of Send's result pills under the stage: 52 dp and its 6 dp below. */
private val PAYMENT_SHEET_FOOT = 58.dp

/** Send's phase line under the stage, with a block's confirmations felt as they land. */
@Composable
private fun sheetPhaseLine(motion: SendMotion, elapsed: Long, amount: String, tip: Long?, confirmedAt: Long?, env: SendEnv,
    attempt: SendAttempt?, live: Boolean): PhaseLine? {
    val reduceMotion = LocalReduceMotion.current
    val needed = env.chainNeeded.takeIf { motion.route == SendRoute.chainArk } ?: 1
    val format = remember(env.locale) { java.text.NumberFormat.getIntegerInstance(env.locale) }
    ConfirmationHaptics(attempt, tip?.let { BlockRow.confirmations(it, confirmedAt) } ?: 0, needed, live)
    return SendPhaseLines.of(motion, elapsed, reduceMotion, amount, tip, confirmedAt, needed) { format.format(it) }
}

/** Whether the payment is still under way: by the stage's clock while it runs, else by the attempt. */
private fun stillPaying(live: SendMotion?, elapsed: Long, reduceMotion: Boolean, attempt: SendAttempt?) =
    live?.let { SendTimeline.stillPaying(it, elapsed, reduceMotion) } ?: (attempt?.pending != null)

/** What happened and what to do, fading in with the result. */
@Composable
private fun SheetResultLine(text: String?, show: Animatable<Float, AnimationVector1D>) {
    text ?: return
    Text(text, Modifier.padding(top = 10.dp).graphicsLayer { alpha = show.value.coerceIn(0f, 1f) }, style = SendType.line,
        color = LocalPalette.current.muted)
}

/** The stage's height in the sheet: Send's phone stage is 270 dp; this keeps the picture whole in a short sheet. */
private val PAYMENT_SHEET_STAGE = 190.dp

/** Send's [stage] at the sheet's height, shrinking away once [blank], then the phase [line] under it. */
@Composable
private fun SheetStage(blank: Boolean, line: PhaseLine?, reduceMotion: Boolean, stage: @Composable (Dp) -> Unit) {
    val height by animateDpAsState(if (blank) 0.dp else PAYMENT_SHEET_STAGE, if (reduceMotion) tween(0) else NoahTokens.Motion.snappy(), label = "sheet-stage")
    if (height > 0.dp) stage(height)
    PhaseText(line?.let { phaseText(it) }, line?.done == true, Modifier.padding(top = if (height > 0.dp) 0.dp else 12.dp))
}

/** The sheet's reading of a request, kept pure so it can be checked without a wallet. */
internal object PaymentSheetRules {
    /** Milliseconds from [elapsed] until [motion]'s stage shows its result (SendTimeline.resultShown); 0 once it has. */
    fun untilResult(motion: SendMotion, elapsed: Long, reduceMotion: Boolean): Long {
        val shows = setOf(SendPhase.finale, SendPhase.back, SendPhase.waiting, SendPhase.stop)
        val at = SendTimeline.started(motion, Long.MAX_VALUE / 4, reduceMotion).firstOrNull { it.phase in shows }?.start ?: return 0
        return (at - elapsed).coerceAtLeast(0)
    }

    fun who(destination: String, type: String?, ownDomain: String?): SendWho {
        val value = SendDestination.cleaned(destination)
        return if (type == "lnurl" && !SendDestination.isLightningAddress(value)) SendWho(lnurlHost(value) ?: "", glyph = SendWho.Glyph.lightning)
        else SendWhoRules.of(destination, type, ownDomain)
    }

    fun recipient(destination: String, type: String?, route: SendRecipientRoute?, ownDomain: String?, payment: SendPayment?): SendWhoRules.Recipient {
        if (type != "lnurl") return SendWhoRules.recipient(destination, type, ownDomain, payment).let { it.copy(title = it.title.substringBefore(" · ")) }
        val value = SendDestination.cleaned(destination)
        val description = route?.metadata?.let(::description)
        // An `lnurl1…` names no one; the site it points to does.
        val title = if (SendDestination.isLightningAddress(value)) SendWhoRules.of(destination, type, ownDomain).name
        else lnurlHost(value) ?: "Lightning payment"
        return SendWhoRules.Recipient(title, description, null)
    }

    /** The host an `lnurl1…` points to. */
    fun lnurlHost(value: String): String? = PaymentEncoding.bech32(value.lowercase())?.let { PaymentEncoding.bytes(it.words) }
        ?.toString(Charsets.UTF_8)?.toHttpUrlOrNull()?.host

    /** LUD-06 metadata's `text/plain` entry, the payee's own description. */
    fun description(metadata: String): String? = runCatching {
        Json.parseToJsonElement(metadata).jsonArray.firstNotNullOfOrNull { entry ->
            entry.jsonArray.takeIf { it.size >= 2 && it[0].jsonPrimitive.content == "text/plain" }?.get(1)?.jsonPrimitive?.content
        }
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.take(200)

    /** An LNURL-pay endpoint whose range allows one whole-sats amount: the amount is already chosen, as Send fixes it. */
    fun fixedSats(route: SendRecipientRoute?): Long? = route?.acceptedSats?.takeIf { it.first == it.last }?.first
}
