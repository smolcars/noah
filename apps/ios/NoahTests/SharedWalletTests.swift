import Foundation
@testable import Noah
import Testing

struct SharedWalletTests {
    private let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
    private var documents: URL { folder.appending(path: "Documents", directoryHint: .isDirectory) }
    private var group: URL { folder.appending(path: "Group", directoryHint: .isDirectory) }
    private var legacy: WalletDataLocation { .init(variant: .regtest, documentsDirectory: documents) }
    private var shared: WalletDataLocation { .init(variant: .regtest, documentsDirectory: group) }
    private let settings: SettingsStorage

    init() throws {
        settings = try SettingsStorage(rootPath: folder.appending(path: "settings").path)
        try setBackups(enabled: false)
    }

    private func setBackups(enabled: Bool, registered: Bool = true) throws {
        var server = PersistedServerState()
        server.isRegisteredWithServer = registered
        server.isBackupEnabled = enabled
        try settings.setPersistedState(server, key: PersistedServerState.key, version: PersistedServerState.version)
    }

    private func migrate() -> URL? { SharedWallet.resolve(variant: .regtest, documents: documents, group: group, migrateUsing: settings) }

    @Test func backgroundWakeBeforeFirstShareLeavesAnEligibleWalletInDocuments() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: legacy.directory, withIntermediateDirectories: true)
        try Data([1]).write(to: legacy.database)

        #expect(SharedWallet.resolve(variant: .regtest, documents: documents, group: group) == documents)
        #expect(legacy.databaseExists)
        #expect(!FileManager.default.fileExists(atPath: shared.directory.path))
        #expect(migrate() == group)
        #expect(try Data(contentsOf: shared.database) == Data([1]))
        #expect(SharedWallet.resolve(variant: .regtest, documents: documents, group: group) == group)
    }

    @Test func waitsForRecentSettledBackupBeforeMovingEnabledWallet() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: legacy.directory, withIntermediateDirectories: true)
        try Data([1]).write(to: legacy.database)
        try setBackups(enabled: false, registered: false)
        #expect(migrate() == documents)
        try setBackups(enabled: true)
        #expect(migrate() == documents)

        let now = Date().timeIntervalSince1970 * 1000
        let hash = String(repeating: "a", count: 64)
        var state = PersistedBackupState()
        func save() throws {
            try settings.setPersistedState(state, key: PersistedBackupState.key, version: PersistedBackupState.version)
        }
        state.markInProgress(now: now - 86_400_001)
        state.markSuccess(snapshotSha256: hash, backupId: "old", uploaded: true, stillPending: false, now: now - 86_400_000)
        try save()
        #expect(migrate() == documents)
        state.markInProgress(now: now - 1)
        state.markSuccess(snapshotSha256: hash, backupId: "new", uploaded: true, stillPending: true, now: now)
        try save()
        #expect(migrate() == documents)
        state.markFailed("offline")
        try save()
        #expect(migrate() == documents)
        #expect(!shared.databaseExists)
        #expect(try Data(contentsOf: legacy.database) == Data([1]))

        state.markSuccess(snapshotSha256: hash, backupId: nil, uploaded: false, stillPending: false, now: now)
        try save()
        #expect(migrate() == group)
        #expect(try Data(contentsOf: shared.database) == Data([1]))
    }

    @Test func uploadCannotClearALaterShareOrAnActiveSubmission() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: shared.directory, withIntermediateDirectories: true)
        try shared.requestShareBackup()
        let first = try #require(shared.pendingShareBackup)
        try shared.requestShareBackup()
        let second = try #require(shared.pendingShareBackup)
        shared.acknowledgeShareBackup(first)
        #expect(shared.pendingShareBackup == second)
        let lock = try WalletHandoff(root: group).lock()
        shared.acknowledgeShareBackup(second)
        #expect(shared.needsPriorityBackup)
        try lock.close()
        shared.acknowledgeShareBackup(second)
        #expect(!shared.needsPriorityBackup)
    }

    @Test func migratesWalletAndJournalsTogetherOnlyAfterRecovery() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: legacy.directory, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: legacy.restoreDirectory, withIntermediateDirectories: true)
        try Data([1]).write(to: legacy.database)
        let attempt = "noah-send-attempt.json"
        try Data([2]).write(to: legacy.directory.appending(path: attempt))
        try Data().write(to: legacy.restoreSettings)
        #expect(migrate() == documents)
        #expect(!shared.databaseExists)
        try FileManager.default.removeItem(at: legacy.restoreSettings)
        #expect(migrate() == group)
        #expect(!legacy.databaseExists)
        #expect(try Data(contentsOf: shared.database) == Data([1]))
        #expect(try Data(contentsOf: shared.directory.appending(path: attempt)) == Data([2]))
        #expect(migrate() == group)
    }

    @Test func missingAppGroupCannotAuthorizeAnotherWallet() {
        defer { try? FileManager.default.removeItem(at: folder) }
        let root = SharedWallet.resolve(variant: .regtest, documents: documents, group: nil, migrateUsing: settings)
        #expect(root == nil)
        let location = WalletDataLocation(variant: .regtest, documentsDirectory: documents, storageConflict: root == nil)
        let inspection = LaunchState.inspect(sources: [.notFound], walletDatabaseExists: location.hasAnyData,
                                             multipleDatabases: location.hasMultipleDatabases)
        #expect(inspection.state == .seedConflict)
    }

    @Test func neverOverwritesAnotherWallet() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        for location in [shared, legacy] {
            try FileManager.default.createDirectory(at: location.directory, withIntermediateDirectories: true)
        }
        try Data([1]).write(to: legacy.database)
        try Data([2]).write(to: shared.database)
        #expect(migrate() == nil)
        #expect(try Data(contentsOf: legacy.database) == Data([1]))
        #expect(try Data(contentsOf: shared.database) == Data([2]))
    }

    @Test(arguments: [true, false])
    func exitPermitStaysExclusiveUntilClosedAndCanBeRevokedBeforeExit(trailingSlash: Bool) throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        let group = URL(filePath: group.path, directoryHint: trailingSlash ? .isDirectory : .notDirectory)
        let shared = WalletDataLocation(variant: .regtest, documentsDirectory: group)
        try FileManager.default.createDirectory(at: shared.directory, withIntermediateDirectories: true)
        let app = WalletHandoff(root: group)
        let share = WalletHandoff(root: group)
        let prepared = WalletHandoff.Permit(id: UUID(), authenticate: false, language: "en", unit: .bip177)
        try app.prepareForExit(prepared)
        defer { app.cancelPreparation() }
        #expect(try share.read() == prepared)
        #expect(throws: WalletSession.OpenError.self) { try share.lock() }
        try shared.requestShareBackup()
        let request = try #require(shared.pendingShareBackup)
        shared.acknowledgeShareBackup(request)
        #expect(shared.pendingShareBackup == nil)
        #expect(throws: WalletSession.OpenError.self) { try share.lock() }

        #expect(try app.reclaim())
        #expect(throws: (any Error).self) { try share.read() }
        try app.prepareForExit(prepared)
        app.cancelPreparation()
        #expect(throws: (any Error).self) { try share.read() }

        try app.prepareForExit(prepared)
        let released = WalletHandoff.Permit(id: UUID(), authenticate: true, language: "en", unit: .bip177)
        try app.publish(released)
        app.cancelPreparation()
        let lock = try share.lock()
        defer { try? lock.close() }
        #expect(try share.read() == released)
    }

    @Test func endpointCommitRevokesAPermitStagedDuringReopen() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        let handoff = WalletHandoff(root: group)
        try handoff.prepareForExit(.init(id: UUID(), authenticate: false, language: "en", unit: .bip177))
        defer { handoff.cancelPreparation() }
        try handoff.reclaim {
            #expect(throws: WalletSession.OpenError.self) { try handoff.lock() }
            #expect(throws: (any Error).self) { try handoff.read() }
        }
        let handle = try handoff.lock()
        defer { try? handle.close() }
        #expect(throws: (any Error).self) { try handoff.read() }
    }

    @Test func changingPolicyCannotConsumeTheSessionsJournalCheck() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        let host = WalletHandoff(root: group)
        let session = WalletHandoff(root: group)
        try host.publish(.init(id: UUID(), authenticate: false, language: "en", unit: .bip177))
        #expect(throws: CocoaError.self) { try host.reclaim { throw CocoaError(.fileWriteUnknown) } }
        #expect(try !session.reclaim())
        #expect(session.takeJournalCheck())
        #expect(!session.takeJournalCheck())
    }

    @Test func ownershipIsExclusiveAndOldApprovalsAreRevoked() throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        let host = WalletHandoff(root: group)
        let share = WalletHandoff(root: group)
        let original = WalletHandoff.Permit(id: UUID(), authenticate: true, language: "en", unit: .bip177)
        try host.publish(original)
        let lock = try share.lock()
        #expect(try share.read() == original)
        #expect(throws: WalletSession.OpenError.self) { try host.reclaim() }
        try lock.close()
        #expect(try host.reclaim())
        #expect(throws: (any Error).self) { try share.read() }
        try host.publish(.init(id: UUID(), authenticate: true, language: "en", unit: .bip177))
        #expect(try share.read() != original)
    }

    @Test func anExtensionWaitsForNoahToFinishClosing() async throws {
        defer { try? FileManager.default.removeItem(at: folder) }
        try FileManager.default.createDirectory(at: group, withIntermediateDirectories: true)
        let handoff = WalletHandoff(root: group)
        let staged = WalletHandoff.Permit(id: UUID(), authenticate: false, language: "en", unit: .bip177)
        let published = WalletHandoff.Permit(id: UUID(), authenticate: false, language: "en", unit: .bip177)
        try handoff.prepareForExit(staged)
        await #expect(throws: WalletSession.OpenError.busy) { try await handoff.readWhenReleased(within: .milliseconds(50)) }
        async let permit = handoff.readWhenReleased()
        try await Task.sleep(for: .milliseconds(150))
        try handoff.publish(published)
        #expect(try await permit == published)
        // Nothing to wait for once Noah has let go without a permit.
        try handoff.reclaim()
        await #expect(throws: CocoaError.self) { try await handoff.readWhenReleased() }
    }
}
