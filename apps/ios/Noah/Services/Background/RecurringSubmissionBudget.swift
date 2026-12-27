import Foundation

/// Inherited by independent executor/Send tasks; revocation forbids submission, not settlement.
final class RecurringSubmissionBudget: @unchecked Sendable {
    @TaskLocal static var current: RecurringSubmissionBudget?
    static var available: Bool { current?.isAvailable ?? true }
    private let lock = NSLock()
    private var revoked = false
    private var isAvailable: Bool { lock.withLock { !revoked } }
    func revoke() { lock.withLock { revoked = true } }
}
