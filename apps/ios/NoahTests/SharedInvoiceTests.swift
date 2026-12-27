import Foundation
@testable import Noah
import Testing

struct SharedInvoiceTests {
    private struct Expected: Decodable {}
    private func fixture(_ prefix: String) throws -> String {
        let fixtures = try Fixtures.load("send-utils", input: SendFixtureTests.ParseInput.self, expected: Expected.self)
        return try #require(fixtures.first { $0.input.destination.hasPrefix(prefix) }?.input.destination)
    }

    @Test func sameInvoiceInDifferentQRFormats() throws {
        let bolt = try fixture("lnbc15u1")
        let invoice = try #require(PaymentEncoding.invoice(bolt))
        for input in [bolt, "LIGHTNING:\(bolt.uppercased())", "bitcoin:?amount=0.000015&lightning=\(bolt)"] {
            let shared = try SharedInvoice(input, network: "mainnet", now: invoice.expires.addingTimeInterval(-1))
            #expect(shared.payment.destination == bolt)
            #expect(shared.payment.amount == 1500)
            #expect(shared.hash == invoice.hash)
        }
        #expect(throws: SharedInvoice.Failure.expired) {
            try SharedInvoice(bolt, network: "mainnet", now: invoice.expires)
        }
        #expect(throws: SharedInvoice.Failure.unsupported) {
            try SharedInvoice(bolt, network: "regtest", now: .distantPast)
        }
    }

    @MainActor @Test func revocationAtTheLastCheckDoesNotLeaveAnUncertainSend() async throws {
        let invoice = try SharedInvoice(fixture("lnbc15u1"), network: "mainnet", now: .distantPast)
        let storage = SendPaymentTests.Storage()
        let budget = RecurringSubmissionBudget()
        let controller = SendPaymentController(dependencies: .init(
            prepare: { _, _ in .init(movementIDs: []) },
            pay: { _, _, _ in throw SendFailure.unresolved },
            reconcile: { _ in .uncertain }, read: { storage.attempt }, write: { try storage.write($0) },
            guardedPay: { _, _, _, check in
                budget.revoke()
                try check()
                Issue.record("Revocation must prevent the SDK call")
                throw SendFailure.unresolved
            }))
        await controller.submitAndWait(invoice.payment, quote: .init(amount: 1500, fee: 83, total: 1583), recurringKey: nil) {
            try invoice.checkApproval(budget: budget, deadline: .now + .seconds(60), now: .distantPast)
        }
        #expect(controller.state == .failed)
        #expect(storage.attempt?.failed == true)
        controller.acknowledge()
        #expect(storage.attempt == nil)
    }

    @Test func requiresOneUnambiguousWholeSatoshiAmount() throws {
        let bolt = try fixture("lnbc15u1")
        for input in [try fixture("lnbc1p"), try fixture("lnbc15n1"),
                      "bitcoin:?amount=0&lightning=\(bolt)",
                      "bitcoin:?amount=0.01&lightning=\(bolt)", "bitcoin:?lightning=\(bolt)&LIGHTNING=\(bolt)",
                      "bitcoin:?req-unknown=x&lightning=\(bolt)", "https://example.org/checkout"] {
            #expect(throws: SharedInvoice.Failure.unsupported) {
                try SharedInvoice(input, network: "mainnet", now: .distantPast)
            }
        }
    }
}
