import BarkBoltFFI
import Foundation

extension WalletSession {
    /// Ark and on-chain addresses, kept paired while an amount is edited. Each is handed out until it's paid, so a Receive
    /// visit derives nothing and later on-chain syncs don't grow.
    /// `newAddress` when several requests can be waiting at once, so a payment belongs to only one of them.
    func receiveRequest(newAddress: Bool = false) async throws -> ReceiveRequest {
        try await withOpenWallet { handles in
            let ark = newAddress ? try await handles.wallet.newAddress() : try await handles.wallet.nextUnusedAddress().address
            let onchain = try await handles.onchain.nextUnusedAddress()
            return ReceiveRequest(arkAddress: ark, onchainAddress: onchain)
        }
    }

    func receiveInvoice(for request: ReceiveRequest, amountSat: Int64, description: String) async throws -> ReceiveRequest {
        let description = description.trimmingCharacters(in: .whitespacesAndNewlines)
        try ReceiveRequest.validate(amountSat: amountSat, description: description)
        let invoice = try await withOpenWallet { handles in
            try await handles.wallet.bolt11Invoice(
                amountSats: UInt64(amountSat), description: description.isEmpty ? nil : description)
        }
        var updated = request
        updated.amountSat = amountSat
        updated.description = description
        updated.lightningInvoice = invoice.invoice
        updated.paymentHash = invoice.paymentHash
        return updated
    }

    // swiftformat:options --ifdef no-indent
    #if !NOAH_SHARE
    /// The foreground pass's on-chain sync. A restored database misses payments to addresses revealed after its backup, and
    /// handing out each address until it's paid never reveals them, so a restore's first one is bark's full scan.
    nonisolated func syncOnchain(_ handles: Handles) async throws {
        let scan = location.directory.appending(path: RestoreTransaction.onchainScanName)
        guard FileManager.default.fileExists(atPath: scan.path) else { _ = try await handles.onchain.sync(); return }
        _ = try await handles.onchain.initialScan(birthdayHeight: nil)
        _ = try await handles.onchain.sync()
        try FileManager.default.removeItem(at: scan)
    }
    #endif
}
