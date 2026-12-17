package com.noahwallet.onchain

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.noahwallet.BuildConfig
import com.noahwallet.R
import com.noahwallet.formatting.BitcoinAmount
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.localization.tr
import com.noahwallet.localization.trPlural
import com.noahwallet.services.wallet.WalletConfiguration
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.activity.*
import com.noahwallet.ui.design.NoahTokens
import com.noahwallet.ui.home.HomeType
import com.noahwallet.ui.home.PulseDot
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.rememberHaptics
import com.noahwallet.ui.send.SendPill
import com.noahwallet.ui.settings.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** A VTXO's time left as the row and page say it. */
@Composable
internal fun expiresText(vtxo: VtxoModel): String {
    if (vtxo.state == "Locked") return tr("Locked")
    if (vtxo.expired) return tr("Expired")
    return when (val left = VtxoRules.left(vtxo.expiry - vtxo.tip)) {
        VtxoRules.Left.UnderAnHour -> tr("Expires in under an hour")
        is VtxoRules.Left.Hours -> trPlural("Expires in {n} hours", left.hours)
        is VtxoRules.Left.Days -> trPlural("Expires in {n} days", left.days)
    }
}

internal fun money(app: AppModel, sats: Long) = if (app.hidden) BitcoinAmount.format(0, app.amountUnit,
    Locale.forLanguageTag(app.localeIdentifier)).replace("0", "••••")
else BitcoinAmount.format(sats, app.amountUnit, Locale.forLanguageTag(app.localeIdentifier))

/** The VTXO lifetime the server gives new VTXOs (blocks), for the expiry line and the lifetime bar. */
@Composable
private fun rememberLifetime(app: AppModel, tip: Long? = null): Long? = produceState<Long?>(null, app, tip) {
    value = try { withContext(Dispatchers.IO) { app.session.arkInfo()?.vtxoLifetime?.toLong() } }
    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled } catch (_: Exception) { null }
}.value

/**
 * VTXOs (prototype `SCR.coins`): the total, "In N VTXOs" and the expiry line, then Expiring, Spendable and Locked. ⋯ holds
 * the filter (named in a chip), Select VTXOs and Refresh list. Renewing is always today's review in a sheet; Home's Renew
 * opens it here with the due VTXOs selected.
 */
@Composable
internal fun VtxosPage(app: AppModel, nav: SettingsNav) {
    val haptics = rememberHaptics()
    val model = rememberOnchainModel(app)
    var filter by rememberSaveable { mutableStateOf(VtxoRules.Filter.all) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    val scope = rememberCoroutineScope()
    val lifetime = rememberLifetime(app, model.overview?.tip)
    OnchainEffects(app, model, reloadOnChange = true)
    RenewReview(model, take = { takeRenewal(app) }, due = { ids -> renewableIDs(app, ids) },
        onStart = { ids -> selecting = true; selected = ids })
    val vtxos = model.overview?.vtxos.orEmpty()
    var focusedID by remember(filter, selecting) { mutableStateOf<String?>(null) }
    val chosen = OnchainDisplay.currentSelection(vtxos, selected.toSet())
    val visible = VtxoRules.visible(vtxos, filter)
    fun renew(ids: List<String>) { scope.launch { model.review(OnchainAction.refresh, ids) } }
    val idle = !model.busy && !app.isWalletSuspended
    SettingsFrame(tr("VTXOs"), nav.back, inlineTitle = true,
        chip = filterChip(filter) { filter = VtxoRules.Filter.all }, actions = {
            VtxoMenu(filter, enabled = !model.busy, onFilter = {
                if (it != filter) haptics.selection()
                filter = it
            },
                onSelect = { selecting = true; selected = VtxoRules.preselected(vtxos).toList(); model.invalidate() },
                onRefresh = { model.invalidate(); scope.launch { model.load() } })
        }, foot = if (!selecting) null else ({
            RenewFoot(chosen.size, enabled = chosen.isNotEmpty() && idle, loading = model.busy,
                cancel = { selecting = false; selected = emptyList() }) { renew(chosen.map { it.id }) }
        })) {
        when {
            app.isWalletSuspended -> FinePrint(tr("Wallet suspended. Resume your wallet in Settings."))
            model.overview == null -> FinePrint(if (model.loading) tr("Loading…") else tr("Couldn't read wallet status. Pull to refresh."))
            vtxos.isEmpty() -> EmptyVtxos()
            else -> {
                val scale = remember(lifetime, vtxos) {
                    TideScale(lifetime, vtxos.maxOf { it.expiry - it.tip },
                        WalletConfiguration.base(BuildConfig.APP_VARIANT).vtxoRefreshExpiryThreshold.toLong())
                }
                val focused = visible.firstOrNull { it.id == focusedID }
                VtxoSummary(app, vtxos, focused)
                if (visible.isEmpty()) FinePrint(tr("No VTXOs in this view."))
                else VtxoTide(visible, scale, app.hidden, focused?.id, selecting) { focusedID = it }
                DueLine(app, vtxos, focused, clear = { focusedID = null }, offer = !selecting, enabled = idle) { due -> haptics.light(); renew(due) }
                VtxoGroups(app, visible, selecting, selected, scale, focused, enabled = !model.busy) { vtxo ->
                    if (selecting) { haptics.selection(); selected = VtxoRules.toggle(selected.toSet(), vtxo).toList() }
                    else nav.open(com.noahwallet.ui.settings.VtxoPage(vtxo.id))
                }
            }
        }
        OnchainStatus(app, model)
    }
    model.quote?.takeIf { it.action == OnchainAction.refresh }?.let { quote ->
        RenewSheet(app, model, quote, scope) { selecting = false; selected = emptyList() }
    }
}

/** Home's Renew hands its VTXOs over once. */
private fun takeRenewal(app: AppModel) = app.renewVtxos?.also { app.renewVtxos = null }

private suspend fun renewableIDs(app: AppModel, ids: Collection<String>) =
    app.session.onchainOverview().vtxos.filter { it.id in ids && it.renewable }.map { it.id }

@Composable
private fun VtxoSummary(app: AppModel, vtxos: List<VtxoModel>, focused: VtxoModel?) {
    val palette = LocalPalette.current
    val amount = money(app, focused?.amount ?: vtxos.sumOf { it.amount })
    val caption = if (focused == null) trPlural("In {n} VTXOs", vtxos.size) else {
        val number = java.text.NumberFormat.getIntegerInstance(Locale.forLanguageTag(app.localeIdentifier))
        tr("Block {height} · {id}", number.format(focused.expiry), focused.id.take(6) + "…")
    }
    androidx.compose.foundation.text.BasicText(amount, Modifier.padding(top = 12.dp).testTag("vtxos-total"),
        style = SettingsType.total.copy(color = palette.foreground), maxLines = 1,
        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = SettingsType.total.fontSize))
    Text(caption, Modifier.padding(top = 3.dp, bottom = 6.dp), style = HomeType.line, color = palette.muted)
}

@Composable
private fun RowScope.RenewFoot(count: Int, enabled: Boolean, loading: Boolean, cancel: () -> Unit, renew: () -> Unit) {
    FootPill(tr("Cancel"), outlined = true, weight = .6f, onClick = cancel)
    FootPill(if (count == 0) tr("Renew") else tr("Renew {n}", count.toString()), Modifier.testTag("vtxos-renew-selected"),
        enabled = enabled, loading = loading, onClick = renew)
}

@Composable
private fun DueLine(app: AppModel, vtxos: List<VtxoModel>, focused: VtxoModel?, clear: () -> Unit, offer: Boolean, enabled: Boolean,
    renew: (List<String>) -> Unit) {
    var showInfo by remember { mutableStateOf(false) }
    val due = VtxoRules.due(vtxos)
    val coin = focused ?: vtxos.filter { it.refreshable }.minByOrNull { it.expiry } ?: vtxos.firstOrNull { it.inPendingRound }
    if (coin != null) ExpiryStatus(coin, focused != null) { if (focused == null) showInfo = true else clear() }
    if (showInfo) AlertDialog(onDismissRequest = { showInfo = false }, title = { Text(tr("VTXOs")) },
        text = { Text(tr("VTXOs are your bitcoin on Ark. Renew them before they expire to keep them safe.")) },
        confirmButton = { TextButton(onClick = { showInfo = false }) { Text(tr("OK")) } })
    if (offer && due.isNotEmpty()) SendPill(tr("Renew {amount}", money(app, due.sumOf { it.amount })),
        Modifier.padding(top = 4.dp).testTag("vtxos-renew-due"), outlined = true, height = 40.dp, enabled = enabled) { renew(due.map { it.id }) }
}

@Composable
private fun ExpiryStatus(coin: VtxoModel, focused: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val left = coin.expiry - coin.tip
    val urgent = VtxoRules.group(coin) == VtxoRules.Group.expiring
    val normal = !focused && !urgent && !coin.inPendingRound
    val tint = if (urgent) palette.orangeText else tideColor()
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(42.dp).background(tint.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(if (normal) SettingsIcons.refresh else SettingsIcons.clock), null, Modifier.size(22.dp), tint = tint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (normal) tr("Next expiry in {time}", timeLeft(left)) else expiresText(coin),
                style = HomeType.qrName, color = if (urgent) tint else palette.foreground)
            val sub = when {
                normal -> tr("Noah renews VTXOs automatically")
                coin.inPendingRound -> tr("Pending In Round")
                left > 0 -> trPlural("{n} blocks", left.toInt())
                else -> null
            }
            if (sub != null) Text(sub, style = HomeType.small, color = palette.muted)
        }
        if (!focused) Text("ⓘ", style = HomeType.qrName, color = palette.muted)
        else Icon(painterResource(R.drawable.ic_home_close), tr("Close"), Modifier.size(16.dp), tint = palette.muted)
    }
}

@Composable
private fun VtxoGroups(app: AppModel, visible: List<VtxoModel>, selecting: Boolean, selected: List<String>, scale: TideScale, focused: VtxoModel?,
    enabled: Boolean, tap: (VtxoModel) -> Unit) {
    val palette = LocalPalette.current
    var byAmount by rememberSaveable { mutableStateOf(false) }
    val groups = VtxoRules.groups(visible)
    for ((group, list) in groups) {
        Row(Modifier.fillMaxWidth().padding(top = 10.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(groupName(group), Modifier.weight(1f).semantics { heading() }, style = HomeType.qrName, color = palette.foreground)
            if (group == groups.first().first && !app.hidden && visible.size > 1) {
                Row(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button) { byAmount = !byAmount }, verticalAlignment = Alignment.CenterVertically) {
                    Text("↑↓ ", color = palette.muted, style = HomeType.small)
                    Text(if (byAmount) tr("Amount") else tr("Expires"), color = palette.muted, style = HomeType.small)
                }
            }
        }
        val rows = if (byAmount && !app.hidden) list.sortedByDescending { it.amount } else list
        rows.forEachIndexed { index, vtxo ->
            VtxoRow(app, vtxo, selecting, vtxo.id in selected, divider = index < rows.lastIndex, enabled = enabled,
                fraction = scale.fraction(vtxo), focused = vtxo.id == focused?.id) { tap(vtxo) }
        }
    }
}

/** The active filter as a chip that clears it; none for All. */
private fun filterChip(filter: VtxoRules.Filter, clear: () -> Unit): (@Composable () -> Unit)? =
    if (filter == VtxoRules.Filter.all) null else ({ FilterChip(filterName(filter), onClear = clear) })

@Composable
private fun filterName(filter: VtxoRules.Filter) = when (filter) {
    VtxoRules.Filter.all -> tr("All"); VtxoRules.Filter.expiring -> tr("Expiring")
    VtxoRules.Filter.spendable -> tr("Spendable"); VtxoRules.Filter.locked -> tr("Locked")
}

@Composable
private fun groupName(group: VtxoRules.Group) = when (group) {
    VtxoRules.Group.expiring -> tr("Expiring"); VtxoRules.Group.spendable -> tr("Spendable"); VtxoRules.Group.locked -> tr("Locked")
}

@Composable
internal fun timeLeft(blocks: Long) = when (val left = VtxoRules.left(blocks)) {
    VtxoRules.Left.UnderAnHour -> tr("under an hour")
    is VtxoRules.Left.Hours -> trPlural("{n} hours", left.hours)
    is VtxoRules.Left.Days -> trPlural("{n} days", left.days)
}

/** ⋯ (Activity's menu): the filter as a checked list, then Select VTXOs and Refresh list. */
@Composable
private fun VtxoMenu(filter: VtxoRules.Filter, enabled: Boolean, onFilter: (VtxoRules.Filter) -> Unit, onSelect: () -> Unit, onRefresh: () -> Unit) {
    val palette = LocalPalette.current
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    Box {
        BarButton(SettingsIcons.more, tr("More"), Modifier.testTag("vtxos-more")) { haptics.light(); open = true }
        val dark = palette === NoahTokens.Dark
        DropdownMenu(open, { open = false }, Modifier.width(220.dp).testTag("vtxos-menu"), offset = DpOffset((-4).dp, 0.dp),
            shape = RoundedCornerShape(12.dp), containerColor = if (dark) androidx.compose.ui.graphics.Color(0xFF2A2A2C) else palette.sheet) {
            val colors = MenuDefaults.itemColors(textColor = palette.foreground, leadingIconColor = palette.foreground, trailingIconColor = palette.foreground)
            for (option in VtxoRules.Filter.entries) {
                val checked = option == filter
                DropdownMenuItem({ Text(filterName(option), style = ActivityType.menu) }, { open = false; onFilter(option) },
                    Modifier.semantics { role = Role.RadioButton; selected = checked }, colors = colors,
                    leadingIcon = { Icon(painterResource(SettingsIcons.check), null, Modifier.size(18.dp).graphicsLayer { alpha = if (checked) 1f else 0f }) })
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = palette.hairline)
            DropdownMenuItem({ Text(tr("Select VTXOs"), style = ActivityType.menu) }, { open = false; onSelect() }, enabled = enabled, colors = colors,
                leadingIcon = { Spacer(Modifier.size(18.dp)) }, trailingIcon = { Icon(painterResource(SettingsIcons.check), null, Modifier.size(20.dp)) })
            DropdownMenuItem({ Text(tr("Refresh list"), style = ActivityType.menu) }, { open = false; onRefresh() }, colors = colors,
                leadingIcon = { Spacer(Modifier.size(18.dp)) }, trailingIcon = { Icon(painterResource(SettingsIcons.refresh), null, Modifier.size(20.dp)) })
        }
    }
}

/** One VTXO (prototype `coinRow`): ₿ (or a lock), its expiry, block and ID, and the amount; a checkbox while selecting. */
@Composable
private fun VtxoRow(app: AppModel, vtxo: VtxoModel, selecting: Boolean, checked: Boolean, divider: Boolean, enabled: Boolean,
    fraction: Float, focused: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val locale = Locale.forLanguageTag(app.localeIdentifier)
    val locked = vtxo.state == "Locked"
    val selectable = VtxoRules.selectable(vtxo)
    val status = if (vtxo.inPendingRound) tr("Pending In Round") else expiresText(vtxo)
    val amount = money(app, vtxo.amount)
    val ink = tideColor()
    Row(Modifier.fillMaxWidth().heightIn(min = 66.dp)
        .then(if (focused) Modifier.background(ink.copy(alpha = .12f), RoundedCornerShape(12.dp)) else Modifier)
        .drawBehind { if (divider) drawRect(palette.hairline, Offset(56.dp.toPx(), size.height - 1.dp.toPx()), Size(size.width - 56.dp.toPx(), 1.dp.toPx())) }
        .clickable(enabled = enabled && (!selecting || selectable), role = if (selecting) Role.Checkbox else Role.Button, onClick = onClick)
        .semantics(mergeDescendants = true) { if (selecting) toggleableState = androidx.compose.ui.state.ToggleableState(checked) }
        .graphicsLayer { alpha = if (selecting && !selectable) .4f else 1f }.testTag("vtxo-row-${vtxo.id.take(12)}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        RowAvatar(vtxo, app.amountUnit, fraction, selecting, checked)
        val label = tr("Block {height}", java.text.NumberFormat.getIntegerInstance(locale).format(vtxo.expiry))
        FlowRow(Modifier.weight(1f).padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(3.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.padding(end = 8.dp)) {
                Text(status, style = HomeType.rowTitle, color = if (vtxo.expired && !locked) palette.failure else palette.foreground)
                Text(label, style = HomeType.small, color = palette.muted)
            }
            Text(amount, style = HomeType.amount, color = if (locked) palette.muted else palette.foreground)
        }
        if (!selecting) Icon(painterResource(R.drawable.ic_home_chevron), null, Modifier.size(14.dp), tint = palette.muted)
    }
}

@Composable
private fun RowAvatar(vtxo: VtxoModel, unit: BitcoinAmountUnit, fraction: Float, selecting: Boolean, checked: Boolean) {
    val palette = LocalPalette.current
    val ink = tideColor()
    val locked = vtxo.state == "Locked"
    if (selecting) Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
        Checkbox(checked, null, enabled = VtxoRules.selectable(vtxo),
            colors = CheckboxDefaults.colors(checkedColor = palette.foreground, checkmarkColor = palette.background,
                uncheckedColor = palette.muted, disabledUncheckedColor = palette.hairline))
    } else Box {
        VtxoAvatar(42.dp, glyphAvatar = !locked, unit = unit, icon = if (locked) SettingsIcons.lock else null, due = vtxo.renewable)
        if (!locked) Canvas(Modifier.matchParentSize().padding(1.5.dp)) {
            drawArc(if (VtxoRules.group(vtxo) == VtxoRules.Group.expiring) palette.orange else ink, -90f, fraction * 360, false,
                style = Stroke(2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
    }
}

/** ₿ or "s" in a soft circle, as a VTXO's avatar. */
@Composable
private fun VtxoAvatar(size: androidx.compose.ui.unit.Dp, glyphAvatar: Boolean, unit: BitcoinAmountUnit, icon: Int?, due: Boolean, pending: Boolean = false) {
    if (glyphAvatar) com.noahwallet.ui.settings.SettingsAvatar(size, initial = if (unit == BitcoinAmountUnit.sats) "s" else "₿", due = due, pending = pending)
    else com.noahwallet.ui.settings.SettingsAvatar(size, icon = icon, due = due, pending = pending)
}

/** No VTXOs yet: a still mark and one line. */
@Composable
private fun EmptyVtxos() {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(top = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        com.noahwallet.ui.home.EmptyMark { Text("₿", style = HomeType.avatar, color = palette.muted) }
        Text(tr("No VTXOs yet"), Modifier.padding(top = 20.dp, bottom = 6.dp), style = HomeType.listTitle, color = palette.foreground)
        Text(tr("Bitcoin you receive shows up here as VTXOs."), Modifier.widthIn(max = 280.dp), style = HomeType.line, color = palette.muted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/**
 * Renew (today's refresh review, renamed): the amount, fee and what you keep, then an explicit Renew. It closes when the
 * quote is dropped or confirmed; a stale quote can't be confirmed.
 */
@Composable
internal fun RenewSheet(app: AppModel, model: OnchainModel, quote: OnchainQuote, scope: kotlinx.coroutines.CoroutineScope, done: () -> Unit) {
    val palette = LocalPalette.current
    val toasts = LocalSettingsToasts.current
    val haptics = rememberHaptics()
    var current by remember(quote) { mutableStateOf(quote.current()) }
    LaunchedEffect(quote) { while (current) { kotlinx.coroutines.delay(250); current = quote.current() } }
    val count = quote.ids.size
    val joined = tr("Joined the next round")
    SettingsSheet(model::invalidate, if (count == 1) tr("Renew this VTXO") else trPlural("Renew {n} VTXOs", count),
        if (count == 1) tr("Joins the next Ark round, so it stays spendable.") else tr("Joins the next Ark round, so they stay spendable."),
        modifier = Modifier.testTag("renew-sheet")) { close ->
        Column(Modifier.padding(top = 8.dp)) {
            DetailRow(tr("Amount"), money(app, quote.amount), ValueKind.number, toasts = toasts)
            quote.fee?.let { fee ->
                DetailRow(tr("Fee"), money(app, fee), ValueKind.number, toasts = toasts)
                DetailRow(tr("You keep"), money(app, quote.net), ValueKind.number, toasts = toasts, last = true)
            }
        }
        if (!current) Text(tr(OnchainFailure.changed.text), Modifier.padding(top = 12.dp), style = HomeType.line, color = palette.failure)
        SheetActions(tr("Cancel"), tr("Renew"), onCancel = close, enabled = current && !app.isWalletSuspended && !model.busy, loading = model.busy,
            confirmTag = "renew-confirm", onConfirm = {
                // The page's scope: confirming drops the quote, which closes this sheet, and must not cancel the submission.
                scope.launch {
                    model.confirm(); app.refresh()
                    if (model.error == null) { haptics.success(); toasts.show(joined); done() }
                }
            })
    }
}

/**
 * One VTXO (prototype `SCR.coin`): amount, status and its lifetime, then State, Expires, Blocks left, VTXO ID and Anchor
 * (with the explorer); everything else under Details; Renew at the bottom. A VTXO a payment spent loads by ID.
 */
@Composable
internal fun VtxoDetailPage(app: AppModel, nav: SettingsNav, id: String) {
    val palette = LocalPalette.current
    val toasts = LocalSettingsToasts.current
    val context = LocalContext.current
    val model = rememberOnchainModel(app)
    val scope = rememberCoroutineScope()
    val locale = Locale.forLanguageTag(app.localeIdentifier)
    val lifetime = rememberLifetime(app)
    var details by rememberSaveable { mutableStateOf(false) }
    OnchainEffects(app, model, reloadOnChange = true)
    val listed = model.overview?.vtxos?.find { it.id == id }
    // A VTXO a payment spent isn't in the overview: load it by ID, again after each completed refresh.
    val stored by produceState<Result<VtxoModel>?>(null, id, model.revision, listed == null) {
        if (model.overview != null && listed == null) value = model.coin(id)
    }
    val vtxo = listed ?: stored?.getOrNull()
    val scroll = androidx.compose.foundation.rememberScrollState()
    val number = java.text.NumberFormat.getIntegerInstance(locale)
    val noBrowser = tr("No browser available to open the explorer.")
    SettingsFrame(tr("VTXO"), nav.back, hero = true, scroll = scroll, foot = if (vtxo?.refreshable == true) ({
        FootPill(tr("Renew"), Modifier.testTag("vtxo-renew"), enabled = !model.busy && !app.isWalletSuspended, loading = model.busy) {
            scope.launch { model.review(OnchainAction.refresh, listOf(id)) }
        }
    }) else null) {
        if (vtxo == null) {
            MissingVtxo(id, read = stored != null, gone = !model.loading && model.overview == null)
            OnchainStatus(app, model)
            return@SettingsFrame
        }
        VtxoHeader(app, vtxo, lifetime, number)
        VtxoRows(vtxo, id, number, noBrowser)
        val dueRenewal = (vtxo.expired || vtxo.expiring) && !vtxo.inPendingRound
        if (dueRenewal && vtxo.refreshable) {
            FinePrint(tr("Renew this VTXO to keep it available."))
        }
        Details(details, { details = it }, scroll) { VtxoDetailRows(vtxo, number) }
        OnchainStatus(app, model)
    }
    model.quote?.takeIf { it.action == OnchainAction.refresh }?.let { quote -> RenewSheet(app, model, quote, scope) {} }
}

/** A VTXO not in the overview: its ID once read failed ([read]), or that it's gone. */
@Composable
private fun MissingVtxo(id: String, read: Boolean, gone: Boolean) {
    val toasts = LocalSettingsToasts.current
    if (read) {
        DetailRow(tr("VTXO ID"), short(id), ValueKind.mono, copy = id, toasts = toasts, last = true)
        FinePrint(tr("Couldn't read wallet status. Pull to refresh."))
    } else if (gone) {
        @Suppress("MaxLineLength") // one translation source string
        FinePrint(tr("This VTXO is no longer in the wallet's current VTXOs. Refresh to check its status."))
    }
}

@Composable
private fun VtxoHeader(app: AppModel, vtxo: VtxoModel, lifetime: Long?, number: java.text.NumberFormat) {
    val palette = LocalPalette.current
    val locked = vtxo.state == "Locked"
    Column(Modifier.padding(top = 6.dp)) {
        VtxoAvatar(60.dp, glyphAvatar = !locked, unit = app.amountUnit, icon = if (locked) SettingsIcons.lock else null, due = vtxo.renewable)
        Text(money(app, vtxo.amount), Modifier.padding(top = 18.dp), style = ActivityType.big, color = palette.foreground, maxLines = 1)
        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (vtxo.renewable) PulseDot(palette.orange)
            Text(expiresText(vtxo), style = ActivityType.status, color = if (vtxo.expired && !locked) palette.failure else palette.foreground)
        }
        lifetime?.let { life -> LifetimeBar(vtxo, life, number) }
    }
}

@Composable
private fun VtxoRows(vtxo: VtxoModel, id: String, number: java.text.NumberFormat, noBrowser: String) {
    val toasts = LocalSettingsToasts.current
    val context = LocalContext.current
    Column(Modifier.padding(top = 22.dp)) {
        DetailRow(tr("State"), when (vtxo.state) { "Spendable" -> tr("Spendable"); "Locked" -> tr("Locked"); else -> vtxo.state }, toasts = toasts)
        DetailRow(tr("Expires"), tr("Block {height}", number.format(vtxo.expiry)), toasts = toasts)
        DetailRow(tr("Blocks left"), if (vtxo.expiry <= vtxo.tip) tr("Expired") else number.format(vtxo.expiry - vtxo.tip), ValueKind.number,
            toasts = toasts)
        DetailRow(tr("VTXO ID"), short(id), ValueKind.mono, copy = id, toasts = toasts)
        DetailRow(tr("Anchor"), short(vtxo.anchorPoint), ValueKind.mono, copy = vtxo.anchorPoint,
            explorer = OnchainDisplay.explorerURL(vtxo.anchorPoint, BuildConfig.APP_VARIANT), toasts = toasts, last = true, onExplorer = { url ->
                try { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, url.toUri())) }
                catch (_: android.content.ActivityNotFoundException) { toasts.show(noBrowser) }
            })
    }
}

@Composable
private fun VtxoDetailRows(vtxo: VtxoModel, number: java.text.NumberFormat) {
    val toasts = LocalSettingsToasts.current
    DetailRow(tr("Type"), vtxo.kind, small = true, toasts = toasts)
    DetailRow(tr("Status"), if (vtxo.registered) tr("Registered") else tr("Not registered"), small = true, toasts = toasts)
    DetailRow(tr("Exit delta"), trPlural("{n} blocks", vtxo.exitDelta), small = true, toasts = toasts)
    DetailRow(tr("Exit depth"), number.format(vtxo.exitDepth), ValueKind.number, small = true, toasts = toasts)
    DetailRow(tr("Exit weight"), tr("{n} wu", number.format(vtxo.exitWeight)), small = true, toasts = toasts)
    DetailBlock(tr("Server key"), vtxo.serverPubkey, toasts)
    DetailBlock(tr("Point"), vtxo.point, toasts)
    DetailRow(tr("Current block"), number.format(vtxo.tip), ValueKind.number, small = true, toasts = toasts, last = true)
}

/** How much of its lifetime a VTXO has used (prototype `.life`): created at expiry − lifetime, an orange mark for now. */
@Composable
private fun LifetimeBar(vtxo: VtxoModel, lifetime: Long, number: java.text.NumberFormat) {
    val palette = LocalPalette.current
    val start = vtxo.expiry - lifetime
    val used = ((vtxo.tip - start).toFloat() / lifetime).coerceIn(0f, 1f)
    Column(Modifier.padding(top = 18.dp).widthIn(max = 340.dp).fillMaxWidth().clearAndSetSemantics { }) {
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val y = 4.dp.toPx()
            drawRoundRect(palette.soft, Offset(0f, y), Size(size.width, 6.dp.toPx()), CornerRadius(3.dp.toPx()))
            drawRoundRect(palette.foreground, Offset(0f, y), Size(size.width * used, 6.dp.toPx()), CornerRadius(3.dp.toPx()))
            drawRoundRect(palette.orange, Offset(size.width * used - 1.dp.toPx(), 0f), Size(2.dp.toPx(), 14.dp.toPx()), CornerRadius(1.dp.toPx()))
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Text(tr("Block {height}", number.format(start.coerceAtLeast(0))), Modifier.weight(1f), style = SettingsType.tick, color = palette.muted)
            Text(number.format(vtxo.expiry), style = SettingsType.tick, color = palette.muted)
        }
    }
}

/**
 * Home's Renew: takes the request once and opens today's refresh review for those VTXOs that are still due ([due]:
 * expiring, spendable, not expired); the user still confirms, and submitting checks again, under the wallet's
 * locks, that every reviewed VTXO is still due. With none left there's no review, and Home's nudge catches up when
 * it next checks. It's keyed on
 * nothing that changes, so clearing the request can't cancel a review whose quote is slow. Nothing announces a
 * renewal: submitting only hands the VTXOs to a round, so the nudge simply folds away once none are due.
 */
@Composable
internal fun RenewReview(model: OnchainModel, take: () -> List<String>?, due: suspend (List<String>) -> List<String>,
    onStart: (List<String>) -> Unit) {
    // A wallet that can't be read now has nothing proven due, so no review is opened on it.
    suspend fun stillDue(ids: List<String>): List<String> = try { withContext(Dispatchers.IO) { due(ids) } }
    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
    catch (_: Exception) { emptyList() }
    LaunchedEffect(Unit) {
        val requested = take() ?: return@LaunchedEffect
        // Home checked a while ago: a VTXO may have expired, been locked or left the expiring set since.
        val ids = stillDue(requested)
        if (ids.isEmpty()) return@LaunchedEffect
        onStart(ids)
        model.review(OnchainAction.refresh, ids, renewal = true)
    }
}
