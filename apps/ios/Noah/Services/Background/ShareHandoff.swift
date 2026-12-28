import UIKit

/// Give the extension a closed wallet only after the app has finished with it.
/// Foreground activation waits for this close before reopening the session.
@MainActor final class ShareHandoff {
    private var work: Task<Void, Never>?
    private var needsObservers = false

    func resumeObserversAfterOpen() -> Bool {
        defer { needsObservers = false }
        return needsObservers
    }

    private var identifier = UIBackgroundTaskIdentifier.invalid

    /// Returning to the default server can make an existing wallet eligible for its first move.
    func retryMigrationAfterEndpointChange(_ app: AppModel) async -> Bool {
        guard app.session.location.awaitingMigration, ForegroundExecution.isActive, !app.isWalletSuspended,
              app.activeReceive?.hasActiveRequest != true, !SendPaymentController.shared.locked, await app.session.isOpen else { return false }
        let closed = try? await AppServices.shared.prepareSharedWallet(server: app.server, push: app.pushPermission, afterEndpointChange: true)
        // A migration closes the session. Restart its streams at the next successful open, even after an interruption.
        if closed == true { needsObservers = true }
        return closed == true
    }

    func prepareForExit(_ app: AppModel, settings: SettingsStorage) async {
        guard await app.session.isOpen, UIApplication.shared.applicationState == .active, work == nil,
              let root = SharedWallet.container, SharedWallet.root == root else { return }
        let handoff = WalletHandoff(root: root)
        guard canShare(app, settings), !app.walletLock.policy.locked else {
            handoff.cancelPreparation()
            return
        }
        try? handoff.prepareForExit(permit(app))
    }

    private func permit(_ app: AppModel) -> WalletHandoff.Permit {
        let server = app.server.state
        let name = SettingsStorage.shared.persistedState(PersistedProfileState.self, key: PersistedProfileState.key)?
            .displayName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return .init(id: UUID(), authenticate: app.walletLock.policy.enabled, language: app.localeIdentifier, unit: app.amountUnit,
                     profile: server.lightningAddress.map { .init(address: $0, displayName: name.isEmpty ? nil : name, avatarBase64: server.avatarBase64) })
    }

    private func cancelPreparation() {
        if let root = SharedWallet.container { WalletHandoff(root: root).cancelPreparation() }
    }

    func enterBackground(_ app: AppModel, settings: SettingsStorage) {
        SendBackgroundWindow.shared.open()
        SendActivityCenter.shared.appEnteredBackground()
        let mailbox = Task { await app.session.reconcileMailboxProcessor() }
        guard work == nil else { return }
        guard canShare(app, settings) else { cancelPreparation(); return }
        identifier = UIApplication.shared.beginBackgroundTask(withName: "Close wallet for sharing") { [weak self] in
            self?.cancelPreparation()
            self?.work?.cancel()
            self?.end()
        }
        guard identifier != .invalid else { cancelPreparation(); return }
        work = Task {
            defer {
                cancelPreparation()
                end()
                work = nil
            }
            await mailbox.value
            let receive = app.activeReceive
            receive?.pause()
            let closed = try? await app.session.yieldToShare {
                guard UIApplication.shared.applicationState == .background, self.canShare(app, settings) else { return nil }
                return self.permit(app)
            }
            // Still closed from last time: Receive waits for the wallet to open again.
            if closed == true { needsObservers = true } else if !needsObservers { receive?.resume() }
        }
    }

    func resume() async {
        work?.cancel()
        await work?.value
    }

    private func canShare(_ app: AppModel, _ settings: SettingsStorage) -> Bool {
        app.phase == .wallet && !app.isWalletSuspended && !app.holdsOnboardingAfterRestore
            && !app.pushPermission.blocksWallet(initialized: true) && !SendBackgroundWindow.shared.isOpen
            && !SendPaymentController.shared.locked && !EsploraSettings(storage: settings).mayUseCustom(for: app.variant)
    }

    private func end() {
        guard identifier != .invalid else { return }
        UIApplication.shared.endBackgroundTask(identifier)
        identifier = .invalid
    }
}
