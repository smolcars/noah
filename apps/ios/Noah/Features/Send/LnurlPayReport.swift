import BarkBoltFFI
import Foundation
import Synchronization

/// The payer's side of an Ark payment report (docs/lnurl_pay.md, "Report"; `apps/fixtures/lnurl-pay-report-*.json`).
enum LnurlPayReport {
    /// The method Noah reports by: the VTXOs the send created for the recipient.
    static let method = "vtxo"
    /// How long a report is worth posting: the service forgets an unmatched payment an hour after its callback.
    static let lifetime: TimeInterval = 3600
    /// The most VTXOs one report names.
    static let maximumVtxos = 64
    /// The longest answer read, as for LNURL lookups; a longer one counts as none.
    static let maximumAnswerBytes = 65536

    /// The VTXOs an arkoor send created for the recipient, from its movement's metadata (`destination_vtxos`, bark !2907), in
    /// order and without repeats. Empty when there are none to report: missing, not all strings, or more than a report takes.
    static func destinationVtxos(_ metadataJSON: String) -> [String] {
        guard let metadata = try? JSONSerialization.jsonObject(with: Data(metadataJSON.utf8)) as? [String: Any],
              let values = metadata["destination_vtxos"] as? [Any] else { return [] }
        var ids: [String] = []
        for value in values {
            guard let id = value as? String, !id.isEmpty else { return [] }
            if !ids.contains(id) { ids.append(id) }
        }
        return ids.count > maximumVtxos ? [] : ids
    }

    /// `receipt` with the VTXOs its paid Ark payment created for the recipient, read from its movement in `movements`, when
    /// the payment has a report URL. Read while the wallet that paid is open, and journaled with the receipt, so reporting
    /// never reads a wallet.
    static func withReportVtxos(_ receipt: SendReceipt, payment: SendPayment, movements: () async throws -> [Movement]) async -> SendReceipt {
        guard payment.method == "ark", payment.arkReport != nil, receipt.reportVtxoIDs == nil, let id = receipt.movementID,
              let metadata = try? await movements().first(where: { $0.id == id })?.metadataJson else { return receipt }
        let ids = destinationVtxos(metadata)
        guard !ids.isEmpty else { return receipt }
        var reported = receipt
        reported.reportVtxoIDs = ids
        return reported
    }

    static func body(_ vtxoIDs: [String]) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["vtxoIds": vtxoIDs])
    }

    /// Whether a report is worth posting again after `answer` (nil: none). Only the body counts, never the HTTP status
    /// (LUD-01): `{"status": "OK"}` and `{"status": "ERROR", ...}` settle it, anything else is no answer.
    static func retries(answer: Data?) -> Bool {
        guard let answer, let object = try? JSONSerialization.jsonObject(with: answer) as? [String: Any],
              let status = object["status"] as? String else { return true }
        return status != #"OK"# && status != #"ERROR"#
    }
}

// swiftformat:options --ifdef no-indent
#if !NOAH_SHARE
/// Reports of paid Ark payments, kept in a file until the service settles them or they expire, so one that fails is posted
/// again on a later foreground pass. A report URL is a capability: neither it nor a reported VTXO is ever logged.
actor LnurlPayReports {
    struct Pending: Codable, Equatable, Sendable {
        var url: String
        var vtxoIds: [String]
        var expires: Date
    }

    struct Dependencies: Sendable {
        /// Posts a report and returns the answer's body, at most `LnurlPayReport.maximumAnswerBytes`; nil when it's longer.
        var post: @Sendable (URL, Data) async throws -> Data?
        var read: @Sendable () throws -> [Pending]
        var write: @Sendable ([Pending]) throws -> Void
        var now: @Sendable () -> Date = { Date() }
    }

    static let shared = LnurlPayReports(.live(location: WalletDataLocation(variant: .current)))

    private let dependencies: Dependencies
    /// Held for each change to the saved reports, never across a post.
    private let storage = Mutex(())
    private var flushing = false

    init(_ dependencies: Dependencies) {
        self.dependencies = dependencies
    }

    /// A paid send's report, if it has one: saved before this returns, so Send shows the payment as sent only once Done can't
    /// discard the report with the journal, then posted in the background.
    nonisolated func report(_ payment: SendPayment, receipt: SendReceipt) {
        guard save(payment, receipt: receipt) else { return }
        Task { await flush() }
    }

    /// A paid send's report, if it has one, saved and posted at once.
    func paid(_ payment: SendPayment, receipt: SendReceipt) async {
        guard save(payment, receipt: receipt) else { return }
        await flush()
    }

    /// Saves a paid send's report, if it has one: the VTXOs journaled with its receipt. A report already saved isn't saved
    /// again. False without a report, or when it couldn't be saved.
    nonisolated func save(_ payment: SendPayment, receipt: SendReceipt) -> Bool {
        guard payment.method == "ark", let url = payment.arkReport, let vtxoIDs = receipt.reportVtxoIDs, !vtxoIDs.isEmpty else { return false }
        do {
            try storage.withLock { _ in
                var pending = try dependencies.read()
                guard !pending.contains(where: { $0.url == url }) else { return }
                pending.append(.init(url: url, vtxoIds: vtxoIDs, expires: dependencies.now().addingTimeInterval(LnurlPayReport.lifetime)))
                try dependencies.write(pending)
            }
            return true
        } catch {
            AppLog("send").w(#"Ark payment report could not be saved"#)
            return false
        }
    }

    /// Posts each pending report once. One that may still succeed stays for the next pass, until it expires.
    func flush() async {
        guard !flushing else { return }
        flushing = true
        defer { flushing = false }
        guard let pending = try? dependencies.read(), !pending.isEmpty else { return }
        var settled: [Pending] = []
        for report in pending {
            if report.expires > dependencies.now(), let url = URL(string: report.url), let body = try? LnurlPayReport.body(report.vtxoIds) {
                let answer = try? await dependencies.post(url, body)
                if LnurlPayReport.retries(answer: answer) { continue }
            }
            settled.append(report)
        }
        guard !settled.isEmpty else { return }
        // Reports saved while this pass posted stay.
        do { try storage.withLock { _ in try dependencies.write(try dependencies.read().filter { !settled.contains($0) }) } } catch {
            AppLog("send").w(#"Settled Ark payment reports could not be removed"#)
        }
    }
}

extension LnurlPayReports.Dependencies {
    static func live(location: WalletDataLocation) -> Self {
        Self(
            post: { url, body in
                var request = URLRequest(url: url, timeoutInterval: 20)
                request.httpMethod = #"POST"#
                request.setValue("application/json", forHTTPHeaderField: #"Content-Type"#)
                request.httpBody = body
                let configuration = URLSessionConfiguration.ephemeral
                configuration.timeoutIntervalForResource = 20
                let urlSession = URLSession(configuration: configuration, delegate: SendRecipientService.RefuseRedirects(), delegateQueue: nil)
                defer { urlSession.invalidateAndCancel() }
                let (bytes, _) = try await urlSession.bytes(for: request)
                var answer = Data()
                for try await byte in bytes {
                    guard answer.count < LnurlPayReport.maximumAnswerBytes else { return nil }
                    answer.append(byte)
                }
                return answer
            },
            read: {
                let file = location.directory.appending(path: "noah-lnurl-pay-reports.json")
                guard FileManager.default.fileExists(atPath: file.path) else { return [] }
                return try JSONDecoder().decode([LnurlPayReports.Pending].self, from: Data(contentsOf: file))
            },
            write: { pending in
                let file = location.directory.appending(path: "noah-lnurl-pay-reports.json")
                guard !pending.isEmpty else {
                    if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
                    return
                }
                try JSONEncoder().encode(pending).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
                var excluded = file
                var values = URLResourceValues()
                values.isExcludedFromBackup = true
                try excluded.setResourceValues(values)
            })
    }
}
#endif
