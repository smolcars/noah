import BarkBoltFFI
import Foundation

/// Process-wide services shared by the UI, push handlers and background
/// work: one wallet session, one token provider (one login at a time), one
/// server client.
final class AppServices: Sendable {
    static let shared = AppServices(variant: .current)

    static let configurationAccess = WalletMutationGate()

    private let foregroundSync = ForegroundWalletSync()

    let variant: AppVariant
    let session: WalletSession
    let tokens: AuthTokenProvider
    let client: Client
    let seed: KeychainPassword
    /// One backup at a time for UI, push and background work.
    let backupCoordinator: BackupCoordinator
    /// Foreground launch recovery; headless jobs defer pending journals/markers.
    let restoreRecovery: RestoreRecovery
    /// LNURL-pay payer data the server matched to Ark receives, into Bark's movements (docs/lnurl_pay.md).
    let lnurlPayReceives: LnurlPayReceiveSync

    init(variant: AppVariant, session: WalletSession = .shared) {
        self.variant = variant
        self.session = session
        let tokens = AuthTokenProvider(dependencies: .live(variant: variant))
        let client = ServerClient.make(variant: variant, tokens: tokens)
        let seed = KeychainPassword.mnemonic(for: variant)
        self.tokens = tokens
        self.client = client
        self.seed = seed
        let backups = BackupService(session: session, client: client, readMnemonic: {
            guard case .found(let mnemonic) = seed.read() else { throw SeedUnavailable() }
            return mnemonic
        })
        let coordinator = BackupCoordinator(dependencies: .live(service: backups, session: session))
        backupCoordinator = coordinator
        lnurlPayReceives = LnurlPayReceiveSync(.init(
            list: { cursor in
                let page = try await client.listLnurlPayReceiveMetadata(body: .json(.init(cursor: cursor))).ok.body.json
                return .init(items: page.items, nextCursor: page.nextCursor)
            },
            movements: { try await session.movements() },
            write: { try await session.updateHistoryMetadata(movementId: $0, patchJSON: $1) },
            backup: { await coordinator.schedule(.databaseChanged, immediate: true) }))
        let location = WalletDataLocation(variant: variant)
        let lifecycle = WalletLifecycle(dependencies: .init(
            session: session, location: location, seed: seed,
            authToken: KeychainPassword.serverAuthToken(for: variant), settings: .shared,
            scratch: .shared, appGroup: variant.appGroup,
            deregister: { _ = try await client.deregister().ok },
            settleBackground: { try await coordinator.settleForDeletion(timeout: $0) },
            clearSiriIndex: { await SiriIndexer.shared.walletDeleted() }))
        restoreRecovery = RestoreRecovery {
            try await lifecycle.recoverRestoreAndDeletionLocked {
                try await WalletRestorer.recoverInterruptedRestore(session: session, location: location, seed: seed)
            }
        }
    }

    var appVersion: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
    }

    struct SeedUnavailable: Error {}

    func readMnemonic() throws -> String {
        guard case .found(let mnemonic) = seed.read() else { throw SeedUnavailable() }
        return mnemonic
    }

    struct WalletSuspended: Error {}

    /// Read-only admission: recovery and seed migration belong to foreground launch.
    struct RestoreNotSettled: Error {}

    func ensureWalletOpen() async throws {
        let mnemonic = try HeadlessWalletGate.mnemonic(
            location: WalletDataLocation(variant: variant), settings: .shared, readSeed: { self.seed.read() })
        try Task.checkCancellation()
        try await session.ensureOpen(mnemonic: mnemonic, appVersion: appVersion)
        try Task.checkCancellation()
    }

    /// A legacy wallet whose last upload was stale needs one pass in Documents.
    /// Close that session before the rename. Failure leaves the original wallet usable.
    /// Returns true if an endpoint switch left an open session that we closed and must reopen.
    func prepareSharedWallet(server: ServerRegistration, push: PushPermissionModel, afterEndpointChange: Bool = false) async throws -> Bool {
        guard session.location.awaitingMigration else { return false }
        return try await Self.configurationAccess.withLock { [self] in
            guard session.location.awaitingMigration, !session.location.storageConflict,
                  !EsploraSettings(storage: .shared).mayUseCustom(for: variant) else { return false }
            if !SharedWallet.backupAllowsMove(.shared) {
                try SettingsStorage.shared.requireHealthy()
                let needsRegistration = await server.state.isRegisteredWithServer != true
                if needsRegistration {
                    await push.refresh()
                    guard await push.settled, !(await push.blocksWallet(initialized: true)) else { return false }
                }
                try await withBackgroundWalletLocked { [self] in
                    try await ensureWalletOpen()
                    if needsRegistration { try await server.ensureRegistered() }
                    try await backupCoordinator.flush(.startup)
                }
            }
            return try await WalletMutationGate.shared.withLock { [self] in
                if afterEndpointChange, !(await ForegroundExecution.isActive) { return false }
                guard session.location.awaitingMigration, !session.location.storageConflict,
                      SharedWallet.backupAllowsMove(.shared) else { return false }
                let reservation = if afterEndpointChange {
                    try await session.reserveForShareMigration()
                } else {
                    try await session.reserve()
                }
                // Reopen at the selected root even if the extension is busy and the move must wait.
                try? SharedWallet.finishMigration()
                await session.release(reservation)
                return afterEndpointChange
            }
        }
    }

    func withBackgroundWallet<T: Sendable>(flushPendingBackup: Bool = false, _ operation: @escaping @Sendable () async throws -> T) async throws -> T {
        try await Self.configurationAccess.withLock { [self] in
            try await withBackgroundWalletLocked { [self] in
                guard flushPendingBackup else { return try await operation() }
                return try await Self.runWithPendingBackup(operation) { [self] in
                    guard session.location.needsPriorityBackup else { return }
                    try await backupCoordinator.flush(.startup)
                }
            }
        }
    }

    /// The job gets the budget first. While it still owns the wallet, a pending backup can
    /// use any time left even after a job failure. Its outcome never replaces the job's.
    static func runWithPendingBackup<T: Sendable>(_ operation: @Sendable () async throws -> T,
                                                  flush: @Sendable () async throws -> Void) async throws -> T {
        let result: Result<T, Error>
        do { result = .success(try await operation()) }
        catch { result = .failure(error) }
        if (try? BackgroundExecution.checkActive()) != nil { try? await flush() }
        return try result.get()
    }

    /// For Siri, which iOS asks as Noah launches: background access would turn away Home's own reads of the wallet the app
    /// just opened, so an open wallet is read beside them. Background jobs wait for it as for each other.
    func withWalletBesideHome<T: Sendable>(_ operation: @escaping @Sendable () async throws -> T) async throws -> T {
        try await Self.configurationAccess.withLock { [self] in
            if await session.isOpen {
                try HeadlessWalletGate.requireReady(location: session.location, settings: .shared)
                return try await operation()
            }
            return try await withBackgroundWalletLocked { [self] in
                try await ensureWalletOpen()
                return try await operation()
            }
        }
    }

    private func withBackgroundWalletLocked<T: Sendable>(_ operation: @escaping @Sendable () async throws -> T) async throws -> T {
        await WalletBackgroundActivity.shared.begin()
        do {
            let result = try await session.withBackgroundAccess(operation, settle: { [self] in await backupCoordinator.settle() })
            await WalletBackgroundActivity.shared.end()
            return result
        } catch {
            await WalletBackgroundActivity.shared.end()
            throw error
        }
    }

    /// Called by the app-wide foreground timer, on foreground entry and after a foreground open; never opens or
    /// recovers a wallet.
    func syncInForeground(waitIfRunning: Bool = false) async {
        do {
            try await foregroundSync.run(
                waitIfRunning: waitIfRunning,
                admit: {
                    try await ForegroundExecution.checkActive()
                    try BackgroundExecution.checkActive()
                },
                canClaim: { try BackgroundExecution.checkActive() },
                stillNeeded: { [self] in await session.awaitingMaintenance }) { [self] in
                    try await ForegroundExecution.checkActive()
                    try BackgroundExecution.checkActive()
                    guard await foregroundPassAllowed() else {
                        await session.foregroundMaintenanceSettled()
                        return
                    }
                    await WalletBackgroundActivity.shared.begin()
                    // A failed stage (on-chain sync offline, say) still leaves the Ark movements to update.
                    var failure: (any Error)?
                    do { try await session.syncInForeground() } catch { failure = error }
                    if !(failure is CancellationError) { await storeLnurlPayReceives() }
                    await WalletBackgroundActivity.shared.end()
                    if let failure { throw failure }
                }
        } catch { /* A later foreground tick retries; no secrets or provider errors are logged. */ }
        // Ark payment reports that failed earlier, outside the wallet gates: posting reads no wallet and can take a while.
        await LnurlPayReports.shared.flush()
    }

    /// An initialized, unsuspended wallet that is open and not being restored or deleted.
    private func foregroundPassAllowed() async -> Bool {
        let location = WalletDataLocation(variant: variant)
        let wallet = SettingsStorage.shared.persistedState(PersistedWalletState.self, key: PersistedWalletState.key)
        guard wallet?.isInitialized != false, wallet?.isWalletSuspended != true,
              !location.restorePending, !FileManager.default.fileExists(atPath: location.deletionMarker.path)
        else { return false }
        return await session.isOpen
    }

    /// Foreground view lifetime; each payment retries independently, without holding up other receive events.
    func observeLnurlPayReceives() async {
        do {
            let changes = try await session.receiveMovements()
            await withTaskGroup(of: Void.self) { group in
                var seen = Set<UInt32>()
                do {
                    for try await movement in changes {
                        guard !Task.isCancelled else { break }
                        guard seen.insert(movement.id).inserted else { continue }
                        group.addTask { [self] in
                            await LnurlPayReceiveSync.retryReceive {
                                await storeLnurlPayReceivesInForeground(for: movement)
                            }
                        }
                    }
                } catch { /* Reopening or the next foreground entry subscribes again. */ }
                group.cancelAll()
            }
        } catch { /* The wallet closed before the observer subscribed. */ }
    }

    /// The minute pass's checks and slot around the payer data alone. A pass already running stores it at its end.
    @MainActor private func storeLnurlPayReceivesInForeground(for movement: Movement) async -> Bool {
        var stored = false
        await ForegroundExecution.run {
            do {
                stored = try await foregroundSync.run { [self] in
                    try await ForegroundExecution.checkActive()
                    try BackgroundExecution.checkActive()
                    guard await foregroundPassAllowed() else { return false }
                    await WalletBackgroundActivity.shared.begin()
                    await storeLnurlPayReceives()
                    let found = (try? await lnurlPayReceives.isStored(movement)) == true
                    await WalletBackgroundActivity.shared.end()
                    return found
                } ?? false
            } catch { /* The next attempt, or the minute's pass, retries. */ }
        }
        return stored
    }

    /// After the pass's sync, so a just-delivered payment's movement exists; never fails the pass.
    private func storeLnurlPayReceives() async {
        let server = SettingsStorage.shared.persistedState(PersistedServerState.self, key: PersistedServerState.key)
        guard server?.isRegisteredWithServer == true else { return }
        do {
            let stored = try await lnurlPayReceives.run()
            if !stored.isEmpty { AppLog("wallet").i("Stored LNURL-pay payer data on \(stored.count) receives") }
        } catch {
            AppLog("wallet").w("LNURL-pay payer data pass failed; the next pass retries")
        }
    }

    func switchEsploraEndpoint(_ input: String?) async throws {
        let endpoint: String?
        if let input { endpoint = try await EsploraEndpoint.validate(input, variant: variant) }
        else if let defaultEndpoint = WalletConfiguration.base(for: variant).esplora {
            endpoint = try await EsploraEndpoint.validate(defaultEndpoint, variant: variant)
        } else { endpoint = nil }
        guard variant != .regtest else { throw EsploraEndpoint.Failure(message: "Regtest wallets use Bitcoin Core instead of Esplora.") }
        let candidate = EsploraSettings.Selection(endpoint: endpoint == WalletConfiguration.base(for: variant).esplora ? nil : endpoint,
                                                  variant: variant.rawValue)
        // Background owners finish before acquiring the lifecycle gate; new jobs wait here.
        try await Self.configurationAccess.withLock { [self] in
            try await restoreRecovery.withSettled { [self] in
                guard await session.isOpen,
                      SettingsStorage.shared.persistedState(PersistedWalletState.self, key: PersistedWalletState.key)?.isWalletSuspended != true else {
                    throw EsploraEndpoint.Failure(message: "Open your wallet before changing the endpoint.")
                }
                let mnemonic = try readMnemonic()
                let store = EsploraSettings()
                let prepared = try store.prepare(candidate)
                let reservation = try await session.reserveForConfigurationChange()
                try await EsploraOpenWait().run(operation: { [self] wait in
                    do {
                        try await store.change(to: candidate, prepared: prepared, commitCandidate: { try wait.commit($0) }) { [self] selection, commit in
                            try await EsploraOpening.$selection.withValue(selection) {
                                try await session.reopen(reservation, mnemonic: mnemonic, appVersion: appVersion, commit: commit)
                            }
                        }
                        await session.release(reservation)
                    } catch {
                        await session.release(reservation)
                        throw error
                    }
                }, lateCompletion: { _ in
                    NotificationCenter.default.post(name: Self.esploraReopened, object: nil)
                })
            }
        }
    }

    static let esploraReopened = Notification.Name("noah.esplora-reopened")

    /// Foreground only: timeout offers a default selection while the worker keeps the datadir reserved.
    func openWalletInForeground(mnemonic: String, wait: EsploraOpenWait,
                                lateCompletion: @escaping @Sendable (Bool) async -> Void) async throws {
        let store = EsploraSettings()
        guard variant != .regtest, let endpoint = try await store.resolve(for: variant), !(await session.isOpen) else {
            // Suspend persists its flag before it closes the session, and the model hears of it only afterwards.
            try await session.ensureOpen(mnemonic: mnemonic, appVersion: appVersion) {
                let wallet = SettingsStorage.shared.persistedState(PersistedWalletState.self, key: PersistedWalletState.key)
                if wallet?.isWalletSuspended == true { throw WalletSuspended() }
            }
            return
        }
        let selection = EsploraSettings.Selection(endpoint: endpoint, variant: variant.rawValue)
        try await Self.configurationAccess.withLock { [self] in
            try await restoreRecovery.withSettled { [self] in
                let reservation = try await session.reserve()
                try await wait.run(operation: { [self] wait in
                    do {
                        do {
                            try await EsploraOpening.$selection.withValue(selection) {
                                try await session.reopen(reservation, mnemonic: mnemonic, appVersion: appVersion, commit: { try wait.commit {} })
                            }
                        } catch {
                            guard wait.timedOut else { throw error }
                            await wait.waitForDefault()
                            let fallback = EsploraSettings.Selection(variant: variant.rawValue)
                            SettingsStorage.shared.useDefaultEsplora(for: variant)
                            try await EsploraOpening.$selection.withValue(fallback) {
                                try await session.reopen(reservation, mnemonic: mnemonic, appVersion: appVersion, commit: {})
                            }
                        }
                        await session.release(reservation)
                    } catch {
                        await session.release(reservation)
                        throw error
                    }
                }, lateCompletion: lateCompletion)
            }
        }
    }

    var backupService: BackupService {
        BackupService(session: session, client: client, readMnemonic: { [self] in try readMnemonic() })
    }
}

extension BackupCoordinator.Dependencies {
    static func live(service: BackupService, session: WalletSession, settings: SettingsStorage = .shared) -> Self {
        Self(
            perform: { last, onUploadRequired in
                try await service.performBackup(lastUploadedSnapshotSha256: last, onUploadRequired: onUploadRequired)
            },
            canBackup: { requireEnabled in
                // RN `canBackup`: initialized, loaded (open) and not suspended;
                // automatic backups also need the user's backup setting.
                guard await session.isOpen else { return false }
                let wallet = settings.persistedState(PersistedWalletState.self, key: PersistedWalletState.key)
                guard wallet?.isInitialized != false, wallet?.isWalletSuspended != true else { return false }
                guard requireEnabled else { return true }
                return settings.persistedState(PersistedServerState.self, key: PersistedServerState.key)?.isBackupEnabled == true
            },
            loadState: { settings.persistedState(PersistedBackupState.self, key: PersistedBackupState.key) ?? .init() },
            saveState: { try? settings.setPersistedState($0, key: PersistedBackupState.key, version: PersistedBackupState.version) },
            awaitingMigration: { session.location.awaitingMigration })
    }
}
