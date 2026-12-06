import Foundation
@testable import Noah
import Testing

struct ForegroundWalletSyncTests {
    @Test @MainActor func foregroundReentryQueuedBehindWalletAccessRechecksSceneState() async {
        let configuration = WalletMutationGate(), mutation = WalletMutationGate()
        let foreground = ForegroundWalletSync(configuration: configuration, mutation: mutation)
        let held = RecurringReservationTests.Gate()
        let active = RecurringExecutorTests.Locked(true)
        let stages = RecurringExecutorTests.Locked(0)
        let holder = Task { await configuration.withLock { await held.wait() } }
        while !(await held.entered) { await Task.yield() }
        let work = Task {
            await ForegroundExecution.run(isActive: { active.withLock { $0 } }) {
                try? await foreground.run {
                    try await WalletSync().run([{ stages.withLock { $0 += 1 } }])
                }
            }
        }
        let deadline = ContinuousClock.now + .seconds(5)
        while await configuration.waitingCount == 0, ContinuousClock.now < deadline { await Task.yield() }
        #expect(await configuration.waitingCount == 1)
        active.withLock { $0 = false }
        await held.release(); await holder.value; await work.value
        #expect(stages.withLock { $0 } == 0)
    }

    @Test func foregroundReentryDropsBeforeWaitingOnEitherOuterGate() async throws {
        for backgroundGate in [false, true] {
            let configuration = WalletMutationGate(), mutation = WalletMutationGate()
            let foreground = ForegroundWalletSync(configuration: configuration, mutation: mutation)
            let flight = WalletSync(), gate = RecurringReservationTests.Gate()
            let held = RecurringReservationTests.Gate()
            let passes = RecurringExecutorTests.Locked(0)
            let holder = Task { await (backgroundGate ? configuration : mutation).withLock { await held.wait() } }
            while !(await held.entered) { await Task.yield() }
            let first = Task {
                try await foreground.run { try await flight.run([{ passes.withLock { $0 += 1 }; await gate.wait() }]) }
            }
            let deadline = ContinuousClock.now + .seconds(5)
            while await configuration.waitingCount + mutation.waitingCount == 0, ContinuousClock.now < deadline { await Task.yield() }
            let returned = RecurringExecutorTests.Locked(false)
            let second = Task {
                try await foreground.run { try await flight.run([{ passes.withLock { $0 += 1 } }]) }
                returned.withLock { $0 = true }
            }
            while !returned.withLock({ $0 }), await configuration.waitingCount + mutation.waitingCount < 2,
                  ContinuousClock.now < deadline { await Task.yield() }
            await held.release(); await holder.value
            while !(await gate.entered) { await Task.yield() }
            await gate.release(); try await first.value; try await second.value
            #expect(passes.withLock { $0 } == 1)
            try await foreground.run { try await flight.run([{ passes.withLock { $0 += 1 } }]) }
            #expect(passes.withLock { $0 } == 2)
        }
    }

    /// A foreground re-entry (`waitIfRunning: true`) waits for a revoked in-flight pass and runs under its own live budget;
    /// a waiter whose own budget was revoked skips without entering the outer gates.
    @Test func waitingReentryRunsUnderItsOwnLiveBudgetAfterRevokedPassEnds() async throws {
        let configuration = WalletMutationGate(), mutation = WalletMutationGate()
        let foreground = ForegroundWalletSync(configuration: configuration, mutation: mutation)
        let firstFinish = RecurringReservationTests.Gate()
        let passes = RecurringExecutorTests.Locked<[String]>([])
        let budget1 = RecurringSubmissionBudget()
        let budget2 = RecurringSubmissionBudget()
        let budget3 = RecurringSubmissionBudget()

        let pass1 = Task {
            try await RecurringSubmissionBudget.$current.withValue(budget1) {
                try await foreground.run {
                    passes.withLock { $0.append("pass1") }
                    await firstFinish.wait()
                }
            }
        }
        let deadline = ContinuousClock.now + .seconds(5)
        while !(await firstFinish.entered), ContinuousClock.now < deadline { await Task.yield() }
        try #require(await firstFinish.entered)
        // App leaves foreground (revoking pass1), returns (pass2), leaves again (revoking pass2), then returns (pass3).
        budget1.revoke()
        let pass2 = Task {
            try? await RecurringSubmissionBudget.$current.withValue(budget2) {
                try await foreground.run(waitIfRunning: true, admit: { try BackgroundExecution.checkActive() }) {
                    passes.withLock { $0.append("pass2") }
                }
            }
        }
        let pass3 = Task {
            try await RecurringSubmissionBudget.$current.withValue(budget3) {
                try await foreground.run(waitIfRunning: true, admit: { try BackgroundExecution.checkActive() }) {
                    try BackgroundExecution.checkActive()
                    passes.withLock { $0.append("pass3") }
                }
            }
        }
        while await foreground.waitingCount < 2, ContinuousClock.now < deadline { await Task.yield() }
        try #require(await foreground.waitingCount == 2)
        budget2.revoke()
        await firstFinish.release()
        _ = try await pass1.value
        _ = await pass2.value
        _ = try await pass3.value
        #expect(passes.withLock { $0 } == ["pass1", "pass3"])
    }
}
