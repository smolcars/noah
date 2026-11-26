import CryptoKit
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
}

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
    /// LNURL's HTTP client, as Android's: no redirects (a 3xx fails the lookup), nothing cached, 20 s in total, and at most
    /// 64 KiB read, refused from `Content-Length` before the body or as soon as the stream passes it. Any status is read:
    /// `response(status:data:host:)` decides, so a service's error reply can say why.
    static func fetch(_ request: URLRequest) async throws -> (Data, URLResponse) {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForResource = 20
        let session = URLSession(configuration: configuration, delegate: RefuseRedirects(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(for: request)
        guard response.expectedContentLength <= 65536 else { throw SendFailure.invalid }
        var data = Data()
        for try await byte in bytes {
            guard data.count < 65536 else { throw SendFailure.invalid }
            data.append(byte)
        }
        return (data, response)
    }
    private final class RefuseRedirects: NSObject, URLSessionTaskDelegate, Sendable {
        func urlSession(_: URLSession, task _: URLSessionTask, willPerformHTTPRedirection _: HTTPURLResponse,
                        // swiftlint:disable:next async_without_await - URLSession's async delegate requirement; a sync one is never called
                        newRequest _: URLRequest) async
            -> URLRequest? { nil }
    }
    static func resolve(_ destination: String, session: WalletSession = .shared,
                        fetch: Fetch = fetch) async throws -> SendRecipientRoute {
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
        if let key = try? await session.sendArkServerKey() {
            let items = endpoint?.queryItems ?? []
            endpoint?.queryItems = items + [URLQueryItem(name: "ark", value: key)]
        }
        guard let url = endpoint?.url else { throw SendFailure.invalid }
        let (data, response) = try await fetch(URLRequest(url: url, timeoutInterval: 20))
        let body = try Self.response(status: (response as? HTTPURLResponse)?.statusCode ?? 0, data: data, host: url.host ?? "")
        struct Response: Decodable {
            let tag: String
            let callback: String
            let minSendable: UInt64
            let maxSendable: UInt64
            let commentAllowed: Int?
            let ark: String?
            let metadata: String?
            let payerData: LnurlPayerData.Advertised?
        }
        guard data.count <= 65536 else { throw SendFailure.invalid }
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
            callback: callback, metadata: decoded.metadata, payerData: decoded.payerData?.requirements ?? [:])
    }
    /// Resolve without paying: Bark's payLnurl/payLightningAddress can resume an old checkpoint. Sends only the payer data
    /// the payment carries (what To showed), as far as this lookup still asks for it.
    static func invoice(_ payment: SendPayment, session: WalletSession = .shared, fetch: Fetch = fetch) async throws -> String {
        let route = try await resolve(payment.destination, session: session, fetch: fetch)
        let (msat, overflow) = payment.amount.multipliedReportingOverflow(by: 1000)
        guard !overflow, msat >= route.minMsat, msat <= route.maxMsat, let callback = route.callback else { throw SendFailure.invalid }
        let url = try callbackURL(callback, msat: msat, comment: payment.comment,
                                  payerData: LnurlPayerData.build(route.payerData, available: payment.payerData ?? [:]))
        let (data, response) = try await fetch(URLRequest(url: url, timeoutInterval: 20))
        let body = try Self.response(status: (response as? HTTPURLResponse)?.statusCode ?? 0, data: data, host: url.host ?? "")
        struct Response: Decodable { let pr: String }
        guard data.count <= 65536 else { throw SendFailure.invalid }
        let invoice = try JSONDecoder().decode(Response.self, from: body).pr
        try validateInvoice(invoice, amount: payment.amount, metadata: route.metadata)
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
    /// The callback with this payment's `amount`, its note as `comment` and LUD-18 `payerdata`, each only when there is one
    /// (`apps/fixtures/lnurl-pay-callback.json`). The service's own query stays as it was. The provider enforces commentAllowed.
    static func callbackURL(_ callback: URL, msat: UInt64, comment: String, payerData: [String: String]) throws -> URL {
        guard var components = URLComponents(url: callback, resolvingAgainstBaseURL: false) else { throw SendFailure.invalid }
        var items = (components.percentEncodedQueryItems ?? []).filter { !["amount", "comment", "payerdata"].contains($0.name) }
        items.append(URLQueryItem(name: "amount", value: String(msat)))
        if !comment.isEmpty { items.append(URLQueryItem(name: "comment", value: queryValue(comment))) }
        if !payerData.isEmpty { try items.append(URLQueryItem(name: "payerdata", value: queryValue(LnurlPayerData.json(payerData)))) }
        components.percentEncodedQueryItems = items
        guard let url = components.url else { throw SendFailure.invalid }
        return url
    }
    /// Everything but RFC 3986's unreserved characters percent-encoded. `URLComponents.queryItems` leaves `+` as is, which a
    /// form decoder reads as a space.
    private static func queryValue(_ value: String) -> String { value.addingPercentEncoding(withAllowedCharacters: unreserved) ?? "" }
    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
    static func validateInvoice(_ value: String, amount: UInt64, metadata: String?) throws {
        let parsed = SendDestination.parse(value)
        guard parsed.destinationType == "lightning", parsed.error == nil,
              let invoice = PaymentEncoding.invoice(value), invoice.sats == Decimal(amount)
        else { throw SendFailure.invalid }
        guard invoice.expires > Date() else { throw SendFailure.expired }
        // Pinned Bark treats metadata binding as a warning (LUD-06); keep RN parity.
        if let metadata, invoice.descriptionHash != SHA256.hash(data: Data(metadata.utf8)).map({ String(format: "%02x", $0) }).joined() {
            AppLog("send").w("LNURL invoice description hash does not commit to endpoint metadata")
        }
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
