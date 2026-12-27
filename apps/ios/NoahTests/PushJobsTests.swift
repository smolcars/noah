import Foundation
import HTTPTypes
@testable import Noah
import OpenAPIRuntime
import Testing

struct PushJobsTests {
    final class Recorder: @unchecked Sendable {
        let lock = NSLock()
        var events: [String] = []
        var failMaintenance = false
        var failBackup = false
        var failHeartbeat = false
        func add(_ event: String) { lock.withLock { events.append(event) } }
        var all: [String] { lock.withLock { events } }
    }

    struct Boom: Error {}

    private func jobs(_ recorder: Recorder) -> PushJobs {
        PushJobs(dependencies: .init(
            ensureWalletOpen: { recorder.add("open") },
            maintenance: { recorder.add("maintenance"); if recorder.failMaintenance { throw Boom() } },
            createInvoice: { sats in recorder.add("invoice \(sats)"); return "lnbcrt1" },
            submitInvoice: { tx, invoice in recorder.add("submit \(tx) \(invoice)") },
            claimLightning: { recorder.add("claim") },
            backup: { recorder.add("backup"); if recorder.failBackup { throw Boom() } },
            reportJob: { report, error, k1 in recorder.add("report \(report.rawValue) \(error == nil ? "success" : "failure") \(k1)") },
            heartbeat: { id in recorder.add("heartbeat \(id)"); if recorder.failHeartbeat { throw Boom() } },
            announceReceived: { sats, usd, _ in recorder.add("announce \(sats) \(usd ?? "-")") },
            refreshWidget: { recorder.add("widget") },
            recurring: { recorder.add("recurring") },
            progressExits: { recorder.add("exits") }))
    }

    private func decode(_ json: String) throws -> PushPayload.NotificationData {
        try JSONDecoder().decode(PushPayload.NotificationData.self, from: Data(json.utf8))
    }

    private func backupTrigger() throws -> PushPayload.NotificationData {
        try decode(#"{"notification_type":"backup_trigger","notification_k1":"k2"}"#)
    }

    /// A backup push under a deadline the test reaches itself with `deadlinePassed()`.
    @MainActor private func execute(_ dispatcher: PushJobs, allowance: Duration, then: @escaping @Sendable () -> Void = {},
                                    completion: @escaping (Bool) -> Void) throws -> BackgroundExecution {
        let notification = try backupTrigger()
        return BackgroundExecution(timeout: .seconds(60), reportAllowance: allowance, completion: completion) {
            try await dispatcher.handle(notification)
            then()
        }
    }

    @MainActor private func waitUntil(_ condition: @MainActor () async -> Bool) async throws {
        let limit = ContinuousClock.now + .seconds(5)
        while !(await condition()), ContinuousClock.now < limit { await Task.yield() }
        try #require(await condition())
    }

    @MainActor @Test func expiryDuringShieldedMaintenanceStopsReportingAndWidget() async throws {
        let recorder = Recorder()
        let gate = RecurringReservationTests.Gate()
        var dependencies = jobs(recorder).dependencies
        dependencies.maintenance = {
            recorder.add("maintenance")
            await Task { await gate.wait() }.value
        }
        let dispatcher = PushJobs(dependencies: dependencies)
        let notification = try decode(#"{"notification_type":"maintenance","notification_k1":"fake"}"#)
        var completed: [Bool] = []
        let execution = BackgroundExecution(completion: { completed.append($0) }) {
            defer { recorder.add("settled") }
            try await dispatcher.handle(notification)
        }
        let limit = ContinuousClock.now + .seconds(3)
        while !(await gate.entered), ContinuousClock.now < limit { await Task.yield() }
        try #require(await gate.entered)
        recorder.add("expire")
        execution.systemExpired()
        await gate.release()
        while !recorder.all.contains("settled"), ContinuousClock.now < limit { await Task.yield() }
        #expect(recorder.all == ["open", "maintenance", "expire", "settled"])
        #expect(completed == [false])
    }

    @Test func recurringWakeOpensWalletThenRunsLocalPolicy() async throws {
        let recorder = Recorder()
        try await jobs(recorder).handle(decode(#"{"notification_type":"recurring_payment_due","due_count":4294967295}"#))
        #expect(recorder.all == ["open", "recurring", "widget"])
    }

    @Test func maintenanceReportsAndRefreshesTheWidget() async throws {
        let recorder = Recorder()
        try await jobs(recorder).handle(decode(#"{"notification_type":"maintenance","notification_k1":"k1"}"#))
        #expect(recorder.all == ["open", "maintenance", "report maintenance success k1", "widget", "exits"])
    }

    @Test func maintenanceSkipsExitProgressOnceItsBudgetIsGone() async throws {
        let recorder = Recorder()
        let budget = RecurringSubmissionBudget()
        var dependencies = jobs(recorder).dependencies
        dependencies.refreshWidget = { recorder.add("widget"); budget.revoke() }
        let notification = try decode(#"{"notification_type":"maintenance","notification_k1":"k1"}"#)
        await #expect(throws: CancellationError.self) {
            try await RecurringSubmissionBudget.$current.withValue(budget) { try await PushJobs(dependencies: dependencies).handle(notification) }
        }
        #expect(recorder.all == ["open", "maintenance", "report maintenance success k1", "widget"])
    }

    @Test func failedMaintenanceIsReportedAndRethrown() async throws {
        let recorder = Recorder()
        recorder.failMaintenance = true
        await #expect(throws: Boom.self) {
            try await jobs(recorder).handle(decode(#"{"notification_type":"maintenance","notification_k1":"k1"}"#))
        }
        #expect(recorder.all == ["open", "maintenance", "report maintenance failure k1"])
    }

    @Test func invoiceRequestTruncatesMillisatoshis() async throws {
        let recorder = Recorder()
        try await jobs(recorder).handle(decode(#"{"notification_type":"lightning_invoice_request","transaction_id":"tx1","amount":21999}"#))
        #expect(recorder.all == ["open", "invoice 21", "submit tx1 lnbcrt1"])
    }

    @Test func failedInvoiceStillAttemptsPendingBackupBeforeReleasingWallet() async throws {
        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        dependencies.submitInvoice = { _, _ in recorder.add("submit"); throw Boom() }
        dependencies.withWalletAccess = { flush, operation in
            defer { recorder.add("release") }
            guard flush else { return try await operation() }
            try await AppServices.runWithPendingBackup(operation) {
                recorder.add("backup")
                throw URLError(.notConnectedToInternet)
            }
        }
        let notification = try decode(#"{"notification_type":"lightning_invoice_request","transaction_id":"tx1","amount":21999}"#)
        await #expect(throws: Boom.self) { try await PushJobs(dependencies: dependencies).handle(notification) }
        #expect(recorder.all == ["open", "invoice 21", "submit", "backup", "release"])
    }

    @Test(arguments: ["active", "revoked", "deadline", "cancelled"], [false, true])
    func pendingBackupRespectsJobBudgetAndPreservesResult(_ state: String, failed: Bool) async throws {
        let recorder = Recorder()
        let budget = RecurringSubmissionBudget()
        let task = Task {
            try await RecurringSubmissionBudget.$current.withValue(budget) {
                try await RecurringExecutionBudget.$deadline.withValue(state == "deadline" ? .now - .seconds(1) : nil) {
                    try await AppServices.runWithPendingBackup {
                        if state == "revoked" { budget.revoke() }
                        if state == "cancelled" { withUnsafeCurrentTask { $0?.cancel() } }
                        if failed { throw Boom() }
                        return 42
                    } flush: {
                        recorder.add("backup")
                        throw URLError(.timedOut)
                    }
                }
            }
        }
        if failed { await #expect(throws: Boom.self) { try await task.value } }
        else { #expect(try await task.value == 42) }
        #expect(recorder.all == (state == "active" ? ["backup"] : []))
    }

    @Test func claimAnnouncesThePaymentAndRefreshesTheWidget() async throws {
        let recorder = Recorder()
        try await jobs(recorder).handle(decode(#"{"notification_type":"lightning_claim_request","payment_hash":"ab","amount_sat":1500,"amount_usd":"1.02"}"#))
        #expect(recorder.all == ["open", "claim", "announce 1500 1.02", "widget"])
    }

    @Test func failedBackupIsReportedAndRethrown() async throws {
        let recorder = Recorder()
        recorder.failBackup = true
        var dependencies = jobs(recorder).dependencies
        dependencies.withWalletAccess = { flush, operation in
            #expect(!flush)
            try await operation()
        }
        await #expect(throws: Boom.self) {
            try await PushJobs(dependencies: dependencies).handle(backupTrigger())
        }
        #expect(recorder.all == ["open", "backup", "report backup failure k2"])
    }

    @Test(arguments: [false, true])
    func backupSettlingAfterTheBudgetIsStillReported(fails: Bool) async throws {
        let recorder = Recorder()
        let budget = RecurringSubmissionBudget()
        var dependencies = jobs(recorder).dependencies
        dependencies.backup = { recorder.add("backup"); budget.revoke(); if fails { throw Boom() } }
        var thrown: Error?
        do {
            try await RecurringSubmissionBudget.$current.withValue(budget) { try await PushJobs(dependencies: dependencies).handle(backupTrigger()) }
        } catch { thrown = error }
        #expect(fails ? thrown is Boom : thrown == nil)
        #expect(recorder.all == ["open", "backup", "report backup \(fails ? "failure" : "success") k2"])
    }

    /// Only a settled backup may report after the budget: not one that never started or stopped waiting.
    @Test(arguments: ["open", "open fails", "backup cancelled"])
    func backupThatDidNotSettleIsNotReportedAfterTheBudget(stage: String) async throws {
        let recorder = Recorder()
        let budget = RecurringSubmissionBudget()
        var dependencies = jobs(recorder).dependencies
        dependencies.ensureWalletOpen = {
            recorder.add("open")
            if stage.hasPrefix("open") { budget.revoke() }
            if stage == "open fails" { throw Boom() }
        }
        dependencies.backup = { recorder.add("backup"); budget.revoke(); throw CancellationError() }
        await #expect(throws: (any Error).self) {
            try await RecurringSubmissionBudget.$current.withValue(budget) { try await PushJobs(dependencies: dependencies).handle(backupTrigger()) }
        }
        #expect(recorder.all == (stage == "backup cancelled" ? ["open", "backup"] : ["open"]))
    }

    @MainActor @Test func reportUnderWayAtTheDeadlineHoldsCompletionUntilItEnds() async throws {
        let recorder = Recorder()
        let gate = RecurringReservationTests.Gate()
        var dependencies = jobs(recorder).dependencies
        dependencies.reportJob = { _, _, _ in recorder.add("report"); await gate.wait(); recorder.add("reported") }
        var completed: [Bool] = []
        let execution = try execute(PushJobs(dependencies: dependencies), allowance: .seconds(60)) {
            recorder.add("completed"); completed.append($0)
        }
        try await waitUntil { await gate.entered }
        execution.deadlinePassed()
        #expect(completed.isEmpty)
        await gate.release()
        try await waitUntil { !completed.isEmpty }
        #expect(recorder.all == ["open", "backup", "report", "reported", "completed"])
        #expect(completed == [false])
    }

    @MainActor @Test func hungReportStillCompletesAtItsTimeout() async throws {
        let recorder = Recorder()
        let gate = RecurringReservationTests.Gate()
        var dependencies = jobs(recorder).dependencies
        // Never answers and ignores cancellation.
        dependencies.reportJob = { _, _, _ in recorder.add("report"); await gate.wait() }
        var completed: [Bool] = []
        let execution = try execute(PushJobs(dependencies: dependencies), allowance: .milliseconds(100)) { completed.append($0) }
        try await waitUntil { await gate.entered }
        execution.deadlinePassed()
        try await waitUntil { !completed.isEmpty }
        #expect(completed == [false])
        #expect(recorder.all == ["open", "backup", "report"])
        await gate.release()
    }

    @MainActor @Test func reportCannotStartOnceThePushHasCompleted() async throws {
        let recorder = Recorder()
        let gate = RecurringReservationTests.Gate()
        var dependencies = jobs(recorder).dependencies
        // Its success arrives only after the deadline has completed the push.
        dependencies.backup = { recorder.add("backup"); await gate.wait() }
        var completed: [Bool] = []
        let execution = try execute(PushJobs(dependencies: dependencies), allowance: .seconds(60), then: { recorder.add("handled") }) {
            recorder.add("completed"); completed.append($0)
        }
        try await waitUntil { await gate.entered }
        execution.deadlinePassed()
        #expect(completed == [false])
        await gate.release()
        try await waitUntil { recorder.all.contains("handled") }
        #expect(recorder.all == ["open", "backup", "completed", "handled"])
    }

    @MainActor @Test func admittedReportDoesNotStartOnceThePushIsCancelled() async throws {
        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        // Expiry cancels the work after the backup settled, before the report's body starts.
        dependencies.backup = { recorder.add("backup"); withUnsafeCurrentTask { $0?.cancel() } }
        var completed: [Bool] = []
        _ = try execute(PushJobs(dependencies: dependencies), allowance: .seconds(60), then: { recorder.add("handled") }) {
            completed.append($0)
        }
        try await waitUntil { !completed.isEmpty }
        #expect(recorder.all == ["open", "backup", "handled"])
        #expect(completed == [false])
    }

    actor ReportTransport: ClientTransport {
        var operations: [String] = []
        func send(_: HTTPRequest, body _: HTTPBody?, baseURL _: URL, operationID: String) -> (HTTPResponse, HTTPBody?) {
            operations.append(operationID)
            return (.init(status: .ok), HTTPBody(#"{"success":true}"#))
        }
    }

    @MainActor @Test func expiredReportReleasesWalletAccessWhileLoginIsStillRunning() async throws {
        let recorder = Recorder()
        let now = Date()
        let fake = ServerAuthTests.Fake(nextToken: ServerAuthTests.token(expiresIn: 72 * 3600, now: now))
        fake.holdLogin = true
        let transport = ReportTransport()
        let serverURL = try #require(URL(string: "https://noah.invalid"))
        let client = Client(serverURL: serverURL, transport: transport,
                            middlewares: [
                                ServerFailureMiddleware(),
                                BearerAuthMiddleware(tokens: AuthTokenProvider(dependencies: fake.dependencies(now: now))),
                            ])
        var dependencies = jobs(recorder).dependencies
        // The live report: the bearer middleware has to log in first.
        dependencies.reportJob = { _, _, k1 in
            recorder.add("report")
            _ = try? await client.reportJobStatus(body: .json(.init(
                errorMessage: nil, notificationK1: k1, reportType: .backup, status: .success))).ok
        }
        // Like the live session, wallet access is held until the job returns.
        dependencies.withWalletAccess = { _, operation in
            defer { recorder.add("access released") }
            try await operation()
        }
        var completed: [Bool] = []
        let execution = try execute(PushJobs(dependencies: dependencies), allowance: .seconds(60)) { completed.append($0) }
        try await waitUntil { fake.sync { fake.gate != nil } }
        execution.systemExpired()
        try await waitUntil { recorder.all.contains("access released") }
        #expect(completed == [false])
        #expect(fake.sync { fake.logins } == 0)
        #expect(await transport.operations.isEmpty)
        // The shared login still finishes and is kept for later callers.
        fake.sync { fake.gate?.resume(); fake.gate = nil }
        try await waitUntil { fake.sync { fake.stored } != nil }
    }

    @MainActor @Test func systemExpiryCancelsAReportUnderWay() async throws {
        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        dependencies.reportJob = { _, _, _ in
            recorder.add("report")
            do { try await Task.sleep(for: .seconds(60)); recorder.add("reported") }
            catch { recorder.add("report cancelled") }
        }
        var completed: [Bool] = []
        let execution = try execute(PushJobs(dependencies: dependencies), allowance: .seconds(60)) { completed.append($0) }
        try await waitUntil { recorder.all.contains("report") }
        execution.systemExpired()
        try await waitUntil { recorder.all.contains("report cancelled") }
        #expect(completed == [false])
        #expect(!recorder.all.contains("reported"))
    }

    @MainActor @Test func reportThatEndsInTimeLeavesTheRestOfThePushAlone() async throws {
        let recorder = Recorder()
        let settling = RecurringReservationTests.Gate()
        var dependencies = jobs(recorder).dependencies
        // The wallet access wrapper keeps settling after the job, as the live session does.
        dependencies.withWalletAccess = { _, operation in try await operation(); await settling.wait(); recorder.add("settled") }
        var completed: [Bool] = []
        _ = try execute(PushJobs(dependencies: dependencies), allowance: .milliseconds(250)) { completed.append($0) }
        try await waitUntil { await settling.entered }
        // Past the report's own timeout, which must have been cancelled when it ended.
        try await Task.sleep(for: .milliseconds(500))
        #expect(completed.isEmpty)
        await settling.release()
        try await waitUntil { !completed.isEmpty }
        #expect(completed == [true])
        #expect(recorder.all == ["open", "backup", "report backup success k2", "settled"])
    }

    private func sendFinished() throws -> PushPayload.NotificationData {
        try decode(#"{"notification_type":"lightning_send_finished","notification_id":"f1"}"#)
    }

    @Test func sendFinishedWithNothingPendingOpensNothing() async throws {
        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        dependencies.checkLightningSend = { recorder.add("check"); return true }
        dependencies.showLightningSend = { recorder.add("show") }
        try await PushJobs(dependencies: dependencies).handle(sendFinished())
        #expect(recorder.all.isEmpty)
    }

    /// The result is shown before the job returns; a payment still in progress is shown as it is, with no widget.
    @Test(arguments: [true, false])
    func sendFinishedChecksThenShowsBeforeReturning(finished: Bool) async throws {
        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        dependencies.lightningSendPending = { true }
        dependencies.checkLightningSend = { recorder.add("check"); return finished }
        dependencies.showLightningSend = { recorder.add("show") }
        try await PushJobs(dependencies: dependencies).handle(sendFinished())
        #expect(recorder.all == ["open", "check", "show"] + (finished ? ["widget"] : []))
    }

    /// Against Send's own controller, wired as the live job is: the push records bark's result, the activity is
    /// shown that result, and bark is never asked to pay. A second push finds nothing pending.
    @MainActor @Test(arguments: ["successful", "failed"])
    func sendFinishedRecordsTheResultWithoutPaying(status: String) async throws {
        let pending = try SendLightningPendingTests()
        let bark = pending.paying()
        let subject = pending.retry.controller(bark, .init())
        try await pending.retry.send(subject)
        #expect(subject.lightningSendPending && bark.calls == 1)
        bark.checkpoint = nil
        bark.finish(status, effective: status == "successful" ? -1079 : 0)

        let recorder = Recorder()
        var dependencies = jobs(recorder).dependencies
        dependencies.lightningSendPending = { @MainActor in subject.lightningSendPending }
        dependencies.checkLightningSend = { @MainActor in try await SendPendingWatch.checkOnce(controller: subject) }
        dependencies.showLightningSend = { @MainActor in
            let phase = SendActivityCenter.phase(state: subject.state, attempt: subject.attempt, refunded: false)
            recorder.add("show \(phase.map { String(describing: $0) } ?? "nothing")")
        }
        let jobs = PushJobs(dependencies: dependencies)
        try await jobs.handle(sendFinished())
        #expect(recorder.all == ["open", "show \(status == "successful" ? "sent" : "failed")", "widget"])
        try await jobs.handle(sendFinished())
        #expect(recorder.all.count == 3)
        #expect(bark.calls == 1, "a push never pays")
    }

    @Test func heartbeatFailureDoesNotFailTheJob() async throws {
        let recorder = Recorder()
        recorder.failHeartbeat = true
        try await jobs(recorder).handle(decode(#"{"notification_type":"heartbeat","notification_id":"h1"}"#))
        #expect(recorder.all == ["heartbeat h1"])
    }
}
