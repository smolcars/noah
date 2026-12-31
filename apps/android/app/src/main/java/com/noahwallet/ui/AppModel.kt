package com.noahwallet.ui

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.noahwallet.BuildConfig
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.services.AppServices
import com.noahwallet.services.backup.*
import com.noahwallet.services.launch.LaunchState
import com.noahwallet.services.logging.LaunchTiming
import com.noahwallet.services.storage.*
import com.noahwallet.services.wallet.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

class AppModel(application: Application, val settings: SettingsStorage = SettingsStorage(application)) : AndroidViewModel(application) {
    val services = AppServices.shared(application)
    val session = services.session
    val server = services.registration
    var walletLock by mutableStateOf(com.noahwallet.ui.settings.WalletLock(settings)); private set
    private val creator = WalletCreator.live(application, settings = settings)
    var launchState by mutableStateOf<LaunchState?>(null); internal set
    var open by mutableStateOf(false); private set
    var onboarded by mutableStateOf(false); internal set
    var step by mutableStateOf("welcome")
    var busy by mutableStateOf(false); private set
    var customServerUnresponsive by mutableStateOf(false); private set
    var switchingToDefaultServer by mutableStateOf(false); private set
    private var customOpenWait: EsploraOpenWait? = null
    var error by mutableStateOf<String?>(null)
    /** An existing wallet opening at launch shows its tabs meanwhile, read-only until [open] ([showsLaunchPreview]). */
    private var previewsLaunch by mutableStateOf(false)
    @Volatile private var launchBalance: ULong? = null
    val showsLaunchPreview get() = previewsLaunch && !open
    /** The wallet's tabs show, once onboarded: open, suspended, or in the launch preview. */
    val showsWallet get() = open || isWalletSuspended || showsLaunchPreview
    /** Home's balance until the launch's first summary: the widget's last, and only in the launch preview. */
    val previewBalance get() = launchBalance.takeIf { showsLaunchPreview }
    var summaryRevision by mutableLongStateOf(0L); private set
    var summary by mutableStateOf<WalletSession.Summary?>(null); private set
    var hidden by mutableStateOf((state("privacy-storage")["isHomeBalanceHidden"] as? JsonPrimitive)?.booleanOrNull ?: false)
        private set
    var amountUnit by mutableStateOf(SettingsPreferences.amountUnit(settings.string("profile-storage")))
        private set
    var preferredCurrency by mutableStateOf(SettingsPreferences.preferredCurrency(settings.string("profile-storage")))
        private set
    var isWalletSuspended by mutableStateOf(settings.persistedState<PersistedWalletState>(PersistedWalletState.key)?.isWalletSuspended == true)
        private set
    var localeIdentifier by mutableStateOf(com.noahwallet.services.storage.LegacyLocale.resolved(application))
        private set
    /** A phone preference like the language: Delete wallet keeps it (SettingsStorage keeps its key). */
    var appearance by mutableStateOf(Appearance.parse(settings.string(Appearance.key)))
        private set
    /** Home offers the backup prompt until this wallet's phrase is confirmed; missing means not backed up. */
    var recoveryPhraseBackedUp by mutableStateOf(RecoveryPhraseBackup.isBackedUp(settings))
        private set
    /** The onboarding restore screen finishes its "Ready" moment before Home appears. */
    var holdRestoreCompletion by mutableStateOf(false)
    /** Non-persistent in-memory Demo Mode for screenshots; never written to disk. */
    var isDemoMode by mutableStateOf(false)

    private val restoreLocation = WalletDataLocation(application.filesDir, BuildConfig.APP_VARIANT)
    private val restoreCompletionJournal = RestoreCompletionJournal(restoreLocation)
    private fun restoreCompletion(openWallet: suspend () -> Unit) = RestoreCompletion.withSettings(settings, restoreCompletionJournal,
        seedRestored = { hash, id -> services.backupCoordinator.seedRestored(hash, id); settings.sync() },
        recover = { services.recoverRestore(walletMutationHeld = true) },
        openWallet = openWallet,
        clearToken = services.tokens::clear,
        acknowledged = { recoveryPhraseBackedUp = true },
    )
    /** Set for the restore in flight; the receipt carries it so completion or replay records the backup. */
    @Volatile private var restoringTypedPhrase = false

    val restore = RestoreFlow(
        restore = { phrase, source, progress ->
            val location = WalletDataLocation(getApplication<Application>().filesDir, BuildConfig.APP_VARIANT)
            if (location.restorePending || location.deletionMarker.exists()) throw RestoreCompletion.RestartRequired()
            if (location.hasAnyData) throw WalletSession.OpenError(WalletSession.OpenFailure.walletDatabaseExists)
            check(!open && !isWalletSuspended)
            val typed = restoringTypedPhrase
            @Suppress("TooGenericExceptionCaught") // clears the journal of a restore that didn't commit, then rethrows
            try {
                services.restorer().restore(phrase, source, beforeInstall = { restoreCompletionJournal.write(it.copy(typedPhrase = typed)) },
                    progress = progress).copy(typedPhrase = typed)
            }
            catch (failure: Exception) {
                if (!location.restorePending && !location.databaseExists) {
                    try { restoreCompletionJournal.clear() } catch (_: Exception) { throw RestoreCompletion.RestartRequired() }
                }
                throw failure
            }
        },
        complete = { outcome ->
            restoreCompletion {
                withContext(Dispatchers.IO) {
                    services.openWalletInForeground(walletMutationHeld = true)
                    services.checkRestoredVtxosAfterOpen()
                }
                open = true; onboarded = true; launchState = LaunchState.existingWallet
                refresh(walletMutationHeld = true); services.startServerServices(); syncInBackground(waitIfRunning = true)
            }.finish(outcome)
        },
        log = com.noahwallet.services.logging.AppLog(application, "restore")::e,
    )

    private var recoveryFilesClear by mutableStateOf(false)
    private fun refreshRecoveryFiles() {
        recoveryFilesClear = !restoreLocation.restorePending && !restoreLocation.deletionMarker.exists() && !restoreCompletionJournal.pending
    }

    val canRestoreWallet get() = !busy && restore.canLeave && !open && !isWalletSuspended &&
        launchState in setOf(LaunchState.onboarding, LaunchState.seedWithoutWalletData) &&
        recoveryFilesClear
    val canDeleteRecoveryWallet get() = !busy && restore.canLeave &&
        recoveryFilesClear

    suspend fun resumeRestoreRecovery() {
        check(launchState == LaunchState.seedWithoutWalletData && restore.canLeave)
        services.lifecycle.resume { retryRestoreSettings() }
        isWalletSuspended = false
    }

    /**
     * The typed phrase of the last restore, kept only while its issue offers another way forward ([RestoreIssue.Action]):
     * the words were cleared from the form when it started.
     */
    private var issuePhrase: String? = null

    fun forgetRestorePhrase() { issuePhrase = null }

    /**
     * The restore issue's second way forward: recover from the Ark server, or restore a phrase it knows nothing about.
     * [typed]: the phrase screen, which needs the words of the restore that failed. Returns whether a restore started.
     */
    fun takeRestoreIssueAction(typed: Boolean): Boolean {
        val action = restore.issue?.action ?: return false
        val phrase = if (typed) issuePhrase ?: return false else null
        if (!canRestoreWallet) return false
        restore.clearIssue() // Restoring would otherwise read the last attempt's error and send us straight back.
        restoreWallet(phrase, WalletRestorer.Source.ArkServer(allowEmpty = action == RestoreIssue.Action.restoreAnyway))
        return true
    }

    fun restoreWallet(phrase: String? = null, source: WalletRestorer.Source = WalletRestorer.Source.Backup) {
        if (!canRestoreWallet) return
        issuePhrase = null
        busy = true
        viewModelScope.launch {
            @Suppress("TooGenericExceptionCaught") // restore boundary: every failure becomes the restore screen's issue
            try {
                withContext(Dispatchers.IO) {
                    services.lifecycle.withWalletMutation {
                        // Recheck after a deletion that may have been draining when this request queued.
                        check(launchState in setOf(LaunchState.onboarding, LaunchState.seedWithoutWalletData))
                        val mnemonic = phrase ?: withContext(Dispatchers.IO) {
                            when (val result = SeedStorage(getApplication(), BuildConfig.APP_VARIANT).read()) {
                                is SecretResult.Found -> result.value
                                else -> throw WalletRestorer.Failure(WalletRestorer.Reason.secureStorageUnavailable)
                            }
                        }
                        restoringTypedPhrase = phrase != null
                        restore.run(mnemonic, source)
                    }
                }
            } catch (failure: Exception) { restore.reject(failure) }
            finally {
                if (restore.issue?.action != null) issuePhrase = phrase
                withContext(Dispatchers.IO) { refreshRecoveryFiles() }; busy = false
            }
        }
    }

    val settingsShares = com.noahwallet.services.sharing.SettingsShareFiles.live(application)
        .also { it.sweep() }
    val historyExports = com.noahwallet.history.HistoryExportFiles.live(application)
        .also { it.sweep() }
    val history = com.noahwallet.history.HistoryModel(com.noahwallet.history.HistoryModel.Dependencies.live(
        session, services.client, BuildConfig.APP_VARIANT,
        suspended = { settings.persistedState<PersistedWalletState>(PersistedWalletState.key)?.isWalletSuspended == true },
        warn = com.noahwallet.services.logging.AppLog(application, "history")::w,
        esploraEndpoint = { WalletConfiguration.effective(BuildConfig.APP_VARIANT,
            EsploraSettings(settings).selection(BuildConfig.APP_VARIANT).endpoint).esplora },
        recurring = { withContext(Dispatchers.IO) { com.noahwallet.recurring.RecurringJournal.historyLinks(application, settings) } },
        rowsShown = { LaunchTiming.shared(application).mark(LaunchTiming.Milestone.historyShown, " ($it rows)") },
    ))
    var recurringNotification by mutableStateOf(false)
    /** A "Payment received" notification's payment, which Activity opens once its history has it. */
    var paymentTap by mutableStateOf<com.noahwallet.history.PaymentTap?>(null)
    var autoBoardSuccessBanner by mutableStateOf<Pair<Long, Long>?>(null)
    var scannedDestination by mutableStateOf<String?>(null)
    /** Send reviews and recurring approvals on screen ([ReviewOpen]); an OS link is rejected while any is open. */
    val openReviews = PaymentReviews.count
    /** Send preparing or showing a review on screen ([ReviewOpen]); widget routes keep the app on Send meanwhile. */
    val sendBusy = mutableIntStateOf(0)
    /** A recurring payment's approval on screen ([ReviewOpen]); widget routes move nothing meanwhile. */
    val recurringApprovals = mutableIntStateOf(0)
    var repeatPayment by mutableStateOf<com.noahwallet.history.RepeatPayment?>(null)
    /** A recent recipient's shortcut or an assistant's Pay, for Send to fill in. */
    var sendPrefill by mutableStateOf<PayRoute?>(null)
    /** The expiring VTXOs Home's Renew nudge hands to today's VTXO refresh review; consumed once. */
    var renewVtxos by mutableStateOf<List<String>?>(null)
    /** Home's in-memory presentation state; never persisted. */
    var homeMemory = com.noahwallet.ui.home.HomeMemory(); private set

    fun preference(key: String, value: String) {
        settings.set(com.noahwallet.services.storage.SettingsPreferences.update(settings.string("profile-storage"), mapOf(key to JsonPrimitive(value))),
            "profile-storage")
        if (key == "bitcoinAmountUnit") amountUnit = if (value == "sats") BitcoinAmountUnit.sats else BitcoinAmountUnit.bip177
        if (key == "preferredCurrency") preferredCurrency = SettingsPreferences.preferredCurrency(settings.string("profile-storage"))
        if (key == "bitcoinAmountUnit" || key == "preferredCurrency") republishWidget()
    }

    /** What the widget follows from Home: unit, hide setting and fiat currency. */
    private val widgetDisplay get() = com.noahwallet.services.push.WidgetDataWriter.Display(amountUnit, hidden, preferredCurrency)

    /** The widget takes a display change, or Home's latest [quote], without reading the wallet; the display is read when it applies. */
    fun republishWidget(quote: com.noahwallet.services.push.WidgetDataWriter.Quote? = null) {
        viewModelScope.launch {
            runCatching { com.noahwallet.services.push.WidgetDataWriter.republish(getApplication(), { widgetDisplay }, BuildConfig.APP_VARIANT, quote) }
        }
    }

    /** The block times Activity has read for confirmed on-chain rows (it rewrites their date once it knows one). */
    private fun widgetBlockTimes(): Map<String, Long> = history.transactions
        .filter { it.source == "onchain-wallet" && it.hasConfirmation == true && it.dateLabel == null }
        .mapNotNull { row -> row.txid?.let { txid -> row.timestamp?.time?.takeIf { it > 0 }?.let { txid to it } } }.toMap()

    fun refreshLocale() { localeIdentifier = com.noahwallet.services.storage.LegacyLocale.resolved(getApplication()) }

    /**
     * Saves [value], then re-themes Noah and, unless [platform] is false (the caller applies it later), the platform.
     * A failed save keeps the current appearance and shows the preference error, as the other Display pickers do.
     */
    @Suppress("TooGenericExceptionCaught") // a full or unwritable disk must not take the app down from a tap
    fun chooseAppearance(value: Appearance, platform: Boolean = true) {
        try { settings.set(value.name, Appearance.key) }
        catch (_: Exception) { error = "Couldn't save your preference."; return }
        appearance = value
        if (platform) value.applyToPlatform(getApplication())
    }

    // KTX edit(commit = true) drops commit()'s result, which is checked here.
    @android.annotation.SuppressLint("UseKtx")
    fun setLanguage(code: String) {
        check(getApplication<Application>().getSharedPreferences("gt_store", android.content.Context.MODE_PRIVATE).edit()
            .putString(com.noahwallet.services.storage.LegacyLocale.key, code).commit())
        localeIdentifier = com.noahwallet.services.storage.LegacyLocale.resolved(getApplication())
        com.noahwallet.services.push.WidgetDataWriter.broadcast(getApplication(), BuildConfig.APP_VARIANT)
    }

    suspend fun suspendWallet() {
        services.lifecycle.suspend()
        history.clear()
        isWalletSuspended = true; open = false; summary = null
    }

    suspend fun resumeWallet() {
        services.lifecycle.resume { retryRestoreSettings() }
        @Suppress("TooGenericExceptionCaught") // suspends again after a failed open, then rethrows
        try { withContext(Dispatchers.IO) { services.openWalletInForeground() } }
        catch (failure: Exception) { services.lifecycle.suspend(); throw failure }
        open = true; isWalletSuspended = false
        refresh(); services.startServerServices(); syncInBackground(waitIfRunning = true)
    }

    /** Delete wallet's progress and its error, kept here so a fold or rotation can't unlock the sheet mid-delete. */
    var deletingWallet by mutableStateOf(false); internal set
    var deleteWalletError by mutableStateOf<String?>(null); internal set

    /** Delete wallet from its sheet, once at a time; a failure unlocks the sheet with [deleteWalletError]. */
    fun startDeletingWallet() {
        if (busy || deletingWallet) return
        deletingWallet = true
        action("Couldn't delete wallet. Restart Noah and try again.", inline = { message ->
            deleteWalletError = message
            if (message != null) deletingWallet = false
        }) { deleteWallet(); deletingWallet = false }
    }

    suspend fun deleteWallet() {
        @Suppress("TooGenericExceptionCaught") // restores the open/suspended state a failed delete left, then rethrows
        try { services.lifecycle.delete() }
        catch (failure: Exception) {
            isWalletSuspended = settings.persistedState<PersistedWalletState>(PersistedWalletState.key)?.isWalletSuspended == true
            open = session.isOpen
            if (!open) {
                summary = null; history.clear()
                if (!isWalletSuspended) runCatching {
                    withContext(Dispatchers.IO) { services.openWalletInForeground() }
                    open = true; refresh(); syncInBackground(waitIfRunning = true)
                }
            }
            throw failure
        }
        history.clear(); repeatPayment = null; sendPrefill = null; scannedDestination = null; autoBoardSuccessBanner = null; renewVtxos = null
        homeMemory = com.noahwallet.ui.home.HomeMemory()
        walletLock.reset(); restore.reset()
        open = false; onboarded = false; isWalletSuspended = false; summary = null; recoveryPhraseBackedUp = false
        hidden = false; amountUnit = BitcoinAmountUnit.bip177; preferredCurrency = "USD"; refreshLocale()
        step = "welcome"; launchState = LaunchState.onboarding
        withContext(Dispatchers.IO) { refreshRecoveryFiles() }
    }

    suspend fun reRegisterWithServer() {
        check(!isWalletSuspended)
        server.reRegister(loadWallet = { services.openWalletInForeground() }, registerPush = {
            com.noahwallet.services.push.PushRuntime(getApplication(), services)
                .register(serverRegistrationPending = true).requireCompleted()
        })
        services.reconcileBackupTriggers()
        services.sendBackupSetting()
        if (services.maintenanceState.value.awaiting) syncInBackground(waitIfRunning = true)
    }

    private var starting = false

    private fun state(key: String): JsonObject = settings.string(key)?.let {
        runCatching { Json.parseToJsonElement(it).jsonObject["state"]?.jsonObject }.getOrNull()
    } ?: JsonObject(emptyMap())

    /** Launch runs once at a time, and never over a restore, an open wallet or a suspended onboarded one. */
    private val launchBlocked get() =
        starting || busy || customServerUnresponsive || !restore.canLeave || open || (isWalletSuspended && onboarded)

    /**
     * The last launch to settle failed to open the wallet on disk, and not over a wrong recovery phrase. Only a settled
     * launch changes it, so a launch still running leaves the last failure standing.
     */
    private var retriesOpen = false

    /** The foreground keeps trying the open ([retryFailedOpen]): it failed, or a custom server's open is still out. */
    val awaitsOpen get() = !open && (retriesOpen || customServerUnresponsive)

    private var launch: kotlinx.coroutines.Job? = null

    /**
     * The launch's open, which runs on its own: the launch already running if there is one, null when launch is
     * blocked otherwise (the wallet is open, say). [retry]: the try after a failed open, which leaves that failure on
     * screen until the wallet opens.
     */
    fun start(retry: Boolean = false): kotlinx.coroutines.Job? {
        if (starting) return launch
        if (launchBlocked) return null
        starting = true
        return viewModelScope.launch {
            var recovering = true
            @Suppress("TooGenericExceptionCaught") // launch boundary: any open failure becomes the launch screen's state
            try {
                withContext(Dispatchers.IO) {
                    com.noahwallet.services.background.PeriodicExecution.awaitIdle()
                    services.lifecycle.withWalletMutation { recoverAndOpen(retry) { recovering = false } }
                }
                retriesOpen = false
            } catch (_: EsploraOpenWait.Timeout) {
                customServerUnresponsive = customOpenWait != null
                // Not pending any more: its late result got here first and has already said whether to retry.
                if (customServerUnresponsive) { error = null; retriesOpen = false }
            } catch (failure: Exception) {
                customOpenWait = null
                if (recovering) launchState = LaunchState.restoreIncomplete
                else if (launchState == LaunchState.existingWallet) launchState = LaunchState.openFailure(failure)
                retriesOpen = !recovering && launchState == LaunchState.secureStorageUnavailable
                // A retry that fails says nothing new: its alert would come back each time it was dismissed.
                if (!(retry && retriesOpen)) error = lifecycleMessage(failure)
                    ?: if (recovering) "Couldn't finish wallet recovery. Your wallet files have been kept. Please try again."
                    else "Couldn't open your wallet. Please try again."
            }
            finally { withContext(Dispatchers.IO) { refreshRecoveryFiles() }; starting = false }
        }.also { launch = it }
    }

    /** Launch under the wallet mutation: finish an interrupted restore, read the launch state, then open the wallet. */
    private suspend fun recoverAndOpen(retry: Boolean, recovered: () -> Unit) {
        val recovery = services.recoverRestore(walletMutationHeld = true)
        if (recovery == com.noahwallet.services.backup.RestoreTransaction.Recovery.waitingForSecret) {
            launchState = LaunchState.secureStorageUnavailable
            return
        }
        RestoreTransaction(restoreLocation).completeSettings(settings)
        restoreCompletion {}.replay(recovery, restoreLocation.databaseExists)
        if (recovery == RestoreTransaction.Recovery.completed) services.tokens.clear()
        recovered()
        isWalletSuspended = persistedSuspended()
        recoveryPhraseBackedUp = RecoveryPhraseBackup.isBackedUp(settings)
        val state = withContext(Dispatchers.IO) { LaunchState.current(getApplication()) }
        // A stored phrase without wallet data opens onboarding at its own recovery step, set first so Welcome never flashes.
        if (state == LaunchState.seedWithoutWalletData) step = "storedSeed"
        // A retry leaves the failed open on screen until the wallet opens.
        if (!retry || state != LaunchState.existingWallet) launchState = state
        if (state == LaunchState.existingWallet) openExistingWallet(retry)
    }

    /** Launch's open of the wallet on disk, under the wallet mutation [start] holds; suspended wallets stay closed. */
    private suspend fun openExistingWallet(retry: Boolean) {
        onboarded = services.isOnboarded()
        if (isWalletSuspended) return
        if (onboarded && !retry) {
            // The open waits on the network (~1.4 s on mainnet); the wallet shows read-only until then.
            launchBalance = com.noahwallet.services.push.WidgetDataWriter.shownBalance(getApplication(), BuildConfig.APP_VARIANT)?.toULong()
            previewsLaunch = true
            LaunchTiming.shared(getApplication()).mark(LaunchTiming.Milestone.previewShown)
        }
        // Read the first summary before opening the UI: once [open] flips true, WalletForeground starts its own
        // refresh() which would overtake an in-flight launch refresh and blank Home's balance when the preview ends.
        try {
            withContext(Dispatchers.IO) {
                if (retry) openInForeground() else openInForegroundTwice()
                services.checkRestoredVtxosAfterOpen()
            }
            LaunchTiming.shared(getApplication()).mark(LaunchTiming.Milestone.walletOpened)
            launchState = LaunchState.existingWallet
            onboarded = services.isOnboarded()
            if (!onboarded) step = OnboardingNavigation.resumeStep
            publishLaunchOpen()
        } finally { previewsLaunch = false }
        services.startServerServices()
    }

    private suspend fun openInForeground() {
        val wait = EsploraOpenWait(); customOpenWait = wait
        services.openWalletInForeground(walletMutationHeld = true, customWait = wait, lateCompletion = ::lateOpen)
        customOpenWait = null
    }

    /** One failure is often a connection still coming up: the launch tries once more, 2 s later, before it says so. */
    private suspend fun openInForegroundTwice() {
        @Suppress("TooGenericExceptionCaught") // any failure but a custom server's timeout gets the second try
        try { openInForeground() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (timeout: EsploraOpenWait.Timeout) { throw timeout }
        catch (_: Exception) { delay(FIRST_RETRY_MILLIS); openInForeground() }
    }

    /** A custom server's open that outlived its wait and has now finished, one way or the other. */
    private suspend fun lateOpen(success: Boolean) {
        // As the open on time does, a restored backup's coins are checked before its first balance shows. Launch stays
        // blocked meanwhile (customServerUnresponsive), so a return to the front can't open and show the wallet first.
        if (success) withContext(Dispatchers.IO) { services.checkRestoredVtxosAfterOpen() }
        withContext(Dispatchers.Main) { publishLateOpen(success) }
    }

    private suspend fun publishLateOpen(success: Boolean) {
        customServerUnresponsive = false; switchingToDefaultServer = false; customOpenWait = null
        if (success) {
            launchState = LaunchState.existingWallet
            services.markForegroundEntering()
            open = true; onboarded = services.isOnboarded()
            if (!onboarded) step = OnboardingNavigation.resumeStep
            refresh(); services.startServerServices(); syncInBackground(waitIfRunning = true)
        } else { error = "Couldn't open your wallet. Please try again."; retriesOpen = true } // the default server's open: retried
    }

    /** The message of a lifecycle failure that explains itself to the user; null for every other failure. */
    private fun lifecycleMessage(failure: Exception, restoreSettings: Boolean = false): String? = when (failure) {
        is WalletLifecycle.TemporaryFiles, is WalletLifecycle.BackupBusy, is WalletLifecycle.WaitingForSecureStorage -> failure.message
        is WalletLifecycle.RestoreSettingsUnavailable -> failure.message.takeIf { restoreSettings }
        else -> null
    }

    fun useDefaultEsploraServer() {
        switchingToDefaultServer = true
        viewModelScope.launch(Dispatchers.IO) {
            // Persist now so restart can recover even if native never returns.
            settings.useDefaultEsplora(BuildConfig.APP_VARIANT)
            customOpenWait?.chooseDefault()
        }
    }

    /** [inline] receives the message instead of the shared alert, for errors shown in place. */
    fun action(fallback: String, useServerMessage: Boolean = false, inline: ((String?) -> Unit)? = null, block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null; inline?.invoke(null)
        viewModelScope.launch {
            @Suppress("TooGenericExceptionCaught") // action boundary: every failure is shown as the action's message
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val message = lifecycleMessage(failure, restoreSettings = true)
                    ?: if (useServerMessage) com.noahwallet.services.server.ServerFailure.message(failure, fallback) else fallback
                if (inline != null) inline(message) else error = message
            }
            finally { busy = false }
        }
    }

    suspend fun create() {
        val location = WalletDataLocation(getApplication<Application>().filesDir, BuildConfig.APP_VARIANT)
        check(launchState == LaunchState.onboarding && !isWalletSuspended && restore.canLeave)
        if (location.restorePending || location.deletionMarker.exists()) throw RestoreCompletion.RestartRequired()
        services.lifecycle.withWalletMutation { withContext(Dispatchers.IO) { creator.createOrResume() } }
        val wallet = settings.persistedState<PersistedWalletState>(PersistedWalletState.key) ?: PersistedWalletState()
        val key = session.peekPublicKey(0u)
        settings.setPersistedState(wallet.copy(isInitialized = false, staticVtxoPubkey = key), PersistedWalletState.key, 0)
        // A new wallet's phrase hasn't been seen; clear any stale answer (missing also means not backed up).
        runCatching { RecoveryPhraseBackup.set(settings, false) }
        recoveryPhraseBackedUp = false
        open = true; step = "creating"
        // Server failure must never block onboarding; the Name and Email steps register again.
        viewModelScope.launch { runCatching { server.ensureRegistered() } }
    }

    suspend fun confirmRecoveryPhraseBackup() {
        withContext(Dispatchers.IO) { RecoveryPhraseBackup.set(settings, true) }
        recoveryPhraseBackedUp = true
    }

    suspend fun mnemonic(): List<String> = withContext(Dispatchers.IO) {
        (SeedStorage(getApplication(), BuildConfig.APP_VARIANT).read() as? SecretResult.Found)
            ?.value?.split(" ") ?: emptyList()
    }

    suspend fun finish() {
        val wallet = settings.persistedState<PersistedWalletState>(PersistedWalletState.key) ?: PersistedWalletState()
        settings.setPersistedState(wallet.copy(isInitialized = true, isWalletLoaded = true), PersistedWalletState.key, 0)
        onboarded = true
        services.startServerServices()
        refresh()
    }

    private suspend fun retryRestoreSettings() {
        RestoreTransaction(restoreLocation).completeSettings(settings)
        restoreCompletion {}.replay(RestoreTransaction.Recovery.nothingPending, restoreLocation.databaseExists)
    }

    private suspend fun retryRestoreSettings(walletMutationHeld: Boolean) {
        if (walletMutationHeld) retryRestoreSettings() else services.lifecycle.withWalletMutation { retryRestoreSettings() }
    }

    private val summaryRefresh = java.util.concurrent.atomic.AtomicLong()
    /** A newer refresh, a suspension, a restore or a deletion has overtaken refresh [generation]. */
    private fun summaryStale(generation: Long) = summaryRefresh.get() != generation || isWalletSuspended || restoreLocation.restorePending ||
        restoreLocation.deletionMarker.exists() || persistedSuspended()
    private fun persistedSuspended() = settings.persistedState<PersistedWalletState>(PersistedWalletState.key)?.isWalletSuspended == true

    /** [sync]: the wallet sync to run first ([WalletSession.sync], or pull to refresh's [WalletSession.syncArk]). */
    suspend fun refresh(sync: (suspend () -> Unit)? = null, walletMutationHeld: Boolean = false): Unit = withContext(Dispatchers.IO) {
        if (open && (RestoreTransaction(restoreLocation).settingsPending || restoreCompletionJournal.pending)) retryRestoreSettings(walletMutationHeld)
        // The launch's own refresh follows the open; one before it would count as a summary with nothing read.
        if (isWalletSuspended || persistedSuspended() || showsLaunchPreview) return@withContext
        val generation = summaryRefresh.incrementAndGet()
        val caller = currentCoroutineContext()
        val admission = com.noahwallet.recurring.RecurringRuntime.shared(getApplication()).syncForegroundAdmission
        val activation = admission.generation
        fun checkStage() {
            caller.checkWalletAdmission()
            admission.checkActive(activation)
            if (summaryStale(generation)) throw CancellationException()
        }
        try {
            checkStage()
            sync?.invoke()
            var ticket = 0L
            val latest = ForegroundWidgetRefresh.read({ ticket = com.noahwallet.services.push.WidgetDataWriter.ticket(); session.summary() },
                session::widgetExtras, ::checkStage) { balance, extras ->
                com.noahwallet.services.push.WidgetDataWriter.write(getApplication(), balance, extras, { widgetDisplay }, BuildConfig.APP_VARIANT,
                    ticket, known = widgetBlockTimes(), checkStage = ::checkStage)
            }
            if (latest != null) summary = latest
            summaryRevision++
            error = null
            if (latest != null) LaunchTiming.shared(getApplication()).mark(LaunchTiming.Milestone.summaryShown)
        } catch (_: CancellationException) { caller.ensureActive() }
        catch (_: Exception) { error = "Couldn't load your balance. Pull down to try again." }
    }

    internal fun previewLaunchBalance(balance: ULong?) { launchBalance = balance; previewsLaunch = true }

    /** Reads the launch's first summary before [open] exposes the wallet, so foreground refreshes can't cancel it and blank Home. */
    internal suspend fun publishLaunchOpen(readSummary: suspend () -> WalletSession.Summary? = session::summary) {
        if (!isWalletSuspended && !persistedSuspended()) {
            try {
                readSummary()?.takeIf { !isWalletSuspended && !persistedSuspended() }?.let {
                    summary = it; summaryRevision++; error = null
                    LaunchTiming.shared(getApplication()).mark(LaunchTiming.Milestone.summaryShown)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "Couldn't load your balance. Pull down to try again." }
        }
        open = true
    }

    /**
     * After pull to refresh's Ark sync: the foreground pass (the minute tick's call, under its admission), whose on-chain
     * sync takes 12 s+ on mainnet, with no spinner waiting on it, then the summary. A pass already running covers it.
     */
    fun syncInBackground(waitIfRunning: Boolean = false) {
        viewModelScope.launch {
            com.noahwallet.recurring.RecurringRuntime.shared(getApplication()).syncForegroundAdmission.run {
                services.syncInForeground(it, waitIfRunning = waitIfRunning)
            }
            refresh()
        }
    }

    /**
     * The app came to the front with the wallet open, a cold launch's open included: Home's summary and history rows,
     * then [pass] (the foreground pass), then the summary again. Home reads first so its balance and history show
     * before the pass, whose on-chain sync takes 12 s+ on mainnet.
     */
    suspend fun catchUpInForeground(pass: suspend () -> Unit) {
        refresh()
        history.refresh()
        pass()
        refresh()
    }

    fun toggleBalance() {
        val value = !hidden
        val envelope = settings.string("privacy-storage")?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }.orEmpty()
        settings.set(JsonObject(envelope + ("state" to JsonObject(state("privacy-storage") +
            ("isHomeBalanceHidden" to JsonPrimitive(value)))) + ("version" to (envelope["version"] ?: JsonPrimitive(0)))).toString(), "privacy-storage")
        hidden = value
        republishWidget()
    }
}

/** Construct disk-backed dependencies once on IO; publish to the Activity store only after awaiting. */
internal class AppModelLoader(application: Application) : AndroidViewModel(application) {
    val ready = viewModelScope.async(Dispatchers.IO) { AppModel(application) }
}

internal suspend fun loadAppModel(activity: androidx.fragment.app.FragmentActivity): AppModel {
    val provider = androidx.lifecycle.ViewModelProvider(activity)
    val prepared = provider[AppModelLoader::class.java].ready.await()
    return androidx.lifecycle.ViewModelProvider(activity, object : androidx.lifecycle.ViewModelProvider.Factory {
        override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return prepared as T
        }
    })[AppModel::class.java]
}

private const val FIRST_RETRY_MILLIS = 2_000L
private const val LONGEST_RETRY_MILLIS = 30_000L

/**
 * bark's open asks the chain server which network it serves, so it fails whenever that request does. While the app is in
 * front a failed open is tried again: after 4 s (the launch itself tried twice, 2 s apart), doubling to 30 s.
 */
internal suspend fun retryFailedOpen(failed: () -> Boolean, pause: suspend (Long) -> Unit = { delay(it) }, start: suspend () -> Unit) {
    var wait = FIRST_RETRY_MILLIS * 2
    while (failed()) { pause(wait); start(); wait = minOf(wait * 2, LONGEST_RETRY_MILLIS) }
}
