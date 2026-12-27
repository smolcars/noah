import UIKit

/// Give the extension a closed wallet only after the app has finished with it.
/// Foreground activation waits for this close before reopening the session.
@MainActor final class ShareHandoff {
    private(set) var work: Task<Void, Never>?
    private var needsObservers = false

    func resumeObserversAfterOpen() -> Bool {
        defer { needsObservers = false }
        return needsObservers
    }

    private var identifier = UIBackgroundTaskIdentifier.invalid

    func enterBackground(_ app: AppModel, settings: SettingsStorage) {
        SendBackgroundWindow.shared.open()
        SendActivityCenter.shared.appEnteredBackground()
        let mailbox = Task { await app.session.reconcileMailboxProcessor() }
        guard app.phase == .wallet, !app.isWalletSuspended, !app.holdsOnboardingAfterRestore,
              !app.pushPermission.blocksWallet(initialized: true), !SendBackgroundWindow.shared.isOpen,
              !SendPaymentController.shared.locked, !EsploraSettings(storage: settings).mayUseCustom(for: app.variant),
              work == nil else { return }
        let permit = WalletHandoff.Permit(id: UUID(), authenticate: app.walletLock.policy.enabled,
                                          language: app.localeIdentifier, unit: app.amountUnit)
        identifier = UIApplication.shared.beginBackgroundTask(withName: "Close wallet for sharing") { [weak self] in
            self?.work?.cancel()
            self?.end()
        }
        guard identifier != .invalid else { return }
        work = Task {
            defer {
                end()
                work = nil
            }
            await mailbox.value
            guard UIApplication.shared.applicationState == .background, !Task.isCancelled else { return }
            if (try? await app.session.yieldToShare(permit)) == true {
                needsObservers = true
            }
        }
    }

    private func end() {
        guard identifier != .invalid else { return }
        UIApplication.shared.endBackgroundTask(identifier)
        identifier = .invalid
    }
}
