import LocalAuthentication
import SwiftUI
import UniformTypeIdentifiers

final class ShareController: UIViewController {
    private let model = ShareReview()
    private var loading: Task<Void, Never>?

    override func viewDidLoad() {
        super.viewDidLoad()
        isModalInPresentation = true
        let host = UIHostingController(rootView: ShareSheet(model: model) { [weak self] in self?.finish() })
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        NotificationCenter.default.addObserver(self, selector: #selector(background),
                                               name: .NSExtensionHostDidEnterBackground, object: nil)
        let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
        let attachments = items.flatMap { $0.attachments ?? [] }
        guard attachments.count == 1, let item = attachments.first,
              item.hasItemConformingToTypeIdentifier(UTType.image.identifier) else {
            model.fail(SharedInvoice.Failure.unsupported)
            return
        }
        item.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { [weak self] data, _ in
            Task { @MainActor in
                guard let self else { return }
                self.loading = Task { await self.model.preview(data) }
            }
        }
    }

    @objc private func background() {
        model.invalidate()
        if !model.sending { finish() }
    }

    private func finish() {
        loading?.cancel()
        model.invalidate()
        extensionContext?.completeRequest(returningItems: [])
    }
}

@MainActor @Observable final class ShareReview {
    let clock = SendMotionClock()
    var review: SharePayment?
    var receipt: SendReceipt?
    var sending = false
    var problem: String?
    var language = LegacyLocale.resolved()
    private let budget = RecurringSubmissionBudget()
    private let authentication = LAContext()

    func invalidate() {
        budget.revoke()
        authentication.invalidate()
    }

    func preview(_ data: Data?) async {
        do {
            guard let data else { throw SharedInvoice.Failure.unsupported }
            let invoice = try await Task.detached { try SharedInvoice.read(data) }.value
            guard let root = SharedWallet.container else { throw SharedInvoice.Failure.unavailable }
            let permit = try WalletHandoff(root: root).read()
            language = permit.language
            if permit.authenticate {
                let reason = L10n.text("Unlock Noah", locale: language)
                guard (try? await authentication.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)) == true else {
                    throw SharedInvoice.Failure.authentication
                }
            }
            try Task.checkCancellation()
            review = try await SharePayment.review(invoice, permit: permit)
        } catch { fail(error) }
    }

    func confirm() {
        guard let review, !sending, receipt == nil, problem == nil else { return }
        clock.start()
        sending = true
        Task {
            defer { sending = false }
            do { receipt = try await review.pay(budget: budget) }
            catch WalletSession.OpenError.busy { fail(SharedInvoice.Failure.unavailable) }
            catch let error as SendNotSubmitted { fail(error.reason) }
            catch let error as SendFailure { fail(error) }
            catch let error as SharedInvoice.Failure { fail(error) }
            catch { fail(SharedInvoice.Failure.pending) }
        }
    }

    func fail(_ error: Error) {
        let message: String
        switch error {
        case SharedInvoice.Failure.unsupported: message = "Unsupported recipient"
        case SharedInvoice.Failure.expired: message = "This Lightning invoice has expired. Request a new invoice."
        case SharedInvoice.Failure.paid: message = "Invoice already paid"
        case SharedInvoice.Failure.failed(let reason): message = reason
        case SharedInvoice.Failure.pending: message = SendReceipt.uncertainMessage
        case SharedInvoice.Failure.authentication: message = "Authentication failed. Please try again."
        case let failure as SendFailure: message = failure.localizedDescription
        default: message = "Noah's wallet isn't ready. Open Noah and try again."
        }
        problem = L10n.text(message, locale: language)
    }
}
