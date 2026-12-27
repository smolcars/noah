import Darwin
import Foundation

/// A single datadir, including its journals, for both processes. Never copy or merge wallets.
enum SharedWallet {
    static let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: AppVariant.current.appGroup)

    #if !NOAH_SHARE
        /// Resolve once, before any component opens the default wallet. An interrupted legacy restore
        /// or deletion must finish in Documents first. A failed rename leaves the old location intact.
        static let root: URL? = {
            let selected = migrate(variant: .current, documents: .documentsDirectory, group: container, settings: .shared)
            if let container, selected != container { _ = try? WalletHandoff(root: container).reclaim() }
            return selected
        }()

        /// A finished restore can leave an empty workspace. A nonempty one still belongs
        /// to recovery, including any orphaned previous wallet or pending settings.
        private static func needsRecovery(_ location: WalletDataLocation) -> Bool {
            let files = FileManager.default
            if files.fileExists(atPath: location.deletionMarker.path) || files.fileExists(atPath: location.deletionDirectory.path) { return true }
            let restore = location.restoreDirectory.path
            guard files.fileExists(atPath: restore) else { return false }
            return (try? files.contentsOfDirectory(atPath: restore).isEmpty) != true
        }

        /// The root is fixed for the process. When a backup is due, open in Documents
        /// and let the coordinator catch up there. Only a subsequent launch may move it.
        private static func backupAllowsMove(_ settings: SettingsStorage) -> Bool {
            // Resetting a registration temporarily writes both flags as false.
            guard (try? settings.requireHealthy()) != nil,
                  let server = settings.persistedState(PersistedServerState.self, key: PersistedServerState.key),
                  server.isRegisteredWithServer == true, let enabled = server.isBackupEnabled else { return false }
            guard enabled else { return true }
            guard let state = settings.persistedState(PersistedBackupState.self, key: PersistedBackupState.key),
                  !state.backupPending, state.lastBackupStatus == .success || state.lastBackupStatus == .idle else { return false }
            return state.hasRecentUpload()
        }

        /// nil indicates uncertain ownership. Never select one by age or create a replacement.
        static func migrate(variant: AppVariant, documents: URL, group: URL?, settings: SettingsStorage) -> URL? {
            // An unavailable group may already hold the only database. Never authorize a
            // replacement or a seed deletion on the strength of an empty Documents folder.
            guard let group else { return nil }
            let legacy = WalletDataLocation(variant: variant, documentsDirectory: documents)
            let shared = WalletDataLocation(variant: variant, documentsDirectory: group)
            let files = FileManager.default
            let recovering = needsRecovery(legacy)
            guard recovering || files.fileExists(atPath: legacy.directory.path) else { return group }
            guard !files.fileExists(atPath: shared.directory.path), !needsRecovery(shared) else { return nil }
            guard !recovering, legacy.databaseExists, !legacy.hasMultipleDatabases, backupAllowsMove(settings) else { return documents }
            guard renamex_np(legacy.directory.path, shared.directory.path, UInt32(RENAME_EXCL)) == 0 else {
                return files.fileExists(atPath: shared.directory.path) ? nil : documents
            }
            try? RestoreTransaction.fullSync(group)
            try? RestoreTransaction.fullSync(documents)
            return group
        }
    #endif
}

/// The app owns the wallet unless it explicitly releases a closed session. The extension
/// holds the file lock only while it has the wallet open, never while waiting for a tap.
struct WalletHandoff: Sendable {
    struct Permit: Codable, Equatable, Sendable {
        let id: UUID
        let authenticate: Bool
        let language: String
        let unit: BitcoinAmountUnit
    }

    let root: URL
    private var file: URL { root.appending(path: ".noah-share-ready") }

    func lock() throws -> FileHandle {
        let descriptor = open(root.appending(path: ".noah-share-lock").path, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
        guard descriptor >= 0 else { throw WalletSession.OpenError.busy }
        let handle = FileHandle(fileDescriptor: descriptor, closeOnDealloc: true)
        guard flock(descriptor, LOCK_EX | LOCK_NB) == 0 else { throw WalletSession.OpenError.busy }
        return handle
    }

    func read() throws -> Permit { try JSONDecoder().decode(Permit.self, from: Data(contentsOf: file)) }

    #if !NOAH_SHARE
        func publish(_ permit: Permit) throws {
            let handle = try lock()
            defer { try? handle.close() }
            try JSONEncoder().encode(permit).write(to: file, options: [.atomic, .completeFileProtection])
            var item = file
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try item.setResourceValues(values)
        }

        /// Unlink even if a protected file isn't readable. The extension checks the permit under
        /// this same lock, so a review cannot outlive a return to Noah or a wallet replacement.
        func reclaim() throws -> Bool {
            let handle = try lock()
            defer { try? handle.close() }
            if unlink(file.path) == 0 { return true }
            guard errno == ENOENT else { throw WalletSession.OpenError.busy }
            return false
        }
    #endif
}
