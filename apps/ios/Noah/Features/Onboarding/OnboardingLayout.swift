import SwiftUI

/// Window metrics for onboarding. Narrow windows (phones, the iPhone Duo
/// closed) get one column, as in the prototype. Wide ones (the Duo open or
/// half-open, iPad, wide landscape) split into two panes at the window's
/// centre, which is where the Duo's vertical fold runs: the picture or
/// headline leads, words and controls trail, and nothing crosses the split.
/// Lay out from the window size and safe area alone; there is no hinge gutter.
struct OnboardingLayout: Equatable {
    /// The whole window, ignoring safe areas and the keyboard.
    var size: CGSize
    var insets: EdgeInsets
    /// Body text size relative to the default; larger text takes room from the compact tree.
    var textScale: CGFloat = 1

    static let paneContentWidth: CGFloat = 420

    var wide: Bool { size.width >= 700 || (size.width >= 560 && size.width > size.height) }

    /// Window coordinates.
    var leadingPane: CGRect {
        wide ? CGRect(x: 0, y: 0, width: size.width / 2, height: size.height) : CGRect(origin: .zero, size: size)
    }
    var trailingPane: CGRect {
        wide ? CGRect(x: size.width / 2, y: 0, width: size.width / 2, height: size.height) : CGRect(origin: .zero, size: size)
    }
}

/// Two panes in a wide window, one column otherwise. Being one `Layout`, a
/// pose change re-places the same views, so their state survives.
/// Subviews: the leading content, then the trailing content.
struct OnboardingPanes: Layout {
    /// How a single column divides its height.
    enum Column: Equatable {
        /// The leading content gets this height (tree screens: down to the chain line).
        case leading(CGFloat)
        /// The leading content gets its ideal height; trailing takes the rest.
        case leadingFits
        /// The trailing content gets its ideal height at the bottom; leading takes the rest.
        case trailingFits
    }

    var wide: Bool
    var column: Column = .leadingFits
    /// Safe-area insets on the sides. The split sits at the window centre, so each pane pads only its outer edge.
    var sideInsets: (leading: CGFloat, trailing: CGFloat) = (0, 0)

    func sizeThatFits(proposal: ProposedViewSize, subviews _: Subviews, cache _: inout ()) -> CGSize {
        proposal.replacingUnspecifiedDimensions()
    }

    func placeSubviews(in bounds: CGRect, proposal _: ProposedViewSize, subviews: Subviews, cache _: inout ()) {
        guard subviews.count == 2 else { return }
        let leading = subviews[0], trailing = subviews[1]
        if wide {
            let leadingWidth = max(0, (bounds.width + sideInsets.leading + sideInsets.trailing) / 2 - sideInsets.leading)
            leading.place(at: bounds.origin, proposal: ProposedViewSize(width: leadingWidth, height: bounds.height))
            trailing.place(at: CGPoint(x: bounds.minX + leadingWidth, y: bounds.minY),
                           proposal: ProposedViewSize(width: bounds.width - leadingWidth, height: bounds.height))
            return
        }
        let height: CGFloat
        switch column {
        case .leading(let value): height = value
        case .leadingFits: height = leading.sizeThatFits(ProposedViewSize(width: bounds.width, height: nil)).height
        case .trailingFits:
            height = bounds.height - trailing.sizeThatFits(ProposedViewSize(width: bounds.width, height: nil)).height
        }
        let split = max(0, min(bounds.height, height))
        leading.place(at: bounds.origin, proposal: ProposedViewSize(width: bounds.width, height: split))
        trailing.place(at: CGPoint(x: bounds.minX, y: bounds.minY + split),
                       proposal: ProposedViewSize(width: bounds.width, height: bounds.height - split))
    }
}

/// Fills the space it is given and scrolls only when its content can't fit
/// (large Dynamic Type, short windows): scrolling is the last resort.
struct FitOrScroll<Content: View>: View {
    @ViewBuilder var content: Content

    var body: some View {
        GeometryReader { proxy in
            ScrollView {
                content.frame(minHeight: proxy.size.height)
            }
            .scrollBounceBehavior(.basedOnSize)
            .scrollDismissesKeyboard(.interactively)
        }
    }
}

/// Vertical rhythm for screens with a headline and a field. Wide panes share
/// one vertical centre; with the keyboard up both top-align under the top bar,
/// so the headline sits level with the field. Compact keeps the prototype's
/// column with the action at the bottom.
struct OnboardingColumn {
    let wide: Bool
    /// A field is focused (the keyboard is up).
    let keyboard: Bool

    static let barClearance: CGFloat = 60

    /// Top padding of the leading headline.
    var headlineTop: CGFloat { !wide || keyboard ? Self.barClearance : 0 }
    var headlineAlignment: Alignment { wide && keyboard ? .top : .center }
    /// Max height of the spacer above the trailing content.
    var lead: CGFloat { wide && !keyboard ? .infinity : 0 }
    /// Max height of the spacer between the content and its action.
    var gap: CGFloat { wide ? NoahTokens.Space.screen : .infinity }
    /// Max height of the spacer below the action.
    var trail: CGFloat { wide ? .infinity : 0 }
    /// Top padding of the first trailing element; `compact` is the prototype's gap under the headline.
    func firstTop(compact: CGFloat) -> CGFloat { wide ? (keyboard ? Self.barClearance : 0) : compact }
}

extension View {
    /// The headline pane: under the top bar when compact, centred or top-aligned when wide.
    func onboardingHeadlinePane(_ column: OnboardingColumn) -> some View {
        padding(.top, column.headlineTop)
            .frame(maxHeight: column.wide ? .infinity : nil, alignment: column.headlineAlignment)
            .onboardingPane()
    }
}

extension View {
    /// Keeps `layout` in step with the window: its size and safe area,
    /// ignoring the keyboard so nothing moves when it appears.
    func onboardingWindow(_ layout: Binding<OnboardingLayout>) -> some View {
        modifier(OnboardingWindow(layout: layout))
    }
}

private struct OnboardingWindow: ViewModifier {
    @Binding var layout: OnboardingLayout
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    func body(content: Content) -> some View {
        let traits = UITraitCollection(preferredContentSizeCategory: UIContentSizeCategory(dynamicTypeSize))
        let textScale = UIFontMetrics(forTextStyle: .body).scaledValue(for: 17, compatibleWith: traits) / 17
        content.background {
            Color.clear
                .ignoresSafeArea(.keyboard)
                .onGeometryChange(for: OnboardingLayout.self) { proxy in
                    let insets = proxy.safeAreaInsets
                    return OnboardingLayout(size: CGSize(width: proxy.size.width + insets.leading + insets.trailing,
                                                         height: proxy.size.height + insets.top + insets.bottom),
                                            insets: insets, textScale: textScale)
                } action: { layout = $0 }
        }
    }
}
