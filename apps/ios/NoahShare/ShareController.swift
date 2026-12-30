import LocalAuthentication
import SwiftUI
import UniformTypeIdentifiers

final class ShareController: UIViewController {
    private let model = ShareReview()
    private var loading: Task<Void, Never>?
    private var finished = false

    override func viewDidLoad() {
        super.viewDidLoad()
        isModalInPresentation = true
        view.backgroundColor = .clear
        let host = UIHostingController(rootView: ShareSheet(model: model) { [weak self] in self?.finish() })
        addChild(host)
        host.view.backgroundColor = .clear
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        NotificationCenter.default.addObserver(self, selector: #selector(background),
                                               name: .NSExtensionHostDidEnterBackground, object: nil)
        let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
        let attachments = items.flatMap { $0.attachments ?? [] }
        if attachments.isEmpty, items.count == 1, let text = items.first?.attributedContentText?.string {
            accept(.text(text))
        } else if attachments.count == 1, let item = attachments.first {
            read(item, text: items.count == 1 ? items.first?.attributedContentText?.string : nil)
        } else {
            model.fail(SharedPaymentRequest.Failure.unsupported)
        }
    }

    private func read(_ item: NSItemProvider, text: String?) {
        if item.hasItemConformingToTypeIdentifier(UTType.image.identifier) {
            item.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { [weak self] data, _ in
                Task { @MainActor in self?.accept(data.map(Input.image)) }
            }
        } else if item.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
            item.loadItem(forTypeIdentifier: UTType.url.identifier) { [weak self] object, _ in
                let url = (object as? URL)?.absoluteString ?? object as? String
                Task { @MainActor in self?.accept(url.map(Input.text)) }
            }
        } else if item.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
            // UIActivityViewController can advertise plain text without vending a String through loadObject.
            item.loadItem(forTypeIdentifier: UTType.plainText.identifier) { [weak self] object, _ in
                let value = object as? String ?? (object as? Data).flatMap { String(data: $0, encoding: .utf8) } ?? text
                Task { @MainActor in self?.accept(value.map(Input.text)) }
            }
        } else {
            accept(nil)
        }
    }

    enum Input: Sendable {
        case text(String), bubble(String), image(Data)

        func request() throws -> SharedPaymentRequest {
            switch self {
            case .text(let text): try SharedPaymentRequest(text)
            case .bubble(let uri): try SharedPaymentRequest(uri, bubble: true)
            case .image(let data): try SharedPaymentRequest.read(data)
            }
        }
    }

    private func accept(_ input: Input?) {
        guard !finished else { return }
        guard let input else {
            model.fail(SharedPaymentRequest.Failure.unsupported)
            return
        }
        loading = Task { await model.preview(input) }
    }

    @objc private func background() {
        model.invalidate()
        if !model.sending { finish() }
    }

    private func finish() {
        guard !finished, !model.sending else { return }
        finished = true
        loading?.cancel()
        model.invalidate()
        extensionContext?.completeRequest(returningItems: [])
    }
}

extension WalletHandoff.Permit {
    @MainActor func unlock(_ authentication: LAContext) async throws {
        guard authenticate else { return }
        let reason = L10n.text("Unlock Noah", locale: language)
        guard (try? await authentication.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)) == true else {
            throw SharedPaymentRequest.Failure.authentication
        }
    }
}

@MainActor @Observable final class ShareReview {
    let clock = SendMotionClock()
    var draft: SharedPaymentDraft?
    var amount = ""
    var unaffordable: UInt64?
    var note = ""
    var unit: BitcoinAmountUnit { permit?.unit ?? .bip177 }
    var preparing = false
    var review: SharePayment?
    /// The LNURL recipient's picture, decoded once for the recipient row and the stage.
    var picture: UIImage?
    private var permit: WalletHandoff.Permit?
    private var preparation: Task<Void, Never>?
    var success: SharePayment.Success?
    var sending = false
    var continueInApp = false
    var problem: (title: LocalizedStringKey, message: String)?
    var language = LegacyLocale.resolved()
    private let budget = RecurringSubmissionBudget()
    private let authentication = LAContext()

    func invalidate() {
        preparation?.cancel()
        budget.revoke()
        authentication.invalidate()
    }

    /// When preparing the review has let go of the wallet.
    func prepared() async { await preparation?.value }

    func preview(_ input: ShareController.Input) async {
        do {
            let invoice = try await Task.detached { try input.request() }.value
            guard let root = SharedWallet.container else { throw SharedPaymentRequest.Failure.unavailable }
            try Task.checkCancellation()
            let location = WalletDataLocation(variant: .current)
            if !FileManager.default.fileExists(atPath: location.directory.path) {
                // Noah doesn't check that a bubble's address is unpaid. It does check an invoice.
                let request = if case .bubble(let uri) = input { try SharedPaymentRequest(uri) } else { invoice }
                try PendingSharedInvoice(root: root).save(request)
                continueInApp = true
                return
            }
            let permit = try await WalletHandoff(root: root).readWhenReleased()
            language = permit.language
            try await permit.unlock(authentication)
            try Task.checkCancellation()
            let draft = try await SharePayment.draft(invoice, permit: permit)
            self.permit = permit
            self.draft = draft
            if let fixed = draft.fixed { amount = String(fixed) }
            if !draft.needsInput { prepare() }
            if let metadata = draft.route?.metadata {
                picture = await Task.detached(priority: .utility) { LnurlPayImage.decode(metadata) }.value
            }
        } catch { fail(error) }
    }

    func edit() {
        guard let review, !sending, success == nil, problem == nil else { return }
        if draft?.route != nil { draft?.previousPayment = review.payment }
        self.review = nil
    }

    func prepare() {
        guard !preparing, !sending, budget.isAvailable, review == nil, let draft, let permit, let sats = UInt64(amount) else { return }
        preparing = true
        preparation = Task { [note] in
            defer { preparing = false }
            do {
                review = try await SharePayment.review(draft, sats: sats, note: note, permit: permit)
            } catch SendFailure.insufficient where draft.fixed == nil { unaffordable = sats }
            catch let error as SharedPaymentRequest.Failure { fail(error) }
            catch let error as SendFailure { fail(error) }
            catch { fail(SharedPaymentRequest.Failure.failed("Unable to prepare this payment. Check the destination and available funds.")) }
        }
    }

    func confirm() {
        guard let review, budget.isAvailable, !sending, success == nil, problem == nil else { return }
        clock.start()
        sending = true
        Task {
            defer { sending = false }
            do { success = try await review.pay(budget: budget) }
            catch WalletSession.OpenError.busy { fail(SharedPaymentRequest.Failure.unavailable) }
            catch let error as SendNotSubmitted { fail(error.reason) }
            catch let error as SendFailure { fail(error) }
            catch let error as SharedPaymentRequest.Failure { fail(error) }
            catch { fail(SharedPaymentRequest.Failure.pending) }
        }
    }

    func fail(_ error: Error) {
        var title: LocalizedStringKey = "Noah can't pay this request"
        let message: String
        switch error {
        case SharedPaymentRequest.Failure.unsupported: message = "Unsupported recipient"
        case SharedPaymentRequest.Failure.expired: message = "This Lightning invoice has expired. Request a new invoice."
        case SharedPaymentRequest.Failure.paid: message = "Already paid"
        case SharedPaymentRequest.Failure.failed(let reason): message = reason
        case SharedPaymentRequest.Failure.pending:
            title = "Payment may have been sent"
            message = SendReceipt.uncertainMessage
        case SharedPaymentRequest.Failure.authentication: message = "Authentication failed. Please try again."
        case let failure as SendFailure: message = failure.localizedDescription
        default: message = "Noah's wallet isn't ready. Open Noah and try again."
        }
        problem = (title, L10n.text(message, locale: language))
    }
}
