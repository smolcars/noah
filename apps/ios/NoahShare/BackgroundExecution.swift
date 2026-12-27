import Foundation

/// Share extensions have no UIApplication or background task allowance. A dismissed sheet revokes
/// its submission budget. Calls already admitted still settle through WalletSession.
enum BackgroundExecution {
    static func checkActive() throws {
        try Task.checkCancellation()
        guard RecurringSubmissionBudget.available else { throw CancellationError() }
    }
}

enum ForegroundExecution {
    @MainActor static func checkActive() throws { try BackgroundExecution.checkActive() }
}
