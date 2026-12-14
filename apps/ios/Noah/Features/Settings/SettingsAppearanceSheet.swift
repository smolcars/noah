import SwiftUI
import UIKit

extension AppAppearance {
    /// The Display row's value.
    var title: String {
        switch self {
        case .automatic: "Automatic"
        case .light: "Light"
        case .dark: "Dark"
        }
    }
}

struct SettingsAppearanceSheet: View {
    let close: () -> Void
    @Environment(AppModel.self) private var app
    @Environment(\.locale) private var locale
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var haptics = OnboardingHaptics()
    @State private var anchor = SwitchAnchor.Box()
    @State private var manual: AppAppearance?

    private var language: String { locale.identifier }
    private var automatic: Bool { app.appearance == .automatic }
    private var shown: AppAppearance { automatic ? (colorScheme == .dark ? .dark : .light) : app.appearance }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text(verbatim: L10n.text("Appearance", locale: language)).noahText(NoahTokens.Typography.sheetTitle)
                    .accessibilityAddTraits(.isHeader)
                Spacer()
                Button(action: close) {
                    Image(systemName: "xmark").font(.system(size: 15, weight: .semibold))
                        .frame(width: 34, height: 34)
                        .glassCompat(in: Circle(), interactive: true)
                        .frame(width: 44, height: 44)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text(verbatim: L10n.text("Close", locale: language)))
            }
            .padding(.horizontal, NoahTokens.Space.screen)
            .zIndex(1)
            EclipseSwitch(light: shown == .light, pick: pick)
                .background(SwitchAnchor(box: anchor))
                .frame(maxWidth: 480)
                .padding(.vertical, -24)
            SettingsToggleRow(icon: "iphone", title: L10n.text("Automatic", locale: language), sub: hint,
                              isOn: Binding(get: { automatic }, set: { on in
                                  if on { manual = shown }
                                  pick(on ? .automatic : manual ?? shown)
                              }), hairline: false, id: "preference-appearance-automatic")
                .padding(.horizontal, NoahTokens.Space.screen)
        }
        .foregroundStyle(NoahTokens.Colors.foreground)
        .padding(.bottom, NoahTokens.Space.xl)
        .onboardingHaptics(haptics)
    }

    private var hint: String {
        switch app.appearance {
        case .automatic:
            L10n.text(colorScheme == .dark ? "Now dark · follows your phone" : "Now light · follows your phone", locale: language)
        case .light: L10n.text("Always light", locale: language)
        case .dark: L10n.text("Always dark", locale: language)
        }
    }

    private func pick(_ choice: AppAppearance) {
        guard choice != app.appearance, !AppearanceReveal.running else { return }
        haptics.play(.selection)
        guard let view = anchor.view, let window = view.window else { app.setAppearance(choice); return }
        let system = window.windowScene?.traitCollection.userInterfaceStyle ?? .unspecified
        guard app.appearance.resolved(system: system) != choice.resolved(system: system) else { app.setAppearance(choice); return }
        let center = view.convert(CGPoint(x: view.bounds.midX, y: view.bounds.midY), to: window)
        AppearanceReveal.run(in: window, from: center, reduceMotion: reduceMotion) { app.setAppearance(choice) }
    }
}

/// Find the presenting window even on a wide layout or with multiple scenes.
private struct SwitchAnchor: UIViewRepresentable {
    final class Box {
        weak var view: UIView?
    }

    let box: Box

    func makeUIView(context _: Context) -> UIView {
        let view = UIView()
        view.isUserInteractionEnabled = false
        box.view = view
        return view
    }

    func updateUIView(_ view: UIView, context _: Context) { box.view = view }
}
