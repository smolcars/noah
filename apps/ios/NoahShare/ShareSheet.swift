import SwiftUI

struct ShareSheet: View {
    let model: ShareReview
    let close: () -> Void
    // A UIKit share host has no SwiftUI scene. Drive the same animation pause
    // rules as Send from the extension host's activation notifications.
    @State private var phase = ScenePhase.active

    var body: some View {
        Group {
            if let problem = model.problem {
                VStack(spacing: 18) {
                    Spacer()
                    Image(systemName: "info.circle").font(.largeTitle).accessibilityHidden(true)
                    Text(verbatim: problem).noahText(NoahTokens.Typography.body).multilineTextAlignment(.center)
                    Spacer()
                    Button(action: close) { Text("Done").frame(maxWidth: .infinity) }
                        .buttonStyle(HomePillStyle(height: 52, font: NoahTokens.Typography.button))
                }
                .padding(20)
            } else if let review = model.review {
                if model.sending || model.receipt != nil {
                    SendOutcomeView(review: review, receipt: model.receipt, done: close, clock: model.clock,
                                    unit: review.permit.unit, onLeave: close)
                } else {
                    SendReview(payment: review.invoice.payment, quote: review.quote, label: .lightningInvoice,
                               unit: review.permit.unit, cancel: close, confirm: model.confirm)
                }
            } else {
                VStack {
                    SendIconButton(systemName: "chevron.left", label: "Back", id: "send-review-back", action: close)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .padding(.horizontal, 20).padding(.top, 4)
            }
        }
        .foregroundStyle(NoahTokens.Colors.foreground)
        .background(NoahTokens.Colors.background.ignoresSafeArea())
        .environment(\.scenePhase, phase)
        .onReceive(NotificationCenter.default.publisher(for: .NSExtensionHostWillResignActive)) { _ in phase = .inactive }
        .onReceive(NotificationCenter.default.publisher(for: .NSExtensionHostDidBecomeActive)) { _ in phase = .active }
        .environment(\.locale, Locale(identifier: model.language))
    }
}
