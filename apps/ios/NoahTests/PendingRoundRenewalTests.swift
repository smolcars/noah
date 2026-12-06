import BarkBoltFFI
import Foundation
@testable import Noah
import Testing

private struct PendingRoundFixtureMovement: Decodable {
    var subsystemName: String
    var status: String
    var inputVtxoIds: [String]
}

private struct PendingRoundFixtureCandidate: Decodable {
    var id: String
    var exitDepth: UInt32
}

private struct PendingRoundFixtureInput: Decodable {
    var operation: String
    var rounds: [String]
    var movements: [PendingRoundFixtureMovement]
    var due: [PendingRoundFixtureCandidate]
    var queued: [String]
    var expiring: [String]
    var maxExitDepth: UInt16?

    enum CodingKeys: String, CodingKey {
        case operation, rounds, movements, due, queued, expiring, maxExitDepth
    }

    init(from decoder: Decoder) throws {
        let values = try decoder.container(keyedBy: CodingKeys.self)
        operation = try values.decode(String.self, forKey: .operation)
        rounds = try values.decodeIfPresent([String].self, forKey: .rounds) ?? []
        movements = try values.decodeIfPresent([PendingRoundFixtureMovement].self, forKey: .movements) ?? []
        due = try values.decodeIfPresent([PendingRoundFixtureCandidate].self, forKey: .due) ?? []
        queued = try values.decodeIfPresent([String].self, forKey: .queued) ?? []
        expiring = try values.decodeIfPresent([String].self, forKey: .expiring) ?? []
        maxExitDepth = try values.decodeIfPresent(UInt16.self, forKey: .maxExitDepth)
    }
}

/// Shared pending-round renewal rules (`apps/fixtures/pending-round-renewal.json`) and
/// delegated maintenance deduplication (`PendingRoundRenewal.runDelegatedMaintenance`).
struct PendingRoundRenewalTests {
    typealias Locked = RecurringExecutorTests.Locked

    private static func roundFlowKind(_ tag: String) throws -> RoundFlowKind {
        switch tag {
        case "delegated-pending": .delegatedPending
        case "pending": .pending
        case "ongoing": .ongoing
        case "awaiting-confirmations": .awaitingConfirmations
        case "failed": .failed
        case "canceled": .canceled
        default: throw NSError(domain: "PendingRoundRenewalTests", code: 1, userInfo: [NSLocalizedDescriptionKey: tag])
        }
    }

    @Test func sharedPendingRoundRenewalFixture() throws {
        let cases = try Fixtures.load("pending-round-renewal", input: PendingRoundFixtureInput.self, expected: [String].self)
        #expect(!cases.isEmpty)
        for testCase in cases {
            switch testCase.input.operation {
            case "queued":
                let rounds = try testCase.input.rounds.map(Self.roundFlowKind)
                let movements = testCase.input.movements.map {
                    PendingRoundRenewal.MovementInput(
                        subsystemName: $0.subsystemName, status: $0.status, inputVtxoIds: $0.inputVtxoIds)
                }
                let actual = PendingRoundRenewal.queuedVtxoIDs(rounds: rounds, movements: movements).sorted()
                #expect(actual == testCase.expected, "\(testCase.name)")
            case "maintenance":
                let due = testCase.input.due.map {
                    PendingRoundRenewal.RefreshCandidate(id: $0.id, exitDepth: $0.exitDepth)
                }
                let actual = PendingRoundRenewal.uncoveredRefreshIDs(
                    due: due, queued: Set(testCase.input.queued),
                    expiring: Set(testCase.input.expiring), maxExitDepth: testCase.input.maxExitDepth).sorted()
                #expect(actual == testCase.expected, "\(testCase.name)")
            default:
                Issue.record("Unknown operation \(testCase.input.operation) in \(testCase.name)")
            }
        }
    }

    private struct FakeWallet {
        var rounds: [RoundFlowKind] = []
        var movements: [PendingRoundRenewal.MovementInput] = []
        var due: [PendingRoundRenewal.RefreshCandidate] = []
        var expiring: Set<String> = []
        var maxExitDepth: UInt16? = 5
        var onSync: (@Sendable (Locked<Self>) -> Void)?
        var progressError: (any Error)?
    }

    private static func access(_ wallet: Locked<FakeWallet>, calls: Locked<[String]>) -> PendingRoundRenewal.MaintenanceAccess {
        .init(
            pendingRoundStates: { wallet.withLock(\.rounds) },
            history: { wallet.withLock(\.movements) },
            sync: {
                calls.withLock { $0.append("sync") }
                let hook = wallet.withLock(\.onSync)
                hook?(wallet)
            },
            progressPendingRounds: {
                calls.withLock { $0.append("progress") }
                if let error = wallet.withLock(\.progressError) { throw error }
            },
            vtxosToRefresh: { wallet.withLock(\.due) },
            expiringVtxoIDs: { wallet.withLock(\.expiring) },
            maxExitDepth: { wallet.withLock(\.maxExitDepth) },
            refreshVtxosDelegated: { ids in calls.withLock { $0.append("refresh:\(ids.sorted().joined(separator: ","))") } },
            maintenanceDelegated: { calls.withLock { $0.append("maintenanceDelegated") } })
    }

    @Test func noActivePendingRoundRunsFullBarkMaintenanceDirectly() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet())
        try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        #expect(calls.withLock { $0 } == ["maintenanceDelegated"])
    }

    @Test func alreadyQueuedVtxosAreNotResubmittedOnReentry() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "a", exitDepth: 1), .init(id: "b", exitDepth: 1)],
            expiring: ["a"]))
        try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        #expect(calls.withLock { $0 } == ["sync", "progress"])
    }

    @Test func newlyExpiringVtxoRefreshesWithoutTouchingAlreadyQueuedInput() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "a", exitDepth: 1), .init(id: "b", exitDepth: 1), .init(id: "c", exitDepth: 1)],
            expiring: ["a", "c"]))
        try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        #expect(calls.withLock { $0 } == ["sync", "progress", "refresh:b,c"])
    }

    @Test func failedPendingRoundClearedBySyncFallsBackToFullMaintenance() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "a", exitDepth: 1)],
            expiring: ["a"],
            onSync: { state in
                state.withLock {
                    $0.rounds = []
                    $0.movements = [.init(subsystemName: "bark.round", status: "failed", inputVtxoIds: ["a"])]
                }
            }))
        try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        #expect(calls.withLock { $0 } == ["sync", "progress", "maintenanceDelegated"])
    }

    @Test func confirmedPendingRoundClearedBySyncWithNothingDueSkipsSecondMaintenance() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "a", exitDepth: 1)],
            expiring: ["a"],
            onSync: { state in
                state.withLock {
                    $0.rounds = []
                    $0.movements = [.init(subsystemName: "bark.round", status: "successful", inputVtxoIds: ["a"])]
                    $0.due = []
                    $0.expiring = []
                }
            }))
        try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        #expect(calls.withLock { $0 } == ["sync", "progress"])
    }

    @Test func progressErrorStillAttemptsUncoveredRefreshAndRethrows() async throws {
        struct Boom: Error {}
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "a", exitDepth: 1), .init(id: "c", exitDepth: 1)],
            expiring: ["a", "c"],
            progressError: Boom()))
        await #expect(throws: Boom.self) {
            try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        }
        #expect(calls.withLock { $0 } == ["sync", "progress", "refresh:c"])
    }

    @Test func progressCancellationPropagatesImmediately() async throws {
        let calls = Locked<[String]>([])
        let wallet = Locked(FakeWallet(
            rounds: [.delegatedPending],
            movements: [.init(subsystemName: "bark.round", status: "pending", inputVtxoIds: ["a"])],
            due: [.init(id: "c", exitDepth: 1)],
            expiring: ["c"],
            progressError: CancellationError()))
        await #expect(throws: CancellationError.self) {
            try await PendingRoundRenewal.runDelegatedMaintenance(Self.access(wallet, calls: calls))
        }
        #expect(calls.withLock { $0 } == ["sync", "progress"])
    }
}
