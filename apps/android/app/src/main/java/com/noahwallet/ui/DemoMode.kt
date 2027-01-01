package com.noahwallet.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import androidx.navigation3.ui.NavDisplay
import com.noahwallet.formatting.FiatCurrency
import com.noahwallet.history.HistoryRules
import com.noahwallet.history.HistoryTransaction
import com.noahwallet.history.LnurlPayReceive
import com.noahwallet.history.RepeatPayment
import com.noahwallet.localization.tr
import com.noahwallet.send.*
import com.noahwallet.services.wallet.ReceiveRequest
import com.noahwallet.services.wallet.WalletBalance
import com.noahwallet.ui.activity.*
import com.noahwallet.ui.home.*
import com.noahwallet.ui.onboarding.OnboardingFrame
import com.noahwallet.ui.onboarding.noahPalette
import com.noahwallet.ui.receive.*
import com.noahwallet.ui.send.*
import com.noahwallet.ui.settings.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** Shared demo data loaded from `apps/assets/demo/demo-mode.json`; never persisted or written to the wallet. */
@Suppress("LongParameterList") // JSON fixture schema
@Serializable
internal data class DemoModeData(
    val address: String,
    val ownDomain: String,
    val arkSpendableSats: Long,
    val onchainConfirmedSats: Long,
    val arkAddress: String,
    val onchainAddress: String,
    val suggestions: List<String> = emptyList(),
    val avatars: Map<String, String> = emptyMap(),
    val shuffleAvatars: List<String> = emptyList(),
    val btcPrices: Map<String, Double>,
    val transactions: List<Transaction>,
) {
    @Suppress("LongParameterList") // JSON fixture schema
    @Serializable
    data class Transaction(
        val id: String,
        val type: String,
        val amount: Long,
        val minutesAgo: Long,
        val direction: String,
        val source: String,
        val destination: String? = null,
        val description: String? = null,
        val invoice: String? = null,
        val movementKind: String? = null,
        val offchainFeeSat: Long = 0,
        val confirmationHeight: UInt? = null,
        val txid: String? = null,
        val payerName: String? = null,
        val payerIdentifier: String? = null,
        val comment: String? = null,
    )

    val balance: WalletBalance
        get() = WalletBalance(
            WalletBalance.Ark(arkSpendableSats.toULong(), 0u, 0u, 0u, 0u, 0u, 0u, 0u, 0u),
            WalletBalance.Onchain(onchainConfirmedSats.toULong(), 0u, onchainConfirmedSats.toULong()),
        )

    fun btcPrice(currency: String): Double = btcPrices[currency] ?: btcPrices["USD"] ?: 98_420.0

    fun receiveRequest(): ReceiveRequest = ReceiveRequest(arkAddress, onchainAddress)

    fun history(now: Date = Date(), currency: String = "USD"): List<HistoryTransaction> {
        val rate = btcPrice(currency)
        return transactions.map { item ->
            val at = Date(now.time - item.minutesAgo * MINUTE_MILLIS)
            val outgoing = item.direction == "outgoing"
            val effective = if (outgoing) -(item.amount + item.offchainFeeSat) else item.amount
            val confirmed = item.confirmationHeight != null
            val payer = if (item.payerName != null || item.payerIdentifier != null || item.comment != null) {
                LnurlPayReceive.of(item.payerName, item.payerIdentifier, item.comment)
            } else {
                null
            }
            val repeat = item.destination?.takeIf { outgoing && item.type == "Lnurl" }?.let { dest ->
                RepeatPayment(dest, "", "SATS", item.amount.toString(), item.amount)
            }
            val invoiceDest = item.invoice?.let { listOf(HistoryTransaction.Destination(it, item.amount, "invoice")) }
            HistoryTransaction(
                id = item.id,
                type = item.type,
                amount = item.amount,
                date = HistoryRules.isoDate(at),
                direction = item.direction,
                sortTimestamp = at.time.toDouble(),
                source = item.source,
                txid = item.txid,
                destination = item.destination ?: item.invoice,
                btcPrice = rate,
                movementStatus = if (item.source == "onchain-wallet") null else "successful",
                movementKind = item.movementKind,
                intendedBalanceSat = if (outgoing) -item.amount else item.amount,
                effectiveBalanceSat = effective,
                offchainFeeSat = item.offchainFeeSat.takeIf { item.source != "onchain-wallet" },
                sentTo = invoiceDest.takeIf { outgoing },
                receivedOn = invoiceDest.takeIf { !outgoing },
                balanceChangeSat = item.amount.takeIf { item.source == "onchain-wallet" },
                hasConfirmation = confirmed.takeIf { it },
                confirmationHeight = item.confirmationHeight,
                repeatPayment = repeat,
                lnurlPay = payer,
            )
        }
    }

    companion object {
        private const val MINUTE_MILLIS = 60_000L
        private val codec = Json { ignoreUnknownKeys = true }

        fun decode(raw: String): DemoModeData = codec.decodeFromString(raw)

        fun load(context: Context): DemoModeData =
            context.assets.open("demo-mode.json").bufferedReader().use { decode(it.readText()) }
    }
}

/**
 * Isolated in-memory Demo Mode shell for screenshots and demos: mounts Home, Activity, Receive, and Send over
 * sample data with `mainnet` chrome (no Regtest/Signet badge). Never touches Bark, settings, widgets, or backups.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun DemoModeHost(model: AppModel) {
    val context = LocalContext.current.applicationContext
    val data by produceState<DemoModeData?>(null, context) {
        value = withContext(Dispatchers.IO) { DemoModeData.load(context) }
    }
    val palette = noahPalette()
    val chrome = LocalWindowChrome.current
    DisposableEffect(palette) {
        chrome.background = palette.background
        onDispose { chrome.background = null }
    }
    val current = data ?: return
    DemoModeTabs(model, current)
}

@Stable
internal class DemoLedger(val data: DemoModeData, currency: String) {
    private val seq = AtomicInteger(100)
    private val recordedKeys = mutableSetOf<String>()
    var balance by mutableStateOf(data.balance); private set
    var rows by mutableStateOf(data.history(Date(), currency)); private set
    var displayName by mutableStateOf("Noah")
    var accountAvatarBase64 by mutableStateOf(data.avatars[data.address])
    val price: (String) -> Double = data::btcPrice

    fun recordSent(payment: SendPayment, receipt: SendReceipt, currency: String) {
        val key = receipt.movementID?.toString() ?: receipt.txid
        if (key != null && !recordedKeys.add(key)) return
        val fee = receipt.fee ?: 0L
        debitBalance(payment.source, (receipt.amount + fee).coerceAtLeast(0L).toULong())
        rows = listOf(buildSentRow(payment, receipt, fee, currency)) + rows
    }

    private fun debitBalance(source: SendSource?, debit: ULong) {
        balance = if (source == SendSource.onchain) {
            val left = if (balance.onchain.confirmed > debit) balance.onchain.confirmed - debit else 0uL
            balance.copy(onchain = WalletBalance.Onchain(left, 0u, left))
        } else {
            val left = if (balance.ark.spendable > debit) balance.ark.spendable - debit else 0uL
            balance.copy(ark = balance.ark.copy(spendable = left, total = left))
        }
    }

    private fun buildSentRow(payment: SendPayment, receipt: SendReceipt, fee: Long, currency: String): HistoryTransaction {
        val now = Date()
        val repeat = parseRepeatMetadata(payment.repeatMetadata)?.copy(amountSat = receipt.amount)
        val onchainSource = payment.source == SendSource.onchain
        val total = receipt.amount + fee
        return HistoryTransaction(
            id = "demo-sent-${seq.incrementAndGet()}",
            type = sentRowType(payment.method, repeat != null),
            amount = receipt.amount,
            date = HistoryRules.isoDate(now),
            direction = "outgoing",
            sortTimestamp = now.time.toDouble(),
            source = if (onchainSource) "onchain-wallet" else "ark",
            txid = receipt.txid,
            destination = repeat?.destination ?: payment.destination,
            btcPrice = price(currency),
            movementId = receipt.movementID.takeUnless { onchainSource },
            movementStatus = "successful".takeUnless { onchainSource },
            movementKind = "offboard".takeIf { payment.method == "onchain" && !onchainSource },
            intendedBalanceSat = -receipt.amount,
            effectiveBalanceSat = -total,
            offchainFeeSat = fee.takeUnless { onchainSource },
            onchainFeeSat = fee.takeIf { onchainSource },
            balanceChangeSat = (-total).takeIf { onchainSource },
            hasConfirmation = true.takeIf { onchainSource },
            repeatPayment = repeat,
        )
    }

    private fun sentRowType(method: String, hasRepeat: Boolean): String = when {
        hasRepeat || method == "lnurl" -> "Lnurl"
        method == "ark" -> "Arkoor"
        method == "onchain" -> "Onchain"
        else -> "Bolt11"
    }
}

@Stable
private class DemoShellState(
    val model: AppModel,
    val data: DemoModeData,
    val ledger: DemoLedger,
    val sendPresentation: SendPresentation,
    val backStack: NavBackStack<NavKey>,
) {
    var tab by mutableStateOf(Destination.Home)
    var hidden by mutableStateOf(model.hidden)
    var showExit by mutableStateOf(false)
    var sendBarHidden by mutableStateOf(false)
    var activityBarHidden by mutableStateOf(false)

    val overlayVisible: Boolean
        get() = tab == Destination.Home && backStack.size > 1

    val barHidden: Boolean
        get() = overlayVisible || (tab == Destination.Send && sendBarHidden) || (tab == Destination.History && activityBarHidden)

    fun selectTab(next: Destination) {
        while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
        tab = next
    }

    fun openProfile() {
        tab = Destination.Home
        if (backStack.lastOrNull() != SettingsDestination.Profile) backStack.add(SettingsDestination.Profile)
    }

    fun push(destination: NavKey) {
        if (backStack.lastOrNull() != destination) backStack.add(destination)
    }

    fun pop() {
        if (tab != Destination.Home) tab = Destination.Home
        else if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun DemoModeTabs(model: AppModel, data: DemoModeData) {
    val currency = model.preferredCurrency.takeIf { it in FiatCurrency.supported } ?: "USD"
    val locale = Locale.forLanguageTag(model.localeIdentifier)
    val price = data.btcPrice(currency)
    val ledger = remember(data) { DemoLedger(data, currency) }
    val currentCurrency by rememberUpdatedState(currency)
    val sendPresentation = remember(data, ledger) { demoSendPresentation(data, ledger) { currentCurrency } }
    val backStack = rememberNavBackStack(Destination.Home)
    val shell = remember(model, data, ledger, sendPresentation, backStack) { DemoShellState(model, data, ledger, sendPresentation, backStack) }
    LaunchedEffect(currency, price, ledger.balance) {
        sendPresentation.model.fiatCurrency = currency
        sendPresentation.model.btcPrice = price
        sendPresentation.model.arkBalance = ledger.balance.ark.spendable.toLong()
        sendPresentation.model.onchainBalance = ledger.balance.onchain.confirmed.toLong()
    }
    BackHandler(enabled = shell.tab != Destination.Home) { shell.pop() }
    val accountAvatar = rememberAvatar(ledger.accountAvatarBase64)
    val tabState = rememberSaveableStateHolder()
    Box(Modifier.fillMaxSize()) {
        AdaptiveNavigation(shell.tab, shell::selectTab, fullWindow = true, showBar = !shell.barHidden) { padding ->
            tabState.SaveableStateProvider(shell.tab) {
                SharedTransitionLayout {
                    CompositionLocalProvider(LocalAppShared provides this, LocalAccountAvatar provides accountAvatar) {
                        DemoNavHost(Modifier.fillMaxSize().padding(padding), shell, price, currency, locale)
                    }
                }
            }
        }
    }
    if (shell.showExit) ExitDemoDialog(onDismiss = { shell.showExit = false }, onExit = { shell.showExit = false; model.isDemoMode = false })
}

@Composable
private fun DemoNavHost(modifier: Modifier, shell: DemoShellState, price: Double, currency: String, locale: Locale) {
    val homeMemory = remember { HomeMemory() }
    val homeToasts = remember { HomeToasts() }
    val homeDetail = rememberActivityState()
    val activityState = rememberActivityState()
    val activityToasts = remember { HomeToasts() }
    val receiveFormat = rememberSaveable { mutableStateOf(ReceiveFormat.lightningAddress) }
    val receiveRequest = remember(shell.data) { mutableStateOf(shell.data.receiveRequest()) }
    val reduceMotion = com.noahwallet.ui.onboarding.rememberReduceMotion()
    val repeat: (RepeatPayment) -> Unit = { payment -> shell.sendPresentation.model.prefill(payment, currency); shell.selectTab(Destination.Send) }
    NavDisplay(
        backStack = mainTabEntries(shell.tab, shell.backStack),
        modifier = modifier,
        onBack = shell::pop,
        sizeTransform = null,
        transitionSpec = { stackTransition(predictive = false, reduceMotion = reduceMotion) },
        popTransitionSpec = { stackTransition(predictive = false, reduceMotion = reduceMotion) },
        predictivePopTransitionSpec = { stackTransition(predictive = true, reduceMotion = reduceMotion) },
        entryProvider = entryProvider {
            entry<SettingsDestination> {
                CompositionLocalProvider(LocalEntryScope provides LocalNavAnimatedContentScope.current) {
                    DemoProfilePage(shell.data, shell.ledger, onBack = shell::pop, onMyCode = { shell.push(QRDestination(false)) })
                }
            }
            entry<QRDestination> {
                QRHubScreen(shell.data.address, shell.ledger.displayName, onBack = shell::pop,
                    onProfile = shell::pop, onScan = { shell.selectTab(Destination.Home) }, startScanning = false)
            }
            entry<Destination> { destination ->
                CompositionLocalProvider(LocalEntryScope provides LocalNavAnimatedContentScope.current) {
                    DemoTabContent(destination, shell, price, currency, locale, homeMemory, homeToasts, homeDetail,
                        activityState, activityToasts, receiveRequest, receiveFormat, repeat)
                }
            }
        },
    )
}

@Composable
private fun DemoTabContent(
    tab: Destination,
    shell: DemoShellState,
    price: Double,
    currency: String,
    locale: Locale,
    homeMemory: HomeMemory,
    homeToasts: HomeToasts,
    homeDetail: ActivityState,
    activityState: ActivityState,
    activityToasts: HomeToasts,
    receiveRequest: MutableState<ReceiveRequest>,
    receiveFormat: MutableState<ReceiveFormat>,
    repeat: (RepeatPayment) -> Unit,
) = when (tab) {
    Destination.Home -> DemoHomeTab(shell.model, shell.data, shell.ledger, price, currency, locale, shell.hidden,
        homeMemory, homeToasts, homeDetail, onToggleHidden = { shell.hidden = !shell.hidden },
        onSeeAll = { shell.selectTab(Destination.History) }, onRepeat = repeat,
        onProfile = shell::openProfile, onSettings = { shell.showExit = true })
    Destination.History -> DemoActivityTab(shell.model, shell.data, shell.ledger.rows, price, currency, locale, shell.hidden,
        activityState, activityToasts, onReceive = { shell.selectTab(Destination.Receive) }, onRepeat = repeat,
        onBarHidden = { shell.activityBarHidden = it })
    Destination.Receive -> DemoReceiveTab(shell.model, shell.data, receiveRequest, receiveFormat, price, currency, locale, shell::openProfile)
    Destination.Send -> DemoSendTab(shell.model, shell.data, shell.ledger.rows, shell.sendPresentation, locale,
        { shell.sendBarHidden = it }) { shell.selectTab(Destination.Home) }
}

@Composable
private fun DemoProfilePage(data: DemoModeData, ledger: DemoLedger, onBack: () -> Unit, onMyCode: () -> Unit) {
    val palette = noahPalette()
    val toasts = remember { HomeToasts() }
    var editingPicture by rememberSaveable { mutableStateOf(false) }
    var editingName by rememberSaveable { mutableStateOf(false) }
    val walletKey = remember { "03" + "7c".repeat(32) }
    val localName = data.address.substringBefore('@')
    CompositionLocalProvider(LocalSettingsToasts provides toasts) {
        OnboardingFrame(null, splitAtWindowCentre = true) {
            SettingsFrame(tr("Profile"), onBack, hero = true) {
                Column(Modifier.padding(top = 6.dp)) {
                    ProfilePictureButton(data.address.take(1)) { editingPicture = true }
                    Text(ledger.displayName.ifBlank { localName }, Modifier.padding(top = 16.dp), style = SettingsType.hero,
                        color = palette.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(data.address, Modifier.padding(top = 2.dp), style = HomeType.line, color = palette.muted)
                }
                Column(Modifier.padding(top = 22.dp)) {
                    DetailRow(tr("Name"), ledger.displayName.ifBlank { tr("Add") }, toasts = toasts) { editingName = true }
                    DetailRow(tr("Lightning address"), data.address, copy = data.address, toasts = toasts)
                    DetailRow(tr("Email"), data.address, ok = true, copy = data.address, toasts = toasts)
                    DetailRow(tr("Wallet key"), short(walletKey, 8, 4), ValueKind.mono, copy = walletKey, toasts = toasts)
                    DetailRow(tr("My code"), "", glyph = SettingsIcons.qr, toasts = toasts, last = true, onClick = onMyCode)
                }
                FinePrint(tr("Your email is only for urgent alerts about your wallet."))
            }
            if (editingPicture) DemoPictureSheet(data, ledger) { editingPicture = false }
            if (editingName) DemoNameSheet(ledger) { editingName = false }
        }
    }
}

@Composable
private fun DemoPictureSheet(data: DemoModeData, ledger: DemoLedger, dismiss: () -> Unit) {
    val toasts = LocalSettingsToasts.current
    val haptics = com.noahwallet.ui.onboarding.rememberHaptics()
    val done = tr("Saved")
    val pool = remember(data) { data.shuffleAvatars.ifEmpty { listOfNotNull(ledger.accountAvatarBase64) } }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    var index by rememberSaveable { mutableIntStateOf(pool.indexOf(ledger.accountAvatarBase64).coerceAtLeast(0)) }
    SettingsSheet(dismiss, tr("Profile picture"), tr("Anyone with your Lightning address can see this picture.")) { close ->
        SettingsAvatar(168.dp, Modifier.align(Alignment.CenterHorizontally).padding(top = 20.dp), you = true,
            initial = data.address.take(1), icon = SettingsIcons.person,
            picture = rememberAvatar(preview) ?: LocalAccountAvatar.current)
        SendPill(tr("Shuffle"), Modifier.fillMaxWidth().padding(top = 16.dp), outlined = true,
            enabled = pool.size > 1, icon = SettingsIcons.refresh) {
            if (pool.size > 1) { index = (index + 1) % pool.size; preview = pool[index] }
        }
        Row(Modifier.fillMaxWidth().padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SendPill(tr("Cancel"), Modifier.weight(1f), outlined = true, onClick = close)
            SendPill(tr("Save"), Modifier.weight(1f), enabled = preview != null) {
                preview?.let { ledger.accountAvatarBase64 = it; haptics.success(); toasts.show(done); close() }
            }
        }
    }
}

@Composable
private fun DemoNameSheet(ledger: DemoLedger, dismiss: () -> Unit) {
    val toasts = LocalSettingsToasts.current
    val haptics = com.noahwallet.ui.onboarding.rememberHaptics()
    val done = tr("Saved")
    var draft by rememberSaveable { mutableStateOf(ledger.displayName) }
    SettingsSheet(dismiss, tr("Name"), tr("Shown to people you pay.")) { close ->
        SettingsField(draft, { draft = limitedProfileName(it) }, tr("Name"),
            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Words))
        Row(Modifier.fillMaxWidth().padding(top = 22.dp)) {
            SendPill(tr("Save"), Modifier.weight(1f)) {
                ledger.displayName = draft.trim()
                haptics.success(); toasts.show(done); close()
            }
        }
    }
}

@Composable
private fun ExitDemoDialog(onDismiss: () -> Unit, onExit: () -> Unit) {
    WalletAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Exit demo mode?")) },
        text = { Text(tr("Returns to your wallet without saving any demo data.")) },
        confirmButton = { TextButton(onClick = onExit) { Text(tr("Leave demo mode")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

@Composable
private fun DemoHomeTab(
    model: AppModel,
    data: DemoModeData,
    ledger: DemoLedger,
    price: Double,
    currency: String,
    locale: Locale,
    hidden: Boolean,
    memory: HomeMemory,
    toasts: HomeToasts,
    detail: ActivityState,
    onToggleHidden: () -> Unit,
    onSeeAll: () -> Unit,
    onRepeat: (RepeatPayment) -> Unit,
    onProfile: () -> Unit,
    onSettings: () -> Unit,
) {
    val balance = ledger.balance
    val rows = ledger.rows
    val ui = HomeUi(
        state = HomeRules.State.everyday,
        address = data.address,
        variant = "mainnet",
        balance = balance,
        unit = model.amountUnit,
        locale = locale,
        hidden = hidden,
        fiat = HomeRules.fiat(balance.totalSats.toLong(), price, currency, locale, hidden),
        status = null,
        nudge = null,
        rows = rows,
        historyError = null,
    )
    val detailUi = ActivityUi(
        records = rows,
        loading = false,
        error = null,
        refreshing = false,
        unit = model.amountUnit,
        locale = locale,
        hidden = hidden,
        ownDomain = data.ownDomain,
        variant = "mainnet",
        currency = currency,
        price = price,
        pastPrices = rows.associate { it.id to price },
    )
    OnboardingFrame(null, splitAtWindowCentre = true) {
        HomeContent(
            ui = ui,
            actions = HomeActions(
                scan = {},
                settings = onSettings,
                toggleHidden = onToggleHidden,
                seeAll = onSeeAll,
                openRow = detail::open,
                profile = onProfile,
            ),
            memory = memory,
            toasts = toasts,
            refreshing = false,
        )
        HomePaymentSheet(detailUi, detail, ActivityActions(repeat = { detail.selected = null; onRepeat(it) }))
    }
}

@Composable
private fun DemoActivityTab(
    model: AppModel,
    data: DemoModeData,
    rows: List<HistoryTransaction>,
    price: Double,
    currency: String,
    locale: Locale,
    hidden: Boolean,
    state: ActivityState,
    toasts: HomeToasts,
    onReceive: () -> Unit,
    onRepeat: (RepeatPayment) -> Unit,
    onBarHidden: (Boolean) -> Unit,
) {
    val ui = ActivityUi(
        records = rows,
        loading = false,
        error = null,
        refreshing = false,
        unit = model.amountUnit,
        locale = locale,
        hidden = hidden,
        ownDomain = data.ownDomain,
        variant = "mainnet",
        currency = currency,
        price = price,
        pastPrices = rows.associate { it.id to price },
    )
    OnboardingFrame(null, splitAtWindowCentre = true) {
        ActivityContent(ui, ActivityActions(receive = onReceive, repeat = onRepeat, barHidden = onBarHidden), state, toasts)
    }
}

@Composable
private fun DemoReceiveTab(
    model: AppModel,
    data: DemoModeData,
    requestState: MutableState<ReceiveRequest>,
    formatState: MutableState<ReceiveFormat>,
    price: Double,
    currency: String,
    locale: Locale,
    onProfile: () -> Unit,
) {
    val ui = ReceiveUi(
        request = requestState.value,
        address = data.address,
        format = formatState.value,
        unit = model.amountUnit,
        locale = locale,
        price = price,
        currency = currency,
        listening = true,
    )
    val actions = ReceiveActions(
        select = { formatState.value = it },
        saveAmount = { sats, note ->
            requestState.value = requestState.value.copy(
                amountSat = sats,
                description = note,
                lightningInvoice = "lnbc${sats}n1pdemo00000000000000000000000000000000000000000000000000000000",
                paymentHash = "demo-hash",
            )
            formatState.value = ReceiveFormat.request
        },
        removeAmount = {
            requestState.value = data.receiveRequest()
            formatState.value = ReceiveFormat.lightningAddress
        },
        profile = onProfile,
    )
    OnboardingFrame(null, splitAtWindowCentre = true) {
        ReceiveContent(ui, actions)
    }
}

@Composable
private fun DemoSendTab(
    model: AppModel,
    data: DemoModeData,
    rows: List<HistoryTransaction>,
    presentation: SendPresentation,
    locale: Locale,
    onBarHidden: (Boolean) -> Unit,
    onDone: () -> Unit,
) {
    val sendModel = presentation.model
    val controller = sendModel.controller
    val scope = rememberCoroutineScope()
    val refund = rememberSendProgress(presentation) { emptyList() }
    val hideBar = sendModel.step() != SendStep.amount
    SideEffect { onBarHidden(hideBar) }
    DisposableEffect(Unit) { onDispose { onBarHidden(false) } }
    LaunchedEffect(sendModel.destination) {
        val query = SendRecipientService.suggestionQuery(sendModel.destination, data.ownDomain)?.lowercase(Locale.ROOT)
        sendModel.suggestions = if (query == null) emptyList() else data.suggestions.filter { it.lowercase(Locale.ROOT).startsWith(query) }
        delay(200L)
        sendModel.previewRecipient()
    }
    BackHandler(enabled = !controller.locked && !sendModel.busy && (sendModel.stage != SendStage.amount || sendModel.progress.recipientConfirmed)) {
        sendModel.back()
    }
    fun finishSend() {
        scope.launch {
            controller.acknowledge()
            if (!controller.locked) {
                presentation.motion = null
                sendModel.reset()
                onDone()
            }
        }
    }
    val env = SendEnv(
        unit = model.amountUnit,
        locale = locale,
        network = "mainnet",
        ownDomain = data.ownDomain,
        history = rows,
        refund = refund,
        estimates = mapOf(SendRail.ark to 0L, SendRail.lightning to 3L, SendRail.onchain to 420L),
        variant = "mainnet",
    )
    OnboardingFrame(null, splitAtWindowCentre = true) {
        SendContent(presentation, env, SendActions(done = ::finishSend, leave = ::finishSend, startOver = { presentation.motion = null; sendModel.reset() }))
    }
}

private fun demoSendPresentation(data: DemoModeData, ledger: DemoLedger, currentCurrency: () -> String): SendPresentation {
    val owner = SendIdentity("demo0000", "bitcoin")
    val nextMovementId = AtomicInteger(900)
    val demoWallet = object : SendWallet {
        override suspend fun identity() = owner
        override suspend fun quote(payment: SendPayment): SendQuote {
            val fee = demoSendFee(payment)
            val available = if (payment.source == SendSource.onchain) ledger.balance.onchain.confirmed.toLong() else ledger.balance.ark.spendable.toLong()
            val amount = if (payment.max) (available - fee).coerceAtLeast(0L) else payment.amount
            requireSend(amount > 0 && amount + fee <= available, SendFailure.Reason.insufficient)
            return SendQuote(amount, fee, amount + fee, walletIdentity = owner)
        }
        override suspend fun prepare(payment: SendPayment, quote: SendQuote) = SendSnapshot(walletIdentity = owner)
        override suspend fun pay(payment: SendPayment, quote: SendQuote, snapshot: SendSnapshot): SendReceipt {
            delay(650L)
            return demoReceipt(payment, quote, nextMovementId.incrementAndGet().toUInt())
        }
        override suspend fun refreshReceipt(payment: SendPayment, receipt: SendReceipt) = receipt
        override suspend fun reconcile(attempt: SendAttempt) = attempt.receipt?.let(SendResolution::Paid) ?: SendResolution.Failed
        override suspend fun discard(quote: SendQuote, includingClaimed: Boolean) = Unit
        override suspend fun discardAll() = Unit
    }
    val controller = SendController(
        SendController.Dependencies(
            read = { null },
            write = {},
            paid = { payment, receipt -> ledger.recordSent(payment, receipt, currentCurrency()) },
            reservation = { it(demoWallet) },
        ),
    )
    val sendModel = SendModel(
        controller = controller,
        network = "mainnet",
        resolveRecipient = { destination -> demoResolveRecipient(destination, data) },
        quotePayment = demoWallet::quote,
        discardQuote = {},
        arkDestination = { rail, _, _, _, _ ->
            when (rail) {
                is SendArkRail.Address -> SendArkDestination(rail.address)
                is SendArkRail.Option -> SendArkDestination(data.arkAddress)
            }
        },
    ).apply {
        arkBalance = ledger.balance.ark.spendable.toLong()
        onchainBalance = ledger.balance.onchain.confirmed.toLong()
    }
    return SendPresentation(sendModel)
}

private fun demoSendFee(payment: SendPayment): Long = when (payment.method) {
    "ark" -> 0L
    "onchain" -> 420L
    else -> maxOf(1L, payment.amount / 1_000L)
}

internal fun demoReceipt(payment: SendPayment, quote: SendQuote, movementId: UInt): SendReceipt = when (payment.method) {
    "ark" -> SendReceipt(quote.amount, movementID = movementId, fee = 0L, proof = SendReceipt.Proof.submitReturnedArkSuccess)
    "onchain" -> SendReceipt(
        amount = quote.amount,
        txid = "d".repeat(56) + "%08x".format(Locale.ROOT, movementId.toInt()),
        movementID = movementId,
        fee = quote.fee,
        proof = SendReceipt.Proof.submitReturnedTxid,
    )
    else -> SendReceipt(
        amount = quote.amount,
        paymentHash = PaymentEncoding.invoice(payment.destination)?.hash ?: "e".repeat(64),
        movementID = movementId,
        fee = quote.fee,
        proof = SendReceipt.Proof.actualMovement,
    )
}

internal suspend fun demoResolveRecipient(destination: String, data: DemoModeData): SendRecipientRoute {
    delay(180L)
    val cleaned = SendDestination.cleaned(destination).lowercase(Locale.ROOT)
    val parts = cleaned.split('@')
    requireSend(parts.size == 2 && parts.all(String::isNotEmpty))
    val domain = parts[1]
    val callback = "https://$domain/.well-known/lnurlp/${parts[0]}".toHttpUrlOrNull() ?: throw SendFailure(SendFailure.Reason.invalid)
    val isOwn = domain == data.ownDomain.lowercase(Locale.ROOT)
    val ark = if (isOwn) data.arkAddress else null
    val arkOption = if (isOwn) SendArkOption("bark", 1_000L, 100_000_000_000L, LnurlPayReport.METHOD) else null
    val metadata = demoLnurlMetadata(cleaned, data.avatars[cleaned])
    return SendRecipientRoute(cleaned, 1_000L, 100_000_000_000L, 144, ark, callback, metadata, arkOption = arkOption)
}

private fun demoLnurlMetadata(address: String, avatarBase64: String?): String {
    val entries = buildList {
        add(JsonArray(listOf(JsonPrimitive("text/identifier"), JsonPrimitive(address))))
        add(JsonArray(listOf(JsonPrimitive("text/plain"), JsonPrimitive("""Paying satoshis to $address"""))))
        if (!avatarBase64.isNullOrEmpty()) add(JsonArray(listOf(JsonPrimitive("image/png;base64"), JsonPrimitive(avatarBase64))))
    }
    return JsonArray(entries).toString()
}

private fun parseRepeatMetadata(metadataJson: String?): RepeatPayment? = metadataJson?.let { raw ->
    runCatching {
        val noah = Json.parseToJsonElement(raw).jsonObject["noah"]?.jsonObject
        RepeatPayment.parse(noah?.get("repeat_payment"))
    }.getOrNull()
}
