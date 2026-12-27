import Foundation

struct SendRecipientRoute: Sendable {
    var destination: String
    var minMsat: UInt64
    var maxMsat: UInt64
    var commentAllowed: Int
    var arkAddress: String?
    var callback: URL?
    var metadata: String?
    var payerData: LnurlPayerData.Requirements = [:]
    /// The `bark` payment option, when the service offers one (lnurl/luds#303).
    var arkOption: SendArkOption?

    /// The whole satoshis it accepts (Noah never pays a fraction of one), or nil when none fits between its limits.
    var acceptedSats: ClosedRange<UInt64>? {
        let low = max(1, minMsat / 1000 + (minMsat.isMultiple(of: 1000) ? 0 : 1)), high = maxMsat / 1000
        return low <= high ? low...high : nil
    }

    /// The limits Amount shows: a minimum above 1 sat, and a maximum below `available` (Amount already stops more than
    /// that). Neither for a fixed amount, which Amount shows as set by the request.
    func shownLimits(available: UInt64) -> (min: UInt64?, max: UInt64?) {
        guard let accepted = acceptedSats, accepted.lowerBound < accepted.upperBound else { return (nil, nil) }
        return (minMsat > 1000 ? accepted.lowerBound : nil, accepted.upperBound < available ? accepted.upperBound : nil)
    }

    /// How Ark pays `sats` here (0: any amount): through the payment option while the amount fits it, else to the address
    /// discovery returned. Nil when neither can.
    func arkRail(sats: UInt64) -> SendArkRail? {
        if let option = arkOption {
            let (msat, overflow) = sats.multipliedReportingOverflow(by: 1000)
            if sats == 0 || (!overflow && msat >= option.minMsat && msat <= option.maxMsat) { return .option(option.id) }
        }
        return arkAddress.map(SendArkRail.address)
    }

    /// Whether Ark pays `sats` here through an option that takes a `vtxo` report, which carries the comment and payer data
    /// to the recipient (docs/lnurl_pay.md, "Report").
    func arkReports(sats: UInt64) -> Bool {
        guard case .option = arkRail(sats: sats) else { return false }
        return arkOption?.reportMethod == LnurlPayReport.method
    }

    /// How Ark pays `sats` with `comment`, sharing `payerData`: an option that reports the payment carries both to the
    /// recipient. Otherwise a note never goes over Ark, and neither does payer data through the option, which can't tie the
    /// payment to its callback; Lightning then carries them. Nil when Ark can't. The address discovery returned still takes a
    /// payment without its payer data (a known limit).
    func arkRail(sats: UInt64, comment: String, payerData: [String: String]) -> SendArkRail? {
        guard let rail = arkRail(sats: sats) else { return nil }
        if arkReports(sats: sats) { return rail }
        guard comment.isEmpty else { return nil }
        if case .option = rail, !payerData.isEmpty { return nil }
        return rail
    }
}

/// Where a Lightning address is paid over Ark: the address, and the report URL when the option takes a report. The URL is a
/// capability: it, and what is reported to it, are never logged.
struct SendArkDestination: Equatable, Sendable {
    var address: String
    var report: String?
}

/// How a Lightning address is paid over Ark.
enum SendArkRail: Equatable, Sendable {
    /// Through a `bark` payment option: its callback returns the address.
    case option(String)
    /// To the address discovery returned for `ark=`, Noah's older contract.
    case address(String)
}

/// The `bark` payment option Noah pays through (lnurl/luds#303, `apps/fixtures/lnurl-pay-options.json`), with the amount range
/// it allows and the report method it takes, if any.
struct SendArkOption: Equatable, Sendable {
    var id: String
    var minMsat: UInt64
    var maxMsat: UInt64
    var reportMethod: String?

    /// A pay request's `paymentOptions`; anything but an array counts as none.
    struct Advertised: Decodable, Sendable {
        let entries: [SendPaymentOptionEntry]

        init(from decoder: any Decoder) {
            entries = (try? decoder.singleValueContainer().decode([SendPaymentOptionEntry].self)) ?? []
        }
    }

    /// The first usable `bark` entry, its own range narrowing the pay request's; nil when there is none. An entry naming an
    /// `operator` (Noah's extension, proposed on lnurl/luds#303) must name `serverKey`, the wallet's own Ark server.
    static func first(_ advertised: Advertised?, minMsat: UInt64, maxMsat: UInt64, serverKey: String? = nil) -> Self? {
        for entry in advertised?.entries ?? [] where entry.usable && entry.type == "bark" {
            guard let id = entry.id, !id.isEmpty else { continue }
            if let operatorKey = entry.operatorKey, operatorKey.lowercased() != serverKey?.lowercased() { continue }
            let low = max(minMsat, entry.minMsat ?? minMsat)
            let high = min(maxMsat, entry.maxMsat ?? maxMsat)
            guard low <= high else { continue }
            return .init(id: id, minMsat: low, maxMsat: high, reportMethod: entry.reportMethod)
        }
        return nil
    }
}

/// One `paymentOptions` entry; `usable` is false when it isn't an object or a field it has is malformed.
struct SendPaymentOptionEntry: Decodable, Sendable {
    var id: String?
    var type: String?
    var minMsat: UInt64?
    var maxMsat: UInt64?
    /// The Ark server's public key the entry names, if any.
    var operatorKey: String?
    /// How the payer reports its payment (docs/lnurl_pay.md, "Report"); anything but a string counts as none.
    var reportMethod: String?
    var usable = true

    init(from decoder: any Decoder) {
        guard let container = try? decoder.container(keyedBy: CodingKeys.self) else {
            usable = false
            return
        }
        id = try? container.decode(String.self, forKey: .id)
        type = try? container.decode(String.self, forKey: .type)
        reportMethod = try? container.decode(String.self, forKey: .reportMethod)
        if container.contains(.operatorKey) {
            operatorKey = try? container.decode(String.self, forKey: .operatorKey)
            if operatorKey == nil { usable = false }
        }
        if container.contains(.available), (try? container.decode(Bool.self, forKey: .available)) != true { usable = false }
        if container.contains(.minSendable) {
            minMsat = try? container.decode(UInt64.self, forKey: .minSendable)
            if minMsat == nil { usable = false }
        }
        if container.contains(.maxSendable) {
            maxMsat = try? container.decode(UInt64.self, forKey: .maxSendable)
            if maxMsat == nil { usable = false }
        }
    }

    private enum CodingKeys: String, CodingKey {
        case id, type, available, minSendable, maxSendable, reportMethod
        case operatorKey = "operator"
    }
}

// swiftformat:options --ifdef no-indent
#if !NOAH_SHARE
/// The identity Noah can send as LUD-18 payer data: the profile's display name and the wallet's own Lightning address.
struct LnurlPayerIdentity: Equatable, Sendable {
    var name: String?
    var identifier: String?

    static func stored(_ storage: SettingsStorage = .shared) -> Self {
        .init(name: storage.persistedState(PersistedProfileState.self, key: PersistedProfileState.key)?.displayName,
              identifier: storage.persistedState(PersistedServerState.self, key: PersistedServerState.key)?.lightningAddress)
    }

    /// The saved values Noah can send, trimmed; an empty one counts as unset.
    var fields: [String: String] {
        ["name": name, "identifier": identifier].compactMapValues { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }.filter { !$0.value.isEmpty }
    }
}

#endif

/// LUD-18 payer data (`apps/fixtures/lnurl-pay-payer-data.json`). Noah sends only the fields a pay request asks for.
enum LnurlPayerData {
    struct Field: Equatable, Sendable { let mandatory: Bool }
    /// Each field a pay request asks for. Empty when it asks for none.
    typealias Requirements = [String: Field]
    /// A pay request's `payerData`, read leniently: a malformed object or field counts as not asked for.
    struct Advertised: Decodable, Sendable {
        let requirements: Requirements

        init(from decoder: any Decoder) {
            requirements = ((try? decoder.singleValueContainer().decode([String: AdvertisedPayerDataField].self)) ?? [:]).compactMapValues(\.field)
        }
    }
    /// What To's notice says Noah shares.
    enum Share: Equatable, Sendable {
        case nameOnly, addressOnly, nameAndAddress

        init?(_ shared: [String: String]) {
            switch (shared["name"] != nil, shared["identifier"] != nil) {
            case (true, true): self = .nameAndAddress
            case (true, false): self = .nameOnly
            case (false, true): self = .addressOnly
            case (false, false): return nil
            }
        }
    }

    static let supported: Set = ["name", "identifier"]

    /// The fields to send: those asked for among `available` (the saved identity on To, what To showed at the quote).
    /// Throws when a field Noah doesn't send is mandatory, then when a mandatory field Noah sends isn't available.
    static func build(_ requirements: Requirements, available: [String: String]) throws -> [String: String] {
        if requirements.contains(where: { !supported.contains($0.key) && $0.value.mandatory }) { throw SendFailure.payerDataUnsupported }
        if requirements.contains(where: { supported.contains($0.key) && $0.value.mandatory && available[$0.key] == nil }) {
            throw SendFailure.payerDataMissing
        }
        return available.filter { supported.contains($0.key) && requirements[$0.key] != nil }
    }

    static func json(_ shared: [String: String]) throws -> String {
        try String(json: JSONSerialization.data(withJSONObject: shared, options: [.sortedKeys, .withoutEscapingSlashes]))
    }
}

/// A payment option's callback response; a `report` that isn't a string counts as none.
private struct ArkCallbackResponse: Decodable {
    let paymentOption: String
    let paymentDestination: String
    let report: String?

    init(from decoder: any Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        paymentOption = try container.decode(String.self, forKey: .paymentOption)
        paymentDestination = try container.decode(String.self, forKey: .paymentDestination)
        report = try? container.decode(String.self, forKey: .report)
    }

    private enum CodingKeys: String, CodingKey { case paymentOption, paymentDestination, report }
}

/// One advertised `payerData` field; `field` is nil when it's malformed (not an object, or `mandatory` isn't a boolean).
private struct AdvertisedPayerDataField: Decodable {
    let field: LnurlPayerData.Field?

    init(from decoder: any Decoder) {
        field = (try? decoder.container(keyedBy: CodingKeys.self).decode(Bool.self, forKey: .mandatory)).map(LnurlPayerData.Field.init(mandatory:))
    }

    private enum CodingKeys: String, CodingKey { case mandatory }
}
enum SendRecipientService {
    typealias Fetch = @Sendable (URLRequest) async throws -> (Data, URLResponse)
    // Only discovery carries LUD-06's inline image (up to 136,536 base64 characters).
    private static let discoveryLimit = 256 * 1024
    private static let callbackLimit = 64 * 1024

    private static func get(_ url: URL, limit: Int, using transport: Fetch?) async throws -> Data {
        let request = URLRequest(url: url, timeoutInterval: 20)
        let (data, reply) = if let transport { try await transport(request) } else { try await fetch(request, limit: limit) }
        guard data.count <= limit else { throw SendFailure.invalid }
        return try response(status: (reply as? HTTPURLResponse)?.statusCode ?? 0, data: data, host: url.host ?? "")
    }

    /// No redirects, nothing cached, 20 s in total. Bound both declared and streamed lengths, including error replies.
    static func fetch(_ request: URLRequest, limit: Int = callbackLimit) async throws -> (Data, URLResponse) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForResource = 20
        let session = URLSession(configuration: configuration, delegate: RefuseRedirects(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(for: request)
        guard response.expectedContentLength <= limit else { throw SendFailure.invalid }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw SendFailure.invalid }
            data.append(byte)
        }
        return (data, response)
    }
    final class RefuseRedirects: NSObject, URLSessionTaskDelegate, Sendable {
        func urlSession(_: URLSession, task _: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
                        // swiftlint:disable:next async_without_await - URLSession's async delegate requirement; a sync one is never called
                        newRequest _: URLRequest) async
            -> URLRequest? { nil }
    }
    static func resolve(_ destination: String, session: WalletSession = .shared,
                        fetch: Fetch? = nil) async throws -> SendRecipientRoute {
        let value = SendDestination.cleaned(destination).lowercased()
        var endpoint: URLComponents?
        if SendDestination.isLightningAddress(value), let at = value.unicodeScalars.lastIndex(of: "@") {
            // The name is one path segment, whatever it contains; a domain that isn't a host fails here.
            if let host = SendDestination.host(String(value.unicodeScalars[value.unicodeScalars.index(after: at)...])),
               let name = String(value.unicodeScalars[..<at]).addingPercentEncoding(withAllowedCharacters: .urlPathAllowed.subtracting(["/"])) {
                endpoint = URLComponents(string: "https://\(host)/.well-known/lnurlp/\(name)")
            }
        } else if let decoded = PaymentEncoding.bech32(value), decoded.prefix == "lnurl",
                  let bytes = PaymentEncoding.bytes(decoded.words) {
            endpoint = String(bytes: bytes, encoding: .utf8).flatMap(SendDestination.urlText).flatMap(URLComponents.init(string:))
            // As Android's HttpUrl requests it: dot segments resolved.
            if let path = endpoint?.percentEncodedPath { endpoint?.percentEncodedPath = SendDestination.removingDotSegments(path) }
        }
        guard endpoint.map(SendDestination.allowsLnurl) == true else { throw SendFailure.invalid }
        let serverKey = try? await session.sendArkServerKey()
        if let key = serverKey {
            let items = endpoint?.queryItems ?? []
            endpoint?.queryItems = items + [URLQueryItem(name: "ark", value: key)]
        }
        guard let url = endpoint?.url else { throw SendFailure.invalid }
        let body = try await get(url, limit: discoveryLimit, using: fetch)
        // A malformed optional metadata field must not invalidate an otherwise usable route.
        struct Metadata: Decodable {
            let value: String?
            init(from decoder: any Decoder) {
                value = try? decoder.singleValueContainer().decode(String.self)
            }
        }
        struct Response: Decodable {
            let tag: String
            let callback: String
            let minSendable: UInt64
            let maxSendable: UInt64
            let commentAllowed: Int?
            let ark: String?
            let metadata: Metadata?
            let payerData: LnurlPayerData.Advertised?
            let paymentOptions: SendArkOption.Advertised?
        }
        let decoded = try JSONDecoder().decode(Response.self, from: body)
        guard decoded.tag == "payRequest", let callback = URL(string: decoded.callback),
              URLComponents(url: callback, resolvingAgainstBaseURL: false).map(SendDestination.allowsLnurl) == true,
              decoded.minSendable <= decoded.maxSendable
        else { throw SendFailure.invalid }
        var ark: String?
        if let address = decoded.ark, (try? await session.validateSendArkAddress(address)) == true { ark = address }
        return SendRecipientRoute(
            destination: value, minMsat: decoded.minSendable, maxMsat: decoded.maxSendable,
            commentAllowed: max(0, decoded.commentAllowed ?? 0), arkAddress: ark,
            callback: callback, metadata: decoded.metadata?.value, payerData: decoded.payerData?.requirements ?? [:],
            arkOption: SendArkOption.first(decoded.paymentOptions, minMsat: decoded.minSendable, maxMsat: decoded.maxSendable,
                                           serverKey: serverKey))
    }
    /// The Ark address to pay: discovery's own, or the one a payment option's callback returns, checked as discovery's is.
    /// An option that takes a `vtxo` report (docs/lnurl_pay.md, "Report") also gets the comment and the payer data the address
    /// asks for among `payerData`, and its report URL comes back. Other options get neither: nothing would tie them to the
    /// payment. `validate` checks the returned address; nil checks it with `session`'s wallet.
    static func arkDestination(_ rail: SendArkRail, route: SendRecipientRoute, sats: UInt64, comment: String = "",
                               payerData: [String: String] = [:], session: WalletSession = .shared, fetch: Fetch? = nil,
                               validate: (@Sendable (String) async throws -> Bool)? = nil) async throws -> SendArkDestination {
        let option: String
        switch rail {
        case .address(let address): return .init(address: address)
        case .option(let id): option = id
        }
        let (msat, overflow) = sats.multipliedReportingOverflow(by: 1000)
        guard !overflow, let callback = route.callback else { throw SendFailure.invalid }
        let reports = route.arkReports(sats: sats)
        let shared = try reports ? LnurlPayerData.build(route.payerData, available: payerData) : [:]
        let url = try callbackURL(callback, msat: msat, comment: reports ? comment : "", payerData: shared, paymentOption: option,
                                  reportMethod: reports ? LnurlPayReport.method : nil)
        let body = try await get(url, limit: callbackLimit, using: fetch)
        let decoded = try JSONDecoder().decode(ArkCallbackResponse.self, from: body)
        // The reply names the option it answers (lnurl/luds#303): one that names another isn't this payment's.
        guard decoded.paymentOption == option else { throw SendFailure.invalid }
        let address = decoded.paymentDestination
        let valid = if let validate { try? await validate(address) } else { try? await session.validateSendArkAddress(address) }
        guard valid == true else { throw SendFailure.invalid }
        // A report URL Noah wouldn't call back is ignored, as if the service took no report.
        let report = decoded.report.flatMap(URLComponents.init(string:)).flatMap { SendDestination.allowsLnurl($0) ? $0.string : nil }
        return .init(address: address, report: reports ? report : nil)
    }
    /// Resolve without paying: Bark's payLnurl/payLightningAddress can resume an old checkpoint. Sends only the payer data
    /// the payment carries (what To showed), as far as this lookup still asks for it.
    static func invoice(_ payment: SendPayment, session: WalletSession = .shared, fetch: Fetch? = nil) async throws -> String {
        let route = try await resolve(payment.destination, session: session, fetch: fetch)
        return try await invoice(payment, route: route, fetch: fetch)
    }

    /// A share has already looked up the recipient to show their limits. Use that exact callback once.
    static func invoice(_ payment: SendPayment, route: SendRecipientRoute, fetch: Fetch? = nil) async throws -> String {
        let (msat, overflow) = payment.amount.multipliedReportingOverflow(by: 1000)
        guard !overflow, msat >= route.minMsat, msat <= route.maxMsat, let callback = route.callback else { throw SendFailure.invalid }
        let url = try callbackURL(callback, msat: msat, comment: payment.comment,
                                  payerData: LnurlPayerData.build(route.payerData, available: payment.payerData ?? [:]))
        let body = try await get(url, limit: callbackLimit, using: fetch)
        struct Response: Decodable { let pr: String }
        let invoice = try JSONDecoder().decode(Response.self, from: body).pr
        try validateInvoice(invoice, amount: payment.amount)
        return invoice
    }
    /// The body when it is a JSON object. A service may answer either request with LUD-06's
    /// `{"status": "ERROR", "reason": …}`, with any status: that is refused with its reason. Anything else but 200 fails.
    static func response(status: Int, data: Data, host: String) throws -> Data {
        let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        if let object, let refusal = refusal(object, host: host) { throw refusal }
        guard status == 200, object != nil else { throw SendFailure.invalid }
        return data
    }
    /// Longest reason shown, in Unicode scalars; a longer one is cut and ends with "…".
    static let reasonLimit = 200
    /// LUD-06's error response as a failure that shows its reason, prefixed by the `host` that gave it: the words are the
    /// service's, never Noah's. Control and format characters and line breaks become spaces, and a long reason is cut.
    static func refusal(_ response: [String: Any], host: String) -> SendFailure? {
        guard let status = response["status"] as? String, status.caseInsensitiveCompare("error") == .orderedSame else { return nil }
        let hidden: [Unicode.GeneralCategory] = [.control, .format, .spaceSeparator, .lineSeparator, .paragraphSeparator]
        var scalars = String.UnicodeScalarView()
        for scalar in ((response["reason"] as? String) ?? "").unicodeScalars {
            scalars.append(hidden.contains(scalar.properties.generalCategory) ? " " : scalar)
        }
        let reason = String(scalars).split(separator: " ").joined(separator: " ")
        guard !reason.isEmpty else { return .refused(nil) }
        guard reason.unicodeScalars.count > reasonLimit else { return .refused("\(host): \(reason)") }
        var cut = String(reason.unicodeScalars.prefix(reasonLimit))
        while cut.hasSuffix(" ") { cut.removeLast() }
        return .refused("\(host): \(cut)…")
    }
    /// The callback with this payment's `amount`, its note as `comment`, LUD-18 `payerdata`, its `paymentOption`
    /// (lnurl/luds#303) and the `reportMethod` Noah will report by, each only when there is one
    /// (`apps/fixtures/lnurl-pay-callback.json`). The service's own query stays as it was. The provider enforces commentAllowed.
    static func callbackURL(_ callback: URL, msat: UInt64, comment: String, payerData: [String: String],
                            paymentOption: String? = nil, reportMethod: String? = nil) throws -> URL {
        guard var components = URLComponents(url: callback, resolvingAgainstBaseURL: false) else { throw SendFailure.invalid }
        // Names compared decoded, so a stale `%61mount` goes too. What's kept goes back as the service wrote it.
        var items = (components.percentEncodedQueryItems ?? []).filter {
            !["amount", "comment", "payerdata", "paymentOption", "reportMethod"].contains($0.name.removingPercentEncoding ?? $0.name)
        }
        items.append(URLQueryItem(name: "amount", value: String(msat)))
        if !comment.isEmpty { items.append(URLQueryItem(name: "comment", value: queryValue(comment))) }
        if !payerData.isEmpty { try items.append(URLQueryItem(name: "payerdata", value: queryValue(LnurlPayerData.json(payerData)))) }
        if let paymentOption { items.append(URLQueryItem(name: "paymentOption", value: queryValue(paymentOption))) }
        if let reportMethod { items.append(URLQueryItem(name: "reportMethod", value: queryValue(reportMethod))) }
        components.percentEncodedQueryItems = items
        guard let url = components.url else { throw SendFailure.invalid }
        return url
    }
    /// Everything but RFC 3986's unreserved characters percent-encoded. `URLComponents.queryItems` leaves `+` as is, which a
    /// form decoder reads as a space.
    private static func queryValue(_ value: String) -> String { value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "" }
    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
    /// LNURL-pay no longer binds the invoice's description hash to the metadata (lnurl/luds#234), so it isn't checked.
    static func validateInvoice(_ value: String, amount: UInt64) throws {
        let parsed = SendDestination.parse(value)
        guard parsed.destinationType == "lightning", parsed.error == nil,
              let invoice = PaymentEncoding.invoice(value), invoice.sats == Decimal(amount)
        else { throw SendFailure.invalid }
        guard invoice.expires > Date() else { throw SendFailure.expired }
    }
    static func suggestionQuery(_ destination: String, domain: String) -> String? {
        let value = SendDestination.cleaned(destination).lowercased()
        let parts = value.split(separator: "@", omittingEmptySubsequences: false)
        guard (1...2).contains(parts.count), let username = parts.first, username.count >= 2,
              username.range(of: "^[a-z0-9_.-]+$", options: .regularExpression) != nil
        else { return nil }
        if parts.count == 1 {
            guard username.count <= 32, username.first?.isLetter == true,
                  !["bc1", "tb1", "bcrt1", "lnbc", "lntb", "lnbcrt", "ark", "tark", "lno"].contains(
                      where: username.hasPrefix)
            else { return nil }
        } else if !domain.hasPrefix(parts[1]) {
            return nil
        }
        return value
    }
}
