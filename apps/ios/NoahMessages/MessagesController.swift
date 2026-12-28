import Messages
import SwiftUI

/// Noah inside iMessage: a request from the + menu, or the payment sheet for a bubble you tapped.
final class MessagesController: MSMessagesAppViewController {
    private struct Payment {
        let model: ShareReview
        let request: MessageRequest
        let session: MSSession?
        let conversation: MSConversation
    }

    private var host: UIViewController?
    private var requesting: MessageRequestModel?
    private var payment: Payment?
    /// Only one task can hold the wallet, so a new bubble waits for the last one to let go.
    private var walletWork: Task<Void, Never>?
    private var style = MSMessagesAppPresentationStyle.expanded
    private var language: String {
        SharedWallet.container.flatMap { try? WalletHandoff(root: $0).read() }?.language ?? LegacyLocale.resolved()
    }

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
        payment?.model.invalidate()
    }

    @objc private func background() {
        payment?.model.invalidate()
        if payment?.model.sending != true { dismiss() }
    }

    /// The success screen counts, because closing it sends "Paid".
    private var paying: Bool { payment.map { $0.model.sending || $0.model.success != nil } ?? false }

    private func retirePayment() {
        guard let model = payment?.model else { return }
        model.invalidate()
        payment = nil
        walletWork = Task { [walletWork] in
            await walletWork?.value
            await model.prepared()
        }
    }

    private func showRequest() {
        guard !paying else { return }
        retirePayment()
        let model = MessageRequestModel()
        requesting = model
        present(.expanded)
        let screen = MessageRequestView(model: model, bubble: { [weak self] in self?.create(model, link: false) },
                                        link: { [weak self] in self?.create(model, link: true) })
        show { _ in screen }
    }

    private func present(_ style: MSMessagesAppPresentationStyle) {
        self.style = style
        if viewIfLoaded?.window != nil { requestPresentationStyle(style) }
    }

    private func create(_ model: MessageRequestModel, link: Bool) {
        guard let conversation = activeConversation else { return }
        walletWork = Task { [walletWork] in
            await walletWork?.value
            // An invoice takes a moment. By then the sheet can be closed, or show a payment.
            if link {
                guard let url = await model.shareLink(), requesting === model, viewIfLoaded?.window != nil else { return }
                requesting = nil
                try? await conversation.insertText(url)
            } else {
                guard let created = await model.create(), requesting === model, viewIfLoaded?.window != nil else { return }
                requesting = nil
                try? await conversation.insert(created.request.message(amount: created.amount, profile: model.profile, language: model.language, session: nil))
            }
            dismiss()
        }
    }

    private func open(_ message: MSMessage, in conversation: MSConversation) {
        guard !paying else { return }
        retirePayment()
        requesting = nil
        guard let url = message.url, let request = MessageRequest(url: url) else {
            showRequest()
            return
        }
        let close = { [weak self] in self?.dismiss() ?? () }
        switch (request.paid, message.senderParticipantIdentifier == conversation.localParticipantIdentifier) {
        case (true, true): show { _ in MessageNotice(title: "Paid", message: "You can see this payment in Noah.", close: close) }
        case (true, false): show { _ in MessageNotice(title: "Marked as paid", message: "Open Noah to check that the payment arrived.", close: close) }
        case (false, true): show { _ in MessageNotice(title: "Your payment request", message: "Open Noah to see when it's paid.", close: close) }
        case (false, false): pay(request, session: message.session, in: conversation)
        }
    }

    private func pay(_ request: MessageRequest, session: MSSession?, in conversation: MSConversation) {
        let model = ShareReview()
        payment = Payment(model: model, request: request, session: session, conversation: conversation)
        let close = { [weak self] in
            _ = Task {
                // Done and the automatic close can both get here. The first one sends "Paid" before the sheet goes.
                guard let self, self.payment?.model === model else { return }
                // Messages reopens Noah when a bubble is sent, so "Paid" waits until the success screen closes.
                await self.markPaid()
                self.dismiss()
            }
        }
        show { MessagePayment(model: model, compact: $0, close: close) }
        present(request.hasAmount ? .compact : .expanded)
        walletWork = Task { [walletWork] in
            await walletWork?.value
            guard payment?.model === model else { return }
            await model.preview(.bubble(request.uri))
        }
    }

    private func markPaid() async {
        guard let paying = payment, paying.model.success != nil, let review = paying.model.review else { return }
        payment = nil
        let permit = review.permit
        let amount = BitcoinAmount.format(sats: Int64(clamping: review.quote.amount), unit: permit.unit, locale: Locale(identifier: permit.language))
        var paid = paying.request
        paid.paid = true
        let message = paid.message(amount: amount, profile: permit.profile, language: permit.language, session: paying.session)
        // Messages can refuse to send without a recent touch. Leave it in the text field instead.
        do { try await paying.conversation.send(message) }
        catch { try? await paying.conversation.insert(message) }
    }

    private func show(@ViewBuilder _ screen: @escaping (_ compact: Bool) -> some View) {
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
