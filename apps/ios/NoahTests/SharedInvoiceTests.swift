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
