// swiftlint:disable file_length - Keep native observer ownership beside close, which stops and drains every reader.
import BarkBoltFFI
import Foundation
import Synchronization

/// Owns the bark wallet handles. Every wallet operation in the app (UI,
/// push, background tasks, backups, App Intents) must go through this actor
/// so loads, closes and replacements never overlap.
///
/// Native work is never abandoned halfway: BoltFFI answers a cancelled Swift
/// caller with `CancellationError` while the Rust work keeps running, so
/// opens, wallet calls and teardown run in their own tasks that the session
/// waits for. `close` waits for wallet calls still running, and a
/// `Reservation` (restore, creation, launch recovery) starts from a fully
/// closed session.
actor WalletSession {
    enum OpenError: Error, Equatable {
        /// No `db.sqlite` in the datadir. Opening would create a new wallet,
        /// which must never happen implicitly.
        case walletDatabaseMissing
        /// The database is not a bark wallet (checked read-only before bark
        /// touches it).
        case notABarkWallet
        /// The database belongs to another network than this build variant.
        case networkMismatch(found: String)
        /// Another open, close or reservation is in progress, or a wallet is
        /// already open.
        case busy
        /// `createNew` found an existing database; it never overwrites one.
        case walletDatabaseExists
        /// An interrupted restore has not been settled (`RestoreTransaction`).
        case restorePending
        /// A new wallet failed after opening and could not be shut down, so
        /// it was left open on its files rather than having them removed.
        case teardownFailed
    }

    enum SessionError: Error, Equatable {
        case notOpen
    }

    /// Opener seam so lifecycle rules can be tested without the SDK.
    /// `create` allows bark to create a new wallet in an empty datadir.
    typealias Opener = @Sendable (
        _ mnemonic: String, _ datadir: String, _ appVersion: String, _ create: Bool) async throws -> Handles

    struct Handles: @unchecked Sendable {
        let wallet: Wallet
        let onchain: OnchainWallet
    }

    /// Since when the app's foreground pass has been progressing exits (each 60 s tick, `ForegroundPass`) in
    /// this session, restarted when the app comes back (the tick doesn't run while it's away); nil when the
    /// wallet was opened for background work. Set by every foreground open, cleared by every close.
    private(set) var exitProgressSince: Date?
    func appBecameActive() {
        exitProgressSince = exitProgressSince.map { _ in Date() }
        if isOpen {
            armForegroundMaintenance()
        }
    }
    /// Snapshot of the entry maintenance hold; `revision` advances on every transition so buffered streams can't coalesce a cycle away.
    struct MaintenanceSnapshot: Equatable, Sendable {
        var awaiting = false
        var revision: UInt64 = 0
    }
    /// Set by each foreground entry (a foreground open, the app coming back); the next foreground pass
    /// takes it and runs bark's delegated maintenance once (`syncInForeground`). Cleared by every close.
    private var maintenanceDue = false
    /// Incremented on every foreground entry or open so an older pass settling can't clear a newer entry's hold.
    private var maintenanceEpoch: UInt64 = 0
    /// True from a foreground open or return until that entry's delegated maintenance stage finishes
    /// (succeeded or failed), so Home doesn't flash the Renew nudge before automatic renewal runs.
    private(set) var maintenanceSnapshot = MaintenanceSnapshot()
    private let latestMaintenance = Mutex(MaintenanceSnapshot())
    /// Synchronous read of the latest maintenance snapshot so `@MainActor` callers can recheck without an actor hop.
    nonisolated var currentMaintenanceSnapshot: MaintenanceSnapshot { latestMaintenance.withLock { $0 } }
    var awaitingMaintenance: Bool { maintenanceSnapshot.awaiting }
    private var maintenanceObservers: [UUID: AsyncStream<MaintenanceSnapshot>.Continuation] = [:]
    func maintenanceChanges() -> AsyncStream<MaintenanceSnapshot> {
        let id = UUID()
        let (stream, continuation) = AsyncStream<MaintenanceSnapshot>.makeStream(bufferingPolicy: .bufferingNewest(1))
        maintenanceObservers[id] = continuation
        continuation.yield(maintenanceSnapshot)
        continuation.onTermination = { _ in Task { await self.removeMaintenanceObserver(id) } }
        return stream
    }
    private func removeMaintenanceObserver(_ id: UUID) { maintenanceObservers[id] = nil }
    private func armForegroundMaintenance() {
        maintenanceEpoch += 1
        maintenanceDue = true
        setAwaitingMaintenance(true)
    }
    private func setAwaitingMaintenance(_ awaiting: Bool) {
        guard maintenanceSnapshot.awaiting != awaiting else { return }
        maintenanceSnapshot.awaiting = awaiting
        maintenanceSnapshot.revision += 1
        latestMaintenance.withLock { $0 = maintenanceSnapshot }
        for observer in maintenanceObservers.values { observer.yield(maintenanceSnapshot) }
    }
    func takeForegroundMaintenance() -> UInt64? {
        guard maintenanceDue else { return nil }
        maintenanceDue = false
        return maintenanceEpoch
    }
    /// The entry's delegated maintenance stage finished (succeeded or failed); Home may show Renew if still due.
    func foregroundMaintenanceSettled(epoch: UInt64? = nil) {
        if let epoch, epoch != maintenanceEpoch { return }
        setAwaitingMaintenance(false)
    }
    /// The pass's maintenance failed: the next pass runs it again.
    func foregroundMaintenanceFailed() { if isOpen { maintenanceDue = true } }
    /// Serializes the app's own exit progress (foreground pass, background jobs, Check the chain): two
    /// concurrent `progress_exits_with_cpfp` calls could each build a fee child for the same transaction.
    let exitProgressGate = WalletMutationGate()
    /// The app's own last exit progress (Check the chain), per wallet: the tip, the parking episode
    /// (`ExitModel.parkedEpisode`) still waiting for a fee child after a completed call tried to fund
    /// it, by exit, what bark said it needed when it reported too few confirmed funds, or that it failed.
    struct ExitCheck: Sendable {
        var tip: UInt32?
        var parked: [String: String] = [:]
        var needed: [String: UInt64] = [:]
        var failed = false
    }
    private(set) var exitChecks: [String: ExitCheck] = [:]
    func recordExitCheck(_ check: ExitCheck, walletID: String) { exitChecks[walletID] = check }
    /// Cancelling or starting these exits ends their run: its proof no longer says anything.
    func forgetExitProof(_ ids: [String], walletID: String) {
        for id in ids { exitChecks[walletID]?.parked[id] = nil }
    }
    func recordFailedExitCheck(walletID: String) { exitChecks[walletID, default: .init()].failed = true }

    private enum State {
        case closed
        case opening(Task<Handles, Error>)
        case open(Handles)
        case quarantined(Handles)
        case closing
        /// Held by a restore, a wallet creation or launch recovery; everyone
        /// else sees `busy`.
        case reserved(UUID)
    }

    /// Exclusive hold on a closed session while the wallet files or seed are
    /// created or replaced. Only its holder may open the wallet
    /// (`verify`, `createNew`) until `release`.
    struct Reservation: Sendable, Equatable {
        fileprivate let id: UUID // swiftlint:disable:this strict_fileprivate - WalletSession, which encloses it, compares it
    }

    /// The one session per app process. bark-bolt-ffi locks the datadir, so a
    /// second session on the same wallet would fail; UI, push handlers,
    /// background tasks and App Intents all share this one.
    static let shared = WalletSession()

    // swiftformat:options --ifdef no-indent
    #if !NOAH_SHARE
    struct Summary: Equatable, Sendable {
        let network: Network
        let fingerprint: String
        let balance: WalletBalance

        var spendableSats: UInt64 { balance.ark.spendable }
    }

    #endif
    private let variant: AppVariant
    let location: WalletDataLocation
    /// Internal for `WalletSession+Restore`; nothing else opens a wallet past the session.
    let opener: Opener
    var sendPreparations: [String: SendPreparation] = [:]
    #if !NOAH_SHARE
    var unsubmittedBoardReviews: [UUID: OnchainQuote] = [:]
    var boardPreparations: [String: BoardPreparation] = [:]
    #endif
    private var state = State.closed
    @TaskLocal static var backgroundOwner: UUID?
    private var backgroundOwner: UUID?
    private var backgroundWaiters: [CheckedContinuation<Void, Never>] = []
    let syncFlight = WalletSync()
    private var settlingCloses = 0
    private var runningCalls = 0
    #if !NOAH_SHARE
    /// The widget's balance check after its records: at most one read unfinished.
    let widgetBalanceCheck = WidgetBalanceCheck()
    #endif
    private var sendReserved = false
    private var exclusiveSend = false
    @TaskLocal private static var sendWork = false
    private var drainWaiters: [CheckedContinuation<Void, Never>] = []
    #if !NOAH_SHARE
    private var historyReads = (running: 0, finished: 0)
    private var observers: [UUID: Observer] = [:]

    /// Long-lived readers (receive completion, state changes). Not counted
    /// calls: `close` stops them first, then waits for them to end.
    private struct Observer {
        let task: Task<Void, Never>
        let stop: WalletObserverStop
        var receiving = false
    }

    #endif
    init(variant: AppVariant = .current, location: WalletDataLocation? = nil, opener: Opener? = nil) {
        self.variant = variant
        self.location = location ?? WalletDataLocation(variant: variant)
        self.opener = opener ?? Self.sdkOpener(variant: variant)
    }

    private var hasBoardPreparations: Bool {
        #if NOAH_SHARE
        false
        #else
        !boardPreparations.isEmpty
        #endif
    }

    /// Holds admission across awaits, including cancelled native settlement. Foreground
    /// calls and another push/task/intent fail busy until the owner releases it.
    func withBackgroundAccess<T: Sendable>(
        _ operation: @escaping @Sendable () async throws -> T,
        settle: @escaping @Sendable () async -> Void = {}) async throws -> T {
        try BackgroundExecution.checkActive()
        guard backgroundOwner == nil, runningCalls == 0, !sendReserved,
              sendPreparations.isEmpty, !hasBoardPreparations else { throw OpenError.busy }
        switch state {
        case .opening, .closing, .reserved, .quarantined: throw OpenError.busy
        case .closed, .open: break
        }
        let owner = UUID()
        backgroundOwner = owner
        let openedHere = !isOpen
        #if !NOAH_SHARE
        // A background sync borrows a released wallet. If it succeeds, put it back
        // with a new review ID so a stale approval cannot survive the sync.
        let released = openedHere ? try? handoff?.read() : nil
        #endif
        defer {
            backgroundOwner = nil
            let waiters = backgroundWaiters
            backgroundWaiters = []
            waiters.forEach { $0.resume() }
        }
        return try await Self.$backgroundOwner.withValue(owner) {
            let result: Result<T, Error>
            do { result = .success(try await operation()) }
            catch { result = .failure(error) }
            // A cancelled flush stops waiting before its upload/native snapshot finishes.
            // Keep admission until those passes and any SDK call have settled.
            await Task { await settle() }.value
            if openedHere {
                #if !NOAH_SHARE
                let borrowed = isOpen
                #endif
                try await Task { try await self.closeSettled() }.value
                #if !NOAH_SHARE
                if borrowed, let released, case .closed = state {
                    try? handoff?.publish(.init(id: UUID(), authenticate: released.authenticate, language: released.language, unit: released.unit))
                }
                #endif
            }
            return try result.get()
        }
    }

    func waitForBackgroundAccess() async {
        if backgroundOwner != nil { await withCheckedContinuation { backgroundWaiters.append($0) } }
    }

    private func checkAccess() throws {
        guard backgroundOwner == Self.backgroundOwner else { throw OpenError.busy }
    }

    // MARK: Lifecycle

    #if !NOAH_SHARE
    private var handoff: WalletHandoff? {
        guard self === Self.shared, let group = SharedWallet.container, SharedWallet.root == group else { return nil }
        return WalletHandoff(root: group)
    }

    /// The actor remains closed until the permit is published. Never invalidate an in-flight
    /// send, a reserved transaction or another background job to make sharing available.
    func yieldToShare(_ authorize: @MainActor @Sendable () -> WalletHandoff.Permit?) async throws -> Bool {
        guard let handoff, let permit = try await closeForSharing(authorize) else { return false }
        // Once closed, observers need restarting even if the OS expires our time or
        // publishing fails. In either case the extension has no permission to open.
        if case .closed = state, !Task.isCancelled { try? handoff.publish(permit) }
        return true
    }

    /// A normal sync can still be draining when the app leaves the foreground. The
    /// background task is cancelled on expiry or reactivation, including during this wait.
    func closeForSharing(_ authorize: @MainActor @Sendable () -> WalletHandoff.Permit?) async throws -> WalletHandoff.Permit? {
        while canReleaseForSharing {
            if runningCalls == 0 {
                guard let permit = await authorize(), canReleaseForSharing else { return nil }
                // A call can start during the hop to the main actor.
                if runningCalls == 0 {
                    try await closeSettled()
                    return permit
                }
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        return nil
    }

    private var canReleaseForSharing: Bool {
        !Task.isCancelled && isOpen && backgroundOwner == nil && !sendReserved && !observers.values.contains(where: \.receiving)
            && sendPreparations.isEmpty && boardPreparations.isEmpty && unsubmittedBoardReviews.isEmpty
    }

    private func reclaimWallet() throws {
        guard !location.storageConflict else { throw StoredSeed.Failure.conflict }
        try handoff?.reclaim()
    }
    #endif

    /// Opens the wallet the React Native app (or a previous native run)
    /// created. Refuses to run if the database is absent, is not a bark
    /// wallet, or belongs to another network.
    func openExisting(mnemonic: String, appVersion: String) async throws {
        try checkAccess()
        try BackgroundExecution.checkActive()
        guard case .closed = state else { throw OpenError.busy }
        guard !location.restorePending else { throw OpenError.restorePending }
        #if !NOAH_SHARE
        try reclaimWallet()
        #endif
        try checkExistingDatabase()
        let admission = RecurringSubmissionBudget()
        let opener = opener
        let datadir = location.directory.path
        // The attempt settles the state itself before anyone awaiting it
        // resumes, so `ensureOpen` joiners and `closeSettled` never see a
        // finished open still marked as opening.
        let attempt = Task {
            do {
                try BackgroundExecution.checkActive()
                guard RecurringSubmissionBudget.$current.withValue(admission, operation: { RecurringSubmissionBudget.available }) else {
                    throw CancellationError()
                }
                #if !NOAH_SHARE
                if handoff?.takeJournalCheck() == true {
                    await SendPaymentController.shared.reloadAfterSharing()
                }
                #endif
                let foreground = Self.backgroundOwner == nil
                let handles = try await opener(mnemonic, datadir, appVersion, false)
                exitProgressSince = foreground ? Date() : nil
                if foreground {
                    armForegroundMaintenance()
                } else {
                    maintenanceEpoch += 1
                    maintenanceDue = false
                    setAwaitingMaintenance(false)
                }
                state = .open(handles)
                return handles
            } catch {
                state = .closed
                throw error
            }
        }
        state = .opening(attempt)
        _ = try await withTaskCancellationHandler {
            try await attempt.value
        } onCancel: {
            // Revoke admission without cancelling native work that already started.
            admission.revoke()
        }
    }

    /// Opens the existing wallet unless it is already open (RN's
    /// `loadWalletIfNeeded`). Still rejects overlapping open/close.
    /// Waits for an open already in progress instead of failing.
    /// `admit` runs on the actor as a closed session starts its open: it and `closeSettled(beforeClose:)` can't pass each other.
    func ensureOpen(mnemonic: String, appVersion: String, admit: @Sendable () throws -> Void = {}) async throws {
        try checkAccess()
        try BackgroundExecution.checkActive()
        switch state {
        case .open:
            return
        case .opening(let inFlight):
            _ = try await inFlight.value
        case .closing, .reserved, .quarantined:
            throw OpenError.busy
        case .closed:
            try admit(); try await openExisting(mnemonic: mnemonic, appVersion: appVersion)
        }
    }

    /// Stops new wallet calls, waits for the running ones, then waits for
    /// bark's teardown (`stopDaemonWait`; no daemon runs, so nothing is left
    /// to stop). Only then is the session closed.
    func close() async throws { try await close(reserving: nil) }

    private func close(reserving reservation: Reservation?) async throws {
        try checkAccess()
        guard !sendReserved else { throw OpenError.busy }
        let previousState = state
        switch state {
        case .closed:
            if let reservation { state = .reserved(reservation.id) }
            return
        case .opening, .closing, .reserved:
            throw OpenError.busy
        case .open(let handles), .quarantined(let handles):
            state = .closing
            #if !NOAH_SHARE
            await stopObservers()
            #endif
            await callsDrained()
            do {
                try await discardSendReviews()
                #if !NOAH_SHARE
                try await discardBoardReviews()
                #endif
                try? await Task { try await handles.wallet.stopMailboxProcessor() }.value
                try await Task { try await handles.wallet.stopDaemonWait() }.value
            } catch {
                state = previousState
                throw error
            }
            exitProgressSince = nil
            maintenanceEpoch += 1
            maintenanceDue = false
            setAwaitingMaintenance(false)
            state = reservation.map { .reserved($0.id) } ?? .closed
        }
    }

    #if !NOAH_SHARE
    /// The switch has committed and reopened the wallet. Never interrupt a new review or receive to move it.
    func reserveForShareMigration() async throws -> Reservation {
        guard canReleaseForSharing else { throw OpenError.busy }
        return try await reserveForConfigurationChange()
    }

    /// Refuse all counted work (including send, board, exit and recurring settlement).
    /// close changes state before its first await, so no new operation can enter.
    func reserveForConfigurationChange() async throws -> Reservation {
        guard runningCalls == 0, !sendReserved, !exclusiveSend else {
            throw EsploraEndpoint.Failure(message: "Wait for the current wallet operation to finish before changing the endpoint.")
        }
        try reclaimWallet()
        let reservation = Reservation(id: UUID())
        try await close(reserving: reservation)
        return reservation
    }

    /// Keep the reservation until the new configuration is durably committed.
    func reopen(_ reservation: Reservation, mnemonic: String, appVersion: String,
                commit: @Sendable () throws -> Void) async throws {
        try checkHeld(reservation)
        try checkExistingDatabase()
        let handles = try await Task { try await opener(mnemonic, location.directory.path, appVersion, false) }.value
        exitProgressSince = Date()
        do {
            // A foreground eligibility check can stage another permit during the open.
            // Revoke it and persist the selected endpoint under the same handoff lock.
            if let handoff { try handoff.reclaim(whileHeld: commit) }
            else { try commit() }
        } catch {
            do { try await Task { try await handles.wallet.stopDaemonWait() }.value }
            catch { state = .quarantined(handles); throw OpenError.teardownFailed }
            exitProgressSince = nil
            throw error
        }
        armForegroundMaintenance()
        state = .open(handles)
    }

    #endif
    /// `close`, after waiting for an open already in progress (suspend,
    /// delete). Still `busy` while a reservation is held.
    func closeSettled(beforeClose: @Sendable () throws -> Void = {}) async throws {
        // Revoke sync before suspension persists or an in-flight open can settle.
        settlingCloses += 1
        defer { settlingCloses -= 1 }
        #if !NOAH_SHARE
        if case .closed = state, backgroundOwner == nil { try reclaimWallet() }
        #endif
        try beforeClose()
        if case .opening(let attempt) = state { _ = try? await attempt.value }
        try await close()
    }

    var isOpen: Bool {
        if case .open = state { true } else { false }
    }

    #if !NOAH_SHARE
    /// Reserves the closed session. Opens, closes, wallet calls and other
    /// reservations fail (or see no wallet) until `release`.
    func reserve() throws -> Reservation {
        try checkAccess()
        guard case .closed = state else { throw OpenError.busy }
        try reclaimWallet()
        let reservation = Reservation(id: UUID())
        state = .reserved(reservation.id)
        return reservation
    }

    func release(_ reservation: Reservation) {
        guard case .reserved(let id) = state, id == reservation.id else { return }
        state = .closed
    }

    /// Runs `body` unless a reservation is held. It runs on the actor without
    /// suspending, so no reservation can start while it does. Returns
    /// whether it ran.
    @discardableResult
    func unlessReserved(_ body: @Sendable () throws -> Void) rethrows -> Bool {
        if backgroundOwner != Self.backgroundOwner { return false }
        if case .reserved = state { return false }
        try body()
        return true
    }

    /// Opens the datadir's wallet with `mnemonic` and
    /// shuts it again: proof a restored wallet is usable before its seed is
    /// committed. Finishes even if the caller is cancelled, so the files are
    /// never swapped back while bark is still on them.
    func verify(_ reservation: Reservation, mnemonic: String, appVersion: String) async throws {
        try checkHeld(reservation)
        try checkExistingDatabase()
        let opener = opener
        let datadir = location.directory.path
        try await Task {
            let handles = try await opener(mnemonic, datadir, appVersion, false)
            try await handles.wallet.stopDaemonWait()
        }.value
    }

    /// Creates a new wallet in an empty datadir and leaves it open, which
    /// ends the reservation. If it fails, the reservation is still held and
    /// nothing is running on the files, so the caller can remove what the
    /// attempt created before anyone else gets in.
    func createNew(_ reservation: Reservation, mnemonic: String, appVersion: String) async throws {
        guard Self.backgroundOwner == nil else { throw OpenError.busy }
        try checkHeld(reservation)
        guard !location.restorePending else { throw OpenError.restorePending }
        guard !location.databaseExists else { throw OpenError.walletDatabaseExists }
        try FileManager.default.createDirectory(at: location.directory, withIntermediateDirectories: true)
        if self === WalletSession.shared { try RecurringStore().protectLegacyBeforeReplacement() }
        let opener = opener
        let datadir = location.directory.path
        let handles = try await Task { try await opener(mnemonic, datadir, appVersion, true) }.value
        exitProgressSince = Date()
        do {
            // RN creation persists key 0 before peeking its registration address.
            _ = try await Task { try await handles.wallet.deriveStoreNextKeypair() }.value
        } catch {
            do {
                try await Task { try await handles.wallet.stopDaemonWait() }.value
            } catch {
                state = .open(handles)
                throw OpenError.teardownFailed
            }
            exitProgressSince = nil
            throw error
        }
        if self === WalletSession.shared { await SendPaymentController.shared.reloadForWalletChange() }
        maintenanceEpoch += 1
        maintenanceDue = true
        setAwaitingMaintenance(false)
        state = .open(handles)
    }

    /// `createNew` under its own reservation (integration tests).
    func createNew(mnemonic: String, appVersion: String) async throws {
        let reservation = try reserve()
        do {
            try await createNew(reservation, mnemonic: mnemonic, appVersion: appVersion)
        } catch {
            release(reservation)
            throw error
        }
    }

    func checkHeld(_ reservation: Reservation) throws {
        try checkAccess()
        guard case .reserved(let id) = state, id == reservation.id else { throw OpenError.busy }
    }

    #endif
    /// Read-only checks before bark touches the database.
    private func checkExistingDatabase() throws {
        guard location.databaseExists else { throw OpenError.walletDatabaseMissing }
        let properties: WalletDatabase.Properties
        do {
            properties = try WalletDatabase.properties(at: location.database)
        } catch {
            AppLog("wallet").w(#"Wallet database check failed: \#(error)"#)
            throw OpenError.notABarkWallet
        }
        let expectedNetwork = WalletConfiguration.base(for: variant).networkName
        guard properties.network == expectedNetwork else {
            throw OpenError.networkMismatch(found: properties.network)
        }
    }

    // MARK: Wallet calls

    /// Runs `body` on the open wallet as a counted call: `close` waits for
    /// it, and it finishes even if the caller is cancelled. Long-lived
    /// observers must not use this, or `close` would wait for them forever.
    func withOpenWallet<T: Sendable>(_ body: @escaping @Sendable (Handles) async throws -> T) async throws -> T {
        try BackgroundExecution.checkActive()
        try checkAccess()
        guard case .open(let handles) = state else { throw SessionError.notOpen }
        guard !exclusiveSend || Self.sendWork else { throw OpenError.busy }
        runningCalls += 1
        defer { callFinished() }
        await retrySendDiscards()
        #if !NOAH_SHARE
        await retryBoardDiscards()
        #endif
        try BackgroundExecution.checkActive()
        return try await Task { try await body(handles) }.value
    }

    /// Covers inspection, durable journal writes and progression; excludes replacement and other Send creators.
    func withSendReservation(_ body: @escaping @MainActor @Sendable () async -> Void, exclusive: Bool = false) async throws {
        try checkAccess()
        guard isOpen, !sendReserved else { throw OpenError.busy }
        sendReserved = true
        exclusiveSend = exclusive
        defer { sendReserved = false; exclusiveSend = false }
        // Automation drains counted work and excludes new callers through the same Send hold.
        if exclusive { await callsDrained() }
        await Self.$sendWork.withValue(true) { await Task { await body() }.value }
    }

    private func callFinished() {
        runningCalls -= 1
        guard runningCalls == 0 else { return }
        let waiters = drainWaiters
        drainWaiters = []
        waiters.forEach { $0.resume() }
    }

    private func callsDrained() async {
        guard runningCalls > 0 else { return }
        await withCheckedContinuation { drainWaiters.append($0) }
    }
}

#if !NOAH_SHARE
/// Reads, receive requests, observers and sync through the open wallet.
extension WalletSession {
    func peekPublicKey(index: UInt32) async throws -> String {
        try await withOpenWallet { try await $0.wallet.peekPublicKey(index: index) }
    }

    /// Stable registration address; never advances the wallet's address index.
    func peekAddress(index: UInt32) async throws -> String {
        try await withOpenWallet { try await $0.wallet.peekAddress(index: index) }
    }

    func summary() async throws -> Summary? {
        guard isOpen else { return nil }
        return try await withOpenWallet { handles in
            let wallet = handles.wallet
            return Summary(
                network: try await wallet.network(),
                fingerprint: wallet.fingerprint(),
                balance: try await Self.balance(handles))
        }
    }

    /// bark's and the on-chain wallet's balances, as Home shows them.
    static func balance(_ handles: Handles) async throws -> WalletBalance {
        let ark = try await handles.wallet.balance()
        let chain = try await handles.onchain.balance()
        return WalletBalance(
            ark: .init(
                spendable: ark.spendableSats,
                needsRefresh: ark.needsRefreshSats,
                pendingLightningSend: ark.pendingLightningSendSats,
                claimableLightningReceive: ark.claimableLightningReceiveSats,
                pendingInRound: ark.pendingInRoundSats,
                pendingExit: ark.pendingExitSats,
                pendingBoard: ark.pendingBoardSats,
                pendingArkoorSend: ark.pendingArkoorSendSats,
                pendingOffboard: ark.pendingOffboardSats,
                pending: ark.pendingSats,
                total: ark.totalSats),
            onchain: .init(confirmed: chain.confirmedSats, pending: chain.pendingSats, total: chain.totalSats))
    }

    /// Both reads stay counted until completion; no observer holds a wallet call open.
    func transactionHistory() async throws -> [HistoryTransaction] {
        historyReadStarted()
        defer { historyReadFinished() }
        return try await withOpenWallet { handles in
            let movements = try await handles.wallet.history().filter(HistoryMapping.include).map { HistoryMapping.transaction($0) }
            // Optional: without bark's exit records a fee child still shows, as a plain on-chain send.
            let exits = (try? await handles.wallet.listAllExits(includeHistory: true, includeTransactions: true)) ?? []
            let exitFees = HistoryMapping.exitFees(exits.map { Self.exitModel($0) })
            let chain = try await handles.onchain.transactions().filter { $0.balanceChangeSats != 0 }
                .map { HistoryMapping.transaction($0, exitFeeFor: exitFees[$0.txid]) }
            return movements + chain
        }
    }

    /// Home's and Activity's history reads (`transactionHistory`, which `HistoryModel` calls on its own): how many are
    /// running and how many have finished. A launch's or return's foreground pass waits briefly for them
    /// (`ForegroundCatchUp`), so its on-chain sync doesn't hold the on-chain wallet while they read it.
    var historyReadsFinished: Int { historyReads.finished }
    func historyReadStarted() { historyReads.running += 1 }
    func historyReadFinished() {
        historyReads.running -= 1
        historyReads.finished += 1
    }

    /// Returns once no history read is running and, given `baseline` (`historyReadsFinished` before an open), one has
    /// finished since; at the latest after `limit`.
    func waitForHistoryReads(finishedSince baseline: Int?, within limit: Duration) async {
        let deadline = ContinuousClock.now + limit
        while historyReads.running > 0 || baseline.map({ historyReads.finished <= $0 }) == true {
            guard ContinuousClock.now < deadline, !Task.isCancelled else { return }
            try? await Task.sleep(for: .milliseconds(50))
        }
    }

    /// Consistent plaintext SQLite export of the open wallet (backups).
    func createSnapshot(at destination: URL) async throws -> WalletSnapshotInfo {
        try await withOpenWallet { try await $0.wallet.createSnapshot(destinationPath: destination.path) }
    }

    /// Background maintenance the server asks for. The wallet's delegated strategy submits due VTXOs to the
    /// next round; Bark leaves out those already queued.
    func maintenanceDelegated() async throws {
        try await withOpenWallet { try await $0.wallet.maintenance() }
    }

    /// BOLT11 invoice for a forwarded Lightning address payment.
    func bolt11Invoice(amountSats: UInt64) async throws -> String {
        try await withOpenWallet { try await $0.wallet.bolt11Invoice(amountSats: amountSats, description: nil).invoice }
    }

    /// Claims pending Lightning receives without waiting (RN `wait: false`).
    func claimLightningReceives() async throws {
        try await withOpenWallet { _ = try await $0.wallet.tryClaimAllLightningReceives(wait: false) }
    }

    // MARK: Receive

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

    /// Finishes with the payment of `request`, like RN's per-address and
    /// per-hash subscriptions (the FFI has one general stream; it is
    /// filtered here). Subscribes before reading history, so a payment made
    /// during setup can't fall in a gap. The observer belongs to the
    /// session: `close` stops it and waits for it.
    func receiveCompletions(for request: ReceiveRequest) throws -> AsyncThrowingStream<ReceiveCompletion, Error> {
        try checkAccess()
        guard case .open(let handles) = state else { throw SessionError.notOpen }
        let holder = handles.wallet.notifications()
        let stop = WalletObserverStop { holder.cancelNextNotificationWait() }
        let id = UUID()
        let (stream, continuation) = AsyncThrowingStream<ReceiveCompletion, Error>.makeStream()
        let task = Task.detached { [weak self] in
            do {
                var completion = try await Self.reconcileReceive(handles, request: request)
                while completion == nil, !stop.isStopped {
                    guard let notification = try await holder.nextNotification() else { break }
                    switch notification {
                    case .movementCreated(let movement), .movementUpdated(let movement):
                        completion = ReceiveCompletion.matching(movement, request: request)
                    case .channelLagging:
                        completion = try await Self.reconcileReceive(handles, request: request)
                    }
                }
                if let completion { continuation.yield(completion) }
                continuation.finish()
            } catch {
                continuation.finish(throwing: error)
            }
            stop.finish()
            await self?.observerEnded(id)
        }
        observers[id] = Observer(task: task, stop: stop, receiving: true)
        continuation.onTermination = { _ in
            stop.requestStop()
            Task.detached { await stop.stop() }
        }
        return stream
    }

    /// Successful, unlabelled Ark receives. The session stops and drains the native reader on close;
    /// the foreground consumer owns the short metadata retries and cancels them when this stream ends.
    func receiveMovements() throws -> AsyncThrowingStream<Movement, Error> {
        try checkAccess()
        guard case .open(let handles) = state else { throw SessionError.notOpen }
        let holder = handles.wallet.notifications()
        let stop = WalletObserverStop { holder.cancelNextNotificationWait() }
        let id = UUID()
        let (stream, continuation) = AsyncThrowingStream<Movement, Error>.makeStream()
        let task = Task.detached { [weak self] in
            do {
                while !stop.isStopped, let event = try await holder.nextNotification() {
                    let movements: [Movement]
                    switch event {
                    case .movementCreated(let movement), .movementUpdated(let movement): movements = [movement]
                    case .channelLagging: movements = try await Task { try await handles.wallet.history() }.value
                    }
                    for movement in movements where LnurlPayReceiveSync.needsMetadata(movement) {
                        continuation.yield(movement)
                    }
                }
                continuation.finish()
            } catch { continuation.finish(throwing: error) }
            stop.finish()
            await self?.observerEnded(id)
        }
        observers[id] = Observer(task: task, stop: stop)
        continuation.onTermination = { _ in
            stop.requestStop()
            Task.detached { await stop.stop() }
        }
        return stream
    }

    /// Every committed database change (`initial`, `databaseChanged`,
    /// `resyncRequired`), for scheduling backups. Session-owned like the
    /// receive observer: `close` stops it and waits for it.
    func stateChanges() throws -> AsyncThrowingStream<StateChangeEvent, Error> {
        try checkAccess()
        guard case .open(let handles) = state else { throw SessionError.notOpen }
        let subscription = try handles.wallet.stateChanges()
        let stop = WalletObserverStop { subscription.stop(); subscription.cancelNextChangeWait() }
        let id = UUID()
        let (stream, continuation) = AsyncThrowingStream<StateChangeEvent, Error>.makeStream()
        let task = Task.detached { [weak self] in
            do {
                while !stop.isStopped, let event = try await subscription.nextChange() {
                    continuation.yield(event)
                }
                continuation.finish()
            } catch {
                continuation.finish(throwing: error)
            }
            subscription.stop()
            stop.finish()
            await self?.observerEnded(id)
        }
        observers[id] = Observer(task: task, stop: stop)
        continuation.onTermination = { _ in
            stop.requestStop()
            Task.detached { await stop.stop() }
        }
        return stream
    }

    /// History read run to completion even if the observer is cancelled.
    private static func reconcileReceive(_ handles: Handles, request: ReceiveRequest) async throws -> ReceiveCompletion? {
        let movements = try await Task { try await handles.wallet.history() }.value
        return movements.lazy.compactMap { ReceiveCompletion.matching($0, request: request) }.first
    }

    private func observerEnded(_ id: UUID) {
        observers.removeValue(forKey: id)
    }

    private func stopObservers() async {
        let running = Array(observers.values)
        for observer in running { observer.stop.requestStop() }
        for observer in running {
            await observer.stop.stop()
            await observer.task.value
        }
    }

    /// RN sync stages share a flight across foreground, pull-to-refresh and background calls.
    func sync(includingLightningClaims: Bool = false) async throws {
        var stages: [@Sendable (Handles) async throws -> Void] = [
            { _ = try await $0.onchain.sync() },
            { try await $0.wallet.sync() },
        ]
        if includingLightningClaims { stages.append { _ = try await $0.wallet.tryClaimAllLightningReceives(wait: false) } }
        try await sync(stages: stages)
    }

    /// Pull-to-refresh's sync: Ark only. The on-chain sync (12 s+ on mainnet) follows in the foreground pass,
    /// with no spinner waiting on it.
    func syncArk() async throws {
        try await sync(stages: [{ try await $0.wallet.sync() }])
    }

    func sync(stages: [@Sendable (Handles) async throws -> Void]) async throws {
        guard isOpen else { return }
        let flight = syncFlight
        try await withOpenWallet { handles in
            try await flight.run(stages.map { stage in { try await self.runSyncStage(stage, handles: handles) } })
        }
    }

    /// The foreground tick's pass (`ForegroundPass`), in the same flight as every other sync. A pass after a launch or a
    /// return to the front (maintenance due) logs its stages' timing.
    func syncInForeground() async throws {
        guard isOpen else { return }
        await reconcileMailboxProcessor()
        let flight = syncFlight
        let timing = maintenanceDue ? PassTiming() : nil
        try await withOpenWallet { handles in
            try await flight.run(ForegroundPass.live(self, handles, timing: timing).stages.map { stage in
                { try await self.runSyncStage({ _ in try await stage() }, handles: handles) }
            })
        }
    }

    /// Runs bark's mailbox processor exactly while the app is in front (or a payment's background window is open), so
    /// an Ark payment lands (and Receive plays it) at once. Repeats if the app moved meanwhile, so a stale start or stop
    /// never wins. Counted like a call (close waits for it) but without the call gates: it must stop even mid-send.
    func reconcileMailboxProcessor() async {
        guard case .open(let handles) = state else { return }
        runningCalls += 1
        defer { callFinished() }
        var active = await ForegroundExecution.wantsMailbox
        while case .open = state {
            do {
                try await Task { [active] in
                    if active { try await handles.wallet.startMailboxProcessor() } else { try await handles.wallet.stopMailboxProcessor() }
                }.value
            } catch { AppLog("mailbox").w(#"Mailbox processor update failed (\#(String(describing: type(of: error))))"#); return }
            let now = await ForegroundExecution.wantsMailbox
            if now == active { return }
            active = now
        }
    }

    private func runSyncStage(_ stage: @escaping @Sendable (Handles) async throws -> Void, handles: Handles) async throws {
        try await ForegroundExecution.checkActive()
        try BackgroundExecution.checkActive()
        guard settlingCloses == 0, isOpen else { throw CancellationError() }
        // The outer counted pass retains these handles through admitted native settlement.
        try await Task { try await stage(handles) }.value
    }
}
#endif

extension WalletSession {
    /// Every open runs without bark's daemon, as RN does: its round handler joins rounds interactively to
    /// refresh due VTXOs. The foreground pass and background jobs do its other work (`ForegroundPass`).
    static func openArgs(datadir: String, create: Bool) -> WalletOpenArgs {
        WalletOpenArgs(runDaemon: false, datadir: datadir, createIfNotExists: create)
    }

    private static func openingEndpoint(for variant: AppVariant) async throws -> String? {
        #if NOAH_SHARE
        // The host withholds sharing while a custom endpoint is selected.
        return nil
        #else
        let endpoint: String?
        if let selection = EsploraOpening.selection { endpoint = selection.endpoint }
        else { endpoint = try await EsploraSettings().resolve(for: variant) }
        try EsploraSettings().protectLogPrivacy(endpoint)
        EndpointLogPrivacy.register(endpoint)
        return endpoint
        #endif
    }

    private static func sdkOpener(variant: AppVariant) -> Opener {
        { mnemonic, datadir, appVersion, create in
            let mnemonic = try StoredSeed.normalized(mnemonic)
            let location = WalletDataLocation(variant: variant, documentsDirectory: URL(fileURLWithPath: datadir).deletingLastPathComponent())
            guard !location.hasMultipleDatabases else { throw StoredSeed.Failure.conflict }
            // Direct/background callers must not bypass the launch seed gate.
            try StoredSeed.requireUsable(KeychainPassword.mnemonic(for: variant).read())
            let endpoint = try await openingEndpoint(for: variant)
            let configuration = WalletConfiguration.effective(for: variant, endpoint: endpoint)
            let config = configuration.sdkConfig(
                userAgent: WalletConfiguration.userAgent(variant: variant, version: appVersion))
            // Existing wallets go through the SDK's read-only identity check
            // (properties, network, seed fingerprint) before anything writes;
            // only creation may use the creating factory.
            let onchain: OnchainWallet
            do {
                onchain = create
                    ? try await OnchainWallet.default(
                        network: configuration.network, mnemonic: mnemonic, config: config, datadir: datadir)
                    : try await OnchainWallet.openExisting(
                        network: configuration.network, mnemonic: mnemonic, config: config, datadir: datadir)
            } catch let error as BarkError where error.message.contains("incorrect mnemonic for existing wallet") {
                throw StoredSeed.Failure.conflict
            }
            let wallet = try await Wallet.openWithOnchain(
                network: configuration.network,
                mnemonicOrSeed: mnemonic,
                config: config,
                args: openArgs(datadir: datadir, create: create),
                onchain: onchain)
            return Handles(wallet: wallet, onchain: onchain)
        }
    }
}
