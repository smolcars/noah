package com.noahwallet.services.wallet

import kotlinx.coroutines.sync.Mutex

/** Foreground reentry and minute ticks share admission before either outer gate can wait. */
internal class ForegroundWalletSync(private val withWalletMutation: suspend (suspend () -> Unit) -> Unit) {
    private val slot = Mutex()

    /**
     * Runs [operation] under both outer gates. Non-entering ticks drop when a pass is already running; foreground
     * re-entries ([waitIfRunning]) wait for it so their maintenance runs under their own live budget.
     */
    suspend fun run(
        waitIfRunning: Boolean = false,
        admit: () -> Boolean = { true },
        stillNeeded: () -> Boolean = { true },
        operation: suspend () -> Unit,
    ) {
        var waited = false
        if (!slot.tryLock()) {
            if (!waitIfRunning) return
            waited = true
            slot.lock()
        }
        try {
            if (!admit() || (waited && !stillNeeded())) return
            WalletBackgroundActivity.withExclusiveAccess {
                withWalletMutation(operation)
            }
        } finally { slot.unlock() }
    }
}
