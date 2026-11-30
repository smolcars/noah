import Foundation
@testable import Noah
import Testing

/// The payer's side of Ark payment reports (docs/lnurl_pay.md, "Report").
@MainActor struct LnurlPayReportTests {
    struct VtxosInput: Decodable { let metadata: String }
    struct VtxosExpected: Decodable { let vtxoIds: [String] }
    struct StatusInput: Decodable { let status: Int? }
    struct StatusExpected: Decodable { let retry: Bool }

    @Test func destinationVtxosFixture() throws {
        let cases = try Fixtures.load("lnurl-pay-report-vtxos", input: VtxosInput.self, expected: VtxosExpected.self)
        #expect(cases.count == 11)
        for fixture in cases {
            #expect(LnurlPayReport.destinationVtxos(fixture.input.metadata) == fixture.expected.vtxoIds, "\(fixture.name)")
        }
    }

    @Test func statusFixture() throws {
        let cases = try Fixtures.load("lnurl-pay-report-status", input: StatusInput.self, expected: StatusExpected.self)
        #expect(cases.count == 10)
        for fixture in cases {
            #expect(LnurlPayReport.retries(status: fixture.input.status) == fixture.expected.retry, "\(fixture.name)")
        }
    }

    /// Reports kept in memory, a service answering with `answers` in turn (nil: no answer), and a clock.
    final class Service: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: [LnurlPayReports.Pending] = []
        private var posts: [(url: URL, vtxoIds: [String])] = []
        private var answers: [Int?]
        private var clock = Date(timeIntervalSince1970: 1_000_000)
        private let movementMetadata: String

        init(answers: [Int?], metadata: String = #"{"destination_vtxos":["a:0","b:1"]}"#) {
            self.answers = answers
            movementMetadata = metadata
        }

        var reports: LnurlPayReports {
            LnurlPayReports(.init(
                metadata: { [self] id in id == 7 ? movementMetadata : nil },
                post: { [self] url, body in try answer(url, body) },
                read: { [self] in locked { stored } },
                write: { [self] pending in locked { stored = pending } },
                now: { [self] in locked { clock } }))
        }

        var pending: [LnurlPayReports.Pending] { locked { stored } }
        var posted: [(url: URL, vtxoIds: [String])] { locked { posts } }
        func advance(_ seconds: TimeInterval) { locked { clock += seconds } }

        private func locked<T>(_ body: () throws -> T) rethrows -> T {
            lock.lock()
            defer { lock.unlock() }
            return try body()
        }

        private func answer(_ url: URL, _ body: Data) throws -> Int {
            try locked {
                posts.append((url, try JSONDecoder().decode([String: [String]].self, from: body)["vtxoIds"] ?? []))
                guard !answers.isEmpty, let status = answers.removeFirst() else { throw URLError(.timedOut) }
                return status
            }
        }
    }

    static let report = "https://example.com/v0/lnurlp/report/token"
    static func payment(method: String = "ark", report: String? = Self.report) -> SendPayment {
        var payment = SendPayment(destination: "tark-recipient", method: method, amount: 1000)
        payment.arkReport = report
        return payment
    }
    static let receipt = SendReceipt(amount: 1000, movementID: 7, proof: .submitReturnedArkSuccess)

    @Test func paidReportPostsTheDestinationVtxos() async {
        let service = Service(answers: [200])
        await service.reports.paid(Self.payment(), receipt: Self.receipt)
        #expect(service.posted.map(\.url.absoluteString) == [Self.report])
        #expect(service.posted.map(\.vtxoIds) == [["a:0", "b:1"]])
        #expect(service.pending.isEmpty)
    }

    @Test func failedReportIsPostedAgainUntilTheServiceSettlesIt() async {
        let service = Service(answers: [503, nil, 409])
        let reports = service.reports
        await reports.paid(Self.payment(), receipt: Self.receipt)
        #expect(service.pending.count == 1)
        await reports.flush()
        #expect(service.pending.count == 1)
        await reports.flush()
        #expect(service.pending.isEmpty && service.posted.count == 3)
        await reports.flush()
        #expect(service.posted.count == 3)
    }

    @Test func expiredReportIsDroppedUnposted() async {
        let service = Service(answers: [503])
        let reports = service.reports
        await reports.paid(Self.payment(), receipt: Self.receipt)
        service.advance(LnurlPayReport.lifetime)
        await reports.flush()
        #expect(service.pending.isEmpty && service.posted.count == 1)
    }

    @Test func reportIsSavedOnce() async {
        let service = Service(answers: [503, 503])
        let reports = service.reports
        await reports.paid(Self.payment(), receipt: Self.receipt)
        await reports.paid(Self.payment(), receipt: Self.receipt)
        #expect(service.pending.count == 1 && service.posted.count == 2)
    }

    /// Nothing is saved or posted without an Ark payment, its report URL and destination VTXOs from its own movement.
    @Test func onlyAnArkPaymentWithAReportAndItsVtxosIsReported() async {
        var unknown = Self.receipt
        unknown.movementID = 8
        for (service, payment, receipt) in [
            (Service(answers: [200]), Self.payment(method: "lnurl"), Self.receipt),
            (Service(answers: [200]), Self.payment(report: nil), Self.receipt),
            (Service(answers: [200]), Self.payment(), unknown),
            (Service(answers: [200], metadata: #"{"noah":{}}"#), Self.payment(), Self.receipt),
        ] {
            await service.reports.paid(payment, receipt: receipt)
            #expect(service.pending.isEmpty && service.posted.isEmpty)
        }
    }

    /// A `bark` payment option's callback, answering with `answer`.
    actor Callback {
        let answer: Data
        var urls: [URL] = []
        init(_ answer: [String: String]) throws {
            self.answer = try JSONSerialization.data(withJSONObject: answer)
        }
        func fetch(_ request: URLRequest) throws -> (Data, URLResponse) {
            let url = try #require(request.url)
            urls.append(url)
            return try (answer, #require(HTTPURLResponse(url: url, statusCode: 200, httpVersion: nil, headerFields: nil)))
        }
    }

    /// The callback's query and the destination, for an option taking `reportMethod` that answers with `report`.
    static func destination(reportMethod: String?, report: String) async throws -> (params: [String: String], destination: SendArkDestination) {
        var route = SendRecipientRoute(destination: "alice@example.com", minMsat: 1000, maxMsat: 10_000_000, commentAllowed: 100,
                                       callback: URL(string: "https://example.com/callback?token=keep"),
                                       payerData: ["name": .init(mandatory: false)])
        route.arkOption = .init(id: "second", minMsat: 1000, maxMsat: 10_000_000, reportMethod: reportMethod)
        let callback = try Callback(["paymentOption": "second", "paymentDestination": "tark-ours", "report": report])
        let destination = try await SendRecipientService.arkDestination(
            .option("second"), route: route, sats: 330, comment: "Lunch", payerData: ["name": "Ada", "identifier": "ada@noahwallet.io"],
            session: WalletSession(variant: .regtest), fetch: { try await callback.fetch($0) }, validate: { $0 == "tark-ours" })
        let url = try #require(await callback.urls.last)
        return try (LnurlPayerDataTests.formDecoded(url), destination)
    }

    /// An option that takes a report gets `reportMethod`, the note and the payer data asked for, and its report URL comes back.
    @Test func reportingOptionCallbackCarriesTheNoteAndReturnsTheReport() async throws {
        let reported = try await Self.destination(reportMethod: "vtxo", report: Self.report)
        var params = reported.params
        #expect(params.removeValue(forKey: "payerdata") == #"{"name":"Ada"}"#)
        #expect(params == ["token": "keep", "amount": "330000", "comment": "Lunch", "paymentOption": "second", "reportMethod": "vtxo"])
        #expect(reported.destination == .init(address: "tark-ours", report: Self.report))
        // A report URL Noah wouldn't call back counts as none.
        #expect(try await Self.destination(reportMethod: "vtxo", report: "http://example.com/report").destination.report == nil)
    }

    /// Any other option gets neither the note nor the payer data, and a report it returns is ignored.
    @Test func otherOptionsGetNoNoteAndNoReport() async throws {
        for method in [nil, "tx"] {
            let (params, destination) = try await Self.destination(reportMethod: method, report: Self.report)
            #expect(params == ["token": "keep", "amount": "330000", "paymentOption": "second"])
            #expect(destination == .init(address: "tark-ours"))
        }
    }
}
