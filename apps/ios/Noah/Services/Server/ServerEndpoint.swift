import Foundation

/// Noah server per variant (`getServerEndpoint` in `client/src/constants.ts`).
enum ServerEndpoint {
    static func priceURLs(base: URL) -> (current: URL, historical: URL) {
        (base.appending(path: "v0/prices"), base.appending(path: "v0/historical-price"))
    }

    /// The web link for a `bitcoin:` request (docs/native-rewrite/deep-links.md). Browsers never send the part after the #.
    static func paymentLink(_ request: String) -> String {
        "\(baseURL(for: .current).appending(path: "pay"))#\(request)"
    }

    /// The host selects the network. The fragment is for other wallets only.
    static func shortPayment(_ value: String, variant: AppVariant = .current) -> (address: String, sats: UInt64?)? {
        let base = baseURL(for: variant).appending(path: "pay").absoluteString + "/"
        let value = value.trimmingCharacters(in: .whitespacesAndNewlines)
        guard value.hasPrefix(base) else { return nil }
        let path = value.dropFirst(base.count).prefix { $0 != "#" && $0 != "?" }
        let parts = path.split(separator: "/", omittingEmptySubsequences: false)
        guard let name = parts.first, parts.count <= 2,
              name.wholeMatch(of: /[a-z0-9_-]+(?:\.[a-z0-9_-]+)*/) != nil else { return nil }
        let address = "\(name)@\(lightningDomain(for: variant))"
        guard SendDestination.isLightningAddress(address) else { return nil }
        if parts.count == 1 { return (address, nil) }
        guard let sats = UInt64(parts[1]), String(sats) == parts[1], (1...1_000_000).contains(sats) else { return nil }
        return (address, sats)
    }

    static func lightningDomain(for variant: AppVariant) -> String {
        if variant == .regtest { return Bundle.main.object(forInfoDictionaryKey: "NOAH_LNURL_DOMAIN") as? String ?? "localhost.com" }
        return baseURL(for: variant).host() ?? ""
    }

    static func baseURL(
        for variant: AppVariant, environment: [String: String] = ProcessInfo.processInfo.environment,
        info: [String: Any] = Bundle.main.infoDictionary ?? [:]) -> URL {
        switch variant {
        case .mainnet: return URL(literal: "https://noahwallet.io")
        case .signet: return URL(literal: "https://signet.noahwallet.io")
        case .regtest:
            // Like EXPO_PUBLIC_REGTEST_SERVER_URL: point regtest at another local server.
            if let override = environment["NOAH_REGTEST_SERVER_URL"], let url = URL(string: override) {
                return url
            }
            return RegtestHost.serverURL(info: info) ?? URL(literal: "http://localhost:3000")
        }
    }
}

/// Regtest endpoints baked in at build time, so a physical device can reach the
/// stack on a developer's machine: `xcodebuild NOAH_REGTEST_HOST=192.168.x.y
/// NOAH_REGTEST_SERVER_URL=http://192.168.x.y:3000`. Mirrors RN's
/// EXPO_PUBLIC_REGTEST_URL / EXPO_PUBLIC_REGTEST_SERVER_URL and Android's -PnoahRegtestHost.
/// `NOAH_REGTEST_ARK_URL` / `NOAH_REGTEST_BITCOIND_URL` replace the host's default
/// :3535 / :18443 endpoints, e.g. for a second stack on other ports. Only regtest reads them.
enum RegtestHost {
    static func host(info: [String: Any] = Bundle.main.infoDictionary ?? [:]) -> String {
        nonEmpty(info["NoahRegtestHost"]) ?? "localhost"
    }

    static func serverURL(info: [String: Any] = Bundle.main.infoDictionary ?? [:]) -> URL? {
        nonEmpty(info["NoahRegtestServerURL"]).flatMap(URL.init(string:))
    }

    static func arkURL(info: [String: Any] = Bundle.main.infoDictionary ?? [:]) -> String? {
        nonEmpty(info["NoahRegtestArkURL"])
    }

    static func bitcoindURL(info: [String: Any] = Bundle.main.infoDictionary ?? [:]) -> String? {
        nonEmpty(info["NoahRegtestBitcoindURL"])
    }

    private static func nonEmpty(_ value: Any?) -> String? {
        guard let value = (value as? String)?.trimmingCharacters(in: .whitespaces), !value.isEmpty else { return nil }
        return value
    }
}
