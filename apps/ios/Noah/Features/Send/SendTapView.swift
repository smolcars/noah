import SwiftUI

/// Tap to pay on screen: waiting for their phone until `readAt`, then their request arriving.
struct SendTap: Equatable {
    let openedAt = Date()
    private(set) var readAt: Date?
    /// The request's own amount, when it has one.
    private(set) var sats: UInt64?

    mutating func read(_ value: String) {
        readAt = Date()
        sats = ServerEndpoint.shortPayment(value)?.sats
            ?? SendDestination.parse(SendDestination.imported(value)).amount.flatMap { UInt64($0.description) }
    }
}

/// Seconds after the read. Android's `SendTapMotion` matches.
enum SendTapMotion {
    static let pour = 0.2, spread = 0.7, travel = 0.8
    static let amount = 1.5, amountFade = 0.2

    /// When the screen may start to leave, the last dots gone.
    static func length(_ reduceMotion: Bool) -> Double { reduceMotion ? 0.7 : 1.75 }

    static func part(_ value: Double, _ from: Double, _ length: Double) -> Double { min(1, max(0, (value - from) / length)) }
    /// A fixed pseudo-random value in 0..<1 for each dot.
    static func noise(_ index: Double, _ salt: Double) -> Double {
        let value = sin(index * 127.1 + salt * 311.7) * 43758.5453
        return value - value.rounded(.down)
    }
}

/// Tap to pay, where this iPhone can read tags, and Scan.
struct SendReadButtons: View {
    let model: SendModel
    let willOpen: () -> Void

    var body: some View {
        if SendTapReader.available {
            SendIconButton(systemName: "wave.3.right", label: "Tap to pay", id: "send-tap") {
                willOpen()
                model.error = nil
                model.tap = SendTap()
            }
        }
        SendIconButton(systemName: "qrcode.viewfinder", label: "Scan QR code", id: "send-scan") {
            willOpen()
            model.scanning = true
        }
    }
}

/// Covers Send while the model's `tap` is set: reads their request over NFC and imports it as a scan would, once its dots have
/// formed the amount.
struct SendTapLayer: ViewModifier {
    @Environment(\.locale) private var locale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let model: SendModel
    let haptics: OnboardingHaptics
    let format: (UInt64) -> String
    let captureTypedAmount: () -> Void

    func body(content: Content) -> some View {
        content
            .accessibilityHidden(model.tap != nil)
            .overlay {
                ZStack {
                    // Covers Send at once and leaves last, so the amount never overlaps the step it led to.
                    if let tap = model.tap {
                        NoahTokens.Colors.background.ignoresSafeArea()
                            .transition(.asymmetric(insertion: .identity, removal: .opacity.animation(.easeOut(duration: 0.15).delay(0.1))))
                        SendTapView(tap: tap, amount: tap.sats.map(format))
                            // Leaving views lose their order, and the background would hide this one.
                            .zIndex(1)
                            .transition(.asymmetric(insertion: .opacity.animation(.easeOut(duration: 0.18)),
                                                    removal: .opacity.animation(.easeOut(duration: 0.1))))
                    }
                }
                .animation(.easeOut(duration: 0.25), value: model.tap == nil)
            }
            .onChange(of: model.tap?.openedAt) { _, opened in
                if opened != nil { Task { await read() } }
            }
    }

    private func read() async {
        defer { model.tap = nil }
        do {
            guard let value = try await SendTapReader.read(
                prompt: L10n.text("Hold your iPhone near their phone.", locale: locale.identifier),
                retry: L10n.text("No payment request found. Try again.", locale: locale.identifier)) else { return }
            haptics.play(.medium)
            model.tap?.read(value)
            captureTypedAmount()
            async let shown: Void? = try? Task.sleep(for: .seconds(SendTapMotion.length(reduceMotion)))
            await model.importRecipient(value)
            // A request Send can't take says so at once.
            if model.error == nil { _ = await shown }
        } catch {
            model.error = "NFC couldn’t start. Try again or scan their QR code."
        }
    }
}

/// The screen over Send while tapping (send-receive.md, "Tap to pay: paying"): a field of dots listens from the top edge, where
/// the phones touch; the request then pours in from there and its dots form the amount. Apple's scan sheet covers the lower half.
struct SendTapView: View {
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var typeSize
    let tap: SendTap
    /// The request's amount as Send writes it; nil shows ₿ alone.
    let amount: String?
    @State private var glyphs = SendTapGlyphs()

    private var figure: some View { Text(verbatim: amount ?? "₿").noahText(SendText.amount).fixedSize() }

    private var title: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Tap to pay").noahText(NoahTokens.Typography.title).foregroundStyle(NoahTokens.Colors.foreground)
                .accessibilityAddTraits(.isHeader)
            Text("Works with any Noah on Android.").noahText(NoahTokens.Typography.sub).foregroundStyle(NoahTokens.Colors.muted)
        }
    }

    var body: some View {
        GeometryReader { proxy in
            let fit = min(1, (proxy.size.width - 48) / max(1, glyphs.size.width))
            let amountTop = max(proxy.safeAreaInsets.top + 44, proxy.size.height * 0.15)
            let titleTop = proxy.size.height * 0.26
            TimelineView(.animation(paused: reduceMotion && tap.readAt == nil)) { timeline in
                let since = tap.readAt.map { timeline.date.timeIntervalSince($0) } ?? -1
                let waiting = 1 - SendTapMotion.part(since, 0, 0.3)
                ZStack(alignment: .topLeading) {
                    if !reduceMotion {
                        Canvas { context, size in
                            let scene = SendTapScene(context: context, size: size, colors: .theme(scheme))
                            scene.field(time: timeline.date.timeIntervalSince(tap.openedAt), since: since, title: titleTop)
                            scene.touch(since)
                            scene.pour(since, to: glyphs.points, at: CGPoint(x: 24, y: amountTop), fit: fit)
                        }
                        .accessibilityHidden(true)
                    }
                    title.padding(.horizontal, 24).offset(y: titleTop + 10 * (1 - waiting)).opacity(waiting)
                    if tap.readAt != nil {
                        figure.foregroundStyle(NoahTokens.Colors.foreground)
                            .scaleEffect(fit, anchor: .topLeading).offset(x: 24, y: amountTop)
                            .opacity(SendTapMotion.part(since, reduceMotion ? 0 : SendTapMotion.amount, SendTapMotion.amountFade))
                            .accessibilityIdentifier("send-tap-amount")
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }
            .ignoresSafeArea()
        }
        .contentShape(Rectangle())
        .accessibilityIdentifier("send-tap-screen")
        .onChange(of: tap.readAt) {
            let renderer = ImageRenderer(content: figure.environment(\.dynamicTypeSize, typeSize))
            renderer.scale = 1
            if let image = renderer.cgImage { glyphs = SendTapGlyphs(image) }
        }
    }
}

/// The amount's shape as dots.
struct SendTapGlyphs {
    var size = CGSize.zero
    var points: [CGPoint] = []

    init() { /* Nothing read yet. */ }

    init(_ image: CGImage) {
        size = CGSize(width: image.width, height: image.height)
        guard let context = CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8, bytesPerRow: image.width,
                                      space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.alphaOnly.rawValue) else { return }
        context.draw(image, in: CGRect(origin: .zero, size: size))
        guard let alpha = context.data?.assumingMemoryBound(to: UInt8.self) else { return }
        let step = 2.9
        for (row, y) in stride(from: 0, to: Double(image.height), by: step).enumerated() {
            for x in stride(from: row.isMultiple(of: 2) ? 0 : step / 2, to: Double(image.width), by: step)
                where alpha[Int(y) * image.width + Int(x)] > 130 {
                points.append(CGPoint(x: x, y: y))
            }
        }
    }
}

/// The Canvas's drawing, from elapsed seconds.
private struct SendTapScene {
    let context: GraphicsContext
    let size: CGSize
    let colors: MotionColors

    private func dot(_ x: Double, _ y: Double, _ radius: Double, _ color: GraphicsContext.Shading, _ opacity: Double) {
        var copy = context
        copy.opacity = opacity
        copy.fill(Path(ellipseIn: CGRect(x: x - radius, y: y - radius, width: radius * 2, height: radius * 2)), with: color)
    }

    /// Nine shades from `base` to orange.
    private func shades(_ base: Color) -> [GraphicsContext.Shading] {
        (0...8).map { .color(base.mix(with: colors.orange, by: Double($0) / 8)) }
    }

    /// Waves roll out from the top edge; a read sends one bright ring through them, then they fade.
    func field(time: Double, since: Double, title: Double) {
        let fade = 1 - SendTapMotion.part(since, 0.5, 0.8)
        guard fade > 0 else { return }
        let shades = shades(colors.muted), middle = size.width / 2, reach = max(360, size.height * 0.62)
        for (row, y) in stride(from: 9.0, to: reach, by: 13).enumerated() {
            for x in stride(from: row.isMultiple(of: 2) ? 8 : 14.5, to: size.width, by: 13) {
                let distance = hypot(x - middle, y + 10)
                let falloff = max(0, 1 - distance / reach)
                let wave = pow(0.5 + 0.5 * sin(distance / 25 - time * 3.4), 5) * falloff * 0.75
                let ring = since < 0 ? 0 : exp(-pow((distance - since * 620) / 34, 2)) * min(1, max(0, 1.3 - distance / 520))
                let lift = min(1, wave + ring)
                let behindText = x < 330 && y > title - 12 && y < title + 90 ? 0.18 : 1
                dot(x, y, 0.85 + lift * 3, shades[Int(min(1, lift * 1.7) * 8)], (0.13 * falloff + lift * 0.95) * fade * behindText)
            }
        }
    }

    /// Two ripples where the phones touched.
    func touch(_ since: Double) {
        guard since > 0, since < 0.9 else { return }
        for ripple in 0..<2 {
            let q = since / 0.9 * 1.25 - Double(ripple) * 0.22
            guard q > 0, q < 1 else { continue }
            let grown = 1 - pow(1 - q, 3), width = 20 + grown * 150, height = 5 + grown * 46
            context.stroke(Path(ellipseIn: CGRect(x: size.width / 2 - width, y: -height, width: width * 2, height: height * 2)),
                           with: .color(colors.orange.opacity((1 - q) * 0.8)), lineWidth: 3 * (1 - q) + 0.5)
        }
    }

    /// Their code's dots come over the top edge through a narrow waist, turn orange and settle into the amount.
    func pour(_ since: Double, to points: [CGPoint], at origin: CGPoint, fit: Double) {
        let fade = 1 - SendTapMotion.part(since, SendTapMotion.amount + 0.05, SendTapMotion.amountFade)
        guard since > SendTapMotion.pour, fade > 0 else { return }
        let shades = shades(colors.foreground), middle = size.width / 2
        for (index, point) in points.enumerated() {
            func noise(_ salt: Double) -> Double { SendTapMotion.noise(Double(index), salt) }
            let q = SendTapMotion.part(since, SendTapMotion.pour + noise(1) * SendTapMotion.spread, SendTapMotion.travel)
            guard q > 0 else { continue }
            let eased = q < 0.5 ? 4 * q * q * q : 1 - pow(2 - 2 * q, 3) / 2
            let e = MotionTime.mix(q, eased, 0.75), rest = 1 - e, arc = sin(q * .pi)
            let start = CGPoint(x: middle + (noise(2) - 0.5) * 200, y: -30 - noise(3) * 170)
            let end = CGPoint(x: origin.x + point.x * fit, y: origin.y + point.y * fit)
            // One curve through the waist at the top edge, with a small swirl that settles.
            let waist = middle + (noise(4) - 0.5) * 46
            let bendX = MotionTime.mix(2 * waist - (start.x + end.x) / 2, middle, 0.55), bendY = 8 - (start.y + end.y) / 2
            let swirl = arc * 8 * sin(noise(5) * 6.3 + q * 6)
            let x = rest * rest * start.x + 2 * e * rest * bendX + e * e * end.x + swirl
            let y = rest * rest * start.y + 2 * e * rest * bendY + e * e * end.y
            let warmth = min(1, max(0, arc * 1.7 - 0.35)) * (1 - SendTapMotion.part(q, 0.86, 0.14))
            dot(x, y, MotionTime.mix(2, 1.42 * fit, e) * (1 + arc * 0.12), shades[Int(warmth * 8)], fade)
        }
    }
}
