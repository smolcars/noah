import SwiftUI

extension SharedPaymentRequest {
    var endpoint: URLComponents? {
        guard method == "lnurl", let encoded = PaymentEncoding.bech32(destination), let bytes = PaymentEncoding.bytes(encoded.words),
              let text = String(bytes: bytes, encoding: .utf8), let url = SendDestination.urlText(text) else { return nil }
        return URLComponents(string: url)
    }

    var label: SendRecipientLabel {
        if let host = endpoint?.encodedHost { return .init(name: host, nameIsVerbatim: true, avatar: .lightning) }
        return .of(destination: destination, ownDomain: "")
    }

    /// The label with the LNURL recipient's picture, as Send shows it.
    func label(picture: UIImage?) -> SendRecipientLabel {
        var shown = label
        shown.image = picture
        return shown
    }
}

struct ShareRecipient: View {
    let request: SharedPaymentRequest
    var detail: String?
    var picture: UIImage?
    @State private var expanded = false

    var body: some View {
        let label = request.label(picture: picture)
        HStack(spacing: 12) {
            SendAvatar(label: label, size: 40)
            VStack(alignment: .leading, spacing: 2) {
                if label.nameIsVerbatim {
                    Text(verbatim: label.name).noahText(SendText.navTitle).fixedSize(horizontal: false, vertical: true)
                } else {
                    Text(LocalizedStringKey(label.name)).noahText(SendText.navTitle)
                        .accessibilityLabel(Text(LocalizedStringKey(label.identity)))
                }
                if let detail {
                    Text(verbatim: detail).noahText(NoahTokens.Typography.sub).foregroundStyle(NoahTokens.Colors.muted).lineLimit(2)
                }
                if request.method != "lightning", let full = SendReview.fullDestination(request.destination, shown: label.name) {
                    let value = request.endpoint?.string ?? full
                    Button { expanded.toggle() } label: {
                        HStack {
                            Text(verbatim: value).lineLimit(expanded ? nil : 1).truncationMode(.middle)
                                .fixedSize(horizontal: false, vertical: true)
                            Image(systemName: expanded ? "chevron.up" : "chevron.down")
                        }
                        .noahText(SendText.mono).foregroundStyle(NoahTokens.Colors.muted)
                        .frame(minHeight: 44).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain).accessibilityLabel(Text(verbatim: value))
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 4)
        .accessibilityIdentifier("send-review-recipient")
    }
}

struct ShareAmount: View {
    @Bindable var model: ShareReview
    let draft: SharedPaymentDraft
    @Environment(\.locale) private var locale
    @FocusState private var editingNote: Bool
    private var sats: UInt64 { UInt64(model.amount) ?? 0 }
    private var insufficient: Bool { sats > draft.available || model.unaffordable == sats }
    private var valid: Bool { draft.limits.contains(sats) && !insufficient && model.note.utf16.count <= draft.noteLimit }

    private func format(_ sats: UInt64) -> String {
        BitcoinAmount.format(sats: Int64(clamping: sats), unit: model.unit, locale: locale)
    }

    private var hint: String? {
        if insufficient { return L10n.text("The selected balance cannot cover this payment and its fee.", locale: model.language) }
        if draft.fixed != nil { return L10n.text("Amount set by payment request", locale: model.language) }
        guard let limits = draft.route?.shownLimits(available: draft.available) else { return nil }
        switch (limits.min, limits.max) {
        case (let min?, let max?): return L10n.text("Between {min} and {max}", format(min), format(max), locale: model.language)
        case (let min?, nil): return L10n.text("Minimum {amount}", format(min), locale: model.language)
        case (nil, let max?): return L10n.text("Maximum {amount}", format(max), locale: model.language)
        default: return nil
        }
    }

    var body: some View {
        VStack(spacing: 8) {
            ShareRecipient(request: draft.request, detail: PaymentEncoding.offerDescription(draft.request.destination), picture: model.picture)
            Text(verbatim: format(sats)).noahText(SendText.summary).lineLimit(1).minimumScaleFactor(0.5)
                .accessibilityIdentifier("send-amount").padding(.top, 4)
            if let hint {
                Text(verbatim: hint).noahText(HomeText.footnote)
                    .foregroundStyle(insufficient ? NoahTokens.Colors.failure : NoahTokens.Colors.muted)
            }
            if draft.noteLimit > 0 {
                HStack {
                    TextField("Add a note", text: $model.note).noahText(NoahTokens.Typography.body)
                        .focused($editingNote).submitLabel(.done).onSubmit { editingNote = false }
                    Text(verbatim: "\(model.note.utf16.count)/\(draft.noteLimit)").noahText(HomeText.footnote)
                        .foregroundStyle(model.note.utf16.count > draft.noteLimit ? NoahTokens.Colors.failure : NoahTokens.Colors.muted)
                }
                .padding(.horizontal, 18).frame(minHeight: 48).glassCompat(in: Capsule())
            }
            if draft.fixed == nil, !editingNote {
                SendKeypad(amount: $model.amount, keyHeight: 46)
            }
            Spacer(minLength: 0)
            SendDetailRow("Available", number: format(draft.available), last: true, wraps: true)
            Button(action: model.prepare) { Text("Review").frame(maxWidth: .infinity) }
                .buttonStyle(HomePillStyle(height: 52, font: NoahTokens.Typography.button))
                .disabled(!valid).accessibilityIdentifier("payment-sheet-review")
        }
    }
}
