import Foundation
@testable import Noah
import Testing

struct SharedWalletTests {
    private let folder = FileManager.default.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
    private var documents: URL { folder.appending(path: "Documents", directoryHint: .isDirectory) }
    private var group: URL { folder.appending(path: "Group", directoryHint: .isDirectory) }
    private var legacy: WalletDataLocation { .init(variant: .regtest, documentsDirectory: documents) }
    private var shared: WalletDataLocation { .init(variant: .regtest, documentsDirectory: group) }
    private func migrate() -> URL? { SharedWallet.migrate(variant: .regtest, documents: documents, group: group) }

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
        let root = SharedWallet.migrate(variant: .regtest, documents: documents, group: nil)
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
}
