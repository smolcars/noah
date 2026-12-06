import ActivityKit
import UIKit
import UserNotifications

/// Shows a Lightning payment sent from Send outside the app (async-payments.md, "Live Activity"). iOS starts an
/// activity only from the foreground, so it begins as the payment is submitted; after that it is updated whenever
/// Noah runs, and ended on the payment's result. With Live Activities off, a result reached out of sight is a
/// notification instead. Neither shows an amount, and recurring payments show nothing.
@MainActor final class SendActivityCenter {
    typealias Content = ActivityContent<SendActivityAttributes.ContentState>
    struct Platform: Sendable {
        var applicationState: @MainActor @Sendable () -> UIApplication.State = { UIApplication.shared.applicationState }
        var showing: @MainActor @Sendable () -> Bool = { SendActivityCenter.showing }
        var request: @MainActor @Sendable (Content) -> Bool = { content in
            guard ActivityAuthorizationInfo().areActivitiesEnabled else { return false }
            return (try? Activity.request(attributes: SendActivityAttributes(), content: content)) != nil
        }
        var update: @Sendable (Content) async -> Void = { await SendActivityCenter.update($0) }
        var end: @Sendable (Content?, ActivityUIDismissalPolicy) async -> Void = { await SendActivityCenter.end($0, dismissal: $1) }
        var notify: @MainActor @Sendable (SendActivityPhase) async -> Void = { await SendActivityCenter.postNotification($0) }
        var beginBackgroundTask: @MainActor @Sendable (@escaping @MainActor @Sendable () -> Void) -> UIBackgroundTaskIdentifier = { onExpire in
            UIApplication.shared.beginBackgroundTask(withName: "send result", expirationHandler: onExpire)
        }
        var endBackgroundTask: @MainActor @Sendable (UIBackgroundTaskIdentifier) -> Void = {
            UIApplication.shared.endBackgroundTask($0)
        }
    }

    static let shared = SendActivityCenter()
    private let controller: SendPaymentController
    private let session: WalletSession
    private let platform: Platform
    private var started = false
    /// The attempt whose result was already shown, so it is said once.
    private var announced: Date?
    private var refreshCount = 0
    private var backgroundTask = UIBackgroundTaskIdentifier.invalid
    private(set) var work: Task<Void, Never>?

    init(controller: SendPaymentController = .shared, session: WalletSession = .shared, platform: Platform = .init()) {
        self.controller = controller
        self.session = session
        self.platform = platform
    }

    /// What the activity shows for the send journal's state; nil for nothing (no Lightning payment of Send's own
    /// in flight, or an outcome the journal doesn't prove).
    static func phase(state: SendPaymentController.State, attempt: SendPaymentController.Attempt?, refunded: Bool,
                      now: Date = Date()) -> SendActivityPhase? {
        guard let attempt, SendMotion.Rail(attempt.payment) == .lightning, attempt.recurringOccurrenceKey == nil else { return nil }
        switch state {
        case .submitting: return .paying
        case .uncertain:
            guard attempt.pending != nil else { return nil }
            let slow = now.timeIntervalSince(attempt.startedAt ?? .distantPast) >= SendMotion.payingStart + SendMotion.stillPayingAfter
            return slow ? .stillPaying : .paying
        case .succeeded: return .sent
        case .failed: return refunded ? .refunded : .failed
        case .ready, .alreadyPaid, .storageBlocked: return nil
        }
    }

    /// Call when Noah comes to the front: follows the journal from then on, or re-checks a result deferred while
    /// `.inactive`. An activity that outlived the last run is found again through ActivityKit, which is the only
    /// record of it. A result already on disk from an earlier run is marked announced so opening Noah never posts
    /// a notification for it.
    func start() {
        endBackgroundTask()
        if started {
            refresh()
            return
        }
        started = true
        if Self.phase(state: controller.state, attempt: controller.attempt, refunded: false)?.ended == true {
            announced = controller.attempt?.startedAt
        }
        follow()
    }

    /// Re-checks a result deferred while `.inactive` (pressing Home or locking) once Noah enters `.background`,
    /// holding a short background task until the notification or Live Activity update finishes.
    func appEnteredBackground() {
        guard started,
              Self.phase(state: controller.state, attempt: controller.attempt, refunded: false)?.ended == true,
              announced != controller.attempt?.startedAt || platform.showing() else { return }
        beginBackgroundTask()
        refresh()
    }

    /// For a push that checked the payment with Noah out of sight: shows the journal's state now and returns once it
    /// is shown (the result, then the activity ended, or the notification posted), because iOS can suspend Noah as
    /// soon as the push completes. iOS may have launched Noah in the background for the push, where `start` was
    /// never called, so this follows the journal from now on too.
    func showNow() async {
        if started {
            refresh()
        } else {
            started = true
            follow()
        }
        await work?.value
    }

    /// Re-armed on every change: `withObservationTracking` reports one.
    private func follow() {
        withObservationTracking { _ = controller.state; _ = controller.attempt } onChange: { [weak self] in
            Task { @MainActor in self?.follow() }
        }
        refresh()
    }

    /// One update at a time, in order.
    private func refresh() {
        refreshCount += 1
        let generation = refreshCount
        work = Task { [previous = work] in
            await previous?.value
            await self.apply()
            if self.refreshCount == generation { self.endBackgroundTask() }
        }
    }

    private func beginBackgroundTask() {
        guard backgroundTask == .invalid else { return }
        backgroundTask = platform.beginBackgroundTask { [weak self] in self?.endBackgroundTask() }
    }

    private func endBackgroundTask() {
        guard backgroundTask != .invalid else { return }
        let ending = backgroundTask
        backgroundTask = .invalid
        platform.endBackgroundTask(ending)
    }

    private func apply() async {
        let state = controller.state, attempt = controller.attempt
        var refunded = false
        if state == .failed, attempt?.failureMessage == nil, let hash = attempt?.paymentHash {
            refunded = (try? await session.lightningSendRefund(paymentHash: hash, before: attempt?.snapshot.movementIDs ?? [])) == .recorded
        }
        let appState = platform.applicationState()
        guard let phase = Self.phase(state: state, attempt: attempt, refunded: refunded) else {
            await platform.end(nil, .immediate)
            return
        }
        guard phase.ended else { await show(phase, attempt: attempt, inFront: appState == .active); return }
        guard announced != attempt?.startedAt else {
            if platform.showing() { await platform.end(nil, .immediate) }
            return
        }
        // `.inactive` is transient (Face ID, Notification Center, or pressing Home/Lock): wait for `.active` or `.background`.
        guard appState != .inactive else { return }
        announced = attempt?.startedAt
        // In front, Send shows the result itself.
        guard appState == .background else {
            if platform.showing() { await platform.end(nil, .immediate) }
            return
        }
        beginBackgroundTask()
        guard platform.showing() else {
            await platform.notify(phase)
            return
        }
        // The Dynamic Island drops an ended activity at once, so it shows the result for a moment first; the Lock
        // Screen then keeps it for a quarter of an hour. If Noah is suspended meanwhile, this ends on its return.
        await platform.update(Self.content(phase))
        try? await Task.sleep(for: Self.linger(before: RecurringExecutionBudget.deadline))
        await platform.end(Self.content(phase), .after(Date().addingTimeInterval(900)))
    }

    /// How long a result shows before its activity ends. Work a push sets off, here through `showNow` or the
    /// journal changing under it, runs under the push's deadline; the activity is then ended a second before that
    /// deadline at the latest, as iOS can suspend Noah once the push completes.
    static func linger(before deadline: ContinuousClock.Instant?, now: ContinuousClock.Instant = .now) -> Duration {
        let linger = SendBackgroundWindow.resultLinger - .seconds(1)
        guard let deadline else { return linger }
        return max(.zero, min(linger, now.duration(to: deadline) - .seconds(1)))
    }

    private func show(_ phase: SendActivityPhase, attempt: SendPaymentController.Attempt?, inFront: Bool) async {
        if platform.showing() { await platform.update(Self.content(phase)); return }
        guard inFront, platform.request(Self.content(phase)) else { return }
        // "Still paying" is due later, perhaps with Noah out of sight but still running.
        guard phase == .paying, let startedAt = attempt?.startedAt else { return }
        let due = startedAt.addingTimeInterval(SendMotion.payingStart + SendMotion.stillPayingAfter + 0.1).timeIntervalSinceNow
        Task {
            do { try await Task.sleep(for: .seconds(max(0, due))) } catch { return }
            self.refresh()
        }
    }

    /// An ended activity stays listed until iOS removes it; only a live one can be updated.
    private static var showing: Bool {
        Activity<SendActivityAttributes>.activities.contains { $0.activityState == .active || $0.activityState == .stale }
    }

    private nonisolated static func update(_ content: Content) async {
        for activity in Activity<SendActivityAttributes>.activities { await activity.update(content) }
    }

    private nonisolated static func end(_ content: Content?, dismissal: ActivityUIDismissalPolicy) async {
        for activity in Activity<SendActivityAttributes>.activities { await activity.end(content, dismissalPolicy: dismissal) }
    }

    /// Each update is good for three minutes; after that the activity reads "Open Noah to check".
    private static func content(_ phase: SendActivityPhase) -> Content {
        .init(state: .init(phase: phase), staleDate: phase.ended ? nil : Date().addingTimeInterval(180))
    }

    private static func postNotification(_ phase: SendActivityPhase) async {
        let locale = LegacyLocale.resolved(from: .standard)
        let content = UNMutableNotificationContent()
        content.title = phase.title(locale: locale)
        if let line = phase.line(locale: locale) { content.body = line }
        try? await UNUserNotificationCenter.current().add(.init(identifier: UUID().uuidString, content: content, trigger: nil))
    }
}
