import Darwin
import Foundation
import Synchronization
import UserNotifications

/// A single datadir, including its journals, for both processes. Never copy or merge wallets.
enum SharedWallet {
    static let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: AppVariant.current.appGroup)

    #if !NOAH_SHARE
        /// A push can be the first launch after an update. Leave legacy data in Documents
        /// until foreground setup so a first share can still offer to continue in Noah.
        static var root: URL? { selectedRoot.withLock { $0 } }
        private static let selectedRoot = Mutex<URL?>({
            let selected = resolve(variant: .current, documents: .documentsDirectory, group: container)
            if let container, selected != container { _ = try? WalletHandoff(root: container).reclaim() }
            return selected
        }())

        static func finishMigration() throws {
            guard let container, root == URL.documentsDirectory else { return }
            try WalletHandoff(root: container).reclaim {
                selectedRoot.withLock { root in
                    root = resolve(variant: .current, documents: .documentsDirectory, group: container, migrateUsing: .shared)
                }
            }
        }

        /// A finished restore can leave an empty workspace. A nonempty one still belongs
        /// to recovery, including any orphaned previous wallet or pending settings.
        private static func needsRecovery(_ location: WalletDataLocation) -> Bool {
            let files = FileManager.default
            if files.fileExists(atPath: location.deletionMarker.path) || files.fileExists(atPath: location.deletionDirectory.path) { return true }
            let restore = location.restoreDirectory.path
            guard files.fileExists(atPath: restore) else { return false }
            return (try? files.contentsOfDirectory(atPath: restore).isEmpty) != true
        }

        static func backupAllowsMove(_ settings: SettingsStorage) -> Bool {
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
        static func resolve(variant: AppVariant, documents: URL, group: URL?, migrateUsing settings: SettingsStorage? = nil) -> URL? {
            // An unavailable group may already hold the only database. Never authorize a
            // replacement or a seed deletion on the strength of an empty Documents folder.
            guard let group else { return nil }
            let legacy = WalletDataLocation(variant: variant, documentsDirectory: documents)
            let shared = WalletDataLocation(variant: variant, documentsDirectory: group)
            let files = FileManager.default
            let recovering = needsRecovery(legacy)
            guard recovering || files.fileExists(atPath: legacy.directory.path) else { return group }
            guard !files.fileExists(atPath: shared.directory.path), !needsRecovery(shared) else { return nil }
            guard let settings, !recovering, legacy.databaseExists, !legacy.hasMultipleDatabases, backupAllowsMove(settings) else { return documents }
            guard renamex_np(legacy.directory.path, shared.directory.path, UInt32(RENAME_EXCL)) == 0 else {
                return files.fileExists(atPath: shared.directory.path) ? nil : documents
            }
            try? RestoreTransaction.fullSync(group)
            try? RestoreTransaction.fullSync(documents)
            return group
        }
    #endif
}

/// The extension must hold the lock and revalidate the same permit for both review
/// and submission. A live app can stage a permit without giving up ownership.
struct WalletHandoff: Sendable {
    struct Permit: Codable, Equatable, Sendable {
        let id: UUID
        let authenticate: Bool
        let language: String
        let unit: BitcoinAmountUnit
        var profile: Profile?
    }

    /// Who a payment request in iMessage is from.
    struct Profile: Codable, Equatable, Sendable {
        let address: String
        let displayName: String?
        let avatarBase64: String?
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

    /// Noah holds the lock until its last wallet call ends, which can be a few seconds after you leave it.
    func readWhenReleased(within limit: Duration = .seconds(10)) async throws -> Permit {
        let deadline = ContinuousClock.now + limit
        while true {
            if let lock = try? lock() {
                defer { try? lock.close() }
                return try read()
            }
            guard ContinuousClock.now < deadline else { throw WalletSession.OpenError.busy }
            try await Task.sleep(for: .milliseconds(100))
        }
    }

    // A permit can outlive a change in Settings. Match the app's physical-device notification gate.
    static func notificationsAllowed() async -> Bool {
        #if targetEnvironment(simulator)
            true
        #else
            await UNUserNotificationCenter.current().notificationSettings().authorizationStatus != .denied
        #endif
    }

    #if !NOAH_SHARE
        // Keep the descriptor until a clean close or process exit. The kernel releases
        // it even if iOS kills Noah before its background task can run.
        private struct Ownership {
            var handles: [URL: FileHandle] = [:]
            var journalChecks: Set<URL> = []
        }
        private static let ownership = Mutex(Ownership())

        /// Policy changes can revoke a released permit before the session reopens.
        /// Keep the obligation to read the extension's final send journal until open.
        func takeJournalCheck() -> Bool {
            Self.ownership.withLock { $0.journalChecks.remove(root) != nil }
        }

        func prepareForExit(_ permit: Permit) throws {
            try Self.ownership.withLock { owner in
                // Keep ownership even if a metadata write fails after the atomic rename.
                if owner.handles[root] == nil { owner.handles[root] = try lock() }
                try write(permit)
            }
        }

        /// Expiry, interrupted closes and ineligible wallets must fail closed.
        func cancelPreparation() {
            Self.ownership.withLock { owner in
                guard let handle = owner.handles[root] else { return }
                guard unlink(file.path) == 0 || errno == ENOENT else { return }
                owner.handles[root] = nil
                try? handle.close()
            }
        }

        func withOwnership(_ operation: () throws -> Void) throws {
            try Self.ownership.withLock { owner in
                let handle = try owner.handles[root] == nil ? lock() : nil
                defer { try? handle?.close() }
                try operation()
            }
        }

        func publish(_ permit: Permit) throws {
            try Self.ownership.withLock { owner in
                let handle = try owner.handles[root] ?? lock()
                try write(permit)
                owner.handles[root] = nil
                try? handle.close()
            }
        }

        private func write(_ permit: Permit) throws {
            // A close or a background borrower can finish after a settings change.
            if root == SharedWallet.container {
                let wallet = SettingsStorage.shared.persistedState(PersistedWalletState.self, key: PersistedWalletState.key)
                guard wallet?.isWalletSuspended != true, wallet?.isInitialized != false,
                      wallet?.isBiometricsEnabled != true || permit.authenticate,
                      !EsploraSettings(storage: .shared).mayUseCustom(for: .current) else { throw WalletSession.OpenError.busy }
            }
            // Like the wallet's own files: a push can borrow the wallet and put it back while the phone is locked.
            try JSONEncoder().encode(permit).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            var item = file
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            do { try item.setResourceValues(values) }
            catch { _ = unlink(file.path); throw error }
        }

        /// Unlink even if a protected file isn't readable. The extension checks the permit under
        /// this same lock, so a review cannot outlive a return to Noah or a wallet replacement.
        @discardableResult func reclaim(whileHeld operation: () throws -> Void = {}) throws -> Bool {
            try Self.ownership.withLock { owner in
                let handle = try owner.handles[root] ?? lock()
                let removed = unlink(file.path) == 0
                guard removed || errno == ENOENT else { throw WalletSession.OpenError.busy }
                if removed, owner.handles[root] == nil { owner.journalChecks.insert(root) }
                owner.handles[root] = nil
                defer { try? handle.close() }
                try operation()
                return removed
            }
        }
    #endif
}
