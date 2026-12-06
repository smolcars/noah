import Foundation
import UserNotifications

/// The payer data an LNURL-pay payment's push carries in `lnurl_pay_receive` (docs/lnurl_pay.md,
/// apps/fixtures/lnurl-pay-receive-notification.json). Payer-provided and unverified. Built into the app and its
/// notification service extension.
enum LnurlPayPush {
    struct PayerData: Codable, Equatable, Sendable {
        var name: String?
        var identifier: String?
    }

    /// `lnurl_pay_receive`'s content, decoded with `decoder` (snake_case keys).
    struct Content: Codable, Equatable, Sendable {
        var amountSat: UInt64
        var payerData: PayerData?
        var comment: String?
    }

    static var decoder: JSONDecoder {
        let decoder = JSONDecoder()
        decoder.keyDecodingStrategy = .convertFromSnakeCase
        return decoder
    }

    /// The content in a push's data (`body`: a JSON string, or an object), or nil when there is none or it isn't
    /// version 2.
    static func open(userInfo: [AnyHashable: Any]) -> Content? {
        open(field: field(userInfo))
    }

    /// Version 2 of `lnurl_pay_receive`: the amount, and the payer data and comment when the payer sent them.
    static func open(field: [String: Any]) -> Content? {
        guard (field["v"] as? Int) == 2, let json = try? JSONSerialization.data(withJSONObject: field) else { return nil }
        return try? decoder.decode(Content.self, from: json)
    }

    /// `lnurl_pay_receive` in the push's data; empty when there is none.
    private static func field(_ userInfo: [AnyHashable: Any]) -> [String: Any] {
        let text = userInfo["body"] as? String
        let body = text.flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] }
            ?? userInfo["body"] as? [String: Any] ?? [:]
        return body["lnurl_pay_receive"] as? [String: Any] ?? [:]
    }

    /// The payer as the title, as a message's sender would be; their comment under the amount.
    static func copy(_ content: Content, unit: BitcoinAmountUnit, defaults: UserDefaults) -> NotificationCopy {
        let payer = LnurlPayReceive.checked(name: content.payerData?.name, identifier: content.payerData?.identifier,
                                            comment: content.comment)
        return NotificationCopy.lnurlPayReceived(sats: Int64(clamping: content.amountSat), unit: unit, payer: payer.payerLabel,
                                                 comment: payer.comment, defaults: defaults)
    }

    /// The push with its payer named, or nil to show it as it came. `group` is the app group's defaults: the language
    /// and amount unit the widget snapshot mirrors.
    static func rewritten(_ original: UNNotificationContent, group: UserDefaults?,
                          variant: AppVariant) -> UNNotificationContent? {
        guard let content = open(userInfo: original.userInfo),
              let rewritten = original.mutableCopy() as? UNMutableNotificationContent
        else { return nil }
        let unit = group.flatMap { WidgetSnapshot.read(from: $0, variant: variant.rawValue) }?.amountUnit ?? .bip177
        let copy = copy(content, unit: unit, defaults: group ?? .standard)
        rewritten.title = copy.title
        rewritten.body = copy.body
        return rewritten
    }
}
