import Foundation
@testable import Noah

/// Loads shared fixtures from `apps/fixtures/<name>.json`, the same files the
/// Android tests read, so both apps are held to identical behaviour.
enum Fixtures {
    static let sampleInvoice = "lnbcrt15u1p3xnhl2pp5jptserfk3zk4qy42tlucycrfwxhydvlemu9pqr93tuzlv9cc7g3sdqsvfhkcap3xyhx7un8cqzpgxqzj"
        + "csp5f8c52y2stc300gl6s4xswtjpc37hrnnr3c9wvtgjfuvqmpm35evq9qyyssqy4lgd8tj637qcjp05rdpxxykjenthxftej7a2"
        + "zzmwrmrl70fyj9hvj0rewhzj7jfyuwkwcg9g2jpwtk3wkjtwnkdks84hsnu8xps5vsqjqjd37"
    static let sampleBitcoin = "bcrt1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqdku202"
    static let sampleArk = "tark1pwh9vsmezqqpjy9akejayl2vvcse6he97rn40g84xrlvrlnhayuuyefrp9nse2yspqqkm2rpd"

    @MainActor static func sampleSummary(ark: UInt64, onchain: UInt64 = 0, pending: UInt64 = 0) -> WalletSession.Summary {
        .init(network: .regtest, fingerprint: "fixture",
              balance: HomeRulesTests.balance(ark: ark, onchain: onchain, onchainPending: pending), movementCount: 0)
    }

    static func sampleDate(daysAgo days: Int, hour: Int, minute: Int) -> String {
        let calendar = Calendar.current
        let date = calendar.date(byAdding: .day, value: -days, to: calendar.startOfDay(for: Date()))
            .flatMap { calendar.date(bySettingHour: hour, minute: minute, second: 0, of: $0)
            }! // swiftlint:disable:this force_unwrapping - near-today Gregorian arithmetic stays in range
        return HistoryRules.isoDate(date)
    }

    static func sampleRow(_ id: String, _ type: String, _ amount: Int64, _ direction: String, _ date: String,
                          to destination: String? = nil, status: String? = "successful", kind: String? = nil,
                          effective: Int64? = nil) -> HistoryTransaction {
        HistoryTransaction(id: id, type: type, amount: amount, date: date, direction: direction, source: "ark",
                           destination: destination, movementStatus: status, movementKind: kind,
                           effectiveBalanceSat: effective ?? (direction == "incoming" ? amount : -amount))
    }

    struct Case<Input: Decodable, Expected: Decodable>: Decodable {
        let name: String
        let input: Input
        let expected: Expected
    }

    struct File<Input: Decodable, Expected: Decodable>: Decodable {
        let cases: [Case<Input, Expected>]
    }

    static func load<Input: Decodable, Expected: Decodable>(
        _ name: String, input _: Input.Type, expected _: Expected.Type) throws -> [Case<Input, Expected>] {
        try decode(name, as: File<Input, Expected>.self).cases
    }

    static func decode<Value: Decodable>(_ name: String, as type: Value.Type) throws -> Value {
        try JSONDecoder().decode(type, from: data(name))
    }

    /// A fixture's bytes, for cases whose input can be any JSON value.
    static func data(_ name: String) throws -> Data {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // NoahTests
            .deletingLastPathComponent() // ios
            .deletingLastPathComponent() // apps
            .appending(path: "fixtures/\(name).json")
        return try Data(contentsOf: url)
    }

    /// A JSON object compared the way Foundation compares it (key order ignored, NSNumber equality).
    static func foundationJSON(_ data: Data) throws -> NSDictionary? { // swiftlint:disable:this legacy_objc_type - NSDictionary equality is the point
        try JSONSerialization.jsonObject(with: data) as? NSDictionary // swiftlint:disable:this legacy_objc_type - as above
    }
}
