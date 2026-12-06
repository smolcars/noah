import BarkBoltFFI
import Foundation

/// Rules for VTXOs already participating in an active pending round.
///
/// In Bark 0.9.0, a delegated round participation (`RoundFlowKind.delegatedPending`) keeps its
/// input VTXOs in `VtxoState.spendable` until the server issues the round's funding transaction.
/// Excluding those inputs prevents Home, widgets, Settings and automatic maintenance from
/// treating already-queued coins as unrenewed or submitting duplicate delegated participations.
enum PendingRoundRenewal {
    struct MovementInput: Equatable, Sendable {
        var subsystemName: String
        var status: String
        var inputVtxoIds: [String]
    }

    struct RefreshCandidate: Equatable, Sendable {
        var id: String
        var exitDepth: UInt32
    }

    /// What delegated maintenance reads and calls, so its deduplication rules are tested without the SDK.
    struct MaintenanceAccess: Sendable {
        var pendingRoundStates: @Sendable () async throws -> [RoundFlowKind]
        var history: @Sendable () async throws -> [MovementInput]
        var sync: @Sendable () async throws -> Void
        var progressPendingRounds: @Sendable () async throws -> Void
        var vtxosToRefresh: @Sendable () async throws -> [RefreshCandidate]
        var expiringVtxoIDs: @Sendable () async throws -> Set<String>
        var maxExitDepth: @Sendable () async throws -> UInt16?
        var refreshVtxosDelegated: @Sendable ([String]) async throws -> Void
        var maintenanceDelegated: @Sendable () async throws -> Void
    }

    /// Non-terminal round states that can still hold queued inputs.
    static func isActive(_ kind: RoundFlowKind) -> Bool {
        switch kind {
        case .delegatedPending, .pending, .ongoing, .awaitingConfirmations: true
        case .failed, .canceled: false
        }
    }

    /// Input VTXO IDs belonging to pending `bark.round` movements while at least one round state is active.
    /// Requiring an active `RoundState` ensures an orphaned pending movement can never suppress a real renewal.
    static func queuedVtxoIDs(rounds: [RoundFlowKind], movements: [MovementInput]) -> Set<String> {
        guard rounds.contains(where: isActive) else { return [] }
        var ids = Set<String>()
        for movement in movements
            where movement.subsystemName.lowercased() == "bark.round" && movement.status.lowercased() == "pending" {
            ids.formUnion(movement.inputVtxoIds)
        }
        return ids
    }

    static func queuedVtxoIDs(rounds: [RoundState], movements: [Movement]) -> Set<String> {
        queuedVtxoIDs(
            rounds: rounds.map(\.state),
            movements: movements.map {
                MovementInput(subsystemName: $0.subsystemName, status: $0.status, inputVtxoIds: $0.inputVtxoIds)
            })
    }

    /// Among `due` VTXOs returned by Bark's `get_vtxos_to_refresh` (`should_refresh_if_must`), returns the
    /// uncovered VTXO IDs that should be submitted when another delegated round is already pending.
    ///
    /// Returns empty unless at least one uncovered VTXO independently meets `must_refresh` criteria
    /// (expiring within threshold / already expired, or at `maxExitDepth`), so opportunistic
    /// `should_refresh` VTXOs don't trigger an unnecessary extra round on their own.
    static func uncoveredRefreshIDs(
        due: [RefreshCandidate], queued: Set<String>, expiring: Set<String>, maxExitDepth: UInt16?) -> [String] {
        let uncovered = due.filter { !queued.contains($0.id) }
        guard !uncovered.isEmpty else { return [] }
        let hasMustRefresh = uncovered.contains { candidate in
            expiring.contains(candidate.id) || maxExitDepth.map { candidate.exitDepth >= UInt32($0) } == true
        }
        guard hasMustRefresh else { return [] }
        return uncovered.map(\.id)
    }

    /// Delegated maintenance that avoids re-submitting VTXOs already queued in an active pending round.
    static func runDelegatedMaintenance(_ access: MaintenanceAccess) async throws {
        let queued = queuedVtxoIDs(
            rounds: try await access.pendingRoundStates(),
            movements: try await access.history())
        guard !queued.isEmpty else {
            try await access.maintenanceDelegated()
            return
        }

        try await access.sync()
        var progressError: (any Error)?
        do { try await access.progressPendingRounds() }
        catch is CancellationError { throw CancellationError() }
        catch { progressError = error }

        let queuedAfterSync = queuedVtxoIDs(
            rounds: try await access.pendingRoundStates(),
            movements: try await access.history())
        let due = try await access.vtxosToRefresh()
        if !due.isEmpty {
            if queuedAfterSync.isEmpty {
                // The previously pending round finished, failed or canceled during sync: run Bark's full
                // delegated maintenance so its unusable-input retry loop stays intact.
                try await access.maintenanceDelegated()
            } else {
                let expiring = try await access.expiringVtxoIDs()
                let maxDepth = try await access.maxExitDepth()
                let ids = uncoveredRefreshIDs(due: due, queued: queuedAfterSync, expiring: expiring, maxExitDepth: maxDepth)
                if !ids.isEmpty {
                    try await access.refreshVtxosDelegated(ids)
                }
            }
        }

        if let progressError { throw progressError }
    }
}

extension WalletSession {
    /// Local SQLite read of VTXO IDs already queued in an active pending round (no network I/O).
    static func pendingRoundVtxoIDs(_ handles: Handles) async throws -> Set<String> {
        let rounds = try await handles.wallet.pendingRoundStates()
        guard rounds.contains(where: { PendingRoundRenewal.isActive($0.state) }) else { return [] }
        return PendingRoundRenewal.queuedVtxoIDs(rounds: rounds, movements: try await handles.wallet.history())
    }

    static func pendingRoundVtxoIDs(_ handles: Handles, movements: [Movement]) async throws -> Set<String> {
        let rounds = try await handles.wallet.pendingRoundStates()
        guard rounds.contains(where: { PendingRoundRenewal.isActive($0.state) }) else { return [] }
        return PendingRoundRenewal.queuedVtxoIDs(rounds: rounds, movements: movements)
    }

    static func runDelegatedMaintenance(_ handles: Handles) async throws {
        let threshold = UInt32(WalletConfiguration.base(for: .current).vtxoRefreshExpiryThreshold)
        let access = PendingRoundRenewal.MaintenanceAccess(
            pendingRoundStates: { try await handles.wallet.pendingRoundStates().map(\.state) },
            history: {
                try await handles.wallet.history().map {
                    PendingRoundRenewal.MovementInput(
                        subsystemName: $0.subsystemName, status: $0.status, inputVtxoIds: $0.inputVtxoIds)
                }
            },
            sync: { try await handles.wallet.sync() },
            progressPendingRounds: { try await handles.wallet.progressPendingRounds() },
            vtxosToRefresh: {
                try await handles.wallet.getVtxosToRefresh().map {
                    PendingRoundRenewal.RefreshCandidate(id: $0.id, exitDepth: $0.exitDepth)
                }
            },
            expiringVtxoIDs: { Set(try await handles.wallet.getExpiringVtxos(thresholdBlocks: threshold).map(\.id)) },
            maxExitDepth: { try await handles.wallet.arkInfo()?.maxVtxoExitDepth },
            refreshVtxosDelegated: { _ = try await handles.wallet.refreshVtxosDelegated(vtxoIds: $0) },
            maintenanceDelegated: { try await handles.wallet.maintenanceDelegated() })
        try await PendingRoundRenewal.runDelegatedMaintenance(access)
    }
}
