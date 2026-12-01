import BarkBoltFFI
import Foundation
@testable import Noah
import Testing

/// The payer's side of Ark payment reports (docs/lnurl_pay.md, "Report").
@MainActor struct LnurlPayReportTests {
    struct VtxosInput: Decodable { let metadata: String }
    struct VtxosExpected: Decodable { let vtxoIds: [String] }
    struct AnswerInput: Decodable { let body: String? }
    struct AnswerExpected: Decodable { let retry: Bool }

    @Test func destinationVtxosFixture() throws {
        let cases = try Fixtures.load("lnurl-pay-report-vtxos", input: VtxosInput.self, expected: VtxosExpected.self)
        #expect(cases.count == 11)
        for fixture in cases {
            #expect(LnurlPayReport.destinationVtxos(fixture.input.metadata) == fixture.expected.vtxoIds, "\(fixture.name)")
        }
    }

    @Test func answerFixture() throws {
        let cases = try Fixtures.load("lnurl-pay-report-answer", input: AnswerInput.self, expected: AnswerExpected.self)
        #expect(cases.count == 12)
        for fixture in cases {
            #expect(LnurlPayReport.retries(answer: fixture.input.body.map { Data($0.utf8) }) == fixture.expected.retry, "\(fixture.name)")
        }
    }

    /// Reports kept in memory, a service answering with `answers` in turn (nil: no answer), and a clock.
    final class Service: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: [LnurlPayReports.Pending] = []
        private var posts: [(url: URL, vtxoIds: [String])] = []
        private var answers: [String?]
        private var clock = Date(timeIntervalSince1970: 1_000_000)

        init(answers: [String?]) {
            self.answers = answers
        }

        var reports: LnurlPayReports {
            LnurlPayReports(.init(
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

        private func answer(_ url: URL, _ body: Data) throws -> Data? {
            try locked {
                posts.append((url, try JSONDecoder().decode([String: [String]].self, from: body)["vtxoIds"] ?? []))
                guard !answers.isEmpty, let answer = answers.removeFirst() else { throw URLError(.timedOut) }
                return Data(answer.utf8)
            }
        }
    }

    static let report = "https://example.com/v0/lnurlp/report/token"
    static let accepted = #"{"status":"OK"}"#
    static let refused = #"{"status":"ERROR","reason":"Unknown or expired report"}"#
    static func payment(method: String = "ark", report: String? = Self.report) -> SendPayment {
        var payment = SendPayment(destination: "tark-recipient", method: method, amount: 1000)
        payment.arkReport = report
        return payment
    }
    static let receipt: SendReceipt = {
        var receipt = SendReceipt(amount: 1000, movementID: 7, proof: .submitReturnedArkSuccess)
        receipt.reportVtxoIDs = ["a:0", "b:1"]
        return receipt
    }()

    @Test func paidReportPostsTheJournaledVtxos() async {
        let service = Service(answers: [Self.accepted])
        await service.reports.paid(Self.payment(), receipt: Self.receipt)
        #expect(service.posted.map(\.url.absoluteString) == [Self.report])
        #expect(service.posted.map(\.vtxoIds) == [["a:0", "b:1"]])
        #expect(service.pending.isEmpty)
    }

    /// Send shows a paid payment once `report` returns, and Done then discards the journal: the report is saved by then,
    /// whatever its post does.
    @Test func reportIsSavedBeforeItIsPosted() {
        let service = Service(answers: [nil])
        service.reports.report(Self.payment(), receipt: Self.receipt)
        #expect(service.pending.map(\.vtxoIds) == [["a:0", "b:1"]])
    }

    /// Only the body settles a report (LUD-01): no answer and a body that isn't one keep it for the next pass.
    @Test func failedReportIsPostedAgainUntilTheServiceAnswers() async {
        let service = Service(answers: ["<html>502 Bad Gateway</html>", nil, Self.refused])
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
        let service = Service(answers: ["Too Many Requests"])
        let reports = service.reports
        await reports.paid(Self.payment(), receipt: Self.receipt)
        service.advance(LnurlPayReport.lifetime)
        await reports.flush()
        #expect(service.pending.isEmpty && service.posted.count == 1)
    }

    /// Restoring a paid attempt saves its report again: a report already saved isn't saved twice.
    @Test func reportIsSavedOnce() async {
        let service = Service(answers: [nil, nil])
        let reports = service.reports
        await reports.paid(Self.payment(), receipt: Self.receipt)
        await reports.paid(Self.payment(), receipt: Self.receipt)
        #expect(service.pending.count == 1 && service.posted.count == 2)
    }

    /// Nothing is saved or posted without an Ark payment, its report URL and the VTXOs journaled with its receipt.
    @Test func onlyAnArkPaymentWithAReportAndItsVtxosIsReported() async {
        var unread = Self.receipt
        unread.reportVtxoIDs = nil
        for (payment, receipt) in [(Self.payment(method: "lnurl"), Self.receipt), (Self.payment(report: nil), Self.receipt), (Self.payment(), unread)] {
            let service = Service(answers: [Self.accepted])
            await service.reports.paid(payment, receipt: receipt)
            #expect(service.pending.isEmpty && service.posted.isEmpty)
        }
    }

    private nonisolated static func movement(_ id: UInt32, metadata: String) -> Movement {
        Movement(id: id, status: "successful", subsystemName: "bark.arkoor", subsystemKind: "send", metadataJson: metadata,
                 intendedBalanceSats: -1000, effectiveBalanceSats: -1000, offchainFeeSats: 0,
                 sentToAddresses: [], receivedOnAddresses: [],
                 inputVtxoIds: [], outputVtxoIds: [], exitedVtxoIds: [],
                 createdAt: "2026-11-30T09:12:00Z", updatedAt: "2026-11-30T09:12:00Z", completedAt: nil,
                 paymentHash: nil, lightningInvoice: nil, lightningOffer: nil)
    }

    private nonisolated static func movements() -> [Movement] {
        [movement(6, metadata: #"{"destination_vtxos":["x:0"]}"#), movement(7, metadata: #"{"destination_vtxos":["a:0","b:1"]}"#)]
    }

    private nonisolated static func noMovements() -> [Movement] { [] }

    /// The VTXOs come from the paid payment's own movement, and only for a payment with a report URL.
    @Test func receiptJournalsTheVtxosOfItsOwnMovement() async {
        var paid = Self.receipt
        paid.reportVtxoIDs = nil
        #expect(await LnurlPayReport.withReportVtxos(paid, payment: Self.payment(), movements: Self.movements).reportVtxoIDs == ["a:0", "b:1"])
        #expect(await LnurlPayReport.withReportVtxos(paid, payment: Self.payment(report: nil), movements: Self.movements).reportVtxoIDs == nil)
        #expect(await LnurlPayReport.withReportVtxos(paid, payment: Self.payment(), movements: Self.noMovements).reportVtxoIDs == nil)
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

    /// A reply that doesn't name the option asked for (lnurl/luds#303) isn't paid, even with an address the wallet accepts.
    @Test func aReplyForAnotherOptionIsRefused() async throws {
        var route = SendRecipientRoute(destination: "alice@example.com", minMsat: 1000, maxMsat: 10_000_000, commentAllowed: 0,
                                       callback: URL(string: "https://example.com/callback"))
        route.arkOption = .init(id: "second", minMsat: 1000, maxMsat: 10_000_000)
        for answer in [["paymentDestination": "tark-ours"], ["paymentOption": "lightning", "paymentDestination": "tark-ours"]] {
            let callback = try Callback(answer)
            await #expect(throws: (any Error).self) {
                _ = try await SendRecipientService.arkDestination(
                    .option("second"), route: route, sats: 330, session: WalletSession(variant: .regtest),
                    fetch: { try await callback.fetch($0) }, validate: { $0 == "tark-ours" })
            }
        }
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
