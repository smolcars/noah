import Foundation
import Security

/// The original datadir name is also the archive and restore identifier.
struct WalletDataLocation: Sendable {
    private let variant: AppVariant
    private let root: @Sendable () -> URL?
    var storageConflict: Bool { root() == nil }
    var directory: URL {
        (root() ?? .documentsDirectory).appending(path: "noah-data-\(variant.rawValue)", directoryHint: .isDirectory)
    }

    init(variant: AppVariant) {
        self.variant = variant
        #if NOAH_SHARE
        root = { SharedWallet.container }
        #else
        root = { variant == .current ? SharedWallet.root : URL.documentsDirectory }
        #endif
    }

    init(variant: AppVariant, documentsDirectory: URL, storageConflict: Bool = false) {
        self.variant = variant
        root = { storageConflict ? nil : documentsDirectory }
    }

    var deletionMarker: URL {
        directory.deletingLastPathComponent().appending(path: ".\(directory.lastPathComponent)-deleting")
    }

    var deletionDirectory: URL {
        directory.deletingLastPathComponent().appending(path: ".\(directory.lastPathComponent)-deleting-data")
    }

    /// Local instance identity: intentionally excluded from backup snapshots.
    var instanceIdentity: URL { directory.appending(path: ".noah-wallet-instance") }

    private var shareBackupFile: URL { directory.appending(path: ".noah-share-backup") }

    /// A unique request per submission. This travels with the wallet and contains no payment details.
    func requestShareBackup() throws {
        try Data(UUID().uuidString.utf8).write(to: shareBackupFile, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    // swiftformat:options --ifdef no-indent
    #if !NOAH_SHARE
    var pendingShareBackup: Data? { try? Data(contentsOf: shareBackupFile) }

    var awaitingMigration: Bool { directory.deletingLastPathComponent().path == URL.documentsDirectory.path }
    var needsPriorityBackup: Bool { awaitingMigration || pendingShareBackup != nil }

    /// A previous upload can finish after the next handoff. Compare and unlink under
    /// the extension's lock so that an older snapshot never consumes a newer request.
    func acknowledgeShareBackup(_ request: Data) {
        // Rebuilding this URL from the datadir can change the trailing slash and miss the held lock.
        guard let root = root() else { return }
        try? WalletHandoff(root: root).withOwnership {
            guard self.root() == root, pendingShareBackup == request else { return }
            try FileManager.default.removeItem(at: shareBackupFile)
        }
    }

    /// Lives outside the removed datadir, so ownership survives every deletion boundary.
    private struct DeletionIdentity: Codable {
        var version = 1
        var id: UUID
        var seedSalt: Data
        var seedTag: Data?
    }

    func writeDeletionIdentity(seed: KeychainPassword.ReadResult) throws {
        if case .unavailable(let status) = seed { throw KeychainPassword.WriteError(status: status) }
        if !FileManager.default.fileExists(atPath: deletionMarker.path) { try removeDiscardedDeletionData() }
        var salt = Data(count: 32)
        let status = salt.withUnsafeMutableBytes { bytes in
            bytes.baseAddress.map { SecRandomCopyBytes(kSecRandomDefault, 32, $0) } ?? errSecAllocate
        }
        guard status == errSecSuccess else { throw RestoreTransaction.Failure.randomUnavailable }
        let tag: Data?
        if case .found(let mnemonic) = seed { tag = RestoreTransaction.tag(mnemonic, salt: salt) }
        else { tag = nil }
        let identity = DeletionIdentity(id: UUID(), seedSalt: salt, seedTag: tag)
        let fm = FileManager.default
        if fm.fileExists(atPath: directory.path) {
            try Data(identity.id.uuidString.utf8).write(to: instanceIdentity, options: .atomic)
            let handle = try FileHandle(forWritingTo: instanceIdentity)
            try handle.synchronize()
            try handle.close()
            try RestoreTransaction.fullSync(directory)
        }
        try JSONEncoder().encode(identity).write(to: deletionMarker, options: .atomic)
    }

    enum DeletionStatus { case matching, mismatched, waitingForKeychain }

    func deletionStatus(seed: KeychainPassword.ReadResult) throws -> DeletionStatus {
        let marker = try Data(contentsOf: deletionMarker)
        // UUID-only and one-byte legacy markers cannot prove seed ownership, even without a datadir.
        guard let identity = try? JSONDecoder().decode(DeletionIdentity.self, from: marker),
              identity.version == 1, identity.seedSalt.count == 32,
              identity.seedTag == nil || identity.seedTag?.count == 32 else { return .mismatched }
        switch seed {
        case .found(let mnemonic):
            guard RestoreTransaction.tag(mnemonic, salt: identity.seedSalt) == identity.seedTag else { return .mismatched }
        case .unavailable: return .waitingForKeychain
        case .notFound: break // Only non-seed cleanup remains.
        }
        guard FileManager.default.fileExists(atPath: directory.path) else { return .matching }
        guard FileManager.default.fileExists(atPath: instanceIdentity.path) else { return .mismatched }
        return try Data(contentsOf: instanceIdentity) == Data(identity.id.uuidString.utf8) ? .matching : .mismatched
    }

    /// Only unmarked staging belongs to an already committed, discarded deletion.
    /// Cleanup must never consume staging still owned by a pending marker.
    func removeDiscardedDeletionData(sync: (URL) throws -> Void = RestoreTransaction.fullSync) throws {
        guard !FileManager.default.fileExists(atPath: deletionMarker.path) else { throw WalletSession.OpenError.restorePending }
        if FileManager.default.fileExists(atPath: deletionDirectory.path) {
            try FileManager.default.removeItem(at: deletionDirectory)
        }
        // Retry an earlier unlink whose directory sync failed, even if staging is now absent.
        let parent = directory.deletingLastPathComponent()
        if FileManager.default.fileExists(atPath: parent.path) { try sync(parent) }
    }

    #endif
    var database: URL { directory.appending(path: "db.sqlite", directoryHint: .notDirectory) }

    var hasMultipleDatabases: Bool {
        storageConflict || (databaseExists && FileManager.default.fileExists(atPath: directory.appending(path: "bark.sqlite").path))
    }

    /// Restore workspace (`RestoreTransaction`): next to the datadir, so on
    /// the same volume and every swap is a rename.
    var restoreDirectory: URL {
        directory.deletingLastPathComponent().appending(
            path: ".\(directory.lastPathComponent)-restore", directoryHint: .isDirectory)
    }

    /// A restore was interrupted and is not settled yet. Nothing may open or
    /// create the wallet until `RestoreTransaction.recover` has run.
    static let restoreJournalName = "journal.json"
    var restoreSettings: URL { restoreDirectory.appending(path: "settings-pending") }
    var restorePending: Bool {
        FileManager.default.fileExists(atPath: restoreDirectory.appending(path: Self.restoreJournalName).path)
    }

    var databaseExists: Bool {
        FileManager.default.fileExists(atPath: database.path)
    }

    /// Anything at all in the datadir, as the RN app checked
    /// (`walletDataExists`). A datadir with other files but no `db.sqlite`
    /// is still someone's data and must never be treated as empty.
    var hasAnyData: Bool {
        if storageConflict { return true }
        let contents = (try? FileManager.default.contentsOfDirectory(atPath: directory.path)) ?? []
        return !contents.isEmpty
    }
}
