import Foundation

/// The payer's side of an Ark payment report (docs/lnurl_pay.md, "Report"; `apps/fixtures/lnurl-pay-report-*.json`).
enum LnurlPayReport {
    /// The method Noah reports by: the VTXOs the send created for the recipient.
    static let method = "vtxo"
    /// How long a report is worth posting: the service forgets an unmatched payment an hour after its callback.
    static let lifetime: TimeInterval = 3600
    /// The most VTXOs one report names.
    static let maximumVtxos = 64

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

    static func body(_ vtxoIDs: [String]) throws -> Data {
        try JSONSerialization.data(withJSONObject: ["vtxoIds": vtxoIDs])
    }

    /// Whether a report is worth posting again after `status` (nil: no answer): after a timeout, a rate limit or a server
    /// error. Any other answer settles it: accepted, unknown (404), reported otherwise (409), or one it will never take.
    static func retries(status: Int?) -> Bool {
        guard let status else { return true }
        return status == 408 || status == 429 || status >= 500
    }
}

/// Reports of paid Ark payments, kept in a file until the service settles them or they expire, so one that fails is posted
/// again on a later foreground pass. A report URL is a capability: neither it nor a reported VTXO is ever logged.
actor LnurlPayReports {
    struct Pending: Codable, Equatable, Sendable {
        var url: String
        var vtxoIds: [String]
        var expires: Date
    }

    struct Dependencies: Sendable {
        /// A movement's metadata JSON; nil when bark has no movement with that ID.
        var metadata: @Sendable (_ movementID: UInt32) async throws -> String?
        /// Posts a report and returns the answer's HTTP status.
        var post: @Sendable (URL, Data) async throws -> Int
        var read: @Sendable () throws -> [Pending]
        var write: @Sendable ([Pending]) throws -> Void
        var now: @Sendable () -> Date = { Date() }
    }

    static let shared = LnurlPayReports(.live(session: .shared, location: WalletDataLocation(variant: .current)))

    private let dependencies: Dependencies
    private var flushing = false

    init(_ dependencies: Dependencies) {
        self.dependencies = dependencies
    }

    /// A paid send's report, if it has one: the VTXOs its movement says it created for the recipient, posted at once.
    func paid(_ payment: SendPayment, receipt: SendReceipt) async {
        guard payment.method == "ark", let url = payment.arkReport, let movementID = receipt.movementID else { return }
        do {
            let vtxoIDs = try await dependencies.metadata(movementID).map(LnurlPayReport.destinationVtxos) ?? []
            guard !vtxoIDs.isEmpty else {
                AppLog("send").w(#"Ark payment has no destination VTXOs to report"#)
                return
            }
            var pending = try dependencies.read()
            if !pending.contains(where: { $0.url == url }) {
                pending.append(.init(url: url, vtxoIds: vtxoIDs, expires: dependencies.now().addingTimeInterval(LnurlPayReport.lifetime)))
                try dependencies.write(pending)
            }
        } catch {
            AppLog("send").w(#"Ark payment report could not be saved"#)
            return
        }
        await flush()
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
                let status = try? await dependencies.post(url, body)
                if LnurlPayReport.retries(status: status) { continue }
            }
            settled.append(report)
        }
        guard !settled.isEmpty else { return }
        // Reports saved while this pass posted stay.
        do { try dependencies.write(try dependencies.read().filter { !settled.contains($0) }) } catch {
            AppLog("send").w(#"Settled Ark payment reports could not be removed"#)
        }
    }
}

extension LnurlPayReports.Dependencies {
    static func live(session: WalletSession, location: WalletDataLocation) -> Self {
        let file = location.directory.appending(path: "noah-lnurl-pay-reports.json")
        return Self(
            metadata: { id in try await session.movements().first { $0.id == id }?.metadataJson },
            post: { url, body in
                var request = URLRequest(url: url, timeoutInterval: 20)
                request.httpMethod = #"POST"#
                request.setValue("application/json", forHTTPHeaderField: #"Content-Type"#)
                request.httpBody = body
                let configuration = URLSessionConfiguration.ephemeral
                configuration.timeoutIntervalForResource = 20
                let urlSession = URLSession(configuration: configuration, delegate: SendRecipientService.RefuseRedirects(), delegateQueue: nil)
                defer { urlSession.invalidateAndCancel() }
                let (_, response) = try await urlSession.data(for: request)
                return (response as? HTTPURLResponse)?.statusCode ?? 0
            },
            read: {
                guard FileManager.default.fileExists(atPath: file.path) else { return [] }
                return try JSONDecoder().decode([LnurlPayReports.Pending].self, from: Data(contentsOf: file))
            },
            write: { pending in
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
