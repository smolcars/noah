package com.noahwallet.services.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What bark's daemon did while Noah is in front, done by Noah itself so no round is ever joined interactively: each
 * foreground pass syncs and moves any live exit forward, and the first pass after the app comes to the front, or on a
 * wallet that has just opened (created, restored or reopened), also runs delegated maintenance, so VTXOs due for refresh
 * go into a delegated round. Background jobs cover the time in between.
 *
 * The on-chain wallet syncs last: its Esplora round trip is the pass's longest stage (12 s+ on mainnet), though since
 * bark-bolt-ffi 0.8.0 reads of that wallet no longer wait for it. Nothing before it needs it fresh: bark's sync and
 * maintenance don't touch it, and exit progress funds fee children from the confirmed coins the last pass found, as
 * bark's daemon did, whose exit loop never waited for its on-chain sync.
 */
@Suppress("LongParameterList") // each stage is a seam the tests drive
internal class ForegroundWalletWork(
    /** bark's wallet sync and Lightning claims, without the on-chain wallet's. */
    private val sync: suspend () -> Unit,
    private val maintenance: suspend () -> Unit,
    /** How many refreshes bark has recorded, failed ones included (its `bark.round` refresh movements). */
    private val refreshes: suspend () -> Int,
    /** Never throws but for cancellation; calls bark only while an exit is live. */
    private val progressExits: suspend () -> Unit,
    private val syncOnchain: suspend () -> Unit,
    /**
     * After a backup restore, until it's done: sync, then check each spendable VTXO with the server ([RestoredVtxoCheck]),
     * before maintenance could try to refresh one the server already has as spent. Nothing otherwise.
     */
    private val checkRestoredVtxos: suspend () -> Unit = {},
    /** The app log: a pass that runs maintenance (after a launch or a return to the front) logs its stages' timing. */
    private val log: (String) -> Unit = {},
) {
    /** Snapshot of the entry maintenance hold; [revision] advances on every transition so fast cycles can't coalesce away. */
    data class MaintenanceState(val awaiting: Boolean = false, val revision: Long = 0)

    private val stateLock = Any()
    private var maintenanceDue = false
    private var entryEpoch = 0L
    /** The open ([WalletSession.walletChanges]) the last pass ran on; passes never overlap ([ForegroundWalletSync]). */
    private var lastOpen: Long? = null
    private val _maintenanceState = MutableStateFlow(MaintenanceState())
    /** Snapshot from a foreground entry until that entry's delegated maintenance stage finishes (succeeded or failed). */
    val maintenanceState: StateFlow<MaintenanceState> = _maintenanceState.asStateFlow()

    /** The app came to the front: the next pass that runs also runs delegated maintenance, once. */
    fun entered() {
        synchronized(stateLock) {
            entryEpoch += 1
            maintenanceDue = true
            setAwaitingLocked(true)
        }
    }

    /** Clears the Renew hold when a foreground pass is skipped (e.g. wallet not open or suspended). */
    fun clearAwaitingMaintenance() {
        synchronized(stateLock) {
            setAwaitingLocked(false)
        }
    }

    private fun setAwaitingLocked(awaiting: Boolean) {
        val current = _maintenanceState.value
        if (current.awaiting != awaiting) {
            _maintenanceState.value = MaintenanceState(awaiting, current.revision + 1)
        }
    }

    private fun settleIfCurrent(epoch: Long) {
        synchronized(stateLock) {
            if (entryEpoch == epoch) setAwaitingLocked(false)
        }
    }

    /**
     * [open] is the wallet's current open ([WalletSession.walletChanges]). Every stage runs, admission checked before
     * each; the first failure is rethrown once all have tried. A maintenance that doesn't complete (failed offline, or
     * the pass ended first) stays due for the next pass: bark's sync never moves an interactive attempt an older version
     * left, so only maintenance frees its VTXOs. One that failed after creating its refresh (the server down or refusing
     * it) doesn't: each try would leave another failed renewal in history, so the next entry tries again.
     */
    suspend fun run(open: Long) {
        val (epoch, maintain) = synchronized(stateLock) {
            val due = maintenanceDue || open != lastOpen
            maintenanceDue = false
            lastOpen = open
            entryEpoch to due
        }
        var settled = !maintain
        val timing = if (maintain) com.noahwallet.services.logging.PassTiming(log) else null
        fun timed(stage: String, work: suspend () -> Unit): suspend () -> Unit = timing?.let { { it.run(stage, work) } } ?: work
        try {
            if (maintain) WalletSync.attemptAll(timed("wallet sync", sync), checkRestoredVtxos, timed("delegated maintenance") {
                runMaintenance(epoch) { settled = true }
            }, timed("exit progress", progressExits), timed("on-chain sync", syncOnchain))
            else WalletSync.attemptAll(sync, checkRestoredVtxos, progressExits, syncOnchain)
        } finally {
            if (!settled) synchronized(stateLock) { maintenanceDue = true }
        }
    }

    private suspend fun runMaintenance(epoch: Long, onSettled: () -> Unit) {
        val created = readRefreshes()
        try {
            maintenance()
            settleIfCurrent(epoch)
            onSettled()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) { // any maintenance failure is rethrown after clearing the Renew hold
            settleIfCurrent(epoch)
            val now = if (created == null) null else readRefreshes()
            if (created != null && now != null && now > created) onSettled()
            throw error
        }
    }

    private suspend fun readRefreshes(): Int? = try {
        refreshes()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) { // best-effort movement count read
        null
    }
}
