import SwiftUI

/// The screen Send shows for the model's state. The steps are today's `SendStage`s.
enum SendScreen: Int, Comparable {
    case amount, recipient, method, source, review, sending

    @MainActor static func of(_ model: SendModel) -> Self {
        if model.controller.locked { return .sending }
        if model.showReview { return .review }
        switch model.stage {
        case .amount: return .amount
        case .recipient: return .recipient
        case .method: return .method
        case .source: return .source
        case .review: return .review
        }
    }

    static func < (a: Self, b: Self) -> Bool { a.rawValue < b.rawValue }
}

extension SendModel {
    /// Phones hide the tab bar on every step after Amount and under Tap to pay; it returns on Done.
    var hidesTabBar: Bool { tap != nil || SendScreen.of(self) != .amount }

    /// Today's review dismissal: the quote is discarded and the flow returns to the recipient.
    func cancelReview() {
        guard !controller.locked, showReview || stage == .review else { return }
        showReview = false
        discardReview()
        if stage == .review { stage = isMax ? .source : .recipient }
    }
}

extension SendView {
    enum Field { case recipient, note }

    /// Under To when a Lightning address asks for LUD-18 payer data: what Noah will share, shown before the quote sends it.
    @ViewBuilder func payerNotice(_ share: LnurlPayerData.Share?) -> some View {
        if let share {
            Group {
                switch share {
                case .nameAndAddress: Text("Your name and Lightning address will be shared with this recipient.")
                case .nameOnly: Text("Your name will be shared with this recipient.")
                case .addressOnly: Text("Your Lightning address will be shared with this recipient.")
                }
            }
            .noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.muted)
            .fixedSize(horizontal: false, vertical: true).padding(.horizontal, 4).padding(.top, 8)
            .accessibilityIdentifier("send-payer-notice")
        }
    }

    func error(_ text: String) -> some View {
        Text(verbatim: text).noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.failure)
            .fixedSize(horizontal: false, vertical: true)
            .accessibilityIdentifier("send-error")
    }

    /// A wrong-network address, under the field: what's wrong, then what to do.
    func wrongNetwork(locale: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            error(L10n.text("This address is for a different Bitcoin network.", locale: locale))
            Text("Use an address for this network.").noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.foreground)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    static func typeName(_ type: String?, destination: String, ownDomain: String) -> String? {
        switch type {
        case "lnurl":
            let value = SendDestination.cleaned(destination)
            guard SendDestination.isLightningAddress(value) else { return "LNURL-pay" }
            let domain = value.split(separator: "@").last.map(String.init)?.lowercased()
            return domain == ownDomain.lowercased() ? "Noah user" : "Lightning address"
        case "onchain": return "Bitcoin address"
        case "lightning": return "Lightning invoice"
        case "bip321": return "Payment request"
        case "ark": return "Ark address"
        case "offer": return "Lightning offer"
        default: return nil
        }
    }

    static func typedAmount(_ model: SendModel, keeping previous: UInt64?) -> UInt64? {
        model.parsed.amount == nil ? model.sats : previous
    }

    /// An error as Send shows it: the parser's own wording, an amount outside an LNURL-pay recipient's limits with the
    /// limit it broke, or else the model's text translated.
    static func errorText(_ error: String, _ model: SendModel, locale: String, format: (UInt64) -> String) -> String {
        if let message = model.destinationError?.screenMessage(locale: locale) { return message }
        guard error == SendModel.amountLimitError, let accepted = model.matchingRoute?.acceptedSats else { return L10n.text(error, locale: locale) }
        return (model.linkAmount ?? model.sats) < accepted.lowerBound
            ? L10n.text("This recipient accepts at least {amount}.", format(accepted.lowerBound), locale: locale)
            : L10n.text("This recipient accepts at most {amount}.", format(accepted.upperBound), locale: locale)
    }

    /// Under the amount: that the request sets it, or an LNURL-pay recipient's limits worth knowing before Next.
    @ViewBuilder static func amountNote(_ model: SendModel, available: UInt64, locale: String, format: (UInt64) -> String) -> some View {
        if !model.parsed.isAmountEditable {
            Text("Amount set by payment request").noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.muted).padding(.top, 8)
        } else if let limits = limitsLine(model, available: available, locale: locale, format: format) {
            Text(verbatim: limits).noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.muted).padding(.top, 8)
                .accessibilityIdentifier("send-amount-limits")
        }
    }

    /// An LNURL-pay recipient's limits worth knowing before Next (`SendRecipientRoute.shownLimits`).
    static func limitsLine(_ model: SendModel, available: UInt64, locale: String, format: (UInt64) -> String) -> String? {
        guard model.parsed.isAmountEditable, let limits = model.matchingRoute?.shownLimits(available: available) else { return nil }
        switch (limits.min, limits.max) {
        case (let min?, let max?): return L10n.text("Between {min} and {max}", format(min), format(max), locale: locale)
        case (let min?, nil): return L10n.text("Minimum {amount}", format(min), locale: locale)
        case (nil, let max?): return L10n.text("Maximum {amount}", format(max), locale: locale)
        case (nil, nil): return nil
        }
    }

    /// Whether the review notes that the invoice sets a different amount from the one you typed.
    static func showsInvoiceNote(typed: UInt64?, fixed: Decimal?) -> Bool {
        guard let fixed, let typed, typed > 0 else { return false }
        return Decimal(typed) != fixed
    }

    static func glyph(_ rail: SendRail) -> String {
        switch rail { case .ark: "sailboat"; case .lightning: "bolt"; case .onchain: "link" }
    }

    static func railSubtitle(_ rail: SendRail, available: Bool, fee: UInt64?, locale: String, format: (UInt64) -> String) -> String {
        guard available else { return L10n.text("Insufficient funds for this payment method.", locale: locale) }
        // Today's estimates, marked as such; a rail without one (still loading or failed) shows only its speed.
        let feeText = fee.map { "≈ " + format($0) }
        switch rail {
        case .ark:
            guard let feeText else { return L10n.text("Instantly", locale: locale) }
            return fee == 0 ? L10n.text("Instant · free", locale: locale) : L10n.text("Instant · {fee} fee", feeText, locale: locale)
        case .lightning:
            return feeText.map { L10n.text("Seconds · {fee} fee", $0, locale: locale) } ?? L10n.text("Usually in seconds", locale: locale)
        case .onchain:
            return feeText.map { L10n.text("About 20 min · {fee} fee", $0, locale: locale) } ?? L10n.text("In about 20 minutes", locale: locale)
        }
    }

    static func sourceCard(_ source: SendSource, enabled: Bool, availableText: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                Image(systemName: source == .offchain ? "sailboat" : "link").accessibilityHidden(true).font(.system(size: 18, weight: .medium))
                    .frame(width: 40, height: 40)
                    .background(NoahTokens.Colors.background, in: Circle())
                    .opacity(enabled ? 1 : 0.4)
                VStack(alignment: .leading, spacing: 0) {
                    Text(LocalizedStringKey(source.label)).noahText(NoahTokens.Typography.button).opacity(enabled ? 1 : 0.4)
                    Text(verbatim: availableText).noahText(HomeText.footnote).foregroundStyle(NoahTokens.Colors.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .foregroundStyle(NoahTokens.Colors.foreground)
            .padding(.vertical, 14).padding(.horizontal, 16)
            .contentShape(RoundedRectangle(cornerRadius: 22, style: .continuous))
            .glassCompat(in: RoundedRectangle(cornerRadius: 22, style: .continuous), interactive: enabled)
        }
        .buttonStyle(HomePressStyle(scale: 0.98))
        .disabled(!enabled)
        .accessibilityIdentifier("send-source-\(source.rawValue)")
    }
}

/// A small Liquid Glass chip ("Max").
struct SendChipStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .noahText(HomeText.strong)
            .foregroundStyle(NoahTokens.Colors.foreground)
            .padding(.horizontal, 14)
            .frame(minHeight: 32)
            .contentShape(Capsule())
            .glassCompat(in: Capsule(), interactive: true)
            .frame(minHeight: NoahTokens.Size.hitTarget)
            .scaleEffect(configuration.isPressed ? 0.95 : 1)
            .animation(NoahTokens.Motion.tap, value: configuration.isPressed)
    }
}

extension View {
    /// While Send is in front with a payment started ([active]), automatic recurring payments wait rather than take it over.
    func payingOnScreen(_ controller: SendPaymentController, _ active: Bool) -> some View {
        onChange(of: active, initial: true) { _, active in controller.paying("send", active) }
            .onDisappear { controller.paying("send", false) }
    }
}
