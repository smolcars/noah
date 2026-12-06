import BarkBoltFFI
import Foundation

/// Moves the payer data the server matched to Ark receives into Bark's movements (docs/lnurl_pay.md): lists ready
/// records, finds the successful Arkoor receive with exactly each record's output VTXOs, writes `noah.lnurl_pay` where
/// it's missing, and makes sure a backup follows. The server keeps each record for seven days and lists it until then,
/// so a record whose movement hasn't synced yet, whose write didn't stick, or whose target this version doesn't handle
/// is simply tried again by a later pass. Never matched by amount or time. One pass at a time; a pass already running
/// makes another return.
actor LnurlPayReceiveSync {
    typealias Record = Components.Schemas.LnurlPayReceiveMetadata

    struct Page: Sendable {
        var items: [Record]
        var nextCursor: String?
    }

    struct Dependencies: Sendable {
        var list: @Sendable (_ cursor: String?) async throws -> Page
        var movements: @Sendable () async throws -> [Movement]
        var write: @Sendable (_ movementId: UInt32, _ patchJSON: String) async throws -> Void
        var backup: @Sendable () async -> Void
    }

    private static let maxPages = 50

    private let dependencies: Dependencies
    private var running = false
    private var resumeCursor: String?

    init(_ dependencies: Dependencies) {
        self.dependencies = dependencies
    }

    /// Check the exact movement again: another pass may have stored it while this trigger yielded the slot.
    func isStored(_ movement: Movement) async throws -> Bool {
        try await dependencies.movements().contains {
            $0.id == movement.id && Set($0.outputVtxoIds) == Set(movement.outputVtxoIds)
                && LnurlPayReceive.parse($0.metadataJson) != nil
        }
    }

    nonisolated static func needsMetadata(_ movement: Movement) -> Bool {
        movement.subsystemName.lowercased() == "bark.arkoor" && movement.subsystemKind.lowercased() == "receive"
            && movement.status == "successful" && !movement.outputVtxoIds.isEmpty
            && LnurlPayReceive.parse(movement.metadataJson) == nil
    }

    /// Empty/busy passes must retry too. Each attempt obtains its own foreground admission and slot.
    nonisolated static func retryReceive(
        sleep: @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
        attempt: @Sendable () async -> Bool) async {
        for delay in [Duration.zero, .seconds(2), .seconds(5)] {
            do { try await sleep(delay); try Task.checkCancellation() } catch { return }
            if await attempt() {
                return
            }
        }
    }

    /// The movements this pass wrote payer data to.
    @discardableResult
    func run() async throws -> [UInt32] {
        guard !running else { return [] }
        running = true
        defer { running = false }
        var cursor = resumeCursor
        var seenCursors = Set<String>()
        if let start = cursor { seenCursors.insert(start) }
        var history: [Movement] = []
        var loadedHistory = false
        var written: [UInt32] = []
        do {
            for _ in 0..<Self.maxPages {
                let page = try await dependencies.list(cursor)
                if !page.items.isEmpty {
                    if !loadedHistory {
                        history = try await dependencies.movements()
                        loadedHistory = true
                    }
                    try await applyPage(page.items, in: history, written: &written)
                }
                guard let next = page.nextCursor, !next.isEmpty, seenCursors.insert(next).inserted else {
                    resumeCursor = nil
                    break
                }
                cursor = next
                resumeCursor = next
            }
        } catch {
            if !written.isEmpty, !(error is CancellationError) { await dependencies.backup() }
            throw error
        }
        if !written.isEmpty { await dependencies.backup() }
        return written
    }

    private func applyPage(_ items: [Record], in history: [Movement], written: inout [UInt32]) async throws {
        for record in items {
            guard let movement = Self.receive(record, in: history), !written.contains(movement.id),
                  LnurlPayReceive.parse(movement.metadataJson) == nil else { continue }
            let metadata = LnurlPayReceive.checked(name: record.payerData?.name, identifier: record.payerData?.identifier,
                                                   comment: record.comment)
            try await dependencies.write(movement.id, metadata.patch())
            written.append(movement.id)
        }
    }

    /// The record's `ark_output_vtxos` target; empty for one this version doesn't handle.
    static func arkOutputs(_ record: Record) -> Set<String> {
        guard case .case2(let target) = record.target else { return [] }
        return Set(target.vtxoIds)
    }

    /// The successful Arkoor receive with exactly the record's output VTXOs.
    private static func receive(_ record: Record, in history: [Movement]) -> Movement? {
        let outputs = arkOutputs(record)
        guard !outputs.isEmpty else { return nil }
        let matches = history.filter {
            $0.subsystemName.lowercased() == "bark.arkoor" && $0.subsystemKind.lowercased() == "receive"
                && $0.status == "successful" && Set($0.outputVtxoIds) == outputs
        }
        return matches.count == 1 ? matches[0] : nil
    }
}

extension WalletSession {
    /// bark's own records, for the LNURL-pay receive pass.
    func movements() async throws -> [Movement] {
        try await withOpenWallet { try await $0.wallet.history() }
    }

    /// Merges `patchJSON` into one movement's metadata, as Send does for `noah.repeat_payment`.
    func updateHistoryMetadata(movementId: UInt32, patchJSON: String) async throws {
        try await withOpenWallet { try await $0.wallet.updateHistoryMetadata(movementId: movementId, patchJson: patchJSON) }
    }
}
