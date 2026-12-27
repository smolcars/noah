import SwiftUI

struct ShareSheet: View {
    let model: ShareReview
    let close: () -> Void
    // A UIKit share host has no SwiftUI scene. Drive the same animation pause
    // rules as Send from the extension host's activation notifications.
    @State private var phase = ScenePhase.active
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var closing = false
    @GestureState private var drag: CGFloat = 0
    // Android's PaymentSheet keeps the tallest step, starting below the header at 392.
    @State private var height: CGFloat = 392
    @State private var viewport: CGFloat = 392

    var body: some View {
        GeometryReader { window in
            ZStack(alignment: .bottom) {
                Color.black.opacity(closing ? 0 : 0.32).ignoresSafeArea()
                    .onTapGesture(perform: dismiss).accessibilityHidden(true)
                VStack(spacing: 0) {
                    header
                    ScrollView {
                        content
                            .padding(.horizontal, 24).padding(.bottom, 16)
                            .frame(maxWidth: .infinity, minHeight: min(height, viewport))
                            .onGeometryChange(for: CGFloat.self) { $0.size.height.rounded(.up) } action: { height = max(height, $0) }
                    }
                    .scrollBounceBehavior(.basedOnSize)
                    .frame(maxHeight: height)
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { viewport = $0 }
                }
                .frame(maxWidth: 640)
                .background {
                    UnevenRoundedRectangle(topLeadingRadius: 28, topTrailingRadius: 28)
                        .fill(NoahTokens.Colors.sheet).ignoresSafeArea(edges: .bottom)
                }
                .offset(y: closing ? window.size.height + window.safeAreaInsets.bottom : drag)
                .allowsHitTesting(!closing)
            }
        }
        .foregroundStyle(NoahTokens.Colors.foreground)
        .accessibilityAction(.escape, dismiss)
        .environment(\.scenePhase, phase)
        .onReceive(NotificationCenter.default.publisher(for: .NSExtensionHostWillResignActive)) { _ in phase = .inactive }
        .onReceive(NotificationCenter.default.publisher(for: .NSExtensionHostDidBecomeActive)) { _ in phase = .active }
        .environment(\.locale, Locale(identifier: model.language))
    }

    private var header: some View {
        VStack(spacing: 0) {
            Capsule().fill(NoahTokens.Colors.muted.opacity(0.6)).frame(width: 32, height: 4)
                .frame(height: 48).accessibilityHidden(true)
            HStack(spacing: 0) {
                if model.draft?.needsInput == true, model.review != nil, !model.sending, model.success == nil, model.problem == nil {
                    Button { model.review = nil } label: {
                        Image(systemName: "chevron.left").frame(width: 44, height: 48)
                    }
                    .buttonStyle(.plain).accessibilityLabel(Text("Back"))
                }
                Text("Pay with Noah").noahText(NoahTokens.Typography.caption)
                    .foregroundStyle(NoahTokens.Colors.muted).accessibilityAddTraits(.isHeader)
                Spacer()
                Button(action: dismiss) {
                    Image(systemName: "xmark").font(.system(size: 17, weight: .medium))
                        .frame(width: 48, height: 48).contentShape(Rectangle())
                }
                .buttonStyle(.plain).disabled(model.sending)
                .foregroundStyle(model.sending ? NoahTokens.Colors.muted : NoahTokens.Colors.foreground)
                .accessibilityLabel(Text("Close")).accessibilityIdentifier("payment-sheet-close")
            }
            .padding(.leading, 24).padding(.trailing, 12)
        }
        .contentShape(Rectangle())
        .simultaneousGesture(DragGesture(coordinateSpace: .global)
            .updating($drag) { value, offset, _ in
                if !model.sending { offset = max(0, value.translation.height) }
            }
            .onEnded { value in
                if max(value.translation.height, value.predictedEndTranslation.height) > 120 { dismiss() }
            })
    }

    private func dismiss() {
        guard !model.sending, !closing else { return }
        model.invalidate()
        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.25), completionCriteria: .removed) {
            closing = true
        } completion: { close() }
    }

    @ViewBuilder private var content: some View {
        if model.continueInApp {
            VStack(alignment: .leading, spacing: 0) {
                Text("Continue in Noah").noahText(SendText.navTitle).padding(.top, 4).accessibilityAddTraits(.isHeader)
                Text("Open Noah and resume your wallet if needed. Review within 10 minutes and before the invoice expires. No payment has been sent.")
                    .noahText(NoahTokens.Typography.sub).padding(.top, 10)
                Spacer(minLength: 12)
                Button(action: dismiss) { Text("Close").frame(maxWidth: .infinity) }
                    .buttonStyle(HomePillStyle(prominent: false, height: 52, font: NoahTokens.Typography.button))
            }
        } else if let problem = model.problem {
            VStack(alignment: .leading, spacing: 0) {
                Text(problem.title).noahText(SendText.navTitle).padding(.top, 4).accessibilityAddTraits(.isHeader)
                Text(verbatim: problem.message).noahText(NoahTokens.Typography.sub)
                    .foregroundStyle(NoahTokens.Colors.failure).padding(.top, 10)
                Spacer(minLength: 12)
                Button(action: dismiss) { Text("Close").frame(maxWidth: .infinity) }
                    .buttonStyle(HomePillStyle(prominent: false, height: 52, font: NoahTokens.Typography.button))
            }
        } else if let review = model.review {
            if model.sending || model.success != nil {
                SendOutcomeView(review: review, success: model.success, done: dismiss, clock: model.clock,
                                unit: review.permit.unit, onLeave: dismiss)
            } else {
                ShareSummary(review: review, confirm: model.confirm)
            }
        } else if let draft = model.draft, draft.needsInput, !model.preparing {
            ShareAmount(model: model, draft: draft)
        } else {
            HStack(spacing: 12) {
                ProgressView().tint(NoahTokens.Colors.foreground)
                Text("Reading payment request…").noahText(NoahTokens.Typography.body).foregroundStyle(NoahTokens.Colors.muted)
            }
            .padding(.bottom, 16)
        }
    }
}

private struct ShareSummary: View {
    let review: SharePayment
    let confirm: () -> Void
    @Environment(\.locale) private var locale

    @State private var fiat: String?

    private var quote: SendQuote { review.quote }
    private func format(_ sats: UInt64) -> String {
        BitcoinAmount.format(sats: Int64(clamping: sats), unit: review.permit.unit, locale: locale)
    }

    private func showFiatUntilExpiry() async {
        fiat = nil
        let variant = AppVariant.current
        guard let defaults = UserDefaults(suiteName: variant.appGroup),
              let snapshot = WidgetSnapshot.read(from: defaults, variant: variant.rawValue),
              snapshot.variant == variant.rawValue, !snapshot.hidden,
              let rate = snapshot.fiat, let expiry = rate.expiresAt, rate.isCurrent(at: .now) else { return }
        fiat = FiatCurrency.display(sats: Int64(clamping: quote.amount), btcPrice: rate.btcPrice, currency: rate.currency, locale: locale)
        do { try await Task.sleep(for: .seconds(max(0, expiry.timeIntervalSinceNow))) } catch { return }
        fiat = nil
    }

    var body: some View {
        VStack(spacing: 0) {
            ShareRecipient(request: review.recipient, detail: SendReview.invoiceDescription(review.payment))
            Text(verbatim: format(quote.amount)).noahText(SendText.summary)
                .lineLimit(1).minimumScaleFactor(0.5).padding(.top, 20)
                .accessibilityAddTraits(.isHeader).accessibilityIdentifier("send-review-title")
            // Reserve the fiat line even when Noah has no price yet.
            Text(verbatim: fiat ?? " ").noahText(NoahTokens.Typography.sub).foregroundStyle(NoahTokens.Colors.muted)
                .accessibilityHidden(fiat == nil)
                .task { await showFiatUntilExpiry() }
                .padding(.top, 6).padding(.bottom, 12)
            let rail = SendMotion.Rail(review.payment)
            SendDetailRow("Via", text: SendOutcomeView.railName(rail), glyph: SendOutcomeView.railGlyph(rail), wraps: true)
            if !review.payment.comment.isEmpty { SendDetailRow("Note", text: review.payment.comment, verbatim: true, wraps: true) }
            SendDetailRow(quote.approximate ? "Estimated fee" : "Fee", number: format(quote.fee), wraps: true)
            SendDetailRow(quote.approximate ? "Estimated total" : "Total", number: format(quote.total), last: true, wraps: true)
            if let note = SendReview.fine(invoiceNote: nil, quote: quote, locale: locale.identifier) {
                Text(verbatim: note).noahText(NoahTokens.Typography.caption).foregroundStyle(NoahTokens.Colors.muted).padding(.top, 8)
            }
            Spacer(minLength: 20)
            SendHoldButton(amount: format(quote.amount), onConfirm: confirm)
        }
    }
}
