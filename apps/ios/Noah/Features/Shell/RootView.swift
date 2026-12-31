import SwiftUI

/// Picks onboarding, the wallet tabs or a blocking message from `AppModel`.
struct RootView: View {
    @Environment(AppModel.self) private var model
    private var lock: WalletLock { model.walletLock }
    @State private var showingDelete = false
    @State private var paymentTap = PaymentTapRoute.shared
    @State private var siriPay: SiriPayRoute
    @Environment(\.scenePhase) private var scenePhase

    init(siriPay: SiriPayRoute = .shared) { _siriPay = State(initialValue: siriPay) }

    /// One onboarding instance across these phases, so a restore's closing
    /// moment survives the switch to `.wallet`.
    private var showsOnboarding: Bool {
        model.phase == .onboarding || model.phase == .blocked(.seedWithoutWalletData) || model.holdsOnboardingAfterRestore
    }

    var body: some View {
        Group {
            if model.isDemoMode {
                DemoModeView()
                    .environment(\.locale, Locale(identifier: model.localeIdentifier))
            } else {
                liveBody
            }
        }
        .onChange(of: scenePhase) { previous, phase in
            if model.isDemoMode, previous != phase, phase == .background { lock.background() }
        }
        .onChange(of: model.isDemoMode) { wasDemo, isDemo in
            if wasDemo, !isDemo, model.showsWallet, lock.policy.locked, scenePhase == .active {
                Task { await lock.unlock() }
            }
        }
    }

    private var liveBody: some View {
        Group {
            if showsOnboarding {
                OnboardingFlow(model: model, storedSeed: model.phase == .blocked(.seedWithoutWalletData))
            } else {
                phaseView
            }
        }
        .onOpenURL {
            model.paymentLink.receive($0, gate: model.paymentLinkGate)
            model.widgetRoute.receive($0, gate: model.paymentLinkGate, variant: model.variant)
        }
        // Launch ending in onboarding or a gate drops a link held through it. Initial: the phase swaps this Group's child.
        .onChange(of: model.paymentLinkGate, initial: true) { _, gate in
            if gate == .ignore { _ = model.paymentLink.take(gate); _ = model.widgetRoute.take(gate); paymentTap.drop() }
        }
        // Siri's Pay takes the payment-link route, with the gate a link would meet.
        .onChange(of: siriPay.pending, initial: true) { _, pay in
            guard let pay else { return }
            siriPay.pending = nil
            model.paymentLink.receive(pay, gate: model.paymentLinkGate)
        }
        // A payment notification tapped behind onboarding or a gate is dropped, as a link would be.
        .onChange(of: paymentTap.pending) { _, tap in if tap != nil && model.paymentLinkGate == .ignore { paymentTap.drop() } }
        .onReceive(NotificationCenter.default.publisher(for: AppServices.esploraReopened)) { _ in
            Task { await model.walletConfigurationChanged() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
            if scenePhase == .active { Task { await model.retrySecureStorage() } }
        }
        .safeAreaInset(edge: .bottom) {
            if model.phase == .blocked(.secureStorageUnavailable) {
                Button("Retry") { Task { await model.retrySecureStorage() } }
                    .padding()
            }
            if model.phase == .blocked(.seedWithoutWalletData) || model.phase == .blocked(.walletDataWithoutSeed) {
                Button("Delete wallet", role: .destructive) { showingDelete = true }
                    .padding()
            }
        }
        .sheet(isPresented: $showingDelete) { DeleteWalletSheet().padding(.top, 22).presentationDetents([.medium]) }
        .modifier(WalletContentProtection(covered: model.showsWallet && lock.policy.locked))
        .environment(lock)
        .environment(\.locale, Locale(identifier: model.localeIdentifier))
        .background(WalletLockOverlay(lock: lock, visible: model.showsWallet && lock.policy.locked,
                                      protectOnBackground: model.showsWallet && lock.policy.enabled))
        // Face ID as soon as the wallet shows, not after launch's server setup and the first sync pass.
        .onChange(of: model.showsWallet) { _, shown in
            if shown && lock.policy.locked && scenePhase == .active { Task { await lock.unlock() } }
        }
        .onChange(of: lock.policy) { Task { await model.prepareShareAfterExit() } }
        .onChange(of: scenePhase, initial: true) { previous, phase in
            // A background wake can mount the root view. Leave the legacy wallet in place until the user opens Noah.
            if phase == .active { Task { await model.start() } }
            guard previous != phase else { return }
            if phase != .active { model.appBecameInactive() }
            if phase == .background { lock.background(); model.appEnteredBackground() }
            if phase == .active {
                model.localeIdentifier = LegacyLocale.resolved()
                Task { await lock.refresh() } // Face ID enrolment or permission may have changed in Settings.
                Task {
                    if model.showsWallet && lock.policy.locked { await lock.unlock() }
                    await model.appBecameActive()
                }
            }
        }
    }

    @ViewBuilder private var phaseView: some View {
        switch model.phase {
        // One branch, so the preview's tabs stay (and Home's entrance plays once) when the open finishes.
        case .launching where model.showsLaunchPreview, .wallet:
            if model.pushPermission.blocksWallet(initialized: true) {
                PushNotificationsRequiredView()
            } else {
                WalletTabs()
            }
        case .launching:
            if model.customServerUnresponsive {
                VStack(spacing: 16) {
                    Text(model.switchingToDefaultServer ? L10n.text("The server isn't responding; switching back…") : L10n
                        .text("The custom server isn't responding."))
                    Button("Use default server") { model.useDefaultEsploraServer() }
                        .disabled(model.switchingToDefaultServer)
                }.padding()
            } else { NoahColor.background.ignoresSafeArea() }
        case .onboarding:
            EmptyView()
        case .blocked(let state):
            LaunchMessageView(state: state)
        case .restoreIncomplete:
            LaunchMessageView(
                title: model.walletError == nil ? "Restore didn't finish" : "Wallet cleanup didn't finish",
                message: LocalizedStringKey(model
                    .walletError ??
                    "Noah couldn't finish or undo an interrupted restore. Your wallet files were left as they are. Restart Noah to try again."))
        }
    }
}

/// Home, Receive, Send, Activity, each with its own navigation stack. Wide
/// windows (the iPhone Duo open or half-open) hide the system tab bar, which
/// would cross the fold, and draw the same tabs as a glass bar in the leading pane.
struct WalletTabs: View {
    enum Tab: Hashable, CaseIterable {
        case home, receive, send, history

        var title: LocalizedStringKey {
            switch self {
            case .home: "Home"
            case .receive: "Receive"
            case .send: "Send"
            case .history: "Activity"
            }
        }

        var symbol: String {
            switch self {
            case .home: "house"
            case .receive: "arrow.down.left"
            case .send: "arrow.up.right"
            case .history: "list.bullet"
            }
        }
    }

    @Environment(AppModel.self) private var app
    @Environment(\.scenePhase) private var scenePhase
    @State private var history: HistoryModel
    /// Home's in-memory "new" set; Activity shares it.
    @State private var tracker = HomeActivityTracker()
    /// Settings' live row values, for every tab that opens a Settings page.
    @State private var settingsSummary = SettingsSummary()
    @State private var activityHidesBar = false
    /// Settings, pushed on Home, hides the phone's tab bar.
    @State private var homeHidesBar = false
    /// Home's and Receive's models; screenshot fixtures pass fakes for these and Send's.
    private let home: HomeModel?
    private let receive: ReceiveModel?
    @State private var pendingRepeatPayment: RepeatPayment?
    @State private var send: SendModel
    @State private var scanBlocked = false
    /// The blocked request was an OS link, not a scan.
    @State private var linkBlocked = false
    @State private var openingRequest = false
    @State private var selection: Tab
    @State private var settingsRoute = SettingsRoute.shared
    @State private var paymentTap = PaymentTapRoute.shared
    @State private var window = OnboardingLayout(size: .zero, insets: EdgeInsets())

    init(history: HistoryModel? = nil, home: HomeModel? = nil, send: SendModel? = nil, receive: ReceiveModel? = nil,
         tab: Tab = .home) {
        _history = State(initialValue: history ?? HistoryModel(dependencies: .live(
            session: .shared, client: AppServices.shared.client, variant: .current)))
        self.home = home
        self.receive = receive
        _send = State(initialValue: send ?? SendModel())
        _selection = State(initialValue: tab)
    }

    /// The launch preview is read-only until the open's identity checks pass: no tab changes, touches or accessibility actions.
    private var tab: Binding<Tab> {
        Binding(get: { selection }, set: { if !app.showsLaunchPreview { selection = $0 } })
    }

    var body: some View {
        TabView(selection: tab) {
            SwiftUI.Tab(Tab.home.title, systemImage: Tab.home.symbol, value: .home) {
                HomeView(isActive: selection == .home, onScan: scanned, onOpenHistory: { selection = .history },
                         onRepeatPayment: repeatPayment, onReceive: { selection = .receive }, home: home)
                    .disabled(app.showsLaunchPreview)
                    .onPreferenceChange(ActivityHidesTabBar.self) { homeHidesBar = $0 }
                    .modifier(WideTabContent(wide: window.wide, padsForBar: false, barHidden: homeHidesBar))
            }
            SwiftUI.Tab(Tab.receive.title, systemImage: Tab.receive.symbol, value: .receive) {
                NavigationStack { ReceiveView(isActive: selection == .receive, model: receive) }
                    .modifier(WideTabContent(wide: window.wide, padsForBar: false))
            }
            SwiftUI.Tab(Tab.send.title, systemImage: Tab.send.symbol, value: .send) {
                NavigationStack { SendView(model: send, isActive: selection == .send) { selection = .home } }
                    .modifier(WideTabContent(wide: window.wide, padsForBar: false, barHidden: send.hidesTabBar))
            }
            SwiftUI.Tab(Tab.history.title, systemImage: Tab.history.symbol, value: .history) {
                TransactionsView(onReceive: { selection = .receive }, onRepeatPayment: repeatPayment)
                    .onPreferenceChange(ActivityHidesTabBar.self) { activityHidesBar = $0 }
                    .modifier(WideTabContent(wide: window.wide, padsForBar: false, barHidden: activityHidesBar))
            }
        }
        // The bar is monochrome like the wide bar; WideTabContent gives the tabs back the brand tint.
        .tint(NoahTokens.Colors.foreground)
        .overlay(alignment: .bottomLeading) {
            if window.wide {
                WideTabBar(selection: tab)
                    .frame(width: max(0, window.size.width / 2 - window.insets.leading))
                    .padding(.bottom, 18)
                    .ignoresSafeArea(.keyboard)
            }
        }
        .allowsHitTesting(!app.showsLaunchPreview)
        .onboardingWindow($window)
        .onChange(of: pendingRepeatPayment) { _, _ in consumeRepeatPayment() }
        .onChange(of: send.controller.locked) { _, _ in
            consumeRepeatPayment()
            if !app.isDemoMode { Task { await app.prepareShareAfterExit() } }
        }
        .onChange(of: send.busy) { _, _ in consumeRepeatPayment() }
        .alert("Payment in progress", isPresented: $scanBlocked) {
            Button("OK", role: .cancel) {}
        } message: { Text(Self.blockedMessage(link: linkBlocked)) }
        .onChange(of: app.paymentLink.pending != nil && app.paymentLinkGate == .open, initial: true) { _, ready in
            if ready, let request = app.paymentLink.takeRequest(.open) { open(request.link, link: true, sats: request.sats) }
        }
        .onChange(of: canResumeSharedInvoice, initial: true) { _, ready in
            if ready { Task { await resumeSharedInvoice() } }
        }
        .onChange(of: app.widgetRoute.pending != nil && app.paymentLinkGate == .open, initial: true) { _, ready in
            if ready, let destination = app.widgetRoute.take(.open) { open(destination) }
        }
        // A payment notification opens Activity on its payment; like a widget's Home it never leaves a payment under way.
        .onChange(of: paymentTap.pending != nil && app.paymentLinkGate == .open, initial: true) { _, ready in
            guard ready, let tap = paymentTap.pending else { return }
            paymentTap.pending = nil
            guard WidgetRoute.tab(for: .home, send: send, approvalOpen: app.paymentLink.approvalOpen) != nil else { return }
            paymentTap.activity = tap
            selection = .history
        }
        .environment(history)
        .environment(tracker)
        .environment(settingsSummary)
        .environment(\.scanPayment, ScanPaymentAction(handle: scanned))
        // Activity's links and a recurring payment notification: Home opens the page with Settings beneath.
        .onChange(of: settingsRoute.page != nil, initial: true) { _, pending in if pending, !app.isDemoMode { selection = .home } }
        .task(id: app.isDemoMode || app.summary == nil || scenePhase != .active ? nil : app.walletSessionRevision) {
            guard !app.isDemoMode, app.summary != nil, scenePhase == .active else { return }
            await AppServices.shared.observeLnurlPayReceives()
        }
        .task(id: app.isDemoMode ? -1 : (app.summary == nil ? nil : app.walletSessionRevision)) {
            guard app.isDemoMode || app.summary != nil else { return }
            await history.observe()
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                Task { await history.refresh() }
            }
        }
        .tint(NoahColor.brand)
        .tabBarMinimizeOnScrollIfAvailable()
    }

    static func blockedMessage(link: Bool) -> LocalizedStringKey {
        link ? "Finish the current payment before opening another payment request." : "Finish the current payment before scanning another request."
    }

    private func scanned(_ value: String) { open(value, link: false) }

    // A saved request can wait for an unlock, a resumed wallet or another payment to finish.
    private var canResumeSharedInvoice: Bool {
        scenePhase == .active && app.paymentLinkGate == .open && !openingRequest && pendingRepeatPayment == nil
            && app.paymentLink.canResumeShare(in: send)
    }

    private func resumeSharedInvoice() async {
        // This task can outlive the active scene phase captured by the view while it waits for the lock.
        func ready() -> Bool { ForegroundExecution.isActive && canResumeSharedInvoice }
        guard let root = SharedWallet.container else { return }
        let pending = PendingSharedInvoice(root: root)
        guard let saved = await pending.load(while: ready), ready() else { return }
        selection = .send
        if await PaymentLinkRoute.apply(saved.invoice.handoff, to: send, fromShare: true) { pending.acknowledge(saved) }
    }

    private func open(_ value: String, link: Bool, sats: UInt64? = nil) {
        selection = .send
        openingRequest = true
        Task {
            defer { openingRequest = false }
            let applied = link ? await PaymentLinkRoute.apply(value, to: send, sats: sats) : await QRScanRoute.apply(value, to: send)
            if !applied { linkBlocked = link; scanBlocked = true }
        }
    }

    /// A widget's tap picks a tab and never discards anything (`WidgetRoute.tab`); Send's camera opens only over a draft.
    private func open(_ destination: WidgetRoute.Destination) {
        guard let tab = WidgetRoute.tab(for: destination, send: send, approvalOpen: app.paymentLink.approvalOpen) else { return }
        selection = tab
        if destination == .scan, WidgetRoute.scans(send) { send.scanning = true }
    }

    private func consumeRepeatPayment() {
        send.consumeRepeatPayment(&pendingRepeatPayment, currency: app.preferredCurrency)
    }

    private func repeatPayment(_ details: RepeatPayment) {
        pendingRepeatPayment = details
        selection = .send
    }
}

private struct LaunchMessageView: View {
    let title: LocalizedStringKey
    let message: LocalizedStringKey

    init(title: LocalizedStringKey, message: LocalizedStringKey) {
        self.title = title
        self.message = message
    }

    init(state: LaunchState) {
        self.init(title: Self.title(for: state), message: Self.message(for: state))
    }

    var body: some View {
        GeometryReader { geometry in
            ScrollView {
                VStack(spacing: 12) {
                    Text(title)
                        .font(NoahFont.title)
                        .foregroundStyle(NoahColor.foreground)
                    Text(message)
                        .font(NoahFont.body)
                        .foregroundStyle(NoahColor.mutedForeground)
                        .multilineTextAlignment(.center)
                        .textSelection(.enabled)
                }
                .padding(32)
                .readableWidth()
                .frame(minHeight: geometry.size.height)
            }
        }
        .background(NoahColor.background.ignoresSafeArea())
    }

    private static func title(for state: LaunchState) -> LocalizedStringKey {
        switch state {
        case .seedWithoutWalletData: "Recovery phrase found"
        case .walletDataWithoutSeed: "Recovery phrase needed"
        case .secureStorageUnavailable: "Waiting for secure storage"
        case .invalidSeed: "Wallet recovery needed"
        case .seedConflict: "Conflicting wallet data"
        case .existingWallet, .onboarding: ""
        }
    }

    private static func message(for state: LaunchState) -> LocalizedStringKey {
        switch state {
        case .seedWithoutWalletData:
            "Use the recovery phrase stored on this device to restore your backup."
        case .walletDataWithoutSeed:
            // swiftlint:disable:next line_length - one literal: translations.mjs reads copy as a single string
            "Wallet data exists on this device, but its recovery phrase is missing. Noah won't replace these files. Keep your recovery phrase and contact support for help recovering this wallet."
        case .secureStorageUnavailable:
            "Noah can't read its secure storage yet. Unlock your device to continue."
        case .invalidSeed:
            // swiftlint:disable:next line_length - one literal: translations.mjs reads copy as a single string
            "Support code: SEED_INVALID. The stored recovery phrase could not be validated. Keep this app installed and contact Noah support at github.com/smolcars/noah. Never send anyone your recovery phrase, private keys, or a wallet database."
        case .seedConflict:
            // swiftlint:disable:next line_length - one literal: translations.mjs reads copy as a single string
            "Support code: WALLET_CONFLICT. Noah found wallet records that cannot be safely matched. Keep this app installed and contact Noah support at github.com/smolcars/noah. Never send anyone your recovery phrase, private keys, or a wallet database."
        case .existingWallet, .onboarding:
            ""
        }
    }
}

/// Wide windows: no system tab bar, and other tabs keep their content clear of the glass bar.
/// Home, Receive and Send keep their own leading pane clear of it. Send hides the phone
/// tab bar on its steps after Amount. Every tab's content keeps the brand tint the bar dropped.
private struct WideTabContent: ViewModifier {
    let wide: Bool
    var padsForBar = true
    var barHidden = false

    func body(content: Content) -> some View {
        content
            .tint(NoahColor.brand)
            .toolbarVisibility(wide || barHidden ? .hidden : .automatic, for: .tabBar)
            .safeAreaPadding(.bottom, wide && padsForBar ? WideTabBar.clearance : 0)
    }
}

/// The four tabs as a Liquid Glass bar at the bottom of the leading pane (prototype `.ph.duo .tabs`).
private struct WideTabBar: View {
    static let clearance: CGFloat = 80
    @Binding var selection: WalletTabs.Tab
    @Namespace private var lens
    @State private var haptics = OnboardingHaptics()
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.locale) private var locale

    var body: some View {
        let tabs = WalletTabs.Tab.allCases
        GlassGroup {
            HStack(spacing: 0) {
                ForEach(Array(tabs.enumerated()), id: \.element) { index, tab in
                    Button {
                        guard selection != tab else { return }
                        haptics.play(.selection)
                        withAnimation(NoahTokens.Motion.travel(reduceMotion)) { selection = tab }
                    } label: {
                        VStack(spacing: 2) {
                            Image(systemName: tab.symbol).accessibilityHidden(true).font(.system(size: 19, weight: .medium)).frame(height: 24)
                            Text(tab.title).noahText(HomeText.tab).lineLimit(1)
                        }
                        .foregroundStyle(NoahTokens.Colors.foreground)
                        .frame(maxWidth: .infinity, minHeight: 52)
                        .background {
                            if selection == tab {
                                Capsule().fill(NoahTokens.Colors.foreground.opacity(0.08))
                                    .matchedGeometryEffect(id: "lens", in: lens)
                            }
                        }
                        .contentShape(Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(selection == tab ? .isSelected : [])
                    // The position a system tab bar announces ("2 of 4").
                    .accessibilityValue(Text(verbatim: L10n.text("{n} of {total}", index + 1, tabs.count, locale: locale.identifier)))
                    .accessibilityIdentifier("wide-tab-\(tab)")
                }
            }
            .padding(.horizontal, 6)
            .frame(width: 288, height: 62)
            .glassCompat(in: Capsule())
        }
        .onboardingHaptics(haptics)
        .accessibilityElement(children: .contain)
        .accessibilityAddTraits(.isTabBar)
    }
}

extension View {
    /// Rows scrolling under the floating tab bar fade out over 24 pt above it, then meet a backing that's opaque
    /// across the bar's whole footprint (the bottom safe area), so its glass never samples or slices text.
    /// The scroll content's own bottom padding (32 pt) lets the last row rise clear of the fade.
    func tabBarScrollEdge() -> some View {
        overlay {
            GeometryReader { proxy in
                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    LinearGradient(colors: [NoahTokens.Colors.background.opacity(0), NoahTokens.Colors.background],
                                   startPoint: .top, endPoint: .bottom)
                        .frame(height: 24)
                    NoahTokens.Colors.background.frame(height: proxy.safeAreaInsets.bottom)
                }
                .ignoresSafeArea(edges: .bottom)
            }
            .allowsHitTesting(false)
            .accessibilityHidden(true)
        }
    }
}

private extension View {
    @ViewBuilder
    func tabBarMinimizeOnScrollIfAvailable() -> some View {
        if #available(iOS 26, *) {
            tabBarMinimizeBehavior(.onScrollDown)
        } else {
            self
        }
    }
}
