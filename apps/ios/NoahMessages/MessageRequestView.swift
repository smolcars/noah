import LocalAuthentication
import SwiftUI

private struct InvoiceRefused: Error {}

@MainActor @Observable final class MessageRequestModel {
    var amount = "" { didSet { problem = nil } }
    var creating = false
    var problem: String?
    private(set) var language = LegacyLocale.resolved()
    private(set) var profile: WalletHandoff.Profile?
    private var unit = BitcoinAmountUnit.bip177
    private let authentication = LAContext()
    private var created: ReceiveRequest?
    /// Nothing entered lets the payer choose.
    var sats: Int64? { Int64(amount).flatMap { $0 > 0 ? $0 : nil } }

    init() {
        if let root = SharedWallet.container, let permit = try? WalletHandoff(root: root).read() { use(permit) }
    }

    private func use(_ permit: WalletHandoff.Permit) {
        language = permit.language
        unit = permit.unit
        profile = permit.profile
    }

    func format(_ sats: Int64) -> String {
        BitcoinAmount.format(sats: sats, unit: unit, locale: Locale(identifier: language))
    }

    func shareLink() async -> String? {
        guard !creating, let request = await receiveRequest(forLink: true) else { return nil }
        return request.shareLink(address: profile?.address)
    }

    func create() async -> (request: MessageRequest, amount: String)? {
        guard !creating else { return nil }
        guard let uri = try? await receiveRequest()?.uri(label: profile?.address) else { return nil }
        return (MessageRequest(uri: uri), sats.map(format) ?? L10n.text("Any amount", locale: language))
    }

    private func receiveRequest(forLink: Bool = false) async -> ReceiveRequest? {
        let sats = sats
        if let created, created.amountSat == sats, forLink || sats == nil || created.lightningInvoice != nil { return created }
        creating = true
        defer { creating = false }
        do {
            guard let root = SharedWallet.container else { throw SharedPaymentRequest.Failure.unavailable }
            let permit = try await WalletHandoff(root: root).readWhenReleased()
            // Noah can finish closing after this sheet opens.
            use(permit)
            try await permit.unlock(authentication)
            let address = profile?.address
            created = try await SharePayment.withWallet(permit, sending: false) { session in
                if forLink {
                    var request = try await session.receiveRequest()
                    request.amountSat = sats
                    if let link = request.shareLink(address: address), ServerEndpoint.shortPayment(link) != nil { return request }
                }
                let request = try await session.receiveRequest(newAddress: true)
                guard let sats else {
                    // Receive shows the newest address while it's unpaid. Leave it another one, as an invoice does.
                    _ = try await session.receiveRequest(newAddress: true)
                    return request
                }
                do { return try await session.receiveInvoice(for: request, amountSat: sats, description: "") }
                catch { throw InvoiceRefused() }
            }
            return created
        } catch {
            AppLog("messages").w("request failed (\(String(describing: type(of: error))))")
            let message = switch error {
            case SharedPaymentRequest.Failure.authentication: "Authentication failed. Please try again."
            // The wallet opened. The server won't make an invoice, such as for an amount below its fee.
            case is InvoiceRefused: "Could not generate a Lightning invoice. Please try again."
            default: "Noah's wallet isn't ready. Open Noah and try again."
            }
            problem = L10n.text(message, locale: language)
            return nil
        }
    }
}

struct MessageRequestView: View {
    @Bindable var model: MessageRequestModel
    let bubble: () -> Void
    let link: () -> Void

    var body: some View {
        VStack(spacing: 8) {
            Text("Payment request").noahText(SendText.navTitle).accessibilityAddTraits(.isHeader)
            Spacer(minLength: 0)
            Text(verbatim: model.format(model.sats ?? 0)).noahText(SendText.amount)
                .lineLimit(1).minimumScaleFactor(0.4).accessibilityIdentifier("message-request-amount")
            Text(verbatim: model.problem ?? " ").noahText(NoahTokens.Typography.sub)
                .foregroundStyle(NoahTokens.Colors.failure).multilineTextAlignment(.center)
            Spacer(minLength: 0)
            SendKeypad(amount: $model.amount).disabled(model.creating)
            Button(action: bubble) {
                ZStack {
                    Text(model.sats == nil ? "Request any amount" : "Request").opacity(model.creating ? 0 : 1)
                    if model.creating { ProgressView() }
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(HomePillStyle(height: 52, font: NoahTokens.Typography.button))
            .disabled(model.creating).accessibilityIdentifier("message-request-send").padding(.top, 12)
            Button(action: link) { Text("Send as link").frame(maxWidth: .infinity) }
                .buttonStyle(HomePillStyle(prominent: false, height: 52, font: NoahTokens.Typography.button))
                .disabled(model.creating).accessibilityIdentifier("message-request-link")
        }
    }
}

/// The payment, in Messages' own sheet. A fixed amount fits the short one, with the chat in view above it.
/// Entering an amount needs the keypad and the full height.
struct MessagePayment: View {
    let model: ShareReview
    let compact: Bool
    let close: () -> Void

    var body: some View {
        ZStack(alignment: .topTrailing) {
            ShareSteps(model: model, dismiss: close, compact: compact)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                .padding(.top, compact ? 0 : 36)
            if !model.sending, model.success == nil {
                if model.draft?.needsInput == true, model.review != nil, model.problem == nil {
                    Button(action: model.edit) { Image(systemName: "chevron.left").frame(width: 48, height: 48).contentShape(Rectangle()) }
                        .buttonStyle(.plain).accessibilityLabel(Text("Back"))
                        .frame(maxWidth: .infinity, alignment: .leading).padding(.leading, -14).padding(.top, compact ? 0 : -12)
                }
                Button(action: close) {
                    Image(systemName: "xmark").font(.system(size: 17, weight: .medium)).frame(width: 48, height: 48).contentShape(Rectangle())
                }
                .buttonStyle(.plain).accessibilityLabel(Text("Close")).accessibilityIdentifier("payment-sheet-close")
                .padding(.trailing, -14).padding(.top, compact ? 0 : -12)
            }
        }
        .environment(\.locale, Locale(identifier: model.language))
    }
}

/// A bubble with nothing to pay: your own request, or one already marked paid.
struct MessageNotice: View {
    let title: LocalizedStringKey
    let message: LocalizedStringKey
    let close: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title).noahText(SendText.navTitle).accessibilityAddTraits(.isHeader)
            Text(message).noahText(NoahTokens.Typography.sub)
            Spacer(minLength: 12)
            Button(action: close) { Text("Close").frame(maxWidth: .infinity) }
                .buttonStyle(HomePillStyle(prominent: false, height: 52, font: NoahTokens.Typography.button))
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
