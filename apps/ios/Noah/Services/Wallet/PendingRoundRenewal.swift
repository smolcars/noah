import BarkBoltFFI
import Foundation

/// Rules for VTXOs already participating in an active pending round.
///
/// A delegated round participation (`RoundFlowKind.delegatedPending`) keeps its input VTXOs in
/// `VtxoState.spendable` until the server issues the round's funding transaction. Excluding those inputs
/// keeps Home, widgets and Settings from treating already-queued coins as unrenewed.
///
/// Since Bark 0.9.3 every sync also schedules a delegated refresh near each VTXO's expiry. Those count as
/// queued only once frozen (within `freeze` blocks of their height); before that, a renewal replaces them.
enum PendingRoundRenewal {
    struct RoundInput: Equatable, Sendable {
        var state: RoundFlowKind
        var inputVtxoIds: [String]
        var scheduledHeight: UInt32?
    }

    /// Non-terminal round states that can still hold queued inputs.
    static func isActive(_ kind: RoundFlowKind) -> Bool {
        switch kind {
        case .delegatedPending, .pending, .ongoing, .awaitingConfirmations: true
        case .failed, .canceled: false
        }
    }

    /// A refresh scheduled for later that the server can't run yet. Without a `tip`, none is.
    static func isDeferred(_ round: RoundInput, tip: UInt32?, freeze: UInt32) -> Bool {
        guard let height = round.scheduledHeight, let tip else { return false }
        return tip + freeze < height
    }

    /// Input VTXO IDs participating in any active pending round that isn't deferred.
    static func queuedVtxoIDs(rounds: [RoundInput], tip: UInt32?, freeze: UInt32) -> Set<String> {
        var ids = Set<String>()
        for round in rounds where isActive(round.state) && !isDeferred(round, tip: tip, freeze: freeze) {
            ids.formUnion(round.inputVtxoIds)
        }
        return ids
    }
}

extension WalletSession {
    /// VTXO IDs already queued in an active pending round: a local SQLite read plus the cached chain tip.
    /// A renewal passes `freshTip`, so a refresh that froze since the last sync counts as queued.
    static func pendingRoundVtxoIDs(_ handles: Handles, freshTip: Bool = false) async throws -> Set<String> {
        let rounds = try await handles.wallet.pendingRoundStates().map(\.renewalInput)
        let tip = freshTip ? try? await handles.wallet.tipHeight() : try? await handles.onchain.tipHeight()
        return PendingRoundRenewal.queuedVtxoIDs(rounds: rounds, tip: tip, freeze: handles.wallet.vtxoRefreshScheduleFreeze())
    }

    /// IDs of the deferred refreshes, which Home doesn't count as rounds in progress.
    static func deferredRoundIDs(_ handles: Handles) async throws -> Set<UInt32> {
        let rounds = try await handles.wallet.pendingRoundStates()
        let tip = try? await handles.onchain.tipHeight()
        let freeze = handles.wallet.vtxoRefreshScheduleFreeze()
        return Set(rounds.filter { PendingRoundRenewal.isDeferred($0.renewalInput, tip: tip, freeze: freeze) }.map(\.id))
    }
}

private extension RoundState {
    var renewalInput: PendingRoundRenewal.RoundInput {
        .init(state: state, inputVtxoIds: inputVtxoIds, scheduledHeight: scheduledHeight)
    }
}
