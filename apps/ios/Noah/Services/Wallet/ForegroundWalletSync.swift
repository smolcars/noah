import Foundation

/// Foreground reentry and minute ticks share admission before either outer gate can wait.
actor ForegroundWalletSync {
    private var running = false
    private var waiters: [UUID: CheckedContinuation<Void, Error>] = [:]
    var waitingCount: Int { waiters.count }
    private let configuration: WalletMutationGate
    private let mutation: WalletMutationGate

    init(configuration: WalletMutationGate = AppServices.configurationAccess, mutation: WalletMutationGate = .shared) {
        self.configuration = configuration
        self.mutation = mutation
    }

    /// Runs `operation` under both outer gates. Non-entering ticks drop when a pass is already running; foreground
    /// re-entries (`waitIfRunning: true`) wait for it so their maintenance runs under their own live budget.
    @discardableResult
    func run<T: Sendable>(
        waitIfRunning: Bool = false,
        admit: @Sendable () async throws -> Void = {},
        canClaim: @Sendable () throws -> Void = {},
        stillNeeded: @Sendable () async -> Bool = { true },
        _ operation: @escaping @Sendable () async throws -> T) async throws -> T? {
        var waited = false
        while true {
            while running {
                guard waitIfRunning else { return nil }
                waited = true
                try await waitForIdle()
            }
            if waited {
                try await admit()
                guard await stillNeeded() else { return nil }
                try canClaim()
                if running { continue }
            }
            break
        }
        running = true
        defer {
            running = false
            wakeWaiters()
        }
        return try await configuration.withLock {
            try await self.mutation.withLock(operation)
        }
    }

    private func waitForIdle() async throws {
        try Task.checkCancellation()
        guard running else { return }
        let id = UUID()
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard running else {
                    continuation.resume()
                    return
                }
                if Task.isCancelled {
                    continuation.resume(throwing: CancellationError())
                    return
                }
                waiters[id] = continuation
            }
        } onCancel: {
            Task { await self.cancelWaiter(id) }
        }
    }

    private func cancelWaiter(_ id: UUID) {
        waiters.removeValue(forKey: id)?.resume(throwing: CancellationError())
    }

    private func wakeWaiters() {
        let pending = waiters.values
        waiters.removeAll()
        for waiter in pending { waiter.resume() }
    }
}
