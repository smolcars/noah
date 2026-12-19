package com.noahwallet.services.wallet

import io.github.niteshbalusu11.bark.RoundFlowKind
import io.github.niteshbalusu11.bark.RoundState

/**
 * Rules for VTXOs already participating in an active pending round.
 *
 * A delegated round participation ([RoundFlowKind.DELEGATED_PENDING]) keeps its input VTXOs in
 * `VtxoState.Spendable` until the server issues the round's funding transaction. Excluding those inputs
 * keeps Home, widgets and Settings from treating already-queued coins as unrenewed.
 *
 * Since Bark 0.9.3 every sync also schedules a delegated refresh near each VTXO's expiry. Those count as
 * queued only once frozen (within `freeze` blocks of their height); before that, a renewal replaces them.
 */
internal object PendingRoundRenewal {
    data class RoundInput(val state: RoundFlowKind, val inputVtxoIds: List<String>, val scheduledHeight: UInt? = null)

    /** Non-terminal round states that can still hold queued inputs. */
    fun isActive(kind: RoundFlowKind): Boolean = when (kind) {
        RoundFlowKind.DELEGATED_PENDING,
        RoundFlowKind.PENDING,
        RoundFlowKind.ONGOING,
        RoundFlowKind.AWAITING_CONFIRMATIONS,
        -> true
        RoundFlowKind.FAILED, RoundFlowKind.CANCELED -> false
    }

    /** A refresh scheduled for later that the server can't run yet. Without a [tip], none is. */
    fun isDeferred(round: RoundInput, tip: UInt?, freeze: UInt): Boolean {
        val height = round.scheduledHeight ?: return false
        return tip != null && tip + freeze < height
    }

    /** Input VTXO IDs participating in any active pending round that isn't deferred. */
    fun queuedVtxoIDs(rounds: List<RoundInput>, tip: UInt?, freeze: UInt): Set<String> = rounds
        .filter { isActive(it.state) && !isDeferred(it, tip, freeze) }
        .flatMapTo(mutableSetOf()) { it.inputVtxoIds }

    @JvmName("queuedVtxoIDsFromSdk")
    fun queuedVtxoIDs(rounds: List<RoundState>, tip: UInt?, freeze: UInt): Set<String> =
        queuedVtxoIDs(rounds.map(::input), tip, freeze)

    /** IDs of the deferred refreshes, which Home doesn't count as rounds in progress. */
    fun deferredRoundIDs(rounds: List<RoundState>, tip: UInt?, freeze: UInt): Set<UInt> =
        rounds.filter { isDeferred(input(it), tip, freeze) }.mapTo(mutableSetOf()) { it.id }

    private fun input(round: RoundState) = RoundInput(round.state, round.inputVtxoIds, round.scheduledHeight)
}
