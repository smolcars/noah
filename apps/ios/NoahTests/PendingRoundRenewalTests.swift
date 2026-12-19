import BarkBoltFFI
import Foundation
@testable import Noah
import Testing

private struct PendingRoundFixtureRound: Decodable {
    var state: String
    var inputVtxoIds: [String]
    var scheduledHeight: UInt32?
}

private struct PendingRoundFixtureInput: Decodable {
    var tip: UInt32?
    var freeze: UInt32
    var rounds: [PendingRoundFixtureRound]
}

/// Shared pending-round renewal rules (`apps/fixtures/pending-round-renewal.json`).
struct PendingRoundRenewalTests {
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
            let rounds = try testCase.input.rounds.map {
                PendingRoundRenewal.RoundInput(
                    state: try Self.roundFlowKind($0.state), inputVtxoIds: $0.inputVtxoIds, scheduledHeight: $0.scheduledHeight)
            }
            let actual = PendingRoundRenewal.queuedVtxoIDs(rounds: rounds, tip: testCase.input.tip, freeze: testCase.input.freeze)
            #expect(actual.sorted() == testCase.expected, "\(testCase.name)")
        }
    }
}
