import BarkBoltFFI
import Foundation
@testable import Noah
import Testing
import UIKit

/// What a Lightning payment's Live Activity may say: only what the send journal's state proves, and never an amount.
@MainActor struct SendActivityTests {
    let pending: SendLightningPendingTests
    let started = Date()

    init() throws { pending = try SendLightningPendingTests() }

    func attempt(_ payment: SendPayment? = nil, pending tracked: Bool = true, recurring: String? = nil) -> SendPaymentController.Attempt {
        var attempt = SendPaymentController.Attempt(
            recurringOccurrenceKey: recurring, payment: payment ?? pending.payment, snapshot: .init(movementIDs: []),
            pending: tracked ? SendLightningCheckpoint(pending.send()) : nil)
        attempt.startedAt = started
        return attempt
    }

    func phase(_ state: SendPaymentController.State, _ attempt: SendPaymentController.Attempt?, refunded: Bool = false,
               after seconds: Double = 1) -> SendActivityPhase? {
        SendActivityCenter.phase(state: state, attempt: attempt, refunded: refunded, now: started.addingTimeInterval(seconds))
    }

    @Test func aPaymentInFlightIsPayingThenStillPaying() {
        #expect(phase(.submitting, attempt(pending: false)) == .paying)
        #expect(phase(.uncertain, attempt()) == .paying)
        #expect(phase(.uncertain, attempt(), after: 60) == .stillPaying)
    }

    @Test func onlyProvenResultsAreShown() {
        let receipt = SendReceipt(amount: 1000, paymentHash: pending.hash, movementID: 5, fee: 79, proof: .actualMovement)
        #expect(phase(.succeeded(receipt), attempt(pending: false)) == .sent)
        #expect(phase(.failed, attempt(pending: false)) == .failed)
        #expect(phase(.failed, attempt(pending: false), refunded: true) == .refunded)
        // "May have been sent", an invoice paid before, unreadable storage, or nothing in flight: no activity.
        #expect(phase(.uncertain, attempt(pending: false)) == nil)
        #expect(phase(.alreadyPaid(receipt), attempt(pending: false)) == nil)
        #expect(phase(.storageBlocked, attempt()) == nil)
        #expect(phase(.ready, nil) == nil)
    }

    @Test func otherRailsAndRecurringPaymentsShowNothing() {
        let ark = SendPayment(destination: "ark1", method: "ark", amount: 1000)
        #expect(phase(.submitting, attempt(ark, pending: false)) == nil)
        #expect(phase(.submitting, attempt(pending: false, recurring: "weekly")) == nil)
    }

    @Test func aStaleActivityStopsClaimingThePaymentIsPaying() {
        #expect(SendActivityPhase.paying.line(locale: "en") == "Paying over Lightning")
        #expect(SendActivityPhase.paying.line(locale: "en", stale: true) == "Open Noah to check")
        #expect(SendActivityPhase.stillPaying.line(locale: "en", stale: true) == "Open Noah to check")
        // A result is a result however old.
        #expect(SendActivityPhase.sent.line(locale: "en", stale: true) == "Paid over Lightning.")
        #expect(SendActivityPhase.failed.line(locale: "en") == nil && SendActivityPhase.refunded.line(locale: "en") == "Back in your wallet")
        #expect(SendActivityPhase.sent.progress == 1 && SendActivityPhase.paying.progress == 0.5 && SendActivityPhase.failed.progress == 0)
    }

    /// ActivityKit can't be faked here, so this covers how long a result shows before its activity ends: the usual
    /// moment, or under a push's deadline what is left of it, so the activity is ended before iOS can suspend Noah.
    @Test func aResultReachedNearThePushDeadlineEndsTheActivityBeforeIt() {
        let now = ContinuousClock.now
        let usual = SendBackgroundWindow.resultLinger - .seconds(1)
        #expect(SendActivityCenter.linger(before: nil, now: now) == usual)
        #expect(SendActivityCenter.linger(before: now + .seconds(20), now: now) == usual)
        #expect(SendActivityCenter.linger(before: now + .seconds(3), now: now) == .seconds(2))
        #expect(SendActivityCenter.linger(before: now + .milliseconds(500), now: now) == .zero)
        #expect(SendActivityCenter.linger(before: now - .seconds(1), now: now) == .zero)
    }

    @MainActor private final class PlatformSpy {
        var state: UIApplication.State
        var showing: Bool
        var notified: [SendActivityPhase] = []
        var updated = 0
        var ended = 0
        var backgroundTasksStarted = 0
        var backgroundTasksEnded = 0
        var onNotify: (@MainActor () async -> Void)?

        init(state: UIApplication.State, showing: Bool = false) {
            self.state = state
            self.showing = showing
        }

        var platform: SendActivityCenter.Platform {
            .init(
                applicationState: { self.state },
                showing: { self.showing },
                request: { _ in false },
                update: { _ in await MainActor.run { self.updated += 1 } },
                end: { _, _ in await MainActor.run { self.ended += 1 } },
                notify: { phase in
                    await self.onNotify?()
                    self.notified.append(phase)
                },
                beginBackgroundTask: { _ in
                    self.backgroundTasksStarted += 1
                    return UIBackgroundTaskIdentifier(rawValue: self.backgroundTasksStarted)
                },
                endBackgroundTask: { _ in self.backgroundTasksEnded += 1 })
        }
    }

    /// Reproduces the relaunch bug: an unacknowledged succeeded (or failed) send left in the journal must not
    /// post a notification when `start()` runs as Noah opens, even if Noah moves to `.background` before the
    /// queued update runs. A lingering Live Activity is ended without updating or lingering.
    @Test(arguments: ["successful", "failed"])
    func openingWithAnUnacknowledgedResultNeverNotifies(status: String) async throws {
        let bark = pending.paying(), storage = SendPaymentTests.Storage()
        let first = pending.retry.controller(bark, storage)
        try await pending.retry.send(first)
        bark.checkpoint = nil
        bark.finish(status, effective: status == "successful" ? -1079 : 0)
        await first.checkStatus()

        let restarted = try pending.retry.restart(bark, storage)
        let withoutActivity = PlatformSpy(state: .inactive, showing: false)
        let center = SendActivityCenter(controller: restarted, platform: withoutActivity.platform)
        center.start()
        // Flip to `.background` before `work` runs so this guards `start()`'s synchronous `announced` mark,
        // not only `apply()`'s background check.
        withoutActivity.state = .background
        await center.work?.value
        #expect(withoutActivity.notified.isEmpty)
        #expect(withoutActivity.ended == 0)

        let withActivity = PlatformSpy(state: .inactive, showing: true)
        let activeCenter = SendActivityCenter(controller: restarted, platform: withActivity.platform)
        activeCenter.start()
        withActivity.state = .background
        await activeCenter.work?.value
        #expect(withActivity.notified.isEmpty)
        #expect(withActivity.updated == 0)
        #expect(withActivity.ended == 1)
    }

    /// A payment that finishes during `.inactive` is deferred until Noah settles: returning to `.active` suppresses
    /// the notification and ends any activity; entering `.background` notifies once and never repeats it.
    @Test func defersInactiveResultUntilActiveOrBackground() async throws {
        // `.inactive` -> `.active`: no notification, and a live activity ends once Noah is back in front.
        let bark = pending.paying(), storage = SendPaymentTests.Storage()
        let subject = pending.retry.controller(bark, storage)
        let spy = PlatformSpy(state: .active)
        let center = SendActivityCenter(controller: subject, platform: spy.platform)
        center.start()
        await center.work?.value
        spy.ended = 0

        try await pending.retry.send(subject)
        await center.work?.value
        spy.showing = true
        spy.state = .inactive
        bark.checkpoint = nil
        bark.finish("successful", effective: -1079)
        await subject.checkStatus()
        await Task.yield()
        await center.work?.value
        #expect(spy.notified.isEmpty && spy.ended == 0)

        spy.state = .active
        center.start()
        await center.work?.value
        #expect(spy.notified.isEmpty && spy.ended == 1)

        // `.inactive` -> `.background`: deferred result notifies once on entering background, never twice.
        let bark2 = pending.paying()
        let subject2 = pending.retry.controller(bark2, SendPaymentTests.Storage())
        let spy2 = PlatformSpy(state: .active)
        let center2 = SendActivityCenter(controller: subject2, platform: spy2.platform)
        center2.start()
        await center2.work?.value

        try await pending.retry.send(subject2)
        await center2.work?.value
        spy2.state = .inactive
        bark2.checkpoint = nil
        bark2.finish("successful", effective: -1079)
        await subject2.checkStatus()
        await Task.yield()
        await center2.work?.value
        #expect(spy2.notified.isEmpty)

        spy2.state = .background
        center2.appEnteredBackground()
        await center2.work?.value
        #expect(spy2.notified == [.sent])
        #expect(spy2.backgroundTasksStarted == 1 && spy2.backgroundTasksEnded == 1)

        // Already announced: entering background again starts no task and sends no duplicate notification.
        center2.appEnteredBackground()
        await center2.showNow()
        #expect(spy2.notified == [.sent])
        #expect(spy2.backgroundTasksStarted == 1 && spy2.backgroundTasksEnded == 1)

        // Observer sees `.background` before `appEnteredBackground()` runs: background task is held while notify runs.
        let bark3 = pending.paying()
        let subject3 = pending.retry.controller(bark3, SendPaymentTests.Storage())
        let spy3 = PlatformSpy(state: .active)
        var notifyStarted: CheckedContinuation<Void, Never>?
        var releaseNotify: CheckedContinuation<Void, Never>?
        spy3.onNotify = {
            await withCheckedContinuation { continuation in
                releaseNotify = continuation
                notifyStarted?.resume()
                notifyStarted = nil
            }
        }
        let center3 = SendActivityCenter(controller: subject3, platform: spy3.platform)
        center3.start()
        await center3.work?.value

        try await pending.retry.send(subject3)
        await center3.work?.value
        spy3.state = .background
        bark3.checkpoint = nil
        bark3.finish("successful", effective: -1079)
        await withCheckedContinuation { started in
            notifyStarted = started
            Task { await subject3.checkStatus() }
        }
        #expect(spy3.backgroundTasksStarted == 1 && spy3.backgroundTasksEnded == 0)
        center3.appEnteredBackground()
        #expect(spy3.backgroundTasksStarted == 1 && spy3.backgroundTasksEnded == 0)
        releaseNotify?.resume()
        await center3.work?.value
        #expect(spy3.notified == [.sent])
        #expect(spy3.backgroundTasksStarted == 1 && spy3.backgroundTasksEnded == 1)
    }

    /// A silent `lightning_send_finished` push that cold-launches Noah in `.background` checks the send and calls
    /// `showNow()`: that result must still notify once, and a later foreground `start()` must not notify again.
    @Test func backgroundPushShowNowNotifiesOnceOnColdLaunch() async throws {
        let bark = pending.paying(), storage = SendPaymentTests.Storage()
        let subject = pending.retry.controller(bark, storage)
        try await pending.retry.send(subject)
        bark.checkpoint = nil
        bark.finish("successful", effective: -1079)
        await subject.checkStatus()

        let spy = PlatformSpy(state: .background)
        let center = SendActivityCenter(controller: subject, platform: spy.platform)
        await center.showNow()
        #expect(spy.notified == [.sent])

        spy.state = .inactive
        center.start()
        await center.work?.value
        #expect(spy.notified == [.sent])
    }
}
