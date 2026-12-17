import SwiftUI

/// The server's lifetime is for new outputs. Older ones can outlive it after a configuration change.
struct TideScale {
    let span: Int64

    init(lifetime: Int64?, longest: Int64, threshold: Int64) {
        let lifetime = lifetime ?? 0
        span = max(6, longest, lifetime > 0 ? lifetime : 4 * threshold)
    }

    static func ticks(_ span: Int64) -> [Int64] {
        let unit: Int64 = span >= 2016 ? 1008 : span >= 288 ? 144 : 6
        let step = max(1, (span + 2 * unit) / (4 * unit)) * unit
        return (0...4).map { $0 * step }.filter { $0 <= span }
    }

    func fraction(_ coin: VtxoModel) -> Double {
        Double(max(0, Int64(coin.expiry) - Int64(coin.tip))) / Double(span)
    }
}

extension Color {
    static func tide(_ scheme: ColorScheme) -> Color {
        scheme == .dark ? Color(red: 0.69, green: 0.83, blue: 1) : Color(red: 0.09, green: 0.31, blue: 0.74)
    }
}

/// The time coordinate never moves. Give nearby dots separate vertical slots, then sample
/// their smooth envelope once per layout. Animation only moves the strands beneath them.
struct TidePlot {
    struct Output {
        let coin: VtxoModel
        let axisX: CGFloat
    }

    struct Dot {
        var outputs: [Output]
        let point: CGPoint
        let radius: CGFloat
    }

    static let left = 25.0
    static let base = 151.0
    let width: CGFloat
    let dots: [Dot]
    let heights: [Double]

    init(coins: [VtxoModel], scale: TideScale, hidden: Bool, width: CGFloat) {
        let width = max(2 * Self.left + 1, width)
        self.width = width
        let largest = max(1, coins.map(\.amount).max() ?? 1)
        var dots: [Dot] = []
        let samples = Int(width / 2) + 1
        var heights = Array(repeating: 0.0, count: samples)
        for coin in coins.sorted(by: { $0.expiry < $1.expiry }) {
            let weight = hidden ? 0.5 : sqrt(Double(coin.amount) / Double(largest))
            let x = Self.left + (width - 2 * Self.left) * scale.fraction(coin)
            let output = Output(coin: coin, axisX: x)
            let radius = 3.5 + 6.5 * weight
            let ideal = 116 - weight * 87
            let nearby = dots.indices.reversed().prefix { x - dots[$0].point.x < 26 }
            guard let y = Self.position(ideal, x: x, radius: radius, nearby: nearby.map { dots[$0] }) else {
                // A full column shares its nearest marker. Taps step through all its outputs.
                func distance(_ index: Int) -> Double { hypot(x - dots[index].point.x, ideal - dots[index].point.y) }
                if let index = nearby.min(by: { distance($0) < distance($1) }) { dots[index].outputs.append(output) }
                continue
            }
            dots.append(Dot(outputs: [output], point: CGPoint(x: x, y: y), radius: radius))
            let spread = 17 + 24 * weight
            for index in heights.indices {
                let distance = (Double(index * 2) - x) / spread
                let peak = (Self.base - y - 6) * exp(-0.5 * distance * distance)
                heights[index] = max(heights[index], peak)
            }
        }
        self.dots = dots
        // Ease the joins where two peaks meet without moving either marker.
        self.heights = heights.indices.map { index in
            let window = heights[max(0, index - 4)...min(heights.count - 1, index + 4)]
            return window.reduce(0, +) / Double(window.count)
        }
    }

    private static func position(_ ideal: Double, x: Double, radius: Double, nearby: [Dot]) -> Double? {
        for step in 0...38 {
            let y = ideal + Double(step.isMultiple(of: 2) ? step : -step) * 3
            if (18...130).contains(y), !nearby.contains(where: {
                hypot(x - $0.point.x, y - $0.point.y) < radius + $0.radius + 6
            }) { return y }
        }
        return nil
    }

    func closest(_ location: CGPoint, after focus: String? = nil) -> String? {
        func distance(_ dot: Dot) -> Double {
            hypot(location.x - dot.point.x, (location.y - dot.point.y) * 0.55)
        }
        guard let dot = dots.min(by: { distance($0) < distance($1) }) else { return nil }
        let next = (dot.outputs.firstIndex { $0.coin.id == focus } ?? -1) + 1
        return dot.outputs.indices.contains(next) ? dot.outputs[next].coin.id : nil
    }
}

struct VtxoTide: View {
    let coins: [VtxoModel]
    let scale: TideScale
    let hidden: Bool
    @Binding var focus: String?
    @Environment(\.colorScheme) private var scheme
    @Environment(\.locale) private var locale
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var phase
    @State private var visible = false

    var body: some View {
        GeometryReader { proxy in
            let plot = TidePlot(coins: coins, scale: scale, hidden: hidden, width: proxy.size.width)
            let still = reduceMotion || phase != .active || !visible
            TimelineView(.animation(minimumInterval: 1 / 24.0, paused: still)) { timeline in
                Canvas { context, _ in
                    let time = still ? 0 : timeline.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 20 * .pi)
                    waves(&context, plot: plot, time: time)
                    axis(&context, width: plot.width)
                    for dot in plot.dots { marker(&context, dot: dot) }
                }
            }
            .accessibilityElement()
            .accessibilityAddTraits(.isButton)
            .accessibilityLabel(Text("When your VTXOs expire"))
            .accessibilityAction {
                let next = (coins.firstIndex { $0.id == focus } ?? -1) + 1
                focus = coins.indices.contains(next) ? coins[next].id : nil
            }
            .contentShape(Rectangle())
            .onTapGesture { at in
                focus = plot.closest(at, after: focus)
            }
            .simultaneousGesture(DragGesture(minimumDistance: 8).onChanged { drag in
                if abs(drag.translation.width) > abs(drag.translation.height) { focus = plot.closest(drag.location) }
            })
        }
        .frame(height: 198)
        .padding(.horizontal, -24)
        .onScrollVisibilityChange { visible = $0 }
    }

    private func waves(_ context: inout GraphicsContext, plot: TidePlot, time: Double) {
        let dark = scheme == .dark
        let blue = dark ? Color(red: 0.2, green: 0.37, blue: 1) : Color.tide(scheme)
        let light = dark ? Color.tide(scheme) : Color(red: 0.42, green: 0.62, blue: 1)
        let gradient = Gradient(colors: [blue, light, blue, light, blue])
        let offset = 48 * sin(time * 0.6)
        let ink = GraphicsContext.Shading.linearGradient(gradient, startPoint: CGPoint(x: offset - 40, y: 0),
                                                         endPoint: CGPoint(x: plot.width + offset + 40, y: 0))
        for (index, height) in plot.heights.enumerated() {
            let y = TidePlot.base - height - Double((index * 73) % 97) + 43
            if y > 8, y < 145 {
                let size = 0.6 + Double(index % 7) / 6
                let alpha = 0.37 + 0.24 * sin(time * 2 + Double(index))
                context.fill(Path(ellipseIn: CGRect(x: Double(index * 2), y: y, width: size, height: size)), with: .color(light.opacity(alpha)))
            }
        }
        for layer in 0..<42 {
            let depth = Double(layer) / 42
            let drift = depth * (24 + 13 * sin(time * 0.7 + depth * 4))
            var path = Path()
            for (index, height) in plot.heights.enumerated() {
                let x = Double(index * 2)
                let ripple = sin(x * 0.029 - time * 0.8 + depth * 6) * 6 + sin(x * 0.047 + time * 0.5 - depth * 4) * 4
                let swell = sin(x * 0.021 + depth * 5 + time * 0.5) * 9
                let y = TidePlot.base - (height + 9 + ripple * (0.45 + depth) + swell) * (1 - depth * 0.93)
                let point = CGPoint(x: x - drift * sin(.pi * x / plot.width), y: y)
                if index == 0 { path.move(to: CGPoint(x: 0, y: y)) }
                path.addLine(to: point)
            }
            if layer == 0 {
                var floor = path
                floor.addLine(to: CGPoint(x: plot.width, y: TidePlot.base))
                floor.addLine(to: CGPoint(x: 0, y: TidePlot.base))
                context.fill(floor, with: .linearGradient(Gradient(colors: [blue.opacity(dark ? 0.52 : 0.24), blue.opacity(0)]),
                                                          startPoint: .zero, endPoint: CGPoint(x: 0, y: TidePlot.base)))
            }
            context.opacity = (dark ? 0.86 : 0.68) * (1 - depth * 0.86)
            context.stroke(path, with: ink, lineWidth: layer == 0 ? 1.3 : 0.65)
        }
        context.opacity = 1
    }

    private func axis(_ context: inout GraphicsContext, width: CGFloat) {
        let left = TidePlot.left, base = TidePlot.base + 9
        let muted = NoahTokens.Colors.muted
        context.fill(Path(CGRect(x: left, y: base, width: width - left * 2, height: 1)), with: .color(NoahTokens.Colors.hairline))
        for index in 0...56 {
            let x = left + (width - left * 2) * Double(index) / 56
            let height = index.isMultiple(of: 2) ? 5.0 : 2.5
            context.fill(Path(CGRect(x: x, y: base - height, width: 0.75, height: height)), with: .color(muted.opacity(0.55)))
        }
        var end = 0.0
        for blocks in TideScale.ticks(scale.span) {
            let x = left + (width - left * 2) * Double(blocks) / Double(scale.span)
            let label = blocks == 0 ? L10n.text("Now", locale: locale.identifier) : VtxoList.span(blocks, span: scale.span, locale: locale.identifier)
            let text = context.resolve(Text(verbatim: label).font(.caption).foregroundStyle(muted))
            let size = text.measure(in: CGSize(width: width, height: 32))
            let origin = max(0, min(x - size.width / 2, width - size.width))
            guard origin >= end else { continue }
            context.fill(Path(CGRect(x: x - 0.5, y: base - 8, width: 1, height: 9)), with: .color(muted))
            context.draw(text, at: CGPoint(x: origin, y: base + 17), anchor: .leading)
            end = origin + size.width + 4
        }
    }

    private func marker(_ context: inout GraphicsContext, dot: TidePlot.Dot) {
        let output = dot.outputs.first { $0.coin.id == focus } ?? dot.outputs[0]
        let coin = output.coin
        let selected = coin.id == focus, point = dot.point, radius = dot.radius + (selected ? 1.5 : 0)
        let locked = coin.state == "Locked", due = VtxoList.isDue(coin)
        let ink = due ? NoahTokens.Colors.orange : Color.tide(scheme)
        func circle(_ r: CGFloat) -> Path {
            Path(ellipseIn: CGRect(x: point.x - r, y: point.y - r, width: r * 2, height: r * 2))
        }
        context.opacity = focus == nil || selected ? 1 : 0.44
        var stem = Path()
        stem.move(to: point)
        stem.addLine(to: CGPoint(x: output.axisX, y: TidePlot.base + 9))
        context.stroke(stem, with: .color(ink.opacity(0.65)), lineWidth: selected ? 2 : 1)
        if !locked {
            let glow = min(4 * radius, point.y)
            context.fill(circle(glow), with: .radialGradient(Gradient(colors: [ink.opacity(scheme == .dark ? 0.73 : 0.35), ink.opacity(0)]),
                                                             center: point, startRadius: 0, endRadius: glow))
        }
        let pearl = Gradient(colors: [scheme == .dark ? .white : ink, scheme == .dark ? ink : ink.opacity(0.68)])
        context.fill(circle(radius), with: locked ? .color(NoahTokens.Colors.background) :
            .radialGradient(pearl, center: point, startRadius: radius * 0.4, endRadius: radius))
        if dot.outputs.count > 1 {
            let color = locked ? ink : NoahTokens.Colors.background
            let length = radius * 1.2
            context.fill(Path(CGRect(x: point.x - length / 2, y: point.y - 0.7, width: length, height: 1.4)), with: .color(color))
            context.fill(Path(CGRect(x: point.x - 0.7, y: point.y - length / 2, width: 1.4, height: length)), with: .color(color))
        }
        if locked || coin.inPendingRound || selected || due {
            context.stroke(circle(locked ? radius : radius + 4), with: .color(ink),
                           style: StrokeStyle(lineWidth: 1.6, dash: locked || coin.inPendingRound ? [3, 2] : []))
        }
    }
}
