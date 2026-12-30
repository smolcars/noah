package com.noahwallet.ui.send

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.noahwallet.formatting.BitcoinAmount
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.formatting.FiatCurrency
import com.noahwallet.history.HistoryTransaction
import com.noahwallet.localization.tr
import com.noahwallet.send.*
import com.noahwallet.ui.SendPresentation
import com.noahwallet.ui.WalletAlertDialog
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.CircleButton
import com.noahwallet.ui.home.HomeIcons
import com.noahwallet.ui.home.HomeRow
import com.noahwallet.ui.home.tonal
import com.noahwallet.ui.keypadInput
import com.noahwallet.ui.onboarding.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/** What Send shows beyond SendModel and SendController: formatting, history and the chain, from the app or a fixture. */
@Immutable
data class SendEnv(
    val unit: BitcoinAmountUnit,
    val locale: Locale,
    val network: String,
    /** Your Lightning address's domain: addresses on it are Noah users. */
    val ownDomain: String?,
    /** Recent outgoing history (recents) and successful rows (Lightning proof). */
    val history: List<HistoryTransaction> = emptyList(),
    /** Today's pending-round line under "available", already in words. */
    val pendingRound: String? = null,
    /** The chain source's tip, and how many confirmations an on-chain send via Ark waits for. */
    val tip: Long? = null,
    val chainNeeded: Long = 1,
    /** What the wallet recorded coming back from a failed Lightning send; null until read. */
    val refund: SendRefund? = null,
    /** Today's per-rail estimates for the method cards, display only. */
    val estimates: Map<SendRail, Long> = emptyMap(),
    val variant: String = "regtest",
    val recipientImage: ImageBitmap? = null,
)

@Suppress("LongParameterList") // one callback per action, all named at the call
class SendActions(
    val scan: () -> Unit = {},
    /** Opens Tap to pay; null while this phone's NFC is off or missing. */
    val tap: (() -> Unit)? = null,
    /** Done on an ended payment: today's acknowledge, then back to Amount. */
    val done: () -> Unit = {},
    /** Leave while Lightning is still paying or a broadcast is still retrying; the payment carries on. */
    val leave: () -> Unit = {},
    val checkStatus: () -> Unit = {},
    val startOver: () -> Unit = {},
    /** The host has no tab bar to leave by (the recurring approval sheet): unresolved results offer Close ([leave]) too. */
    val leaveUnresolved: Boolean = false,
)

/** One screen of the flow. Sending covers the motion and every ending. */
enum class SendStep { amount, to, method, source, review, sending }

internal fun SendModel.step(): SendStep = when {
    controller.locked -> SendStep.sending
    else -> when (stage) {
        SendStage.amount -> SendStep.amount
        SendStage.recipient -> SendStep.to
        SendStage.method -> SendStep.method
        SendStage.source -> SendStep.source
        SendStage.review -> SendStep.review
    }
}

/** What the result area says for the controller's state. Lines and titles keep today's wording for edge states. */
enum class SendEnding { sending, arkSent, lightningSent, chainSent, pending, refunded, failed, notSent, alreadyPaid, unknown, unavailable;
    companion object {
        /** [failed]: Lightning failed, but a retried invoice's refund can't be tied to this attempt. */
        fun of(state: SendController.State, attempt: SendAttempt?, refund: SendRefund?, stillPaying: Boolean): SendEnding? {
            val route = attempt?.payment?.let(SendRoute::of)
            return when (state) {
                SendController.State.ready -> null
                SendController.State.submitting -> if (stillPaying) pending else sending
                SendController.State.succeeded -> sent(route)
                SendController.State.failed -> failed(route, refund)
                SendController.State.alreadyPaid -> alreadyPaid
                SendController.State.uncertain -> when {
                    route == SendRoute.lightning && attempt.existingLightning != null -> pending
                    attempt?.pending != null -> if (stillPaying) pending else sending
                    else -> unknown
                }
                SendController.State.storageBlocked -> unavailable
            }
        }

        private fun sent(route: SendRoute?) = when (route) {
            SendRoute.ark -> arkSent
            SendRoute.lightning -> lightningSent
            SendRoute.chainArk, SendRoute.chainWallet -> chainSent
            null -> unknown
        }

        private fun failed(route: SendRoute?, refund: SendRefund?) = when {
            route != SendRoute.lightning -> notSent
            refund == SendRefund.recorded -> refunded
            refund == SendRefund.untied -> failed
            else -> notSent
        }
    }
}

/** How a payment reads on Send: the name and the stage's avatar, from the typed destination or the attempt. */
internal object SendWhoRules {
    fun of(destination: String, method: String?, ownDomain: String?): SendWho {
        val value = SendDestination.cleaned(destination)
        return when (method) {
            "lnurl" -> {
                if (!SendDestination.isLightningAddress(value)) return SendWho(short(value), glyph = SendWho.Glyph.lightning)
                val address = value.lowercase(Locale.ROOT)
                val local = address.substringBefore('@')
                val noahUser = ownDomain != null && address.substringAfter('@', "") == ownDomain.lowercase(Locale.ROOT)
                SendWho(if (noahUser) local else address, local.take(1).ifEmpty { null })
            }
            "lightning" -> SendWho("Lightning invoice", glyph = SendWho.Glyph.lightning)
            "offer" -> SendWho("Lightning offer", glyph = SendWho.Glyph.lightning)
            "onchain" -> SendWho(short(value), glyph = SendWho.Glyph.chain)
            "ark" -> SendWho(short(value), glyph = SendWho.Glyph.ark)
            "bip321" -> SendWho("Payment request", glyph = SendWho.Glyph.request)
            else -> SendWho(short(value), glyph = SendWho.Glyph.request)
        }
    }
    /** The type line under a result: Lightning address, Noah user, Bitcoin address and so on. */
    fun kind(type: String?, destination: String, ownDomain: String?): String? = when (type) {
        "lnurl" -> {
            val value = SendDestination.cleaned(destination)
            when {
                !SendDestination.isLightningAddress(value) -> "LNURL-pay"
                value.substringAfter('@').lowercase(Locale.ROOT) == ownDomain?.lowercase(Locale.ROOT) -> "Noah user"
                else -> "Lightning address"
            }
        }
        "onchain" -> "Bitcoin address"
        "lightning" -> "Lightning invoice"
        "bip321" -> "Payment request"
        "ark" -> "Ark address"
        "offer" -> "Lightning offer"
        else -> null
    }
    fun short(value: String) = if (value.length <= 14) value else value.take(4) + "…" + value.takeLast(4)

    /**
     * Who a payment goes to, from what was entered only: a name ([title]), the Lightning address behind a Noah
     * name or an invoice's own description ([detail]), and the [full] address, invoice or request to compare.
     */
    data class Recipient(val title: String, val detail: String?, val full: String?)
    fun recipient(destination: String, method: String?, ownDomain: String?, payment: SendPayment? = null): Recipient {
        val value = SendDestination.cleaned(destination)
        // A payment request shows only the method you picked, as iOS does, and no card until it is prepared.
        if (method == "bip321") {
            return payment?.let { recipient(it.destination, it.method, ownDomain) }.let { Recipient("Payment request", it?.detail, it?.full) }
        }
        return when (method) {
            "lnurl" -> {
                val name = of(destination, method, ownDomain).name
                if (SendDestination.isLightningAddress(value)) Recipient(name, value.lowercase(Locale.ROOT).takeIf { it != name }, null)
                else Recipient(name, null, value)
            }
            "lightning" -> Recipient("Lightning invoice · recipient not named",
                com.noahwallet.send.PaymentEncoding.invoice(value.removePrefix("lightning:"))?.description?.trim()?.takeIf { it.isNotEmpty() }, value)
            else -> Recipient(kind(method, destination, ownDomain) ?: "Payment request", null, value)
        }
    }

    /** Recent recipients from outgoing history (no new storage): payable again, newest first, each once. */
    fun recents(history: List<HistoryTransaction>, network: String, limit: Int = 8): List<String> = history
        .filter { it.direction == "outgoing" && it.movementStatus == "successful" }
        .mapNotNull { row -> (row.repeatPayment?.destination ?: row.destination)?.takeIf { it.isNotEmpty() } }
        .filter { SendDestination.parse(it, network).let { parsed -> parsed.error == null && parsed.destinationType in setOf("lnurl", "ark", "onchain") } }
        .distinctBy { SendDestination.cleaned(it).lowercase(Locale.ROOT) }
        .take(limit)
}

/** Shared-axis (X) transition on the snappy spring; disables SizeTransform so tab-bar hiding never shifts layout vertically. */
private fun AnimatedContentTransitionScope<*>.sendStepTransition(forward: Boolean, reduceMotion: Boolean, shift: Int): ContentTransform {
    if (reduceMotion) {
        return (fadeIn(tween(NoahTokens.Motion.REDUCE_MOTION_FADE_MS)) togetherWith
            fadeOut(tween(NoahTokens.Motion.REDUCE_MOTION_FADE_MS))) using null
    }
    val enter = fadeIn(tween(210, delayMillis = 90, easing = LinearOutSlowInEasing)) +
        slideInHorizontally(NoahTokens.Motion.snappy()) { if (forward) shift else -shift }
    val exit = fadeOut(tween(90, easing = FastOutLinearInEasing)) +
        slideOutHorizontally(NoahTokens.Motion.snappy()) { if (forward) -shift else shift }
    return (enter togetherWith exit) using null
}

/**
 * Send (docs/native-rewrite/design/send-receive.md): today's SendModel steps restyled. Must sit inside
 * [OnboardingFrame], which resolves the pose: one column, two panes split at the fold, or tabletop.
 */
@Composable
internal fun SendContent(presentation: SendPresentation, env: SendEnv, actions: SendActions) {
    val step = presentation.model.step()
    val current = env.copy(recipientImage = rememberLnurlPayImage(presentation.model.matchingRoute?.metadata))
    val reduceMotion = LocalReduceMotion.current
    val shift = with(LocalDensity.current) { 30.dp.roundToPx() }
    AnimatedContent(step, Modifier.fillMaxSize(), label = "send-step", transitionSpec = {
        sendStepTransition(targetState.ordinal >= initialState.ordinal, reduceMotion, shift)
    }) { shown ->
        // Keep an exiting step at its last active height so hiding the tab bar doesn't drop bottom-aligned controls while it fades out.
        val activeHeight = remember { IntArray(1) }
        Box(Modifier.fillMaxSize().clipToBounds().layout { measurable, constraints ->
            val exiting = transition.targetState == EnterExitState.PostExit
            if (!exiting && constraints.hasBoundedHeight) activeHeight[0] = constraints.maxHeight
            val childConstraints = if (exiting && activeHeight[0] > 0) constraints.copy(minHeight = activeHeight[0], maxHeight = activeHeight[0])
            else constraints
            val placeable = measurable.measure(childConstraints)
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
            val height = if (constraints.hasBoundedHeight) constraints.maxHeight else placeable.height
            layout(width, height) { placeable.place(0, 0) }
        }) {
            when (shown) {
                SendStep.amount -> AmountStep(presentation, current, actions)
                SendStep.to -> ToStep(presentation, current, actions)
                SendStep.method -> MethodStep(presentation, current)
                SendStep.source -> SourceStep(presentation, env)
                SendStep.review -> ReviewStep(presentation, current)
                SendStep.sending -> SendingStep(presentation, current, actions)
            }
        }
    }
}

/**
 * A recurring payment's manual approval (iOS `RecurringPaymentsView.approval`): the executor's reviewed [payment] and
 * [quote] on Send's review, then Sending and the result once the controller holds the payment. [confirm] hands the
 * hold to the recurring executor, which submits through the same controller; [paying] is true until that run returns.
 * Back is [cancel]. Must sit inside [OnboardingFrame].
 */
@Composable
internal fun SendApproval(presentation: SendPresentation, payment: SendPayment, quote: SendQuote, env: SendEnv, actions: SendActions,
    paying: Boolean, cancel: () -> Unit, confirm: () -> Unit) {
    val controller = presentation.model.controller
    val reduceMotion = LocalReduceMotion.current
    val shift = with(LocalDensity.current) { 30.dp.roundToPx() }
    AnimatedContent(controller.locked, Modifier.fillMaxSize(), label = "send-approval", transitionSpec = {
        sendStepTransition(targetState, reduceMotion, shift)
    }) { sending ->
        if (sending) SendingStep(presentation, env, actions, reviewed = payment)
        else ReviewPanes(quote.amount, presentation.model.fiatOf(quote.amount, env), payment.destination, payment.method, payment.rail(), payment.source,
            quote, payment, env,
            backEnabled = !paying, back = cancel, notes = {
                reviewNote(null, quote, env, null)?.let { Text(it, Modifier.padding(top = 12.dp), style = SendType.line, color = LocalPalette.current.muted) }
                controller.message?.let { ErrorLine(it) }
            }) {
            HoldToSend(formatted(quote.amount, env), enabled = !paying, sending = paying, modifier = Modifier.padding(bottom = 6.dp), onConfirm = confirm)
        }
    }
}

internal fun SendPayment.rail() = when (SendRoute.of(this)) { SendRoute.ark -> SendRail.ark; SendRoute.lightning -> SendRail.lightning
    else -> SendRail.onchain }

internal fun formatted(sats: Long, env: SendEnv) = BitcoinAmount.format(sats, env.unit, env.locale)

/** Under a ₿ amount with no price to show: the same number in sats, so "₿1,500" reads as 1,500 sats. */
@Composable
private fun satsLine(sats: Long, env: SendEnv): String? =
    if (env.unit == BitcoinAmountUnit.bip177) com.noahwallet.localization.trPlural("{n} sats", sats) else null

/** The amount in the chosen currency, when today's price is known (as the amount step shows it). */
private fun SendModel.fiatOf(sats: Long, env: SendEnv) = btcPrice?.let { FiatCurrency.display(sats, it, fiatCurrency, env.locale) }

/**
 * The step's two parts: [leading] (the amount, title, recipient or stage) and [trailing] (keypad, results,
 * cards, rows and actions). One column on phones; split at the fold (or the centre) when wide; above and
 * below the fold in tabletop.
 */
@Composable
private fun StepPanes(nav: @Composable RowScope.() -> Unit, leadingCentred: Boolean, trailingAt: Alignment.Vertical,
    leading: @Composable ColumnScope.() -> Unit, trailing: @Composable ColumnScope.() -> Unit,
    bottom: (@Composable ColumnScope.() -> Unit)? = null) {
    val pose = LocalPose.current
    val navRow = @Composable { Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically, content = nav) }
    // One column (or tabletop's lower half): [trailing] from the top and [bottom] pinned to the foot, scrolling only if they don't fit.
    val stacked = @Composable { modifier: Modifier ->
        BoxWithConstraints(modifier) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                verticalArrangement = if (bottom != null) Arrangement.SpaceBetween else arrangement(trailingAt)) {
                Column(Modifier.fillMaxWidth(), content = trailing)
                bottom?.let { Column(Modifier.fillMaxWidth(), content = it) }
            }
        }
    }
    when (pose) {
        OnboardingPose.Compact -> Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp).padding(top = 6.dp, bottom = 16.dp)) {
            navRow()
            CompactPanes(leading, trailing, bottom, stacked)
        }
        is OnboardingPose.Wide -> Row(Modifier.fillMaxSize()) {
            Box(Modifier.width(pose.start).fillMaxHeight().padding(start = 34.dp, end = 34.dp, top = 14.dp, bottom = 24.dp),
                contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = OnboardingPose.paneContent.dp).fillMaxSize()) {
                    navRow()
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = if (leadingCentred) Arrangement.Center else Arrangement.Top, content = leading)
                }
            }
            Spacer(Modifier.width(pose.end - pose.start))
            Box(Modifier.weight(1f).fillMaxHeight().imePadding().padding(start = 40.dp, end = 34.dp, top = 22.dp, bottom = 24.dp),
                contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = OnboardingPose.paneContent.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = arrangement(trailingAt)) { trailing(); bottom?.invoke(this) }
            }
        }
        is OnboardingPose.Tabletop -> Column(Modifier.fillMaxSize()) {
            Box(Modifier.height(pose.top).fillMaxWidth().clipToBounds().padding(horizontal = 20.dp).padding(top = 6.dp, bottom = 8.dp),
                contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = OnboardingPose.paneContent.dp).fillMaxSize()) {
                    navRow()
                    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center,
                        content = leading)
                }
            }
            Spacer(Modifier.height(pose.bottom - pose.top))
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().imePadding().padding(horizontal = 20.dp, vertical = 12.dp),
                contentAlignment = Alignment.TopCenter) {
                stacked(Modifier.widthIn(max = OnboardingPose.paneContent.dp).fillMaxSize())
            }
        }
    }
}

/** One column under the nav row: [leading], then [trailing] and [bottom]. */
@Composable
private fun ColumnScope.CompactPanes(leading: @Composable ColumnScope.() -> Unit, trailing: @Composable ColumnScope.() -> Unit,
    bottom: (@Composable ColumnScope.() -> Unit)?, stacked: @Composable (Modifier) -> Unit) {
    val column = Modifier.fillMaxWidth().widthIn(max = 520.dp).align(Alignment.CenterHorizontally)
    // A step with an action at the foot (Hold to send, Done) keeps it pinned and whole: the content above scrolls
    // when it doesn't fit (a short window or large text), and the foot's own top spacing keeps them apart.
    val room = LocalPaneRoom.current
    if (bottom != null) Column(column.weight(1f)) {
        Column(Modifier.fillMaxWidth().weight(1f).onSizeChanged { room?.viewport = it.height }.verticalScroll(rememberScrollState())
            .onSizeChanged { room?.content = it.height }) {
            Column(Modifier.fillMaxWidth(), content = leading)
            Column(Modifier.fillMaxWidth(), content = trailing)
        }
        Column(Modifier.fillMaxWidth(), content = bottom)
    } else {
        Column(column, content = leading)
        stacked(column.weight(1f))
    }
}

/** A compact step's scroll viewport and content heights (px), so a decorative stage can give up room before content does. */
internal class PaneRoom {
    var viewport by mutableIntStateOf(0)
    var content by mutableIntStateOf(0)
}
internal val LocalPaneRoom = staticCompositionLocalOf<PaneRoom?> { null }

private fun arrangement(at: Alignment.Vertical) = when (at) {
    Alignment.Bottom -> Arrangement.Bottom
    Alignment.CenterVertically -> Arrangement.Center
    else -> Arrangement.Top
}

@Composable
private fun RowScope.Back(enabled: Boolean = true, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    // Android's plain 48 dp back, as Settings, Exit and Activity use; its arrow lines up with the content's edge.
    com.noahwallet.ui.activity.BarButton(com.noahwallet.R.drawable.ic_activity_back, tr("Back"),
        Modifier.offset(x = (-12).dp).testTag("send-back").alpha(if (enabled) 1f else .4f)) { if (enabled) { haptics.light(); onClick() } }
}

@Composable
private fun RowScope.Title() {
    Text(tr("Send"), Modifier.weight(1f).semantics { heading() }, style = SendType.title, color = LocalPalette.current.foreground, textAlign = TextAlign.Center)
}

@Composable
private fun RowScope.Scan(enabled: Boolean, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    CircleButton(HomeIcons.scan, tr("Scan"), Modifier.testTag("send-scan")) { if (enabled) { haptics.light(); onClick() } }
}

@Composable
private fun RowScope.Tap(enabled: Boolean, onClick: (() -> Unit)?) {
    val haptics = rememberHaptics()
    if (onClick != null) CircleButton(SendIcons.tap, tr("Tap to pay"), Modifier.padding(end = 8.dp).testTag("send-tap")) {
        if (enabled) { haptics.light(); onClick() }
    }
}

/** The clipboard's first item as text, as Paste reads it. */
internal fun Context.clipboardText(): String? =
    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()

/**
 * Back one step, as today's flow allows; the review's back discards its quote first (today's leaveReview).
 * Returning to To clears the rail and balance choices, so continuing asks for them again.
 */
internal fun SendModel.back() {
    if (controller.locked || busy) return
    when (stage) {
        SendStage.amount -> if (progress.recipientConfirmed) stage = SendStage.recipient
        SendStage.recipient -> when {
            isMax -> stage = SendStage.source
            progress.entry == "amount-first" -> stage = SendStage.amount
            else -> reset()
        }
        SendStage.method -> backToRecipient()
        SendStage.source -> if (isMax) reset() else if (progress.rails.size > 1) stage = SendStage.method else backToRecipient()
        SendStage.review -> backFromReview()
    }
}

private fun SendModel.backToRecipient() {
    progress = progress.copy(railConfirmed = false, sourceConfirmed = isMax && progress.sourceConfirmed)
    stage = SendStage.recipient
}

private fun SendModel.backFromReview() {
    discardReview()
    when {
        isMax -> stage = SendStage.source
        progress.selectedRail == SendRail.onchain && progress.sourceOptions.size > 1 -> stage = SendStage.source
        progress.rails.size > 1 || progress.selectedRailAvailable == false -> stage = SendStage.method
        else -> backToRecipient()
    }
}

// Amount

@Composable
private fun AmountStep(presentation: SendPresentation, env: SendEnv, actions: SendActions) {
    val model = presentation.model
    val haptics = rememberHaptics()
    val scope = presentation.viewModelScope
    val context = LocalContext.current
    val shake = rememberAmountShake()
    val available = maxOf(model.arkBalance, model.onchainBalance)
    val over = !model.isMax && model.parsed.isAmountEditable && model.sats > available
    val editable = model.parsed.isAmountEditable && !model.busy
    LaunchedEffect(model.amount) { if (over) { haptics.error(); shake.shakeAmount() } }
    // Today's import, as Scan does: an amount in the request skips the keypad; one it can't accept stays here with its error.
    fun paste() {
        haptics.light()
        val value = context.clipboardText()?.takeIf { it.isNotBlank() } ?: return
        scope.launch { model.importRecipient(value, stay = true) }
    }
    StepPanes(nav = {
        Spacer(Modifier.weight(1f))
        SendChip(tr("Paste"), Modifier.padding(end = 8.dp).testTag("send-paste-from-amount"), enabled = !model.busy, onClick = ::paste)
        Tap(!model.busy, actions.tap)
        Scan(!model.busy, actions.scan)
    }, leadingCentred = true, trailingAt = Alignment.Bottom, leading = {
        AmountFigures(model, env, available, over, editable, shake)
        AmountNotes(model, env)
    }, trailing = {
        SendKeypad(model.useFiat, editable, Modifier.padding(top = 12.dp),
            keyHeight = if (LocalPose.current is OnboardingPose.Tabletop) 48.dp else 60.dp) { key ->
            model.amount = keypadInput(model.amount, key, model.useFiat)
        }
        // An empty amount continues recipient-first, as today's "Choose recipient first" did.
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SendPill(tr("Clear"), Modifier.weight(3f).testTag("send-clear"), outlined = true,
                enabled = !model.busy && (model.amount.isNotEmpty() || model.destination.isNotEmpty())) {
                haptics.light()
                model.reset(); presentation.typedBefore = null
            }
            SendPill(if (model.busy) tr("Preparing…") else tr("Next"), Modifier.weight(7f).testTag("send-continue"),
                enabled = !model.busy && !over) {
                haptics.light()
                scope.launch { if (model.amount.isEmpty() && !model.progress.recipientConfirmed) model.recipientFirst() else model.continueStage() }
            }
        }
    })
}

/** The amount step's figures: what's available, the typed amount and its other currency (tap to switch). */
@Composable
private fun AmountFigures(model: SendModel, env: SendEnv, available: Long, over: Boolean, editable: Boolean,
    shake: Animatable<Float, AnimationVector1D>) {
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val sats = model.sats
    val text = when {
        model.useFiat -> fiatTyping(model.amount.ifEmpty { "0" }, model.fiatCurrency, env.locale)
        model.amount.isEmpty() -> formatted(0, env)
        else -> formatted(model.amount.toLongOrNull() ?: 0, env)
    }
    Text(if (over) tr("Only {amount} available", formatted(available, env)) else tr("{amount} available", formatted(available, env)),
        Modifier.fillMaxWidth().padding(top = 28.dp), style = SendType.line, color = if (over) palette.failure else palette.muted,
        textAlign = TextAlign.Center)
    Box(Modifier.fillMaxWidth().padding(top = 30.dp).height(72.dp), contentAlignment = Alignment.BottomCenter) {
        AutoFit { AmountFigure(text, model.amount.isEmpty(), shake.value, modifier = Modifier.testTag("send-amount")) }
    }
    val price = model.btcPrice
    val toggle = if (price != null && editable) {
        Modifier.clickableNoRipple { haptics.selection(); model.toggleCurrency() }.testTag("send-currency-toggle")
    } else Modifier
    Row(Modifier.fillMaxWidth().padding(top = 14.dp).height(24.dp).then(toggle),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (price != null) {
            Text(if (model.useFiat) formatted(sats, env) else FiatCurrency.display(sats, price, model.fiatCurrency, env.locale),
                style = SendType.body, color = palette.muted)
            Icon(painterResource(SendIcons.swap), null, Modifier.padding(start = 8.dp).size(16.dp), tint = palette.muted)
        } else satsLine(sats, env)?.let { Text(it, style = SendType.body, color = palette.muted) }
    }
}

/** Under the amount: who it's for, Max, the pending round and fixed-amount notes, and any error. */
@Composable
private fun AmountNotes(model: SendModel, env: SendEnv) {
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val canMax = model.parsed.isAmountEditable && (model.arkBalance > 0 || model.onchainBalance > 0) &&
        (model.destination.isEmpty() || SendFlow.canMax(model.parsed.destinationType, model.parsed.bip321))
    // Recipient-first (a scan or paste without an amount): who it's for while you type the amount.
    if (model.progress.recipientConfirmed && !model.isMax) {
        RecipientLine(model, env, Modifier.fillMaxWidth().padding(top = 10.dp).testTag("send-amount-recipient"))
    }
    Row(Modifier.fillMaxWidth().padding(top = 16.dp).height(32.dp), horizontalArrangement = Arrangement.Center) {
        if (canMax) SendChip(tr("Max"), Modifier.testTag("send-max"), enabled = !model.busy) {
            haptics.light()
            val keep = model.destination.takeIf { it.isNotEmpty() }
            model.maxSend(); keep?.let(model::setRecipient)
        }
    }
    val request = if (model.parsed.isAmountEditable) limitsLine(model, env) else tr("Amount set by payment request")
    listOfNotNull(env.pendingRound, request).forEach {
        Text(it, Modifier.fillMaxWidth().padding(top = 10.dp), style = SendType.small, color = palette.muted, textAlign = TextAlign.Center)
    }
    model.error?.let { ErrorLine(it, model, limitError(model, env)) }
}

/** An amount outside an LNURL-pay recipient's limits names the limit it broke. */
@Composable
internal fun limitError(model: SendModel, env: SendEnv): String? = model.brokenLimit?.let { (below, sats) ->
    val limit = formatted(sats, env)
    if (below) tr("This recipient accepts at least {amount}.", limit) else tr("This recipient accepts at most {amount}.", limit)
}

/** An LNURL-pay recipient's limits worth knowing before Next ([com.noahwallet.send.SendRecipientRoute.shownLimits]). */
@Composable
internal fun limitsLine(model: SendModel, env: SendEnv): String? {
    val (min, max) = model.matchingRoute?.shownLimits(maxOf(model.arkBalance, model.onchainBalance)) ?: return null
    return when {
        min != null && max != null -> tr("Between {min} and {max}", formatted(min, env), formatted(max, env))
        min != null -> tr("Minimum {amount}", formatted(min, env))
        max != null -> tr("Maximum {amount}", formatted(max, env))
        else -> null
    }
}

private fun fiatTyping(amount: String, currency: String, locale: Locale): String {
    val symbol = runCatching { java.util.Currency.getInstance(currency).getSymbol(locale) }.getOrDefault(currency)
    val separator = java.text.DecimalFormatSymbols.getInstance(locale).decimalSeparator
    return symbol + amount.replace('.', separator)
}

/** Shrinks its content to fit the width, so a long amount never clips. */
@Composable
private fun AutoFit(content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content, Modifier.fillMaxWidth()) { measurables, constraints ->
        val placeable = measurables.first().measure(constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity))
        val scale = if (placeable.width > constraints.maxWidth) constraints.maxWidth / placeable.width.toFloat() else 1f
        layout(constraints.maxWidth, placeable.height) {
            placeable.placeWithLayer((constraints.maxWidth - placeable.width) / 2, 0) { scaleX = scale; scaleY = scale
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(.5f, 1f) }
        }
    }
}

private fun Modifier.clickableNoRipple(onClick: () -> Unit) = clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)

@Composable
internal fun ErrorLine(text: String, model: SendModel? = null, shown: String? = null) {
    val context = LocalContext.current
    // A wrong network says so plainly; the parser's own wording ("expected regtest, got mainnet") stays in its error.
    val wrongNetwork = wrongNetwork(model?.destinationError)
    Text(if (wrongNetwork) tr("This address is for a different Bitcoin network.") else model?.destinationError?.localized(context) ?: shown ?: tr(text),
        Modifier.fillMaxWidth().padding(top = 12.dp), style = SendType.small,
        color = LocalPalette.current.failure, textAlign = TextAlign.Center)
}

/** An address for another Bitcoin network (the parser's own error, kept for its wording elsewhere). */
private fun wrongNetwork(error: com.noahwallet.send.SendDestinationError?): Boolean {
    val mismatch = { e: com.noahwallet.send.SendDestinationError -> e is com.noahwallet.send.SendDestinationError.NetworkMismatch }
    return error != null && (mismatch(error) || (error is com.noahwallet.send.SendDestinationError.InvalidMethods && error.errors.all(mismatch)))
}

// To

@Composable
private fun ToStep(presentation: SendPresentation, env: SendEnv, actions: SendActions) {
    val model = presentation.model
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val scope = presentation.viewModelScope
    val context = LocalContext.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    fun next() { focus.clearFocus(); scope.launch { model.continueStage() } }
    val typed = model.destination.isNotEmpty()
    val parsed = remember(model.destination) { SendDestination.parse(model.recipientAddress, env.network) }
    // Another network's address can't be paid (acceptRecipient refuses any parse error): say so under the field, and Next waits.
    val otherNetwork = typed && wrongNetwork(parsed.error)
    StepPanes(nav = {
        Back { model.back() }
        // Keeps the title centred.
        if (actions.tap != null) Spacer(Modifier.width(48.dp))
        Title()
        Tap(!model.busy, actions.tap)
        Scan(!model.busy, actions.scan)
    }, leadingCentred = false, trailingAt = Alignment.Top, leading = {
        if (model.sats > 0 && !model.isMax) Text(formatted(model.sats, env), Modifier.padding(top = 6.dp), style = SendType.summary, color = palette.foreground)
        ToField(model.destination, model::setRecipient, !model.busy, onPaste = {
            context.clipboardText()?.let { value ->
                haptics.light(); focus.clearFocus(); scope.launch { model.importRecipient(value) }
            }
        }, onDone = ::next, modifier = Modifier.padding(top = 18.dp))
        WrongNetworkNote(otherNetwork)
    }, trailing = {
        if (!typed) Recents(env) { destination -> haptics.light(); scope.launch { model.importRecipient(destination) } }
        else if (!otherNetwork) Results(model, env, parsed.destinationType, ::next)
        RecipientNote(model)
        ToErrors(model, otherNetwork)
        if (typed) SendPill(if (model.busy || model.resolvingRecipient) tr("Preparing…") else tr("Next"),
            Modifier.fillMaxWidth().padding(top = 20.dp).testTag("send-continue"),
            enabled = !model.busy && !model.resolvingRecipient && !otherNetwork) {
            haptics.light(); next()
        }
    })
}

/** The To step's errors; another network's is already under the field. */
@Composable
private fun ToErrors(model: SendModel, otherNetwork: Boolean) {
    if (!otherNetwork) model.error?.let { ErrorLine(it, model) }
    model.controller.message?.let { ErrorLine(it) }
}

/** Under the To field when the address is for another network: what's wrong and what to do. */
@Composable
private fun WrongNetworkNote(shown: Boolean) {
    if (!shown) return
    val palette = LocalPalette.current
    Column(Modifier.padding(top = 10.dp, start = 18.dp, end = 18.dp).testTag("send-wrong-network")) {
        Text(tr("This address is for a different Bitcoin network."), style = SendType.line, color = palette.failure)
        Text(tr("Use an address for this network."), style = SendType.line, color = palette.foreground)
    }
}

/** The recipient's note, when its Lightning address takes one, and a notice when the note takes Ark away. Then what Noah will
 *  share with the address as LUD-18 payer data, shown before the quote sends it. */
@Composable
private fun RecipientNote(model: SendModel) {
    val route = model.matchingRoute ?: return
    if (route.commentAllowed > 0) NoteField(model.comment, { model.comment = it }, route.commentAllowed, !model.busy)
    RecipientNotices(model)
}

/** Under the note: when the note takes Ark away, and what Noah will share with the address as LUD-18 payer data. */
@Composable
internal fun RecipientNotices(model: SendModel) {
    if (model.noteSendsOverLightning) {
        Text(tr("Adding a note will send this payment over Lightning."), Modifier.padding(top = 8.dp), style = SendType.small,
            color = LocalPalette.current.muted)
    }
    val notice = when (model.payerShare) {
        LnurlPayerData.Share.nameAndAddress -> tr("Your name and Lightning address will be shared with this recipient.")
        LnurlPayerData.Share.nameOnly -> tr("Your name will be shared with this recipient.")
        LnurlPayerData.Share.addressOnly -> tr("Your Lightning address will be shared with this recipient.")
        null -> return
    }
    Text(notice, Modifier.padding(top = 8.dp).testTag("send-payer-notice"), style = SendType.small, color = LocalPalette.current.muted)
}

/** Before you type: recent recipients from history, each a tap to [pick]. */
@Composable
private fun Recents(env: SendEnv, pick: (String) -> Unit) {
    val palette = LocalPalette.current
    val recents = remember(env.history) { SendWhoRules.recents(env.history, env.network) }
    if (recents.isEmpty()) return
    Section(tr("Recent"))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        recents.forEach { destination ->
            val type = SendDestination.parse(destination, env.network).destinationType
            val who = SendWhoRules.of(destination, type, env.ownDomain)
            Column(Modifier.width(60.dp).clickableNoRipple { pick(destination) }
                .semantics(mergeDescendants = true) { }, horizontalAlignment = Alignment.CenterHorizontally) {
                WhoAvatar(who, 56.dp,
                    SendType.initial.copy(fontSize = androidx.compose.ui.unit.TextUnit(22f, androidx.compose.ui.unit.TextUnitType.Sp)))
                Text(who.name.substringBefore('@'), Modifier.padding(top = 6.dp),
                    style = SendType.small.copy(fontSize = androidx.compose.ui.unit.TextUnit(12f, androidx.compose.ui.unit.TextUnitType.Sp)),
                    color = palette.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** What you typed, as a payable result, and Noah users whose names match it. */
@Composable
private fun Results(model: SendModel, env: SendEnv, type: String?, next: () -> Unit) {
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    Section(tr("Results"))
    val recipient = model.recipientAddress
    val kind = SendWhoRules.kind(type, recipient, env.ownDomain)
    val suggestions = model.suggestions.filter { it.lowercase(Locale.ROOT) != SendDestination.cleaned(model.destination).lowercase(Locale.ROOT) }
    if (kind != null) {
        val who = SendWhoRules.of(recipient, type, env.ownDomain)
        val subtitle = listOfNotNull(tr(kind), if (model.matchingRoute != null) tr("Recipient verified") else null).joinToString(" · ")
        WhoRow(who.copy(name = tr(who.name), image = env.recipientImage), subtitle, divider = suggestions.isNotEmpty(), enabled = !model.busy,
            busy = model.resolvingRecipient || model.busy, modifier = Modifier.testTag("send-result")) { haptics.light(); next() }
    }
    suggestions.forEachIndexed { index, suggestion ->
        WhoRow(SendWhoRules.of(suggestion, "lnurl", env.ownDomain).copy(name = suggestion), tr("Noah user"), divider = index < suggestions.lastIndex,
            enabled = !model.busy) {
            haptics.light(); model.setRecipient(suggestion); next()
        }
    }
    if (kind == null && suggestions.isEmpty() && !model.resolvingRecipient)
        Text(tr("No matches"), Modifier.padding(top = 12.dp), style = SendType.small, color = palette.muted)
}

@Composable
private fun Section(title: String) {
    Text(title, Modifier.padding(top = 22.dp, bottom = 8.dp).semantics { heading() }, style = SendType.section, color = LocalPalette.current.muted)
}

@Composable
private fun NoteField(value: String, onValue: (String) -> Unit, limit: Int, enabled: Boolean) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(top = 18.dp).heightIn(min = 52.dp).tonal(RoundedCornerShape(26.dp), palette.soft).padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(value, onValue, Modifier.weight(1f).padding(vertical = 14.dp).testTag("send-note"), enabled = enabled,
            textStyle = SendType.body.copy(color = palette.foreground), cursorBrush = SolidColor(palette.orange), maxLines = 3,
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) Text(tr("Add a note"), style = SendType.body, color = palette.muted)
                    inner()
                }
            })
        Text("${value.length}/$limit", Modifier.padding(start = 8.dp), style = SendType.small,
            color = if (value.length > limit) palette.failure else palette.muted)
    }
}

// Method and balance

internal fun railIcon(rail: SendRail) = when (rail) { SendRail.ark -> SendIcons.ark; SendRail.lightning -> HomeIcons.lightning
    SendRail.onchain -> HomeIcons.chain }

/** A card's line: the SDK's fee estimate, labelled as one; without an estimate, just the timing (never a zero fee). */
@Composable
private fun railLine(rail: SendRail, fee: Long?, env: SendEnv): String = when (rail) {
    SendRail.ark -> when (fee) { null -> tr("Instantly"); 0L -> tr("Instant · free"); else -> tr("Instant · {fee} fee", formatted(fee, env)) }
    SendRail.lightning -> fee?.let { tr("Seconds · {fee} fee", formatted(it, env)) } ?: tr("Usually in seconds")
    SendRail.onchain -> fee?.let { tr("About 20 min · {fee} fee", formatted(it, env)) } ?: tr("In about 20 minutes")
}

@Composable
private fun RecipientLine(model: SendModel, env: SendEnv, modifier: Modifier) {
    val who = SendWhoRules.of(model.destination, model.parsed.destinationType, env.ownDomain)
    val name = tr(who.name)
    val line = tr("to {recipient}", name)
    // Keep the picture next to the name, including when "to" follows it in Japanese and Korean.
    val prefix = if (env.recipientImage != null && line.endsWith(name)) line.dropLast(name.length).trimEnd() else ""
    val muted = LocalPalette.current.muted
    Row(modifier.semantics(mergeDescendants = true) { contentDescription = line }, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
        if (prefix.isNotEmpty()) Text(prefix, style = SendType.body, color = muted, maxLines = 1)
        if (env.recipientImage != null) WhoAvatar(who.copy(image = env.recipientImage), 28.dp)
        Text(if (prefix.isEmpty()) line else name, style = SendType.body, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MethodStep(presentation: SendPresentation, env: SendEnv) {
    val model = presentation.model
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val scope = presentation.viewModelScope
    val rails = model.rails
    val availability = model.availability
    val best = SendFlow.recommend(rails, availability)
    StepPanes(nav = { Back { model.back() }; Title(); Spacer(Modifier.width(40.dp)) }, leadingCentred = false, trailingAt = Alignment.Top, leading = {
        Text(tr("How to send {amount}", formatted(model.sats, env)), Modifier.padding(top = 18.dp).semantics { heading() }, style = SendType.big,
            color = palette.foreground)
        if (env.recipientImage != null) RecipientLine(model, env, Modifier.padding(top = 12.dp))
        Text(tr("Choose payment method"), Modifier.padding(top = 12.dp), style = SendType.small, color = palette.muted)
    }, trailing = {
        Column(Modifier.padding(top = 22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rails.forEach { rail ->
                val available = availability[rail.name] == true
                RailCard(railIcon(rail), tr(rail.label),
                    if (available) railLine(rail, env.estimates[rail], env) else tr("Insufficient funds for this payment method."),
                    best = available && rail == best && rails.size > 1, enabled = available && !model.busy, selected = model.progress.railConfirmed &&
                        model.progress.selectedRail == rail,
                    modifier = Modifier.testTag("send-rail-${rail.name}")) {
                    haptics.selection()
                    model.progress = model.progress.copy(selectedRail = rail, railConfirmed = true)
                    scope.launch { model.continueStage() }
                }
            }
        }
        model.error?.let { ErrorLine(it, model) }
    })
}

@Composable
private fun SourceStep(presentation: SendPresentation, env: SendEnv) {
    val model = presentation.model
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    val scope = presentation.viewModelScope
    StepPanes(nav = { Back { model.back() }; Title(); Spacer(Modifier.width(40.dp)) }, leadingCentred = false, trailingAt = Alignment.Top, leading = {
        Text(tr("Choose balance"), Modifier.padding(top = 18.dp).semantics { heading() }, style = SendType.big, color = palette.foreground)
        if (!model.isMax) Text(tr("Send {amount}", formatted(model.sats, env)), Modifier.padding(top = 12.dp), style = SendType.small, color = palette.muted)
    }, trailing = {
        Column(Modifier.padding(top = 22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SendSource.entries.forEach { source ->
                val balance = if (source == SendSource.offchain) model.arkBalance else model.onchainBalance
                RailCard(if (source == SendSource.offchain) SendIcons.ark else HomeIcons.chain, tr(source.label),
                    tr("{amount} available", formatted(balance, env)),
                    best = false, enabled = source in model.sources && !model.busy, selected = model.source == source,
                    modifier = Modifier.testTag("send-source-${source.name}")) {
                    haptics.selection(); model.source = source
                    scope.launch { model.continueStage() }
                }
            }
        }
        model.error?.let { ErrorLine(it, model) }
    })
}

// Review

@Composable
private fun ReviewStep(presentation: SendPresentation, env: SendEnv) {
    val context = LocalContext.current
    val model = presentation.model
    val controller = model.controller
    val haptics = rememberHaptics()
    val scope = presentation.viewModelScope
    val quote = model.quote
    val payment = model.payment
    val ready = (model.showReview || controller.locked) && quote != null && payment != null
    val amount = quote?.amount ?: model.sats
    ReviewPanes(amount, model.fiatOf(amount, env), model.destination, model.parsed.destinationType, model.progress.selectedRail, model.source,
        quote, payment, env, backEnabled = !model.busy, back = model::back, notes = {
            reviewNote(model, quote, env,
                presentation.typedBefore)?.let { Text(it, Modifier.padding(top = 12.dp), style = SendType.line, color = LocalPalette.current.muted) }
            model.error?.let { ErrorLine(it, model) }
            controller.message?.let { ErrorLine(it) }
        }) {
        if (ready) HoldToSend(formatted(amount, env), enabled = !controller.locked, sending = controller.locked, modifier = Modifier.padding(bottom = 6.dp)) {
            // A Lightning payment can outlast the screen: its service starts here, while Noah is visible.
            if (presentation.confirm(payment, quote) && SendRoute.of(payment) == SendRoute.lightning)
                com.noahwallet.services.background.SendPendingService.start(context)
        } else SendPill(if (model.busy) tr("Preparing…") else tr("Next"), Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("send-continue"),
            enabled = !model.busy) {
            haptics.light(); scope.launch { model.continueStage() }
        }
    }
}

/** The review's layout: "Send ₿X", who it goes to, the rows, then [notes] and [action] (Hold to send) at the foot. */
@Composable
private fun ReviewPanes(amount: Long, fiat: String?, destination: String, method: String?, rail: SendRail?, source: SendSource?, quote: SendQuote?,
    payment: SendPayment?, env: SendEnv, backEnabled: Boolean, back: () -> Unit, notes: @Composable ColumnScope.() -> Unit,
    action: @Composable ColumnScope.() -> Unit) {
    val palette = LocalPalette.current
    val tabletop = LocalPose.current is OnboardingPose.Tabletop
    val rows = @Composable { ReviewRows(source, quote, payment, rail, env, if (tabletop) 16.dp else 24.dp) }
    StepPanes(nav = { Back(backEnabled, back); Spacer(Modifier.weight(1f)) }, leadingCentred = false, trailingAt = Alignment.Bottom, leading = {
        Text(tr("Send {amount}", formatted(amount, env)), Modifier.padding(top = 18.dp).semantics { heading() }.testTag("send-review-title"),
            style = SendType.big, color = palette.foreground)
        (fiat ?: satsLine(amount, env))?.let { Text(it, Modifier.padding(top = 6.dp), style = SendType.body, color = palette.muted) }
        RecipientBlock(destination, method, env, Modifier.padding(top = 20.dp), payment, avatarSize = 40.dp)
        if (tabletop) rows()
    }, trailing = {
        if (!tabletop) rows()
        notes()
    }, bottom = {
        Spacer(Modifier.height(24.dp))
        action()
    })
}

/**
 * "To": the recipient's name and avatar, then the full address or invoice in a soft card, selectable, so it can be compared
 * before sending (and after, on the result). A long invoice shows its first lines and expands in place.
 */
@Composable
private fun RecipientBlock(destination: String, method: String?, env: SendEnv, modifier: Modifier = Modifier, payment: SendPayment? = null,
    avatarSize: Dp = 36.dp) {
    val palette = LocalPalette.current
    val who = SendWhoRules.of(destination, method, env.ownDomain).copy(image = env.recipientImage)
    val recipient = SendWhoRules.recipient(destination, method, env.ownDomain, payment)
    Column(modifier.fillMaxWidth().testTag("send-review-recipient")) {
        Text(tr("To"), Modifier.semantics { heading() }, style = SendType.section, color = palette.muted)
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            ReviewAvatar(who, avatarSize)
            Column(Modifier.weight(1f)) {
                Text(tr(recipient.title), style = SendType.strong, color = palette.foreground)
                recipient.detail?.let { Text(it, style = SendType.line, color = palette.muted) }
            }
        }
        recipient.full?.let { DestinationCard(it, collapses = (payment?.method ?: method) == "lightning", Modifier.padding(top = 12.dp)) }
    }
}

/**
 * The whole destination, mono and muted on a soft card; [collapses] (an invoice) shows its first two lines and its last
 * characters until "Show full invoice" expands it in place.
 */
@Composable
private fun DestinationCard(full: String, collapses: Boolean, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val haptics = rememberHaptics()
    var expanded by rememberSaveable(full) { mutableStateOf(false) }
    var overflows by remember(full) { mutableStateOf(false) }
    val collapsed = collapses && !expanded
    // Light theme: darker than muted, so the identifier clears 4.5:1 on the soft card.
    val ink = if (palette.background.luminance() > .5f) Color(0xFF666666) else palette.muted
    Column(modifier.fillMaxWidth().tonal(RoundedCornerShape(16.dp), palette.soft).padding(start = 16.dp, top = 16.dp, bottom = 16.dp, end = 4.dp)
        .testTag("send-destination")) {
        Row(verticalAlignment = Alignment.Top) {
            androidx.compose.foundation.text.selection.SelectionContainer(Modifier.weight(1f).padding(end = 4.dp)) {
                // Collapsed: its start, then its end, so both can be compared without expanding; TalkBack reads it whole.
                Column(Modifier.fillMaxWidth().animateContentSize()
                    .then(if (collapsed && overflows) Modifier.clearAndSetSemantics { contentDescription = full } else Modifier)) {
                    Text(full, Modifier.fillMaxWidth(), style = SendType.mono, color = ink,
                        maxLines = if (collapsed) 2 else Int.MAX_VALUE, overflow = TextOverflow.Clip,
                        onTextLayout = { if (collapsed) overflows = it.hasVisualOverflow })
                    // Display-only: kept out of selection so a copied range is never a corrupted invoice.
                    if (collapsed && overflows) androidx.compose.foundation.text.selection.DisableSelection {
                        Text("…", style = SendType.mono, color = ink)
                        Text(full.takeLast(12), style = SendType.mono, color = ink)
                    }
                }
            }
            val copyLabel = tr("Copy")
            Box(Modifier.offset(y = (-12).dp).size(48.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .clickable(role = Role.Button, onClickLabel = copyLabel) {
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(copyLabel, full))
                    haptics.success()
                }.semantics { contentDescription = copyLabel }.testTag("send-destination-copy"), contentAlignment = Alignment.Center) {
                Icon(painterResource(SendIcons.copy), null, Modifier.size(18.dp), tint = palette.foreground)
            }
        }
        // Reversible: the full invoice can fold back to its first lines.
        if (collapses && (expanded || overflows)) TextButton({ expanded = !expanded },
            Modifier.heightIn(min = 48.dp).offset(x = (-12).dp).testTag("send-destination-expand")) {
            Text(tr(if (expanded) "Show less" else "Show full invoice"),
                style = SendType.line.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = palette.foreground)
        }
    }
}

@Composable
private fun ReviewRows(source: SendSource?, quote: SendQuote?, payment: SendPayment?, rail: SendRail?, env: SendEnv, top: Dp) {
    Column(Modifier.padding(top = top)) {
        if (rail != null) ValueRow(tr("Via"), tr(rail.label), icon = railIcon(rail))
        if (rail != null) ValueRow(tr("Arrives"),
            arrives(rail, source, env.chainNeeded).let { (words, count) -> if (count == null) tr(words) else tr(words, count) })
        if (quote != null) {
            ValueRow(tr(if (quote.approximate) "Estimated fee" else "Fee"),
                if (quote.fee == 0L && rail == SendRail.ark) tr("Free") else formatted(quote.fee, env), number = quote.fee != 0L || rail != SendRail.ark)
            payment?.source?.let { ValueRow(tr("From"), tr(it.label)) }
            if (!payment?.comment.isNullOrEmpty()) ValueRow(tr("Note"), payment.comment)
            ValueRow(tr(if (quote.approximate && quote.vtxoIDs.isNullOrEmpty()) "Estimated total" else "Total"),
                formatted(quote.total, env), number = true, divider = false)
        }
    }
}

/** The Arrives row's words and count. An Ark-funded on-chain send waits for the round's confirmations (today's setting). */
internal fun arrives(rail: SendRail, source: SendSource?, needed: Long): Pair<String, Long?> = when (rail) {
    SendRail.ark, SendRail.lightning -> "Usually in seconds" to null
    SendRail.onchain -> when {
        source == SendSource.onchain -> "In about 20 minutes" to null
        // The method sheet's "About 20 min" for on-chain, with the blocks it waits for; one block isn't 20 minutes.
        needed <= 1 -> "After one Bitcoin block" to null
        else -> "About 20 min · {count} Bitcoin blocks" to needed
    }
}

/** At most one line of fine print, today's notes first: checkpoint, invoice amount, sweep, estimate. [model] is null for a recurring approval (no typed amount). */
@Composable
internal fun reviewNote(model: SendModel?, quote: SendQuote?, env: SendEnv, typedBefore: Long?): String? = when {
    quote?.checkpoint != null -> tr("An existing Lightning payment will be checked. No new payment will be created.")
    model?.parsed?.amount != null && typedBefore != null && typedBefore > 0 && typedBefore != quote?.amount ->
        tr("The invoice sets the amount to {amount}", formatted(model.parsed.amount!!.toLong(), env))
    !quote?.vtxoIDs.isNullOrEmpty() -> tr("Fee is an estimate set when sent. It comes out of this total.")
    quote?.approximate == true -> tr("Fee is an estimate set when sent. It can rise if more coins are needed.")
    else -> null
}

// Sending and results

/** [reviewed]: the payment just confirmed, until the controller has saved its attempt. */
@Composable
private fun SendingStep(presentation: SendPresentation, env: SendEnv, actions: SendActions, reviewed: SendPayment? = presentation.model.payment) {
    val model = presentation.model
    val controller = model.controller
    val reduceMotion = LocalReduceMotion.current
    val haptics = rememberHaptics()
    val pose = LocalPose.current
    val attempt = controller.attempt
    val receipt = attempt?.alreadyPaid ?: attempt?.receipt
    val payment = attempt?.payment ?: reviewed
    val route = payment?.let(SendRoute::of) ?: presentation.motion?.route ?: SendRoute.ark
    // A live motion runs on the wall clock (so pose changes resume it); otherwise show the ending's last frame.
    val live = presentation.motion?.takeIf { it.route == route }
    val waitingForBlock = receipt?.chainStatus?.kind != com.noahwallet.services.wallet.ChainStatus.Kind.confirmed
    val elapsed by rememberSendClock(live, waitingForBlock, reduceMotion)
    // Without a live motion (a saved attempt), a send bark is still paying shows its pending result at once.
    val ending = SendEnding.of(controller.state, attempt, env.refund,
        live?.let { SendTimeline.stillPaying(it, elapsed, reduceMotion) } ?: (attempt?.pending != null))
    val motion = live ?: SendMotion(route, 0, staticMilestones(ending, receipt?.broadcastRetryPending == true))
    MotionHaptics(presentation, live, SendTimeline.started(motion, elapsed, reduceMotion), elapsed)
    val amount = sentAmount(receipt, attempt, payment)
    val who = sentTo(payment, env, presentation.submitted(attempt))
    val confirmedAt = receipt?.chainStatus?.takeIf { it.kind == com.noahwallet.services.wallet.ChainStatus.Kind.confirmed }?.height
    val tip = shownTip(env.tip, confirmedAt)
    // Ark's swap waits for its confirmations; everything else for one.
    val needed = env.chainNeeded.takeIf { route == SendRoute.chainArk } ?: 1
    val format = remember(env.locale) { java.text.NumberFormat.getIntegerInstance(env.locale) }
    val line = SendPhaseLines.of(motion, elapsed, reduceMotion, formatted(amount, env), tip, confirmedAt, needed) { format.format(it) }
    ConfirmationHaptics(attempt, if (tip != null) BlockRow.confirmations(tip, confirmedAt) else 0, needed, live != null)
    val resultShown = live == null || SendTimeline.resultShown(motion, elapsed, reduceMotion)
    val show = rememberResultReveal(resultShown, reduceMotion)
    val shown = ending.takeIf { resultShown }
    val room = remember { PaneRoom() }
    var stagePx by remember { mutableIntStateOf(0) }
    val fit = stageFit(room, stagePx, pose)
    CompositionLocalProvider(LocalPaneRoom provides room) {
        StepPanes(nav = { }, leadingCentred = false, trailingAt = Alignment.CenterVertically, leading = {
            val sent = shown in setOf(SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent)
            SwapTitle(sendingTitle(shown, amount, receipt, env), SendType.big, Modifier.padding(top = 6.dp).testTag(if (sent) "send-success" else "send-title"))
            val height by stageHeight(resultShown, motion, elapsed, reduceMotion, pose, fit)
            SendingPicture(who, payment, env, motion, elapsed, tip, confirmedAt, line, height, { stagePx = it }, content = {
                // The outcome, who and why sit together at the top.
                ResultLine(shown, attempt, receipt, formatted(amount, env), who, env, controller.message, show)
            })
            LongWait(live, shown, route)
        }, trailing = {
            Column(Modifier.fillMaxWidth().padding(top = 18.dp).graphicsLayer { alpha = show.value.coerceIn(0f, 1f)
                if (!reduceMotion) translationY = 16 * (1 - show.value) * density }) {
                shown?.takeIf { it != SendEnding.sending }?.let { ResultArea(it, controller, attempt, receipt, env, actions) }
            }
        }, bottom = {
            Spacer(Modifier.height(16.dp))
            SendingFoot(shown, receipt, controller, actions, show)
        })
    }
}

/**
 * On a phone the stage takes only the room the rest of the step leaves ([stagePx]: its height now), so every row and action
 * stays in view; with too little it folds away. Null elsewhere, or until measured.
 */
@Composable
private fun stageFit(room: PaneRoom, stagePx: Int, pose: OnboardingPose): Dp? {
    if (pose != OnboardingPose.Compact || room.viewport <= 0) return null
    val fit = with(LocalDensity.current) { (room.viewport - (room.content - stagePx)).toDp() } - 8.dp // less the stage's top padding
    return if (fit < 120.dp) 0.dp else fit
}

/** The stage's height: a stopped stage has faded to nothing, so its room goes to the result instead of an empty gap. */
@Composable
private fun stageHeight(resultShown: Boolean, motion: SendMotion, elapsed: Long, reduceMotion: Boolean, pose: OnboardingPose, fit: Dp?): State<Dp> {
    val blank = resultShown && SendTimeline.started(motion, elapsed, reduceMotion).any { it.phase == SendPhase.stop }
    return androidx.compose.animation.core.animateDpAsState(if (blank) 0.dp else minOf(stageHeight(pose), fit ?: stageHeight(pose)),
        if (reduceMotion) tween(0) else NoahTokens.Motion.snappy(), label = "stage-height")
}

/** Why the result is what it is, under the outcome and recipient; muted for a plain success. */
@Composable
private fun ResultLine(shown: SendEnding?, attempt: SendAttempt?, receipt: SendReceipt?, amount: String, who: SendWho, env: SendEnv,
    message: String?, show: Animatable<Float, AnimationVector1D>) {
    val palette = LocalPalette.current
    // "Payment not sent" says why right under it: today's message, shown once.
    val text = shown?.takeIf { it != SendEnding.sending }?.let { resultLine(it, attempt, receipt, amount, who, env) }
        ?: message?.takeIf { shown == SendEnding.notSent }?.let { tr(it) } ?: return
    val sent = shown in setOf(SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent)
    Text(text, Modifier.padding(top = 8.dp).graphicsLayer { alpha = show.value.coerceIn(0f, 1f) }.testTag("send-result-line"), style = SendType.body,
        color = if (sent) palette.muted else palette.foreground)
}

/**
 * A quiet line once [live] sending has run 8 s with nothing [shown] yet (Lightning has its own "still paying" ending);
 * nothing else changes. Its own timer: the stage's clock stops once the picture is still.
 */
@Composable
private fun LongWait(live: SendMotion?, shown: SendEnding?, route: SendRoute) {
    val waiting = shown == null && route != SendRoute.lightning
    val longWait by produceState(false, live, waiting) {
        value = false
        if (live == null || !waiting) return@produceState
        kotlinx.coroutines.delay((8_000 - (SystemClock.elapsedRealtime() - live.startedAt)).coerceAtLeast(0))
        value = true
    }
    androidx.compose.animation.AnimatedVisibility(longWait, enter = fadeIn(), exit = fadeOut()) {
        Text(tr("Still working… this can take a minute."), Modifier.fillMaxWidth().padding(top = 6.dp), style = SendType.line,
            color = LocalPalette.current.muted, textAlign = TextAlign.Center)
    }
}

/** The result fades and rises in once it's shown (at once when it already was). */
@Composable
internal fun rememberResultReveal(resultShown: Boolean, reduceMotion: Boolean): Animatable<Float, AnimationVector1D> {
    val show = remember { Animatable(if (resultShown) 1f else 0f) }
    LaunchedEffect(resultShown) { if (resultShown) show.animateTo(1f, if (reduceMotion) tween(180) else NoahTokens.Motion.snappy()) }
    return show
}

/** "Sending ₿X" until a result is [shown], then the result's title. */
@Composable
internal fun sendingTitle(shown: SendEnding?, amount: Long, receipt: SendReceipt?, env: SendEnv): String =
    if (shown == null || shown == SendEnding.sending) tr("Sending {amount}", formatted(amount, env)) else resultTitle(shown, amount, receipt, env)

private fun stageHeight(pose: OnboardingPose): Dp = when (pose) {
    is OnboardingPose.Wide -> 330.dp
    is OnboardingPose.Tabletop -> 200.dp
    OnboardingPose.Compact -> 270.dp
}

/** Who it's to, the stage and its phase line. */
@Composable
private fun SendingPicture(who: SendWho, payment: SendPayment?, env: SendEnv, motion: SendMotion, elapsed: Long, tip: Long?, confirmedAt: Long?,
    line: PhaseLine?, stageHeight: Dp, measured: (Int) -> Unit, content: @Composable () -> Unit) {
    // The same To block the review showed: the name, an invoice's description and the whole destination.
    payment?.let { RecipientBlock(it.destination, it.method, env, Modifier.padding(top = 16.dp)) }
    content() // the explanation, under the To block
    Box(Modifier.fillMaxWidth().onSizeChanged { measured(it.height) }) {
        if (stageHeight > 0.dp) SendStage(motion, elapsed, who.copy(name = tr(who.name)), tip, confirmedAt,
            Modifier.fillMaxWidth().padding(top = 8.dp).height(stageHeight).testTag("send-stage"))
    }
    PhaseText(line?.let { phaseText(it) }, line?.done == true, Modifier.padding(top = if (stageHeight > 0.dp) 4.dp else 12.dp))
}

/** Haptics fire once per moment, only while the motion is [live]; checked every 100 ms, so moments inside a phase land on time. */
@Composable
internal fun MotionHaptics(presentation: SendPresentation, live: SendMotion?, started: List<SendTimeline.Started>, elapsed: Long) {
    val haptics = rememberHaptics()
    LaunchedEffect(elapsed / 100, live) {
        if (live == null) return@LaunchedEffect
        for (event in SendHaptics.between(started, presentation.hapticsAt, elapsed)) when (event) {
            SendHaptics.Kind.light -> haptics.light(); SendHaptics.Kind.success -> haptics.success(); SendHaptics.Kind.error -> haptics.error()
        }
        presentation.hapticsAt = elapsed
    }
}

/** Who [payment] goes to. The resolved recipient's picture belongs only to [own] payments: another attempt isn't to them. */
internal fun sentTo(payment: SendPayment?, env: SendEnv, own: Boolean): SendWho =
    (payment?.let { SendWhoRules.of(it.destination, it.method, env.ownDomain) } ?: SendWho("")).copy(image = env.recipientImage.takeIf { own })

/** The wallet's tip, never below the block the payment confirmed in. */
internal fun shownTip(tip: Long?, confirmedAt: Long?): Long? = tip?.let { current -> confirmedAt?.let { maxOf(current, it) } ?: current } ?: confirmedAt

/** Ticks each frame until the picture is still; a new milestone (a new motion) starts it again. */
@Composable
internal fun rememberSendClock(live: SendMotion?, waitingForBlock: Boolean, reduceMotion: Boolean): State<Long> =
    produceState(live?.let { SystemClock.elapsedRealtime() - it.startedAt } ?: Long.MAX_VALUE / 4, live, waitingForBlock, reduceMotion) {
        if (live == null) return@produceState
        val quiet = SendTimeline.quietAt(live, reduceMotion, waitingForBlock)
        while (isActive) {
            withFrameMillis { }
            value = SystemClock.elapsedRealtime() - live.startedAt
            if (quiet != null && value > quiet) break
        }
    }

/** The amount the screen names: the receipt's settled amount, else the existing payment's, the quote's or the payment's. */
internal fun sentAmount(receipt: SendReceipt?, attempt: SendAttempt?, payment: SendPayment?): Long =
    receipt?.takeIf { it.amount > 0 && !it.amountIsPending }?.amount ?: attempt?.existingLightning?.amount ?: attempt?.quote?.amount
        ?: payment?.amount ?: 0

/** A block confirming while you watch: light, and success once it has all its confirmations. */
@Composable
internal fun ConfirmationHaptics(attempt: SendAttempt?, confirmations: Long, needed: Long, live: Boolean) {
    val haptics = rememberHaptics()
    var seenConfirmations by remember(attempt?.startedAt) { mutableStateOf<Long?>(null) }
    LaunchedEffect(confirmations) {
        val before = seenConfirmations
        seenConfirmations = confirmations
        if (before != null && confirmations > before && live) { if (confirmations >= needed) haptics.success() else haptics.light() }
    }
}

@Composable
internal fun phaseText(phase: PhaseLine): String {
    val text = if (phase.argument != null) tr(phase.source, phase.argument) else tr(phase.source)
    return phase.suffix?.let { (n, total) -> text + " · " + tr("{n} of {total}", n.toString(), total.toString()) } ?: text
}

/** Done or Close under a shown result ([ending] is null until then). */
@Composable
internal fun SendingFoot(ending: SendEnding?, receipt: SendReceipt?, controller: SendController, actions: SendActions,
    show: Animatable<Float, AnimationVector1D>) {
    val haptics = rememberHaptics()
    val doneShown = ending in setOf(SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent, SendEnding.refunded,
        SendEnding.failed, SendEnding.notSent, SendEnding.alreadyPaid, SendEnding.pending)
    // Today's broadcast retry can't be acknowledged, and the phone hides the tab bar: Leave goes back with the
    // attempt and the send lock exactly as they are. A host without a tab bar offers the same on every unresolved result.
    val unresolved = actions.leaveUnresolved && ending in setOf(SendEnding.unknown, SendEnding.unavailable)
    val fade = Modifier.graphicsLayer { alpha = show.value.coerceIn(0f, 1f) }
    // While the outcome is unresolved, Check status is the primary action and Done steps back.
    val secondary = unresolved || ending == SendEnding.pending || receipt?.broadcastRetryPending == true
    // Every result action sits here, whole above the navigation bar: the status check first, then Done.
    ending?.takeIf { it != SendEnding.sending }?.let { CheckStatusPill(it, controller, receipt, actions, Modifier.padding(bottom = 12.dp).then(fade)) }
    if ((doneShown && receipt?.broadcastRetryPending == true) || unresolved) {
        SendPill(tr("Done"), Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("send-leave").then(fade), outlined = secondary) {
            haptics.light(); actions.leave()
        }
    } else if (doneShown) {
        // Send's Done starts Send over, so a payment that wasn't sent says where it goes; another host (Recurring) just closes.
        val backToSend = !actions.leaveUnresolved && ending in setOf(SendEnding.failed, SendEnding.notSent)
        SendPill(tr(if (backToSend) "Back to Send" else "Done"), Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("send-success-done").then(fade),
            enabled = !controller.checking, outlined = secondary) {
            haptics.light(); if (ending == SendEnding.pending) actions.leave() else actions.done()
        }
    }
}

/**
 * The milestones that give an ending's final frame when no motion is running (opened later, or a fixture).
 * [broadcastPending]: today's broadcast retry, which shows no network progress until the broadcast succeeds.
 */
internal fun staticMilestones(ending: SendEnding?, broadcastPending: Boolean = false): Map<SendMilestone, Long> = buildMap {
    put(SendMilestone.submitted, 0L)
    when (ending) {
        SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent -> put(if (broadcastPending) SendMilestone.stopped else SendMilestone.sent, 0L)
        SendEnding.refunded -> put(SendMilestone.refunded, 0L)
        SendEnding.pending -> { put(SendMilestone.paying, 0L); put(SendMilestone.pending, 0L) }
        SendEnding.sending -> put(SendMilestone.paying, 0L)
        else -> put(SendMilestone.stopped, 0L)
    }
}

@Composable
internal fun resultTitle(ending: SendEnding, amount: Long, receipt: SendReceipt?, env: SendEnv): String = when (ending) {
    SendEnding.sending -> tr("Sending {amount}", formatted(amount, env))
    SendEnding.arkSent, SendEnding.lightningSent, SendEnding.chainSent ->
        if (receipt?.amountIsPending == true || receipt?.broadcastRetryPending == true) tr("Payment submitted") else tr("Sent {amount}", formatted(amount, env))
    SendEnding.pending -> tr("Still sending {amount}", formatted(amount, env))
    SendEnding.refunded, SendEnding.failed -> tr("Payment failed")
    SendEnding.notSent -> tr("Payment not sent")
    SendEnding.alreadyPaid -> tr("Invoice already paid")
    SendEnding.unknown -> tr("Payment may have been sent")
    SendEnding.unavailable -> tr("Payment status unavailable")
}

/**
 * The result line and rows. Success, pending and refund use the design's words; every other state keeps
 * today's meaning and wording (status, messages, retries and the override audit), restyled.
 */
@Composable
internal fun ResultArea(ending: SendEnding, controller: SendController, attempt: SendAttempt?, receipt: SendReceipt?, env: SendEnv,
    actions: SendActions) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    val haptics = rememberHaptics()
    fun copy(label: String, value: String) {
        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(label, value)); haptics.success()
    }
    Column {
        val rows = resultRows(ending, attempt, receipt, env, ::copy)
        rows.forEachIndexed { index, row -> row(index < rows.lastIndex) }
    }
    // Today's notes, in the order today's receipt showed them.
    resultNotes(ending, controller, attempt, receipt, env).forEach { (text, failure) ->
        Text(text, Modifier.padding(top = 10.dp), style = SendType.line, color = if (failure) palette.failure else palette.muted)
    }
    ResultActions(ending, controller, receipt, env, actions)
}

@Composable
internal fun resultLine(ending: SendEnding, attempt: SendAttempt?, receipt: SendReceipt?, amount: String, who: SendWho, env: SendEnv): String? = when (ending) {
    SendEnding.arkSent -> if ((attempt?.quote?.fee ?: 0L) == 0L) tr("It arrived instantly. Ark sends are free.") else null
    SendEnding.lightningSent -> if (receipt != null && attempt != null &&
        SendSuccessDetails(receipt, attempt.payment, env.history, java.util.Date(attempt.startedAt)).proof != null)
        tr("Paid over Lightning. The proof below shows this payment was made.") else tr("Paid over Lightning.")
    SendEnding.chainSent -> when {
        receipt?.broadcastRetryPending == true -> tr(SendReceipt.broadcastPendingMessage)
        receipt?.chainStatus?.takeIf { it.kind == com.noahwallet.services.wallet.ChainStatus.Kind.confirmed }?.height != null ->
            null // The block row's phase line names the block.
        else -> tr("It confirms in about 20 minutes. You'll see it in Activity.")
    }
    SendEnding.pending -> tr("Lightning is still finding a route. You can leave this screen; Noah finishes it in the background.")
    // Only a person or address can be "reached"; an invoice just gets the refund line.
    SendEnding.refunded -> if (who.initial != null) {
        tr("{amount} is back in your wallet. Lightning couldn’t reach {recipient}.", amount, who.name)
    } else tr("{amount} is back in your wallet.", amount)
    // A retried invoice: bark's records can't say this attempt's coins came back, so no "back in your wallet".
    SendEnding.failed -> tr("That payment didn’t go through.")
    SendEnding.unknown -> tr(SendReceipt.uncertainMessage)
    else -> null
}

private typealias ResultRow = @Composable (Boolean) -> Unit

/** The result's rows (Via, fees, status and proof), each told whether a divider follows it. */
private fun resultRows(ending: SendEnding, attempt: SendAttempt?, receipt: SendReceipt?, env: SendEnv,
    copy: (String, String) -> Unit): List<ResultRow> = buildList {
    attempt?.payment?.rail()?.let { rail -> add { divider -> ValueRow(tr("Via"), tr(rail.label), icon = railIcon(rail), divider = divider) } }
    when (ending) {
        SendEnding.pending -> (attempt?.existingLightning?.fee ?: attempt?.quote?.fee)?.let { fee ->
            add { d -> ValueRow(tr("Fee"), tr("up to {amount}", formatted(fee, env)), number = true, divider = d) }
        }
        SendEnding.refunded -> add { d -> ValueRow(tr("Fee"), tr("None"), divider = d) }
        SendEnding.arkSent -> {
            val fee = receipt?.fee ?: attempt?.quote?.fee ?: 0
            add { d -> ValueRow(tr("Fee"), if (fee == 0L) tr("Free") else formatted(fee, env), number = fee != 0L, divider = d) }
        }
        SendEnding.failed, SendEnding.notSent, SendEnding.unavailable -> Unit
        else -> receipt?.let { addAll(receiptRows(ending, it, attempt, env, copy)) }
    }
    attempt?.existingLightning?.takeIf { ending == SendEnding.unknown }?.let { existing ->
        add { d -> ValueRow(tr("Existing fee"), formatted(existing.fee, env), number = true, divider = d) }
    }
}

/** A receipt's fee (actual, pending or estimated), its on-chain status and its proof of payment. */
private fun receiptRows(ending: SendEnding, r: SendReceipt, attempt: SendAttempt?, env: SendEnv, copy: (String, String) -> Unit): List<ResultRow> =
    buildList {
        when {
            r.fee != null -> add { d -> ValueRow(tr("Fee"), formatted(r.fee, env), number = true, divider = d) }
            r.amountIsPending -> add { d -> ValueRow(tr("Fee"), tr("Actual fee pending"), divider = d) }
            else -> attempt?.quote?.takeIf { it.approximate }?.let { quote ->
                add { d -> ValueRow(tr("Estimated fee"), formatted(quote.fee, env), number = true, divider = d) }
                add { d -> ValueRow(tr("Estimated total"), formatted(quote.total, env), number = true, divider = d) }
            }
        }
        if (r.txid != null && ending != SendEnding.chainSent) add { d -> ValueRow(tr("Status"), tr(receiptStatus(r.status)), divider = d) }
        val proof = attempt?.let { SendSuccessDetails(r, it.payment, env.history, java.util.Date(it.startedAt)).proof }
        proof?.let { p ->
            add { d ->
                ValueRow(tr(if (p.label == "Payment preimage") "Proof of payment" else p.label),
                    SendSuccessDetails.truncate(p.value).let { if (it.length > 18) it.take(8) + "…" + it.takeLast(6) else it }, divider = d,
                    copy = { copy(p.label, p.value) }, modifier = Modifier.testTag("send-success-copy-proof"))
            }
        }
    }

private fun receiptStatus(status: SendReceipt.Status) = when (status) {
    SendReceipt.Status.confirmed -> "Confirmed"
    SendReceipt.Status.unlocated -> "Unable to locate"
    SendReceipt.Status.conflicted -> "Conflicted"
    SendReceipt.Status.submitted -> "Submitted"
}

/** Today's notes under the rows, each with whether it reads as a failure. */
@Composable
private fun resultNotes(ending: SendEnding, controller: SendController, attempt: SendAttempt?, receipt: SendReceipt?,
    env: SendEnv): List<Pair<String, Boolean>> = buildList {
    receipt?.conflictDescription?.let { add(tr(it) to false) }
    if (ending == SendEnding.alreadyPaid || ending == SendEnding.unknown) attempt?.existingLightning?.let {
        val amount = java.text.NumberFormat.getIntegerInstance(env.locale).format(it.amount)
        add(tr("A payment of {amount} sats for this invoice is already in progress. Do not pay again.", amount) to false)
    }
    receipt?.chainStatus?.takeIf { it.kind == com.noahwallet.services.wallet.ChainStatus.Kind.notFound }?.let { add(tr(it.text) to false) }
    if (ending != SendEnding.chainSent && receipt?.broadcastRetryPending == true) add(tr(SendReceipt.broadcastPendingMessage) to false)
    controller.message?.takeIf { ending != SendEnding.notSent }?.let { add(tr(it) to true) }
}

/** Today's actions: check status (never submits), the explorer link and the audited override. */
@Composable
private fun ResultActions(ending: SendEnding, controller: SendController, receipt: SendReceipt?, env: SendEnv, actions: SendActions) {
    val palette = LocalPalette.current
    val context = LocalContext.current
    // It only reloads the saved payment (SendController.checkStatus), so say it can't pay twice; the check itself is in the footer.
    if (checksStatus(ending, receipt) && controller.state == SendController.State.storageBlocked) {
        Text(tr("The outcome isn't known yet. This checks the payment. It won't send it again."),
            Modifier.padding(top = 10.dp), style = SendType.line, color = palette.foreground)
    }
    receipt?.txid?.takeIf { it.isNotEmpty() && env.variant != "regtest" && ending == SendEnding.chainSent }?.let { txid ->
        val explorer = "https://mempool.space/${if (env.variant == "mainnet") "" else "signet/"}tx/$txid"
        TextButton({ context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, explorer.toUri())) },
            Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("View in explorer"), style = SendType.line, color = palette.foreground)
        }
    }
    if (controller.canOverride) OverrideAction(controller, actions)
}

private fun checksStatus(ending: SendEnding, receipt: SendReceipt?) =
    ending in setOf(SendEnding.unknown, SendEnding.unavailable, SendEnding.pending) || receipt?.txid != null

/** Check status (never submits): the filled next step while unresolved (a broadcast still retrying too); otherwise a secondary refresh. */
@Composable
private fun CheckStatusPill(ending: SendEnding, controller: SendController, receipt: SendReceipt?, actions: SendActions, modifier: Modifier) {
    if (!checksStatus(ending, receipt)) return
    val label = when {
        controller.checking -> "Checking…"
        controller.state == SendController.State.storageBlocked -> "Check status again"
        controller.state == SendController.State.succeeded -> "Refresh payment status"
        else -> "Check status"
    }
    val unresolved = ending in setOf(SendEnding.unknown, SendEnding.unavailable, SendEnding.pending) || receipt?.broadcastRetryPending == true
    SendPill(tr(label), Modifier.fillMaxWidth().then(modifier).testTag("send-check-status"), enabled = !controller.checking,
        outlined = !unresolved, onClick = actions.checkStatus)
}

/** "Pay again anyway", a quiet action under its caution: two confirmations, then the audited override. */
@Composable
private fun OverrideAction(controller: SendController, actions: SendActions) {
    val scope = rememberCoroutineScope()
    var overrideStep by remember { mutableIntStateOf(0) }
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().padding(top = 20.dp).semantics(mergeDescendants = true) { }, horizontalArrangement = Arrangement.Center) {
        Icon(painterResource(com.noahwallet.ui.settings.SettingsIcons.shield), null, Modifier.padding(top = 1.dp, end = 8.dp).size(16.dp),
            tint = palette.muted)
        Text(tr("Don't pay again until you've checked Activity. Paying again could pay the recipient twice."), style = SendType.line,
            color = palette.muted)
    }
    TextButton({ overrideStep = 1 }, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("send-override")) {
        Text(tr("Pay again anyway"), style = SendType.line.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = palette.foreground)
    }
    if (overrideStep == 0) return
    fun confirm() {
        if (overrideStep == 1) overrideStep = 2
        else scope.launch { controller.startNewPaymentAfterHistoryCheck(true); overrideStep = 0; actions.startOver() }
    }
    WalletAlertDialog(onDismissRequest = { overrideStep = 0 },
        title = { Text(tr(if (overrideStep == 1) "Have you checked?" else SendOverrideAudit.titleText)) },
        text = {
            Text(tr(if (overrideStep == 1) "Check your history and confirm with the recipient. This payment may already have been sent."
            else controller.overrideWarning))
        },
        confirmButton = {
            TextButton(onClick = ::confirm) { Text(tr(if (overrideStep == 1) "I checked history" else SendOverrideAudit.confirmationText)) }
        },
        dismissButton = { TextButton(onClick = { overrideStep = 0 }) { Text(tr("Keep checking")) } })
}

/** The prototype's haptics during the motion, as moments after each phase's start. */
internal object SendHaptics {
    enum class Kind { light, success, error }
    private val moments = mapOf(
        SendPhase.split to listOf(0L to Kind.light),
        SendPhase.sign to listOf(420L to Kind.light, 900L to Kind.light),
        SendPhase.finale to listOf(0L to Kind.success),
        SendPhase.lock to listOf(0L to Kind.light),
        SendPhase.key to listOf(900L to Kind.light),
        SendPhase.fizzle to listOf(0L to Kind.error),
        SendPhase.back to listOf(0L to Kind.success),
        SendPhase.drop to listOf(0L to Kind.light),
    )
    /** Haptics whose moment falls after [since] and by [now] (both ms into the motion). */
    fun between(started: List<SendTimeline.Started>, since: Long, now: Long): List<Kind> = started.flatMap { phase ->
        moments[phase.phase].orEmpty().mapNotNull { (offset, kind) -> (phase.start + offset).takeIf { it > since && it <= now }?.let { it to kind } }
    }.sortedBy { it.first }.map { it.second }
}
