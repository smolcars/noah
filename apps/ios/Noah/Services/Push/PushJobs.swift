import Foundation
import UserNotifications

/// Runs the work a silent push asks for, ported from `handleNotificationData`
/// and `client/src/lib/tasks.ts`. Maintenance and backups report their
/// outcome to the server with the push's k1; failures are rethrown so the
/// system sees `.failed`.
struct PushJobs: Sendable {
    typealias NotificationData = Components.Schemas.NotificationData

    enum Report: String, Sendable {
        case maintenance, backup
    }

    struct Dependencies: Sendable {
        var ensureWalletOpen: @Sendable () async throws -> Void
        var maintenance: @Sendable () async throws -> Void
        var createInvoice: @Sendable (_ sats: UInt64) async throws -> String
        var submitInvoice: @Sendable (_ transactionID: String, _ invoice: String) async throws -> Void
        var claimLightning: @Sendable () async throws -> Void
        var backup: @Sendable () async throws -> Void
        var reportJob: @Sendable (_ report: Report, _ error: Error?, _ k1: String) async throws -> Void
        var heartbeat: @Sendable (_ notificationID: String) async throws -> Void
        var announceReceived: @Sendable (_ sats: Int64, _ usd: String?, _ paymentHash: String) async -> Void
        var refreshWidget: @Sendable () async -> Void
        var recurring: @Sendable () async throws -> Void = {}
        /// Pending exits' progress; never throws.
        var progressExits: @Sendable () async -> Void = {}
        /// Send's journal holds a Lightning payment of Send's own that bark was still paying. Opens nothing.
        var lightningSendPending: @Sendable () async -> Bool = { false }
        /// Checks that payment's status once, after any check already under way; never pays. True once it is no longer pending.
        var checkLightningSend: @Sendable () async throws -> Bool = { false }
        /// Shows Send's journal outside the app and returns once it is shown.
        var showLightningSend: @Sendable () async -> Void = {}
        var withWalletAccess: @Sendable (_ flushPendingBackup: Bool, _ operation: @escaping @Sendable () async throws -> Void)
            async throws -> Void = { try await $1() }
    }

    let dependencies: Dependencies
    var history: BackgroundJobHistory?
    private let log = AppLog("pushJobs")

    func handle(_ notification: NotificationData, recordID: String? = nil,
                trigger: BackgroundJobTrigger = .apns, launchMode: BackgroundJobLaunchMode? = nil) async throws {
        let id = history?.recordStarted(
            jobType: BackgroundJobType(notification), trigger: trigger,
            launchMode: launchMode, id: recordID ?? UUID().uuidString)
        do {
            // A backup push already flushes and reports its own attempt, including failures.
            let flushPendingBackup = if case .backupTrigger = notification { false } else { true }
            try await dependencies.withWalletAccess(flushPendingBackup) { try await handleAction(notification, recordID: id) }
            if let id {
                if (try? BackgroundExecution.checkActive()) != nil {
                    history?.markSucceededIfInProgress(id: id)
                } else {
                    history?.markTimedOutIfInProgress(id: id)
                }
            }
        } catch is CancellationError {
            if let id { history?.recordFinished(id: id, status: .timedOut) }
            throw CancellationError()
        } catch {
            if let id { history?.recordFinished(id: id, status: .failed, errorMessage: SafeErrorDescription.of(error)) }
            throw error
        }
    }

    private func handleAction(_ notification: NotificationData, recordID: String?) async throws {
        try BackgroundExecution.checkActive()
        let d = dependencies
        log.i("Handling \(Self.name(notification)) push")
        defer { log.i("Finished \(Self.name(notification)) push") }
        switch notification {
        case .maintenance(let payload):
            let result = await outcome { try await d.ensureWalletOpen(); try BackgroundExecution.checkActive(); try await d.maintenance() }
            try BackgroundExecution.checkActive()
            await reportStatus(recordID: recordID) { try await d.reportJob(.maintenance, result, payload.notificationK1) }
            if let result { throw result }
            try BackgroundExecution.checkActive()
            await d.refreshWidget()
            // Last: bark's daemon never runs, so nothing else moves exits while the app is away.
            try BackgroundExecution.checkActive()
            await d.progressExits()

        case .lightningInvoiceRequest(let payload):
            try await d.ensureWalletOpen()
            try BackgroundExecution.checkActive()
            // msat → sat, truncating like the RN app's Nitro call.
            let sats = UInt64(max(payload.amount, 0)) / 1000
            let invoice = try await d.createInvoice(sats)
            try BackgroundExecution.checkActive()
            try await d.submitInvoice(payload.transactionId, invoice)

        case .lightningClaimRequest(let payload):
            try await d.ensureWalletOpen()
            try BackgroundExecution.checkActive()
            try await d.claimLightning()
            try BackgroundExecution.checkActive()
            await d.announceReceived(payload.amountSat, payload.amountUsd, payload.paymentHash)
            try BackgroundExecution.checkActive()
            await d.refreshWidget()

        case .backupTrigger(let payload):
            var attempted = false
            let result = await outcome {
                try await d.ensureWalletOpen()
                try BackgroundExecution.checkActive()
                attempted = true
                try await d.backup()
            }
            // A backup that settled is reported unless the push has already completed.
            let settled = attempted && !(result.map(BackupCoordinator.isCancellation) ?? false)
            if !settled { try BackgroundExecution.checkActive() }
            await BackgroundExecution.report {
                await reportStatus(recordID: recordID) { try await d.reportJob(.backup, result, payload.notificationK1) }
            }
            if let result { throw result }

        case .heartbeat(let payload):
            try await handleHeartbeat(notificationID: payload.notificationId, recordID: recordID)

        case .recurringPaymentDue:
            try await d.ensureWalletOpen()
            try BackgroundExecution.checkActive()
            try await d.recurring()
            try BackgroundExecution.checkActive()
            await d.refreshWidget()

        case .lightningSendFinished:
            // Nothing of Send's own is being paid (a recurring payment, or a result already recorded).
            guard await d.lightningSendPending() else { return }
            try await d.ensureWalletOpen()
            try BackgroundExecution.checkActive()
            let finished = try await d.checkLightningSend()
            try BackgroundExecution.checkActive()
            // Before returning: iOS can suspend Noah as soon as the push completes.
            await d.showLightningSend()
            guard finished else { return }
            try BackgroundExecution.checkActive()
            await d.refreshWidget()
        }
    }

    private func handleHeartbeat(notificationID: String, recordID: String?) async throws {
        do {
            try await dependencies.heartbeat(notificationID)
            if let recordID { history?.recordServerReport(id: recordID, report: .reported) }
        } catch is CancellationError {
            if let recordID { history?.recordServerReport(id: recordID, report: .skipped) }
            throw CancellationError()
        } catch {
            log.w("Failed to answer heartbeat")
            if let recordID {
                let message = SafeErrorDescription.of(error)
                history?.recordServerReport(id: recordID, report: .failed, errorMessage: message)
                history?.recordFinished(id: recordID, status: .failed, errorMessage: message)
            }
        }
    }

    private func reportStatus(recordID: String?, _ send: () async throws -> Void) async {
        do {
            try await send()
            if let recordID { history?.recordServerReport(id: recordID, report: .reported) }
        } catch is CancellationError {
            if let recordID { history?.recordServerReport(id: recordID, report: .skipped) }
        } catch {
            if let recordID { history?.recordServerReport(id: recordID, report: .failed, errorMessage: SafeErrorDescription.of(error)) }
        }
    }

    static func name(_ notification: NotificationData) -> String {
        switch notification {
        case .maintenance: "maintenance"
        case .lightningInvoiceRequest: "lightning_invoice_request"
        case .lightningClaimRequest: "lightning_claim_request"
        case .backupTrigger: "backup_trigger"
        case .heartbeat: "heartbeat"
        case .recurringPaymentDue: "recurring_payment_due"
        case .lightningSendFinished: "lightning_send_finished"
        }
    }

    /// A tap opens the payment with `paymentHash` (`PaymentTap`).
    static func receivedContent(sats: Int64, usd: String?, unit: BitcoinAmountUnit, paymentHash: String,
                                defaults: UserDefaults = .standard) -> UNMutableNotificationContent {
        let copy = NotificationCopy.received(sats: sats, usd: usd, unit: unit, defaults: defaults)
        let content = UNMutableNotificationContent()
        content.title = copy.title
        content.body = copy.body
        content.sound = .default
        content.userInfo = PaymentTap.lightningUserInfo(paymentHash: paymentHash)
        return content
    }

    private func outcome(_ work: () async throws -> Void) async -> Error? {
        do {
            try await work()
            return nil
        } catch {
            return error
        }
    }
}

extension PushJobs.Dependencies {
    static func live(_ services: AppServices) -> Self {
        let session = services.session
        let client = services.client
        return Self(
            ensureWalletOpen: { try await services.ensureWalletOpen() },
            maintenance: { try await session.maintenanceDelegated() },
            createInvoice: { try await session.bolt11Invoice(amountSats: $0) },
            submitInvoice: { transactionID, invoice in
                _ = try await client.submitInvoice(body: .json(.init(invoice: invoice, transactionId: transactionID))).ok
            },
            claimLightning: { try await session.claimLightningReceives() },
            backup: {
                // RN `triggerBackupTask`: flush regardless of the backup setting.
                try await services.backupCoordinator.flush(.push, requireEnabled: false)
            },
            reportJob: { report, error, k1 in
                let message = error.map(SafeErrorDescription.of)
                _ = try await client.reportJobStatus(body: .json(.init(
                    errorMessage: message, notificationK1: k1,
                    reportType: report == .maintenance ? .maintenance : .backup,
                    status: error == nil ? .success : .failure))).ok
            },
            heartbeat: { id in
                _ = try await client.heartbeatResponse(body: .json(.init(notificationId: id))).ok
            },
            announceReceived: { sats, usd, hash in
                let unit = SettingsStorage.shared.persistedState(PersistedProfileState.self, key: PersistedProfileState.key)?.amountUnit ?? .bip177
                let content = PushJobs.receivedContent(sats: sats, usd: usd, unit: unit, paymentHash: hash)
                try? await UNUserNotificationCenter.current().add(
                    UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil))
            },
            refreshWidget: {
                let ticket = WidgetDataWriter.ticket(variant: services.variant)
                guard let summary = try? await session.summary() else { return }
                guard (try? BackgroundExecution.checkActive()) != nil else { return }
                let facts = (try? await session.widgetFacts()) ?? .init()
                guard (try? BackgroundExecution.checkActive()) != nil else { return }
                WidgetDataWriter.write(balance: summary.balance, facts: facts, variant: services.variant, ticket: ticket)
                guard (try? BackgroundExecution.checkActive()) != nil else { return }
                await SiriIndexer.shared.refresh(balance: summary.balance.totalSats, session: session)
            },
            recurring: { await RecurringExecutor.shared.execute() },
            progressExits: { await session.progressPendingExits { AppLog("pushJobs").w("Background exit progress failed: \($0)") } },
            lightningSendPending: { @MainActor in SendPaymentController.shared.lightningSendPending },
            checkLightningSend: { @MainActor in try await SendPendingWatch.checkOnce(controller: .shared) },
            showLightningSend: { await SendActivityCenter.shared.showNow() },
            withWalletAccess: { try await services.withBackgroundWallet(flushPendingBackup: $0, $1) })
    }
}
