import BarkBoltFFI
import Foundation
@testable import Noah
import SQLite3
import Testing

struct WalletSummaryTests {
    /// A launch waits for the summary, so it can't read the whole history: it still answers once that can't be read.
    @Test(.timeLimit(.minutes(1))) func theSummaryNeverReadsTheHistory() async throws {
        try await withOfflineWallet { session, location in
            var db: OpaquePointer?
            try #require(sqlite3_open(location.database.path, &db) == SQLITE_OK)
            defer { sqlite3_close(db) }
            try #require(sqlite3_exec(db, "DROP VIEW bark_movements_view", nil, nil, nil) == SQLITE_OK)
            await #expect(throws: BarkError.self) { try await session.movements() }
            #expect(try await session.summary() != nil)
        }
    }

    /// iOS asks for Siri's suggestions as Noah launches, while Home reads the wallet: neither turns the other away. A
    /// background job would be turned away, so Siri takes turns with those; and it reads no wallet awaiting recovery.
    @Test(.timeLimit(.minutes(1))) func siriReadsAnOpenWalletBesideHomeButNotBesideABackgroundJob() async throws {
        try await withOfflineWallet { session, location in
            let read = SiriIndexer.Dependencies.live(services: AppServices(variant: .regtest, session: session)).read
            let balance = try await session.withOpenWallet { _ in try await read().balance }
            #expect(balance == 0)

            let gate = AppServices.configurationAccess
            let queued = try await gate.withLock {
                let queued = Task { try await read().balance }
                while await gate.waitingCount == 0 { try await Task.sleep(for: .milliseconds(1)) }
                return queued
            }
            #expect(try await queued.value == 0)

            try Data().write(to: location.deletionMarker)
            await #expect(throws: AppServices.RestoreNotSettled.self) { _ = try await read() }
            try FileManager.default.removeItem(at: location.deletionMarker)
        }
    }

    private func withOfflineWallet(_ body: (WalletSession, WalletDataLocation) async throws -> Void) async throws {
        let root = FileManager.default.temporaryDirectory.appending(path: "summary-\(UUID())")
        defer { try? FileManager.default.removeItem(at: root) }
        let server = try LocalEsploraServer(.notFound)
        defer { server.stop() }
        let config = Config(serverAddress: "http://127.0.0.1:1", esploraAddress: server.url)
        let location = WalletDataLocation(variant: .regtest, documentsDirectory: root)
        let session = WalletSession(variant: .regtest, location: location) { mnemonic, datadir, _, create in
            let onchain = try await OnchainWallet.default(network: .regtest, mnemonic: mnemonic, config: config, datadir: datadir)
            let wallet = try await Wallet.openWithOnchain(network: .regtest, mnemonicOrSeed: mnemonic, config: config,
                                                          args: WalletOpenArgs(runDaemon: false, datadir: datadir, createIfNotExists: create,
                                                                               createWithoutServer: true, skipRecovery: true), onchain: onchain)
            return .init(wallet: wallet, onchain: onchain)
        }
        try await session.createNew(mnemonic: generateMnemonic(), appVersion: "test")
        try await body(session, location)
        try await session.close()
    }
}
