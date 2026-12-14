import SwiftUI

struct EclipseSwitch: View {
    let light: Bool
    let pick: (AppAppearance) -> Void
    @Environment(\.locale) private var locale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @GestureState private var drag: CGFloat?

    var body: some View {
        Color.clear.aspectRatio(396 / 249, contentMode: .fit)
            .overlay {
                GeometryReader { proxy in
                    let scale = proxy.size.width / 396
                    EclipseScene(progress: drag ?? (light ? 1 : 0))
                        .frame(width: 396, height: 249)
                        .scaleEffect(scale)
                        .frame(width: 248 * scale, height: 107 * scale)
                        .contentShape(Capsule())
                        .gesture(slide(scale: scale))
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .animation(reduceMotion ? nil : .linear(duration: 1.15), value: light)
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: L10n.text("Appearance", locale: locale.identifier)))
            .accessibilityValue(Text(verbatim: L10n.text(light ? "Light" : "Dark", locale: locale.identifier)))
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { pick(light ? .dark : .light) }
            .accessibilityIdentifier("preference-appearance-switch")
    }

    private func slide(scale: CGFloat) -> some Gesture {
        DragGesture(minimumDistance: 5)
            .updating($drag) { value, progress, _ in
                guard !reduceMotion else { return }
                // Invert the thumb's quadratic travel so it stays under the finger.
                let x = min(1, max(-1, (light ? -1 : 1) + value.translation.width / (60 * scale)))
                progress = (1 - copysign(sqrt(abs(x)), x)) / 2
            }
            .onEnded { value in
                let delta = value.translation.width
                guard abs(value.translation.height) <= max(10, abs(delta)) else { return }
                if (light ? delta : -delta) >= 60 * scale {
                    pick(light ? .dark : .light)
                }
            }
            .exclusively(before: TapGesture().onEnded { pick(light ? .dark : .light) })
    }
}

/// A single reversible timeline, dark to light. The glass slows down during totality.
private struct EclipseScene: View, Animatable {
    nonisolated var progress: CGFloat
    nonisolated var animatableData: CGFloat {
        get { progress }
        set { progress = newValue }
    }

    private func ramp(_ start: CGFloat, _ end: CGFloat) -> CGFloat {
        let t = min(1, max(0, (progress - start) / (end - start)))
        return t * t * (3 - 2 * t)
    }

    var body: some View {
        let travel = 1 - 2 * progress
        let daylight = ramp(0.58, 0.91)
        ZStack {
            artwork("appearance_dark.png")
                .opacity(1 - daylight)
            artwork("appearance_light.png")
                .mask {
                    Circle().frame(width: 520 * daylight, height: 520 * daylight).blur(radius: 13)
                }
            Image(systemName: "sun.max").font(.system(size: 23)).accessibilityHidden(true)
                .foregroundStyle(.white).opacity(0.76 * (1 - ramp(0, 0.28))).offset(x: -60)
            Image(systemName: "moon").font(.system(size: 23)).accessibilityHidden(true)
                .foregroundStyle(.black).opacity(0.72 * ramp(0.72, 1)).offset(x: 60)
            ZStack {
                Capsule().fill(.clear).glassCompat(in: Capsule(), interactive: true)
                    .environment(\.colorScheme, daylight < 0.5 ? .dark : .light)
                    .overlay { artwork("appearance_thumb.png").opacity(0.72) }
                    .shadow(color: .black.opacity(0.32), radius: 4, y: 2)
                eclipse
            }
            .frame(width: 118 + 5 * (1 - abs(travel)), height: 95)
            .offset(x: 60 * travel * abs(travel))
        }
        .environment(\.layoutDirection, .leftToRight)
    }

    // Shared with Compose as loose PNGs, outside the asset catalog.
    private func artwork(_ name: String) -> some View {
        Image(uiImage: UIImage(named: name) ?? UIImage()).resizable().accessibilityHidden(true)
    }

    private var eclipse: some View {
        let cover = ramp(0.23, 0.43)
        let glow = cover * (1 - ramp(0.59, 0.69))
        let glint = ramp(0.43, 0.54) * (1 - ramp(0.54, 0.62))
        let diameter = 30 - 12 * ramp(0.59, 0.86)
        let core = Color(red: 0.16, green: 0.13, blue: 0.11)
        return ZStack {
            Circle().fill(.orange).frame(width: 40, height: 40).blur(radius: 12).opacity(glow * 0.65)
            // The upper-right cutout grows to cover the full moon. Its dark disc becomes the sun.
            ZStack {
                Circle().fill(.white)
                Circle().fill(.black).frame(width: 26 + 4 * cover, height: 26 + 4 * cover)
                    .offset(x: 7.5 * (1 - cover), y: -7.5 * (1 - cover))
                    .blendMode(.destinationOut)
            }
            .frame(width: 30, height: 30).compositingGroup()
            Circle().fill(core).opacity(cover)
                .offset(x: 7.5 * (1 - cover), y: -7.5 * (1 - cover))
                .clipShape(Circle())
                .overlay {
                    Circle().stroke(LinearGradient(colors: [.white, .orange], startPoint: .topTrailing, endPoint: .bottomLeading),
                                    lineWidth: 1.2).opacity(glow)
                }
                .frame(width: diameter, height: diameter)
            Circle().fill(.white).frame(width: 4, height: 4)
                .shadow(color: .yellow, radius: 3).shadow(color: .white, radius: 6)
                .offset(x: 13, y: -7.5).opacity(glint)
            let rays = ramp(0.59, 0.72)
            ForEach(0..<8, id: \.self) { index in
                Capsule().fill(core)
                    .overlay { Circle().fill(.yellow).opacity(1 - rays) }
                    .frame(width: 2.5, height: 2 + 3 * rays)
                    .offset(y: -15 - 1.5 * rays)
                    .rotationEffect(.degrees(Double(index) * 45))
                    .opacity(ramp(0.58, 0.63))
            }
        }
    }
}
