import CoreNFC
@testable import Noah
import Testing

/// Tap to pay: what a tag's records mean to Send.
@MainActor
struct SendTapTests {
    @Test func readsTheSharedRecordFixtures() throws {
        struct Record: Decodable { let tnf: UInt8, type: String, payload: String }
        struct Input: Decodable { let records: [Record] }
        struct Expected: Decodable { let request: String? }
        let cases = try Fixtures.load("nfc-records", input: Input.self, expected: Expected.self)
        #expect(cases.count == 13)
        for fixture in cases {
            let records = try fixture.input.records.map { record in
                let hex = Array(record.payload)
                let bytes = stride(from: 0, to: hex.count, by: 2).compactMap { UInt8(String(hex[$0...$0 + 1]), radix: 16) }
                return try NFCNDEFPayload(format: #require(NFCTypeNameFormat(rawValue: record.tnf)), type: Data(record.type.utf8),
                                          identifier: Data(), payload: Data(bytes))
            }
            #expect(SendTapReader.request(in: records) == fixture.expected.request, "\(fixture.name)")
        }
    }

    @Test func showsTheRequestsOwnAmount() {
        var tap = SendTap()
        tap.read("\(ServerEndpoint.baseURL(for: .current))/pay/maya/600")
        #expect(tap.sats == 600)
        tap.read("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22?amount=0.000021")
        #expect(tap.sats == 2_100)
        tap.read("bitcoin:bcrt1q5mq29kaq9kq660m3eepqy8pkv7jhefd69klc22")
        #expect(tap.sats == nil)
    }
}
