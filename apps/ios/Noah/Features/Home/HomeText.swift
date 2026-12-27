import SwiftUI

/// Home's text styles that the shared tokens don't name (prototype sizes).
enum HomeText {
    static let footnote = NoahTokens.TextStyle(size: 13, lineHeight: 18, weight: .regular, display: false, tracking: 0, textStyle: .footnote)
    static let section = NoahTokens.TextStyle(size: 13, lineHeight: 18, weight: .medium, display: false, tracking: 0, textStyle: .footnote)
    static let strong = NoahTokens.TextStyle(size: 15, lineHeight: 20, weight: .semibold, display: false, tracking: 0, textStyle: .subheadline)
    static let amount = NoahTokens.TextStyle(size: 17, lineHeight: nil, weight: .medium, display: true, tracking: 0, textStyle: .body)
    static let initial = NoahTokens.TextStyle(size: 17, lineHeight: nil, weight: .semibold, display: true, tracking: 0, textStyle: .body)
    static let initialLarge = NoahTokens.TextStyle(size: 24, lineHeight: nil, weight: .semibold, display: true, tracking: 0, textStyle: .title2)
    static let chipInitial = NoahTokens.TextStyle(size: 14, lineHeight: nil, weight: .semibold, display: true, tracking: 0, textStyle: .subheadline)
    static let tucked = NoahTokens.TextStyle(size: 17, lineHeight: nil, weight: .semibold, display: true, tracking: -0.02, textStyle: .headline)
    static let received = NoahTokens.TextStyle(size: 30, lineHeight: nil, weight: .semibold, display: true, tracking: -0.02, textStyle: .title1)
    static let listTitle = NoahTokens.TextStyle(size: 22, lineHeight: 28, weight: .semibold, display: false, tracking: -0.01, textStyle: .title2)
    static let badge = NoahTokens.TextStyle(size: 11, lineHeight: nil, weight: .semibold, display: false, tracking: 0, textStyle: .caption2)
    static let toast = NoahTokens.TextStyle(size: 13, lineHeight: 18, weight: .semibold, display: false, tracking: 0, textStyle: .footnote)
    static let tab = NoahTokens.TextStyle(size: 10, lineHeight: nil, weight: .medium, display: false, tracking: 0, textStyle: .caption2)
}

/// Scale down a little while pressed (prototype `:active`).
struct HomePressStyle: ButtonStyle {
    var scale: CGFloat = 0.94

    func makeBody(configuration: Configuration) -> some View {
        Pressed(configuration: configuration, scale: scale)
    }

    private struct Pressed: View {
        let configuration: Configuration
        let scale: CGFloat
        @Environment(\.accessibilityReduceMotion) private var reduceMotion

        var body: some View {
            configuration.label
                .scaleEffect(configuration.isPressed && !reduceMotion ? scale : 1)
                .animation(NoahTokens.Motion.tap, value: configuration.isPressed)
        }
    }
}

/// Capsule actions: the black pill (prominent glass tinted to the foreground) or clear glass.
struct HomePillStyle: ButtonStyle {
    var prominent = true
    var height: CGFloat = 36
    var font = HomeText.strong

    private struct Fill: ViewModifier {
        let prominent: Bool
        let enabled: Bool
        func body(content: Content) -> some View {
            // Disabled, filled or outlined alike: the same opaque soft surface and hairline.
            if prominent || !enabled {
                content.pillFill(enabled: enabled, tint: NoahTokens.Colors.foreground)
            } else {
                content.glassCompat(in: Capsule(), interactive: enabled, fallbackBorder: NoahTokens.Colors.hairline)
            }
        }
    }

    func makeBody(configuration: Configuration) -> some View {
        Styled(configuration: configuration, prominent: prominent, height: height, font: font)
    }

    private struct Styled: View {
        let configuration: Configuration
        let prominent: Bool
        let height: CGFloat
        let font: NoahTokens.TextStyle
        @Environment(\.isEnabled) private var isEnabled
        @Environment(\.accessibilityReduceMotion) private var reduceMotion

        var body: some View {
            configuration.label
                .noahText(font)
                .lineLimit(1)
                .foregroundStyle(isEnabled ? prominent ? NoahTokens.Colors.background : NoahTokens.Colors.foreground : NoahTokens.Colors.muted)
                .padding(.horizontal, 16)
                .frame(minHeight: height)
                .contentShape(Capsule())
                // Disabled: a muted label (readable), not a faded pill; filled ones get the soft fill.
                .modifier(Fill(prominent: prominent, enabled: isEnabled))
                .scaleEffect(configuration.isPressed && !reduceMotion ? 0.95 : 1)
                .animation(NoahTokens.Motion.tap, value: configuration.isPressed)
        }
    }
}
