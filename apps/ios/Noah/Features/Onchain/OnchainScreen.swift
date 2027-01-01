import SwiftUI

struct OnchainAmountRow: View {
    @Environment(\.locale) private var locale
    @Environment(AppModel.self) private var app
    let title: String
    let sats: UInt64
    var body: some View {
        LabeledContent(
            title, value: BitcoinAmount.format(sats: Int64(clamping: sats), unit: app.amountUnit, locale: locale))
            .monospacedDigit()
    }
}

struct OnchainStatusSection: View {
    let model: OnchainModel
    @State private var discardID: UUID?
    var body: some View {
        if model.loading || model.busy {
            ProgressView().frame(maxWidth: .infinity).accessibilityLabel("Updating wallet")
        }
        ForEach(model.attempts) { attempt in
            Section(
                attempt.overrideAudit != nil ? "Overridden attempt"
                    : attempt.receipt == nil ? "Check operation status" : "Submitted") {
                details(attempt)
                actions(attempt)
            }
            .alert(OnchainOperationJournal.OverrideAudit.titleText, isPresented: Binding(
                get: { discardID == attempt.id }, set: { if !$0 { discardID = nil } })) {
                    Button("Keep attempt", role: .cancel) { discardID = nil }
                    Button(LocalizedStringKey(OnchainOperationJournal.OverrideAudit.confirmationText), role: .destructive) {
                        discardID = nil
                        Task { await model.discardUncertain(attempt.id) }
                    }
            } message: {
                Text(LocalizedStringKey(OnchainOperationJournal.OverrideAudit.warningText))
            }
        }
        if model.estimateFallback != nil {
            Section {
                Text("Fee estimate unavailable")
                Button("Continue without estimate") { Task { await model.continueWithoutEstimate() } }
                    .disabled(model.busy)
            }
        }
        if let error = model.error { Section { Text(LocalizedStringKey(error)).foregroundStyle(NoahColor.destructive) } }
        if let message = model.message { Section { Text(LocalizedStringKey(message)) } }
    }

    @ViewBuilder private func details(_ attempt: OnchainOperationJournal.Attempt) -> some View {
        Text(LocalizedStringKey(attempt.quote.action.title)).font(NoahFont.headline)
        OnchainAmountRow(title: "Reviewed amount", sats: attempt.quote.amount)
        Text(attempt.quote.createdAt, style: .date).font(NoahFont.footnote)
        Text(LocalizedStringKey(attempt.receipt?.message ?? OnchainFailure.uncertain.message)).textSelection(.enabled)
        if attempt.receipt?.broadcastRetryPending == true {
            Text("Boarding submitted, but delivery is unconfirmed. Noah will keep retrying the broadcast. Do not board again.")
        }
        if let audit = attempt.overrideAudit {
            LabeledContent("Repeat protection overridden") {
                Text(audit.overriddenAt, format: .dateTime)
            }
            DisclosureGroup("Override confirmation") {
                Text(LocalizedStringKey(audit.statusMessage))
                Text(LocalizedStringKey(audit.title))
                Text(LocalizedStringKey(audit.warning))
                Text(LocalizedStringKey(audit.confirmation))
            }
        }
        if let fee = attempt.receipt?.arkFee { OnchainAmountRow(title: "Ark fee", sats: fee) }
        if let fee = attempt.receipt?.onchainFee {
            OnchainAmountRow(title: "Actual onchain fee", sats: fee)
        }
        if attempt.quote.action == .board, let receipt = attempt.receipt {
            let amounts = receipt.boardAmounts(quote: attempt.quote)
            OnchainAmountRow(title: "Ark receives", sats: amounts.arkReceives)
            OnchainAmountRow(title: "Total leaving onchain wallet", sats: amounts.totalLeaving)
        }
        if let status = attempt.receipt?.chainStatus { Text(LocalizedStringKey(status.message)) }
        if let error = attempt.chainStatusError { Text(LocalizedStringKey(error)).foregroundStyle(NoahColor.destructive) }
    }

    @ViewBuilder private func actions(_ attempt: OnchainOperationJournal.Attempt) -> some View {
        // An uncertain board still has its exact journaled funding txid (Android parity).
        if let txid = attempt.receipt?.txid ?? attempt.txid {
            ExitTransactionRow(title: "Transaction ID", txid: txid)
            Button("Copy transaction ID") { UIPasteboard.general.string = txid }
            if attempt.receipt != nil {
                Button("Refresh network status") { Task { await model.checkStatus(attempt.id) } }.disabled(model.busy)
            }
        }
        if attempt.receipt?.broadcastRetryPending == true {
            Button("Check status") { Task { await model.checkStatus(attempt.id) } }.disabled(model.busy)
        } else if attempt.receipt != nil {
            Button("Done") { Task { await model.acknowledge(attempt.id) } }.disabled(model.busy)
        } else {
            Text("Noah checks again automatically as your wallet syncs.")
            Button("Check status") { Task { await model.checkStatus(attempt.id) } }.disabled(model.busy)
            // An uncertain board may be partly recorded: only Check status can release it.
            if attempt.overrideAudit == nil, attempt.uncertainBoard != true {
                Button("Override repeat protection…", role: .destructive) { discardID = attempt.id }
                    .disabled(model.busy)
            }
        }
    }
}

struct OnchainReviewSheet: View {
    let quote: OnchainQuote
    let confirm: () -> Void
    var cancelTitle = "Cancel"
    var onCancel: (() -> Void)?
    /// Inside `HomePaneSheet` on wide windows (already provides its own drag handle and background).
    var inPane = false
    @Environment(AppModel.self) private var app
    @Environment(\.locale) private var locale
    @Environment(\.dismiss) private var dismiss
    @State private var height: CGFloat = 300
    @State private var current = true
    @State private var haptics = OnboardingHaptics()

    private struct Row: Identifiable {
        let id: String
        let label: String
        let value: String
        var mono = false
        var numeric = true
        var compact = false
    }

    private var language: String { locale.identifier }
    private var destructive: Bool { quote.action == .startExit || quote.action == .progress || quote.action == .claim }
    private var confirmTitle: String {
        quote.feesUnknown ? (quote.action == .claim ? "Broadcast without estimate" : "Start selected exit") : quote.action.title
    }

    var body: some View {
        if inPane {
            ScrollView { content }
                .scrollBounceBehavior(.basedOnSize)
                .onboardingHaptics(haptics)
                .task(id: quote.id) { await watchExpiry() }
        } else {
            ScrollView {
                content
                    .padding(.top, 22)
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
            }
            .scrollBounceBehavior(.basedOnSize)
            .presentationDetents([.height(min(max(height, 200), 720))])
            .presentationBackground(NoahTokens.Colors.sheet)
            .presentationDragIndicator(.visible)
            .onboardingHaptics(haptics)
            .task(id: quote.id) { await watchExpiry() }
        }
    }

    private var content: some View {
        SettingsSheetBody(title: L10n.text(quote.feesUnknown ? "Continue without estimate?" : quote.action.title, locale: language)) {
            rowsView
            warningsView
        } actions: {
            SettingsSheetButtons(
                cancel: L10n.text(cancelTitle, locale: language),
                action: L10n.text(confirmTitle, locale: language),
                destructive: destructive,
                enabled: current && !app.isWalletSuspended,
                wrap: true,
                actionID: "onchain-confirm",
                onCancel: {
                    haptics.play(.light)
                    onCancel?()
                    if !inPane { dismiss() }
                },
                onAction: {
                    haptics.play(destructive ? .warning : .light)
                    confirm()
                })
        }
    }

    private var rows: [Row] {
        var items: [Row] = [
            Row(id: "amount", label: L10n.text(quote.action == .board ? "Amount boarded" : "Amount selected", locale: language),
                value: money(quote.amount)),
        ]
        if !quote.ids.isEmpty {
            items.append(Row(id: "vtxos", label: L10n.text("VTXOs selected", locale: language), value: "\(quote.ids.count)"))
        }
        if quote.action != .cancel, let fee = quote.fee, let chainFee = quote.chainFee {
            let feeLabel = quote.action == .board ? "Ark fee" : quote.action == .refresh ? "Refresh fee" : "Estimated claim fee"
            items.append(Row(id: "fee", label: L10n.text(feeLabel, locale: language), value: money(fee)))
            if quote.action == .board || quote.action == .startExit || quote.action == .progress {
                let chainLabel = quote.action == .board ? "On-chain fee" : "Estimated broadcast fees"
                items.append(Row(id: "chainFee", label: L10n.text(chainLabel, locale: language), value: money(chainFee)))
            }
            items.append(Row(id: "net", label: L10n.text(quote.action == .board ? "Ark receives" : "Amount after fee", locale: language),
                             value: money(quote.net)))
        }
        if let prepared = quote.prepared, let chainFee = quote.chainFee {
            items.append(Row(id: "total", label: L10n.text("Total leaving onchain wallet", locale: language), value: money(quote.amount + chainFee)))
            items.append(Row(id: "vsize", label: L10n.text("Signed transaction size", locale: language), value: "\(prepared.vsize) vB",
                             numeric: false, compact: true))
            items.append(Row(id: "inputs", label: L10n.text("Funding inputs", locale: language), value: "\(prepared.inputCount)",
                             numeric: false, compact: true))
        }
        if quote.automatic, let chainFee = quote.chainFee {
            items.append(Row(id: "reserve", label: L10n.text("On-chain reserve left", locale: language),
                             value: money(quote.confirmed - quote.amount - chainFee)))
        }
        if let destination = quote.destination {
            items.append(Row(id: "destination", label: L10n.text("Destination", locale: language), value: destination,
                             mono: true, numeric: false, compact: true))
        }
        return items
    }

    private var rowsView: some View {
        let items = rows
        return VStack(spacing: 0) {
            ForEach(Array(items.enumerated()), id: \.element.id) { index, row in
                ReviewDetailRow(label: row.label, value: row.value, mono: row.mono, numeric: row.numeric,
                                compact: row.compact, hairline: index < items.count - 1)
            }
        }
        .padding(.top, 8)
    }

    @ViewBuilder private var warningsView: some View {
        if let warning = quote.externalDestinationWarning {
            SettingsFine(text: L10n.text(warning, locale: language), failure: true)
        }
        if quote.feesUnknown {
            SettingsFine(text: L10n.text(
                "Fee estimate unavailable. Fees and amount to receive are unknown. Continue without an estimate only if you accept this uncertainty.",
                locale: language), failure: true)
            if quote.action == .startExit {
                SettingsFine(text: L10n.text(
                    "Noah couldn't check whether your on-chain balance can cover the fees. Confirmed on-chain funds are needed.",
                    locale: language))
            }
        }
        SettingsFine(text: explanation)
        if quote.action == .startExit || quote.action == .progress || quote.action == .claim {
            if let fee = quote.fee, quote.chainFee != nil, let warning = ExitRules.warning(
                amount: quote.amount, claimFee: fee, totalFee: quote.totalFee,
                claimOnly: quote.action == .claim) {
                SettingsFine(text: L10n.text(warning, locale: language), failure: true)
            }
            if !quote.feesUnknown && !quote.fundable {
                SettingsFine(text: L10n.text(
                    "Additional confirmed onchain funds required. You are starting tracking anyway; fund the wallet before progressing.",
                    locale: language))
            }
        }
        if !current {
            SettingsFine(text: L10n.text(OnchainFailure.changed.message, locale: language), failure: true)
        }
    }

    private func money(_ sats: UInt64) -> String {
        BitcoinAmount.format(sats: Int64(clamping: sats), unit: app.amountUnit, locale: locale)
    }

    private func watchExpiry() async {
        current = quote.isCurrent
        while !Task.isCancelled && current {
            try? await Task.sleep(for: .milliseconds(250))
            current = quote.isCurrent
        }
    }

    // swiftlint:disable line_length - copy literals stay whole: translations.mjs reads each as a single string
    static func boardSelectionNote(_ quote: OnchainQuote, locale: String) -> String {
        if !quote.selectedOutpoints.isEmpty {
            return quote.boardAll == true
                ? " " + L10n.text("Moves only the selected confirmed coins and deducts the onchain fee from them, with no change output.", locale: locale)
                : " " + L10n.text("Uses only the selected confirmed coins. Any remainder returns as on-chain change.", locale: locale)
        }
        return quote.boardAll == true
            ? " " + L10n.text("MAX uses confirmed funds only and deducts the onchain fee from that balance.", locale: locale)
            : ""
    }

    private var explanation: String {
        switch quote.action {
        case .board:
            L10n.text(
                "Move onchain bitcoin into Ark using this exact signed funding transaction. The boarding amount includes the Ark fee; the onchain fee is paid in addition. Funds become spendable after the board completes. This review expires after two minutes.",
                locale: language)
                + Self.boardSelectionNote(quote, locale: language)
        case .refresh:
            L10n.text("This refreshes the selected VTXOs in a delegated Ark round.", locale: language)
        case .startExit:
            if quote.feesUnknown {
                L10n.text(
                    "Once started, Noah progresses the exit on its own, including in the background when the system lets it, broadcasting and fee-bumping exit transactions and paying fees from your onchain balance. Only the claim fee is deducted from the recovered value. Cancellation is possible only until the final exit transaction is broadcast.",
                    locale: language)
            } else {
                L10n.text(
                    "Once started, Noah progresses the exit on its own, including in the background when the system lets it, broadcasting and fee-bumping exit transactions and paying fees from your onchain balance. The fees shown are estimates and may change. Only the claim fee is deducted from the recovered value. Cancellation is possible only until the final exit transaction is broadcast.",
                    locale: language)
            }
        case .progress:
            L10n.text(
                "This may broadcast or fee-bump Bitcoin transactions required by the emergency exit process. Fees are paid from your onchain balance. Cancellation is possible only before the final exit transaction is broadcast.",
                locale: language)
        case .claim:
            L10n.text("This broadcasts the claim transaction. Earlier broadcast fees are not deducted again.", locale: language)
        case .cancel:
            L10n.text(
                "Cancel this exit before its final transaction is broadcast. The VTXO remains spendable. The wallet will recheck whether cancellation is still possible.",
                locale: language)
        }
    }
    // swiftlint:enable line_length
}

private struct ReviewDetailRow: View {
    let label: String
    let value: String
    var mono = false
    var numeric = true
    var compact = false
    var hairline = true

    var body: some View {
        Group {
            if mono {
                ViewThatFits(in: .horizontal) {
                    inline(wrapLabel: false)
                    stacked
                }
            } else {
                // Keep amounts intact across locales and Dynamic Type sizes: fit on one line, wrap
                // the label beside the value, or stack when accessibility text leaves no room.
                ViewThatFits(in: .horizontal) {
                    inline(wrapLabel: false)
                    inline(wrapLabel: true)
                    stacked
                }
            }
        }
        .overlay(alignment: .bottom) { if hairline { HomeHairline() } }
        .accessibilityElement(children: .combine)
    }

    private var labelText: some View {
        Text(verbatim: label)
            .noahText(compact ? NoahTokens.Typography.sub : NoahTokens.Typography.body)
            .foregroundStyle(NoahTokens.Colors.muted)
            .multilineTextAlignment(.leading)
    }

    @ViewBuilder private var valueText: some View {
        if mono {
            Text(verbatim: value)
                .font(compact ? ActivityDetailText.monoSmall : ActivityDetailText.mono)
                .foregroundStyle(NoahTokens.Colors.foreground)
                .lineLimit(1)
                .textSelection(.enabled)
        } else {
            Text(verbatim: value)
                .noahText(numeric ? HomeText.amount : compact ? NoahTokens.Typography.control : NoahTokens.Typography.label)
                .monospacedDigit()
                .foregroundStyle(NoahTokens.Colors.foreground)
                .lineLimit(1)
                .textSelection(.enabled)
        }
    }

    private func inline(wrapLabel: Bool) -> some View {
        HStack(alignment: wrapLabel ? .firstTextBaseline : .center, spacing: 18) {
            if wrapLabel {
                labelText.fixedSize(horizontal: false, vertical: true)
                    .frame(minWidth: 110, maxWidth: .infinity, alignment: .leading)
            } else {
                labelText.fixedSize()
                Spacer(minLength: 0)
            }
            valueText.fixedSize()
        }
        .frame(minHeight: compact ? 44 : 48)
        .padding(.vertical, wrapLabel ? 10 : 0)
    }

    private var stacked: some View {
        VStack(alignment: .leading, spacing: 2) {
            labelText.fixedSize(horizontal: false, vertical: true).padding(.top, 10)
            Group {
                if mono {
                    IdentifierText(value: value, selectable: true)
                } else {
                    Text(verbatim: value)
                        .noahText(numeric ? HomeText.amount : compact ? NoahTokens.Typography.control : NoahTokens.Typography.label)
                        .monospacedDigit()
                        .foregroundStyle(NoahTokens.Colors.foreground)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.bottom, 10)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// Shared review presentation also invalidates quotes on backgrounding or navigation.
struct OnchainScreen: ViewModifier {
    @Environment(\.scenePhase) private var phase
    @Environment(AppModel.self) private var app
    let model: OnchainModel
    /// Settings' pages present their own review (Renew, Move to Ark) in a pane-aware sheet.
    var presentsReview = true
    /// More to reload when pulled (a VTXO read by ID).
    var refresh: (() async -> Void)?
    func body(content: Content) -> some View {
        content
            .disabled(app.isWalletSuspended)
            .task {
                await model.load()
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(60)) } catch { return }
                    if phase == .active && !model.busy && model.quote == nil { await model.load() }
                }
            }
            // A renew, an exit step or arriving funds show at once, not at the next minute (keyed as History's observer).
            .task(id: app.summary == nil ? nil : app.walletSessionRevision) {
                guard app.summary != nil else { return }
                await model.observeChanges { phase == .active && !model.busy && model.quote == nil }
            }
            .refreshable {
                model.invalidate()
                await model.load()
                await refresh?()
            }
            .onChange(of: phase) { _, new in
                model.invalidate()
                model.sceneChanged()
                // Back in the app: read again once the foreground sync lets go of the wallet (the read waits for it).
                if new == .active, !model.busy { Task { await model.load() } }
            }
            .onChange(of: app.isWalletSuspended) { _, suspended in
                if suspended { model.invalidate() }
            }
            .onChange(of: app.summary?.fingerprint) { _, _ in model.invalidate() }
            .onDisappear { model.invalidate() }
            .sheet(item: Binding(get: { presentsReview ? model.quote : nil }, set: { if $0 == nil { model.invalidate() } })) {
                quote in
                OnchainReviewSheet(quote: quote) { Task { await model.confirm() } }
            }
    }
}
