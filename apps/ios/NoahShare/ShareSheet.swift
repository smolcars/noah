import SwiftUI

struct ShareSheet: View {
    let model: ShareReview
    let close: () -> Void
    private var completed: Bool { model.receipt != nil }
    private var locale: Locale { Locale(identifier: model.language) }

    var body: some View {
        VStack(spacing: 18) {
            HStack {
                Text("Noah").noahText(NoahTokens.Typography.sheetTitle)
                Spacer()
                if AppVariant.current == .regtest { Text("Regtest").foregroundStyle(NoahTokens.Colors.orangeText) }
                if AppVariant.current == .signet { Text("Signet").foregroundStyle(NoahTokens.Colors.orangeText) }
            }
            Spacer(minLength: 0)
            if let problem = model.problem {
                Image(systemName: "info.circle").font(.largeTitle).accessibilityHidden(true)
                Text(verbatim: problem).multilineTextAlignment(.center)
            } else if let review = model.review {
                details(review)
            } else {
                ProgressView()
            }
            Spacer(minLength: 0)
            if let review = model.review, model.problem == nil, !completed {
                if model.sending {
                    ProgressView("Sending…").frame(minHeight: 58)
                } else {
                    SendHoldButton(amount: format(review.quote.amount), onConfirm: model.confirm)
                }
            }
            Button(completed || model.problem != nil ? "Done" : "Cancel", action: close)
                .font(.headline).frame(minHeight: 44).disabled(model.sending)
        }
        .padding(.horizontal, 24).padding(.vertical, 18)
        .foregroundStyle(NoahTokens.Colors.foreground)
        .background(NoahTokens.Colors.background.ignoresSafeArea())
        .environment(\.locale, locale)
        .animation(.easeOut(duration: 0.18), value: completed)
    }

    private func format(_ sats: UInt64) -> String {
        BitcoinAmount.format(sats: Int64(clamping: sats), unit: model.review?.permit.unit ?? .bip177, locale: locale)
    }

    @ViewBuilder private func details(_ review: SharePayment) -> some View {
        let fee = model.receipt?.fee ?? review.quote.fee
        VStack(spacing: 12) {
            Image(systemName: completed ? "checkmark.circle.fill" : "bolt.fill")
                .font(.system(size: 38)).foregroundStyle(NoahTokens.Colors.orange)
                .frame(width: 74, height: 74).background(NoahTokens.Colors.orangeTint, in: Circle())
                .accessibilityHidden(true)
            if completed { Text("Payment sent").noahText(NoahTokens.Typography.sheetTitle) }
            Text(verbatim: format(review.quote.amount)).noahText(NoahTokens.Typography.balance)
                .minimumScaleFactor(0.5).lineLimit(1).monospacedDigit()
            if review.permit.unit == .bip177 {
                Text(verbatim: BitcoinAmount.satsLine(Int64(clamping: review.quote.amount), locale: locale)).foregroundStyle(NoahTokens.Colors.muted)
            }
            if let memo = review.invoice.memo, !memo.isEmpty {
                Text(verbatim: memo).lineLimit(2).multilineTextAlignment(.center)
            } else { Text("Lightning invoice") }
        }
        VStack(spacing: 14) {
            LabeledContent("Fee", value: format(fee))
            LabeledContent("Total", value: format(review.quote.amount + fee)).fontWeight(.semibold)
            Divider()
            LabeledContent("Payment hash") {
                Text(verbatim: String(review.invoice.hash.prefix(12)) + "…").font(.footnote.monospaced())
            }
        }.padding(18).background(NoahTokens.Colors.soft, in: RoundedRectangle(cornerRadius: 18))
    }
}
