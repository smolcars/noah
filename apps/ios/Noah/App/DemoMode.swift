import BarkBoltFFI
import Foundation
import Observation
import SwiftUI

/// Shared demo data loaded from `apps/assets/demo/demo-mode.json`; never persisted or written to the wallet.
struct DemoModeData: Decodable, Equatable, Sendable {
    struct Transaction: Decodable, Equatable, Sendable {
        let id: String
        let type: String
        let amount: Int64
        let minutesAgo: Int64
        let direction: String
        let source: String
        let destination: String?
        let description: String?
        let invoice: String?
        let movementKind: String?
        let offchainFeeSat: Int64?
        let confirmationHeight: UInt32?
        let txid: String?
        let payerName: String?
        let payerIdentifier: String?
        let comment: String?
    }

    let address: String
    let ownDomain: String
    let arkSpendableSats: UInt64
    let onchainConfirmedSats: UInt64
    let arkAddress: String
    let onchainAddress: String
    let suggestions: [String]
    let avatars: [String: String]
    let shuffleAvatars: [String]
    let btcPrices: [String: Double]
    let transactions: [Transaction]

    var balance: WalletBalance {
        WalletBalance(
            ark: WalletBalance.Ark(
                spendable: arkSpendableSats, needsRefresh: 0, pendingLightningSend: 0, claimableLightningReceive: 0,
                pendingInRound: 0, pendingExit: 0, pendingBoard: 0, pendingArkoorSend: 0, pendingOffboard: 0),
            onchain: WalletBalance.Onchain(confirmed: onchainConfirmedSats, pending: 0, total: onchainConfirmedSats))
    }

    var receiveRequest: ReceiveRequest {
        ReceiveRequest(arkAddress: arkAddress, onchainAddress: onchainAddress)
    }

    func btcPrice(for currency: String) -> Double {
        btcPrices[currency] ?? btcPrices["USD"] ?? 98_420
    }

    func history(now: Date = Date(), currency: String = "USD") -> [HistoryTransaction] {
        let rate = btcPrice(for: currency)
        return transactions.map { item in
            let at = now.addingTimeInterval(-Double(item.minutesAgo) * 60)
            let outgoing = item.direction == "outgoing"
            let fee = item.offchainFeeSat ?? 0
            let effective = outgoing ? -(item.amount + fee) : item.amount
            let confirmed = item.confirmationHeight != nil
            let payer = (item.payerName != nil || item.payerIdentifier != nil || item.comment != nil)
                ? LnurlPayReceive.checked(name: item.payerName, identifier: item.payerIdentifier, comment: item.comment) : nil
            let repeatPayment = outgoing && item.type == "Lnurl" ? item.destination.map {
                RepeatPayment(destination: $0, comment: "", amountMode: "SATS", amountInput: String(item.amount), amountSat: item.amount)
            } : nil
            let invoiceDest = item.invoice.map { [HistoryTransaction.Destination(destination: $0, amount_sat: item.amount, paymentMethod: "invoice")] }
            return HistoryTransaction(
                id: item.id, type: item.type, amount: item.amount, date: HistoryRules.isoDate(at), direction: item.direction,
                sortTimestamp: at.timeIntervalSince1970 * 1000, source: item.source, txid: item.txid, destination: item.destination ?? item.invoice,
                btcPrice: rate, movementStatus: item.source == "onchain-wallet" ? nil : "successful", movementKind: item.movementKind,
                intendedBalanceSat: outgoing ? -item.amount : item.amount, effectiveBalanceSat: effective,
                offchainFeeSat: item.source == "onchain-wallet" ? nil : fee,
                sentTo: outgoing ? invoiceDest : nil, receivedOn: outgoing ? nil : invoiceDest,
                balanceChangeSat: item.source == "onchain-wallet" ? item.amount : nil,
                hasConfirmation: confirmed ? true : nil, confirmationHeight: item.confirmationHeight,
                repeatPayment: repeatPayment, paymentDescription: item.description, lnurlPay: payer)
        }
    }

    static func decode(_ data: Data) throws -> Self {
        try JSONDecoder().decode(Self.self, from: data)
    }

    static func load(from bundle: Bundle = .main) -> Self {
        if let url = bundle.url(forResource: "demo-mode", withExtension: "json"),
           let raw = try? Data(contentsOf: url),
           let decoded = try? decode(raw) {
            return decoded
        }
        return fallback
    }

    private static let fallback = Self(
        address: "noah@noahwallet.io", ownDomain: "noahwallet.io", arkSpendableSats: 348_500, onchainConfirmedSats: 75_000,
        arkAddress: "ark1p0demo00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000",
        onchainAddress: "bc1qdemo0000000000000000000000000000000000",
        suggestions: ["satoshi@noahwallet.io", "dove@noahwallet.io", "jonah@noahwallet.io", "raven@noahwallet.io"],
        avatars: [:], shuffleAvatars: [],
        btcPrices: ["USD": 98_420], transactions: [])
}

/// Isolated in-memory Demo Mode shell for screenshots and demos: mounts Home, Activity, Receive, and Send over
/// sample data with mainnet chrome (no Regtest/Signet badge). Never touches Bark, settings, widgets, Siri, or backups.
struct DemoModeView: View {
    @Environment(AppModel.self) private var app
    @State private var demo = DemoModeState()
    @State private var showingExit = false
    @State private var savedBalanceHidden = false

    var body: some View {
        let data = demo.data
        let price = data.btcPrice(for: app.preferredCurrency)
        let summary = demo.summary
        WalletTabs(history: demo.history, home: demo.home, send: demo.send, receive: demo.receive)
            .environment(demo.ledger)
            .environment(\.homeFixture, HomeFixture(
                summary: summary, walletError: nil, needsRecoveryPhraseBackup: false, updateRequired: false,
                address: data.address, avatarBase64: demo.ledger.accountAvatarBase64, hideVariantBadge: true, hideEmailPrompt: true,
                onSettings: { showingExit = true }))
            .environment(\.sendReceiveFixture, SendReceiveFixture(
                summary: summary, history: demo.rows, fees: [.ark: 0, .lightning: 3, .onchain: 420],
                btcPrice: price, address: data.address, ownDomain: data.ownDomain, suggestions: data.suggestions))
            .environment(\.activityFixture, ActivityFixture(ownDomain: data.ownDomain))
            .onAppear {
                savedBalanceHidden = app.isBalanceHidden
                demo.ledger.currency = app.preferredCurrency
            }
            .onChange(of: app.preferredCurrency) { _, next in demo.ledger.currency = next }
            .alert(L10n.text("Exit demo mode?", locale: app.localeIdentifier), isPresented: $showingExit) {
                Button(L10n.text("Leave demo mode", locale: app.localeIdentifier), role: .destructive) {
                    app.isBalanceHidden = savedBalanceHidden
                    app.isDemoMode = false
                }
                Button(L10n.text("Cancel", locale: app.localeIdentifier), role: .cancel) {}
            } message: {
                Text(L10n.text("Returns to your wallet without saving any demo data.", locale: app.localeIdentifier))
            }
    }
}

/// Pure, nonisolated helpers for Demo Mode's simulated payments and LNURL resolution.
enum DemoMode {
    static func fee(for payment: SendPayment) -> UInt64 {
        switch payment.method {
        case "ark": 0
        case "onchain": 420
        default: max(1, payment.amount / 1_000)
        }
    }

    static func receipt(payment: SendPayment, quote: SendQuote, movementID: UInt32) -> SendReceipt {
        switch payment.method {
        case "ark":
            SendReceipt(amount: quote.amount, movementID: movementID, fee: 0, proof: .submitReturnedArkSuccess)
        case "onchain":
            SendReceipt(
                amount: quote.amount,
                txid: String(repeating: "d", count: 56) + String(format: "%08x", movementID),
                movementID: movementID, fee: quote.fee, proof: .submitReturnedTxid)
        default:
            SendReceipt(
                amount: quote.amount,
                paymentHash: PaymentEncoding.invoice(payment.destination)?.hash ?? String(repeating: "e", count: 64),
                movementID: movementID, fee: quote.fee, proof: .actualMovement)
        }
    }

    static func reconcile(_ attempt: SendPaymentController.Attempt) -> SendPaymentController.Resolution {
        attempt.receipt.map(SendPaymentController.Resolution.paid) ?? .failed
    }

    static func sentRowType(method: String, hasRepeat: Bool) -> String {
        if hasRepeat || method == "lnurl" { return "Lnurl" }
        switch method {
        case "ark": return "Arkoor"
        case "onchain": return "Onchain"
        default: return "Bolt11"
        }
    }

    static func resolve(_ destination: String, data: DemoModeData) async throws -> SendRecipientRoute {
        try await Task.sleep(for: .milliseconds(180))
        let cleaned = SendDestination.cleaned(destination).lowercased()
        let parts = cleaned.split(separator: "@", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2, parts.allSatisfy({ !$0.isEmpty }),
              let callback = URL(string: "https://\(parts[1])/.well-known/lnurlp/\(parts[0])") else {
            throw SendFailure.invalid
        }
        let isOwn = parts[1] == data.ownDomain.lowercased()
        let arkAddress = isOwn ? data.arkAddress : nil
        let arkOption = isOwn ? SendArkOption(id: "bark", minMsat: 1_000, maxMsat: 100_000_000_000, reportMethod: LnurlPayReport.method) : nil
        let metadata = lnurlMetadata(address: cleaned, avatarBase64: data.avatars[cleaned])
        return SendRecipientRoute(
            destination: cleaned, minMsat: 1_000, maxMsat: 100_000_000_000, commentAllowed: 144,
            arkAddress: arkAddress, callback: callback, metadata: metadata, arkOption: arkOption)
    }

    private static func lnurlMetadata(address: String, avatarBase64: String?) -> String? {
        var entries: [[String]] = [
            ["text/identifier", address],
            ["text/plain", "Paying satoshis to \(address)"],
        ]
        if let avatarBase64, !avatarBase64.isEmpty {
            entries.append(["image/png;base64", avatarBase64])
        }
        guard let encoded = try? JSONSerialization.data(withJSONObject: entries) else { return nil }
        return String(data: encoded, encoding: .utf8)
    }
}

@MainActor
@Observable
final class DemoLedger {
    let data: DemoModeData
    var currency = "USD"
    var displayName = "Noah"
    var accountAvatarBase64: String?
    private(set) var balance: WalletBalance
    private(set) var rows: [HistoryTransaction]
    private var nextMovementID: UInt32 = 900
    private var recordedReceipts: Set<String> = []
    @ObservationIgnored weak var history: HistoryModel?
    @ObservationIgnored weak var send: SendModel?

    var summary: WalletSession.Summary {
        WalletSession.Summary(network: .bitcoin, fingerprint: "demo0000", balance: balance)
    }

    init(data: DemoModeData, now: Date) {
        self.data = data
        accountAvatarBase64 = data.avatars[data.address]
        balance = data.balance
        rows = data.history(now: now)
    }

    func takeMovementID() -> UInt32 {
        nextMovementID += 1
        return nextMovementID
    }

    func quote(_ payment: SendPayment) throws -> SendQuote {
        let fee = DemoMode.fee(for: payment)
        let available = payment.source == .onchain ? balance.onchain.confirmed : balance.ark.spendable
        let amount = payment.max ? (available > fee ? available - fee : 0) : payment.amount
        guard amount > 0, amount + fee <= available else { throw SendFailure.insufficient }
        return SendQuote(amount: amount, fee: fee, total: amount + fee)
    }

    func recordSent(payment: SendPayment, receipt: SendReceipt) {
        let key = receipt.movementID.map(String.init) ?? receipt.txid
        if let key, !recordedReceipts.insert(key).inserted { return }
        let fee = receipt.fee ?? 0
        debitBalance(source: payment.source, debit: receipt.amount + fee)
        rows.insert(sentRow(payment: payment, receipt: receipt, fee: fee), at: 0)
        if let history { Task { await history.refresh() } }
    }

    private func debitBalance(source: SendSource?, debit: UInt64) {
        if source == .onchain {
            let left = balance.onchain.confirmed > debit ? balance.onchain.confirmed - debit : 0
            balance = WalletBalance(ark: balance.ark, onchain: WalletBalance.Onchain(confirmed: left, pending: 0, total: left))
        } else {
            let left = balance.ark.spendable > debit ? balance.ark.spendable - debit : 0
            balance = WalletBalance(
                ark: WalletBalance.Ark(
                    spendable: left, needsRefresh: 0, pendingLightningSend: 0, claimableLightningReceive: 0,
                    pendingInRound: 0, pendingExit: 0, pendingBoard: 0, pendingArkoorSend: 0, pendingOffboard: 0),
                onchain: balance.onchain)
        }
        send?.arkBalance = balance.ark.spendable
        send?.onchainBalance = balance.onchain.confirmed
        send?.onchainTotal = balance.onchain.total
    }

    private func sentRow(payment: SendPayment, receipt: SendReceipt, fee: UInt64) -> HistoryTransaction {
        let now = Date()
        let onchainSource = payment.source == .onchain
        var repeatPayment = HistoryMetadata.parse(payment.repeatMetadata ?? "").repeatPayment
        repeatPayment?.amountSat = Int64(receipt.amount)
        let amount = Int64(receipt.amount)
        let feeSat = Int64(fee)
        return HistoryTransaction(
            id: "demo-sent-\(takeMovementID())", type: DemoMode.sentRowType(method: payment.method, hasRepeat: repeatPayment != nil),
            amount: amount, date: HistoryRules.isoDate(now), direction: "outgoing",
            sortTimestamp: now.timeIntervalSince1970 * 1000, source: onchainSource ? "onchain-wallet" : "ark",
            txid: receipt.txid, destination: repeatPayment?.destination ?? payment.destination,
            btcPrice: data.btcPrice(for: currency), movementId: onchainSource ? nil : receipt.movementID,
            movementStatus: onchainSource ? nil : "successful",
            movementKind: payment.method == "onchain" && !onchainSource ? "offboard" : nil,
            intendedBalanceSat: -amount, effectiveBalanceSat: -(amount + feeSat),
            offchainFeeSat: onchainSource ? nil : feeSat, onchainFeeSat: onchainSource ? feeSat : nil,
            balanceChangeSat: onchainSource ? -(amount + feeSat) : nil,
            hasConfirmation: onchainSource ? true : nil, repeatPayment: repeatPayment)
    }
}

@MainActor
private struct DemoModeState {
    let ledger: DemoLedger
    let history: HistoryModel
    let home: HomeModel
    let receive: ReceiveModel
    let send: SendModel

    var data: DemoModeData { ledger.data }
    var rows: [HistoryTransaction] { ledger.rows }
    var summary: WalletSession.Summary { ledger.summary }

    init(data: DemoModeData = DemoModeData.load(), now: Date = Date()) {
        let ledger = DemoLedger(data: data, now: now)
        self.ledger = ledger
        let history = HistoryModel(dependencies: HistoryModel.Dependencies(
            load: { await MainActor.run { ledger.rows } },
            sync: {},
            changes: { AsyncThrowingStream { continuation in continuation.onTermination = { _ in } } },
            blockTime: { _ in nil },
            price: { _, currency in data.btcPrice(for: currency) },
            currentPrice: { currency in data.btcPrice(for: currency) }))
        self.history = history
        home = HomeModel(dependencies: HomeModel.Dependencies(
            price: { currency in data.btcPrice(for: currency) },
            rounds: { [] },
            backup: { PersistedBackupState() },
            retryBackup: {},
            autoBoards: { [] },
            backgroundSnapshot: { WalletBackgroundActivity.Snapshot(isRunning: false, completionRevision: 0) }))
        let baseRequest = data.receiveRequest
        receive = ReceiveModel(dependencies: ReceiveModel.Dependencies(
            addresses: { baseRequest },
            invoice: { current, amountSat, description in
                ReceiveRequest(
                    arkAddress: current.arkAddress, onchainAddress: current.onchainAddress,
                    amountSat: amountSat, description: description,
                    lightningInvoice: "lnbc\(amountSat)n1pdemo00000000000000000000000000000000000000000000000000000000",
                    paymentHash: "demo-hash")
            },
            completions: { _ in AsyncThrowingStream { continuation in continuation.onTermination = { _ in } } }))
        let controller = SendPaymentController(dependencies: SendPaymentController.Dependencies(
            prepare: { _, _ in SendSnapshot(movementIDs: []) },
            pay: { payment, quote, _ in
                try await Task.sleep(for: .milliseconds(650))
                let movementID = await MainActor.run { ledger.takeMovementID() }
                return DemoMode.receipt(payment: payment, quote: quote, movementID: movementID)
            },
            reconcile: { DemoMode.reconcile($0) },
            read: { nil },
            write: { _ in },
            paid: { payment, receipt in
                Task { @MainActor in ledger.recordSent(payment: payment, receipt: receipt) }
            }))
        let send = SendModel(
            controller: controller,
            resolveRecipient: { destination in try await DemoMode.resolve(destination, data: data) },
            quotePayment: { payment in try await MainActor.run { try ledger.quote(payment) } },
            discardQuote: { _ in },
            offerAmount: { _ in nil },
            payerIdentity: { LnurlPayerIdentity() },
            arkDestination: { rail, _, _, _, _ in
                switch rail {
                case .address(let address): SendArkDestination(address: address)
                case .option: SendArkDestination(address: data.arkAddress)
                }
            })
        send.arkBalance = ledger.balance.ark.spendable
        send.onchainBalance = ledger.balance.onchain.confirmed
        send.onchainTotal = ledger.balance.onchain.total
        ledger.history = history
        ledger.send = send
        self.send = send
    }
}

struct DemoProfileView: View {
    private enum Sheet: String, Identifiable { case name, picture; var id: Self { self } }

    let ledger: DemoLedger
    @Environment(\.locale) private var locale
    @Environment(\.settings) private var parentSettings
    @Environment(\.dismiss) private var dismiss
    @State private var sheet: Sheet?
    @State private var showingMyCode = false
    @State private var nameDraft = ""
    @State private var picturePreview: String?
    @State private var shuffleIndex = 0
    @State private var toast: HomeToast?
    @State private var haptics = OnboardingHaptics()

    private var language: String { locale.identifier }
    private var address: String { ledger.data.address }
    private var username: String { address.split(separator: "@").first.map(String.init) ?? address }
    private var walletKey: String { "03" + String(repeating: "7c", count: 32) }
    private var pool: [String] {
        ledger.data.shuffleAvatars.isEmpty ? [ledger.accountAvatarBase64].compactMap(\.self) : ledger.data.shuffleAvatars
    }

    var body: some View {
        SettingsScroll {
            header
            details
            SettingsFine(text: L10n.text("Your email is only for urgent alerts about your wallet.", locale: language))
        }
        .settingsChrome(nil)
        .background(NoahTokens.Colors.background.ignoresSafeArea())
        .navigationBarBackButtonHidden(parentSettings.wide)
        .environment(\.settingsSubpage, true)
        .environment(\.settings, SettingsNavigator(
            live: parentSettings.live, wide: parentSettings.wide, leadingWidth: parentSettings.leadingWidth,
            select: { _ in }, open: { _ in }, back: goBack,
            swap: { _, _ in }, leave: { _ in }, close: goBack, myCode: { showingMyCode = true }, map: {}, receive: goBack,
            toast: { showToast($0) }))
        .foregroundStyle(NoahTokens.Colors.foreground)
        .tint(NoahTokens.Colors.foreground)
        .navigationDestination(isPresented: $showingMyCode) {
            DemoMyCodeView(address: address, displayName: ledger.displayName)
        }
        .overlay(alignment: .top) {
            if let toast { HomeToastView(text: toast.text).padding(.top, 8).id(toast.id) }
        }
        .task(id: toast?.id) {
            guard let current = toast else { return }
            do { try await Task.sleep(for: .seconds(current.seconds)) } catch { return }
            if toast?.id == current.id { toast = nil }
        }
        .onboardingHaptics(haptics)
        .settingsSheet(item: $sheet) { page in
            switch page {
            case .picture: pictureSheet
            case .name: nameSheet
            }
        }
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 0) {
            Button {
                picturePreview = nil
                shuffleIndex = pool.firstIndex(of: ledger.accountAvatarBase64 ?? "") ?? 0
                sheet = .picture
            } label: {
                SettingsInitial(name: username, size: 84, avatarBase64: ledger.accountAvatarBase64)
                    .overlay(alignment: .bottomTrailing) {
                        Image(systemName: "arrow.clockwise").font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(NoahTokens.Colors.background).frame(width: 28, height: 28)
                            .background(NoahTokens.Colors.foreground, in: Circle())
                    }
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text(verbatim: L10n.text("Profile picture", locale: language)))
            .padding(.top, 6)
            Text(verbatim: ledger.displayName.isEmpty ? username : ledger.displayName)
                .noahText(SettingsText.heroName).padding(.top, 16)
            Text(verbatim: address).noahText(NoahTokens.Typography.sub)
                .foregroundStyle(NoahTokens.Colors.muted).padding(.top, 2)
        }
    }

    private var details: some View {
        VStack(spacing: 0) {
            SettingsDetailRow(label: L10n.text("Name", locale: language),
                              value: ledger.displayName.isEmpty ? L10n.text("Add", locale: language) : ledger.displayName) {
                haptics.play(.light)
                nameDraft = ledger.displayName
                sheet = .name
            }
            SettingsDetailRow(label: L10n.text("Lightning address", locale: language), value: address, copy: address)
            SettingsDetailRow(label: L10n.text("Email", locale: language), value: address, copy: address,
                              glyph: "checkmark.circle.fill", glyphColor: NoahTokens.Colors.orange)
            SettingsDetailRow(label: L10n.text("Wallet key", locale: language), value: walletKey, mono: true, copy: walletKey)
            SettingsDetailRow(label: L10n.text("My code", locale: language), value: "", glyph: "qrcode", hairline: false) {
                haptics.play(.light)
                showingMyCode = true
            }
        }
        .padding(.top, 22)
    }

    private var pictureSheet: some View {
        SettingsSheetBody(title: L10n.text("Profile picture", locale: language),
                          line: L10n.text("Anyone with your Lightning address can see this picture.", locale: language)) {
            SettingsInitial(name: username, size: 168, avatarBase64: picturePreview ?? ledger.accountAvatarBase64)
                .frame(maxWidth: .infinity).padding(.top, 20)
            Button {
                guard pool.count > 1 else { return }
                shuffleIndex = (shuffleIndex + 1) % pool.count
                picturePreview = pool[shuffleIndex]
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: "arrow.clockwise").accessibilityHidden(true)
                    Text(verbatim: L10n.text("Shuffle", locale: language))
                }
            }
            .buttonStyle(OnboardingSecondaryButtonStyle(height: NoahTokens.Size.button))
            .disabled(pool.count <= 1)
            .padding(.top, 16)
        } actions: {
            SettingsSheetButtons(cancel: L10n.text("Cancel", locale: language), action: L10n.text("Save", locale: language),
                                 enabled: picturePreview != nil, onCancel: { sheet = nil }) {
                if let picturePreview {
                    ledger.accountAvatarBase64 = picturePreview
                    haptics.play(.success)
                    showToast("Saved")
                    sheet = nil
                }
            }
        }
    }

    private var nameSheet: some View {
        SettingsSheetBody(title: L10n.text("Name", locale: language),
                          line: L10n.text("Shown to people you pay.", locale: language)) {
            SettingsField(placeholder: L10n.text("Name", locale: language), text: $nameDraft)
                .onChange(of: nameDraft) { _, value in
                    let limited = ProfileView.limitedName(value)
                    if limited != value { nameDraft = limited }
                }
        } actions: {
            SettingsSheetButtons(cancel: L10n.text("Cancel", locale: language), action: L10n.text("Save", locale: language),
                                 onCancel: { sheet = nil }) {
                ledger.displayName = nameDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                haptics.play(.success)
                showToast("Saved")
                sheet = nil
            }
        }
    }

    private func goBack() {
        if parentSettings.live { parentSettings.back() } else { dismiss() }
    }

    private func showToast(_ text: String) { toast = HomeToast(text: text) }
}

private struct DemoMyCodeView: View {
    let address: String
    let displayName: String
    @Environment(\.locale) private var locale
    @State private var copied = false

    var body: some View {
        GeometryReader { geometry in
            let qrSide = AdaptiveLayout.qrSide(availableHeight: geometry.size.height - 80)
            ScrollView {
                AdaptiveColumns { _ in
                    StyledQRCode(content: address)
                        .frame(maxWidth: qrSide, maxHeight: qrSide).padding(20)
                        .background(.white, in: RoundedRectangle(cornerRadius: 28))
                        .frame(maxWidth: .infinity)
                    details
                }
                .padding(24).frame(maxWidth: AdaptiveLayout.pairedWidth).frame(maxWidth: .infinity)
            }
        }
        .navigationTitle("QR Code").navigationBarTitleDisplayMode(.inline)
        .background(NoahColor.background.ignoresSafeArea())
    }

    private var details: some View {
        VStack(spacing: 28) {
            if !displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Text(verbatim: displayName).font(NoahFont.title)
            }
            Button {
                UIPasteboard.general.string = address
                copied = true
            } label: {
                Text(verbatim: copied ? L10n.text("Copied", locale: locale.identifier) : QRHubModel.displayAddress(address))
                    .multilineTextAlignment(.center).font(NoahFont.headline)
            }
            .accessibilityIdentifier("qr-copy-address")
            .task(id: copied) {
                guard copied else { return }
                do { try await Task.sleep(for: .milliseconds(1_800)) } catch { return }
                copied = false
            }
            Text("This QR contains only your Lightning address.")
                .font(NoahFont.footnote).foregroundStyle(NoahColor.mutedForeground)
                .multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
    }
}
