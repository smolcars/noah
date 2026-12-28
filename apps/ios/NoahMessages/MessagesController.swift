import Messages
import SwiftUI

/// Noah inside iMessage: a request from the + menu, or the payment sheet for a bubble you tapped.
final class MessagesController: MSMessagesAppViewController {
    private var host: UIViewController?
    private var payment: ShareReview?
    private var style = MSMessagesAppPresentationStyle.expanded

    override func viewDidLoad() {
        super.viewDidLoad()
        NotificationCenter.default.addObserver(self, selector: #selector(background),
                                               name: .NSExtensionHostDidEnterBackground, object: nil)
    }

    override func didBecomeActive(with conversation: MSConversation) {
        super.didBecomeActive(with: conversation)
        if let message = conversation.selectedMessage { open(message, in: conversation) } else { showRequest() }
    }

    // Messages opens a bubble at the full height, and ignores this until the sheet is on screen.
    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        requestPresentationStyle(style)
    }

    override func didSelect(_ message: MSMessage, conversation: MSConversation) {
        super.didSelect(message, conversation: conversation)
        open(message, in: conversation)
    }

    override func willResignActive(with conversation: MSConversation) {
        super.willResignActive(with: conversation)
        payment?.invalidate()
    }

    @objc private func background() {
        payment?.invalidate()
        if payment?.sending != true { dismiss() }
    }

    private func showRequest() {
        guard payment?.sending != true else { return }
        payment = nil
        let model = MessageRequestModel()
        let screen = MessageRequestView(model: model, bubble: { [weak self] in
            Task {
                guard let created = await model.create() else { return }
                try? await self?.activeConversation?.insert(created.request.message(amount: created.amount, profile: model.profile, session: nil))
                self?.dismiss()
            }
        }, link: { [weak self] in
            Task {
                guard let link = await model.create()?.request.url, let self else { return }
                try? await self.activeConversation?.insertText(link.absoluteString)
                self.dismiss()
            }
        })
        show(language: model.language) { _ in screen }
    }

    private func open(_ message: MSMessage, in conversation: MSConversation) {
        guard payment?.sending != true else { return }
        payment?.invalidate()
        payment = nil
        guard let url = message.url, let request = MessageRequest(url: url) else {
            showRequest()
            return
        }
        let close = { [weak self] in self?.dismiss() ?? () }
        switch (request.paid, message.senderParticipantIdentifier == conversation.localParticipantIdentifier) {
        case (true, true): show { _ in MessageNotice(title: "Paid", message: "You can see this payment in Noah.", close: close) }
        case (true, false): show { _ in MessageNotice(title: "Marked as paid", message: "Open Noah to check that the payment arrived.", close: close) }
        case (false, true): show { _ in MessageNotice(title: "Your payment request", message: "Open Noah to see when it's paid.", close: close) }
        case (false, false): pay(request, session: message.session)
        }
    }

    private func pay(_ request: MessageRequest, session: MSSession?) {
        let model = ShareReview()
        payment = model
        let close = { [weak self] in
            _ = Task {
                // Messages reopens Noah when a bubble is sent, so "Paid" waits until the success screen closes.
                if model.success != nil, let review = model.review { await self?.markPaid(request, review: review, session: session) }
                self?.dismiss()
            }
        }
        show { MessagePayment(model: model, compact: $0, close: close) }
        style = request.hasAmount ? .compact : .expanded
        if viewIfLoaded?.window != nil { requestPresentationStyle(style) }
        Task { await model.preview(.text(request.uri)) }
    }

    private func markPaid(_ request: MessageRequest, review: SharePayment, session: MSSession?) async {
        // Done and the automatic close can both get here.
        guard payment != nil else { return }
        payment = nil
        let permit = review.permit
        let amount = BitcoinAmount.format(sats: Int64(clamping: review.quote.amount), unit: permit.unit, locale: Locale(identifier: permit.language))
        var paid = request
        paid.paid = true
        let message = paid.message(amount: amount, profile: permit.profile, session: session)
        // Messages can refuse to send without a recent touch. Leave it in the text field instead.
        do { try await activeConversation?.send(message) }
        catch { try? await activeConversation?.insert(message) }
    }

    private func show(language: String = LegacyLocale.resolved(), @ViewBuilder _ screen: @escaping (_ compact: Bool) -> some View) {
        host?.willMove(toParent: nil)
        host?.view.removeFromSuperview()
        host?.removeFromParent()
        let content = GeometryReader { window in
            let compact = window.size.height < 392
            ScrollView {
                screen(compact).padding(.horizontal, 24).padding(.vertical, compact ? 8 : 20)
                    .frame(maxWidth: 640, minHeight: window.size.height).frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .foregroundStyle(NoahTokens.Colors.foreground).background(NoahTokens.Colors.sheet)
        .modifier(ExtensionScenePhase())
        .environment(\.locale, Locale(identifier: language))
        let host = UIHostingController(rootView: content)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        self.host = host
    }
}
