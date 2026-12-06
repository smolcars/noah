package com.noahwallet.services.wallet

import io.github.niteshbalusu11.bark.Movement
import io.github.niteshbalusu11.bark.RoundFlowKind
import io.github.niteshbalusu11.bark.RoundState
import kotlinx.coroutines.CancellationException
import java.util.Locale

/**
 * Rules for VTXOs already participating in an active pending round.
 *
 * In Bark 0.9.0, a delegated round participation ([RoundFlowKind.DELEGATED_PENDING]) keeps its
 * input VTXOs in `VtxoState.Spendable` until the server issues the round's funding transaction.
 * Excluding those inputs prevents Home, widgets, Settings and automatic maintenance from
 * treating already-queued coins as unrenewed or submitting duplicate delegated participations.
 */
internal object PendingRoundRenewal {
    data class MovementInput(val subsystemName: String, val status: String, val inputVtxoIds: List<String>)
    data class RefreshCandidate(val id: String, val exitDepth: UInt)

    /** What delegated maintenance reads and calls, so its deduplication rules are tested without the SDK. */
    interface MaintenanceAccess {
        suspend fun pendingRoundStates(): List<RoundFlowKind>
        suspend fun history(): List<MovementInput>
        suspend fun sync()
        suspend fun progressPendingRounds()
        suspend fun vtxosToRefresh(): List<RefreshCandidate>
        suspend fun expiringVtxoIDs(): Set<String>
        suspend fun maxExitDepth(): UShort?
        suspend fun refreshVtxosDelegated(ids: List<String>)
        suspend fun maintenanceDelegated()
    }

    /** Non-terminal round states that can still hold queued inputs. */
    fun isActive(kind: RoundFlowKind): Boolean = when (kind) {
        RoundFlowKind.DELEGATED_PENDING,
        RoundFlowKind.PENDING,
        RoundFlowKind.ONGOING,
        RoundFlowKind.AWAITING_CONFIRMATIONS,
        -> true
        RoundFlowKind.FAILED, RoundFlowKind.CANCELED -> false
    }

    /**
     * Input VTXO IDs belonging to pending `bark.round` movements while at least one round state is active.
     * Requiring an active [RoundState] ensures an orphaned pending movement can never suppress a real renewal.
     */
    fun queuedVtxoIDs(rounds: List<RoundFlowKind>, movements: List<MovementInput>): Set<String> {
        if (rounds.none(::isActive)) return emptySet()
        return movements
            .filter {
                it.subsystemName.lowercase(Locale.ROOT) == "bark.round" &&
                    it.status.lowercase(Locale.ROOT) == "pending"
            }
            .flatMapTo(mutableSetOf()) { it.inputVtxoIds }
    }

    @JvmName("queuedVtxoIDsFromSdk")
    fun queuedVtxoIDs(rounds: List<RoundState>, movements: List<Movement>): Set<String> =
        queuedVtxoIDs(
            rounds.map { it.state },
            movements.map { MovementInput(it.subsystemName, it.status, it.inputVtxoIds) },
        )

    /**
     * Among [due] VTXOs returned by Bark's `get_vtxos_to_refresh` (`should_refresh_if_must`), returns the
     * uncovered VTXO IDs that should be submitted when another delegated round is already pending.
     *
     * Returns empty unless at least one uncovered VTXO independently meets `must_refresh` criteria
     * (expiring within threshold / already expired, or at [maxExitDepth]), so opportunistic
     * `should_refresh` VTXOs don't trigger an unnecessary extra round on their own.
     */
    fun uncoveredRefreshIDs(
        due: List<RefreshCandidate>,
        queued: Set<String>,
        expiring: Set<String>,
        maxExitDepth: UShort?,
    ): List<String> {
        val uncovered = due.filter { it.id !in queued }
        val hasMustRefresh = uncovered.any { candidate ->
            candidate.id in expiring || (maxExitDepth != null && candidate.exitDepth >= maxExitDepth.toUInt())
        }
        return if (hasMustRefresh) uncovered.map { it.id } else emptyList()
    }

    /** Delegated maintenance that avoids re-submitting VTXOs already queued in an active pending round. */
    suspend fun runDelegatedMaintenance(access: MaintenanceAccess) {
        val queued = queuedVtxoIDs(access.pendingRoundStates(), access.history())
        if (queued.isEmpty()) {
            access.maintenanceDelegated()
            return
        }

        access.sync()
        var progressError: Exception? = null
        try {
            access.progressPendingRounds()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") error: Exception) { // matches Bark's maintenance_delegated error aggregation
            progressError = error
        }

        val queuedAfterSync = queuedVtxoIDs(access.pendingRoundStates(), access.history())
        val due = access.vtxosToRefresh()
        if (due.isNotEmpty()) {
            if (queuedAfterSync.isEmpty()) {
                // The previously pending round finished, failed or canceled during sync: run Bark's full
                // delegated maintenance so its unusable-input retry loop stays intact.
                access.maintenanceDelegated()
            } else {
                val ids = uncoveredRefreshIDs(due, queuedAfterSync, access.expiringVtxoIDs(), access.maxExitDepth())
                if (ids.isNotEmpty()) {
                    access.refreshVtxosDelegated(ids)
                }
            }
        }

        progressError?.let { throw it }
    }
}
