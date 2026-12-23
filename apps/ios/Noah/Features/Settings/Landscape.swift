import SwiftUI
import UIKit

/// The cities behind Settings' Language and Currency sheets. Their artwork is pre-rendered (landscapes.html), so a
/// frame is a few image draws, and drawing stops once a scene settles.
enum LandscapeCity: String, CaseIterable {
    case newyork, barcelona, fuji, seoul, stockholm, london, paris, toronto, zurich, sydney, rio, mumbai, mexico, singapore

    init(language: String) {
        switch language.prefix(2) {
        case "es": self = .barcelona
        case "ja": self = .fuji
        case "ko": self = .seoul
        case "sv": self = .stockholm
        default: self = .newyork
        }
    }

    init(currency: String) {
        switch currency {
        case "EUR": self = .paris
        case "GBP": self = .london
        case "CAD": self = .toronto
        case "CHF": self = .zurich
        case "AUD": self = .sydney
        case "JPY": self = .fuji
        case "BRL": self = .rio
        case "KRW": self = .seoul
        case "INR": self = .mumbai
        case "MXN": self = .mexico
        case "SGD": self = .singapore
        default: self = .newyork
        }
    }

    /// A sprite that travels in a line, in scene points and points a second. `box` is its image around that point.
    struct Rider {
        let image: String
        let box: CGRect
        let start: CGPoint
        var speed = CGVector.zero
        var scale = 1.0
    }

    var riders: [Rider] {
        let balloon = CGRect(x: -14, y: -17, width: 28, height: 32)
        return switch self {
        case .newyork:
            [Rider(image: "cab", box: CGRect(x: 0, y: -10, width: 19, height: 13), start: CGPoint(x: 411, y: 203), speed: CGVector(dx: -46, dy: 0))]
        case .barcelona:
            [Rider(image: "cable", box: CGRect(x: -8, y: -1, width: 16, height: 24), start: CGPoint(x: 272, y: 94.2), speed: CGVector(dx: -20, dy: 10.3))]
        case .london:
            [Rider(image: "bus", box: CGRect(x: -37, y: -23, width: 38, height: 27), start: CGPoint(x: 405, y: 198), speed: CGVector(dx: -83, dy: 0))]
        case .fuji:
            [Rider(image: "rails", box: CGRect(x: -400, y: 194, width: 606, height: 28), start: .zero),
             Rider(image: "train", box: CGRect(x: -186, y: -10, width: 196, height: 11), start: CGPoint(x: -18, y: 209), speed: CGVector(dx: 103, dy: 0))]
        case .paris:
            [Rider(image: "balloon", box: balloon, start: CGPoint(x: 201, y: 125), speed: CGVector(dx: 6, dy: -13)),
             Rider(image: "balloon", box: balloon, start: CGPoint(x: 236, y: 71), speed: CGVector(dx: 6, dy: -13), scale: 0.78)]
        default: []
        }
    }
}

/// One city's decoded layers.
struct Landscape: Sendable {
    let city: LandscapeCity
    let dark: Bool
    private let images: [String: UIImage]

    /// Off the main thread: decoding a scene takes longer than a frame.
    @concurrent static func load(_ city: LandscapeCity, dark: Bool) async -> Self {
        Self(city: city, dark: dark, images: files(city, dark: dark).compactMapValues { name in
            Bundle.main.path(forResource: name, ofType: "webp").flatMap(UIImage.init(contentsOfFile:))?.preparingForDisplay()
        })
    }

    /// The artwork file for each layer.
    static func files(_ city: LandscapeCity, dark: Bool) -> [String: String] {
        let layers = ["glints", "\(city)_far", "\(city)_near", "\(city)_water"] + city.riders.map(\.image) + (city == .stockholm ? ["ferry"] : [])
        var files = Dictionary(layers.map { ($0, dark ? "\($0)_dark" : $0) }) { first, _ in first }
        files["sky"] = dark ? "sky_dark" : city == .seoul ? "sky_seoul" : "sky"
        files["ship"] = "ship"
        return files
    }

    /// How far each layer has risen (0 to 1), and where everything that travels is.
    struct Pose {
        var clock: Double
        var back = 1.0
        var front = 1.0
        var sink = 0.0
        var opacity = 1.0
    }

    /// Draws in 400 × 252 scene points with the waterline at 222; `margin` is the open water left of the scene.
    func draw(_ context: GraphicsContext, margin: Double, pose: Pose) {
        var land = context
        land.clip(to: Path(CGRect(x: -margin, y: 0, width: 400 + margin, height: 222)))
        land.opacity = pose.opacity * pose.back
        let scenery = CGRect(x: 120, y: 0, width: 280, height: 222)
        draw("sky", in: scenery, land)
        draw("\(city)_far", in: scenery.offsetBy(dx: 0, dy: pose.sink + (1 - pose.back) * 205), land)
        land.opacity = pose.opacity * pose.front
        var shore = land
        shore.translateBy(x: 0, y: pose.sink + (1 - pose.front) * 160)
        draw("\(city)_near", in: scenery, shore)
        // The train passes behind the shore.
        if city == .fuji { shore.clip(to: Path(CGRect(x: -margin, y: 0, width: 206 + margin, height: 222))) }
        for rider in city.riders { draw(rider, shore, clock: pose.clock) }
        weather(land, clock: pose.clock)

        var sea = context
        sea.opacity = pose.opacity * pose.back
        func water(_ context: GraphicsContext) {
            draw("\(city)_water", in: CGRect(x: -400, y: 222, width: 800, height: 30), context)
            draw("glints", in: CGRect(x: -410 + 4 * sin(2 * pose.clock), y: 222, width: 820, height: 30), context)
        }
        water(sea)
        // A pane on an external display can be wider than the art: its open water continues mirrored, stretched to fill.
        if margin > 400 {
            let stretch = max(1, (margin - 400) / 800)
            var beyond = sea
            beyond.translateBy(x: -400 * (1 + stretch), y: 0)
            beyond.scaleBy(x: -stretch, y: 1)
            water(beyond)
        }
        if city == .stockholm {
            draw("ferry", in: CGRect(x: 381 - 55 * pose.clock, y: 204, width: 58, height: 27), sea)
        }
        sea.translateBy(x: -30 - margin + 63 * pose.clock, y: 238 + 1.1 * sin(4 * pose.clock))
        sea.rotate(by: .radians(0.022 * sin(5 * pose.clock)))
        draw("ship", in: CGRect(x: -50, y: -52, width: 90, height: 66), sea)
    }

    private func draw(_ name: String, in rect: CGRect, _ context: GraphicsContext) {
        if let image = images[name] { context.draw(Image(uiImage: image), in: rect) }
    }

    private func draw(_ rider: LandscapeCity.Rider, _ context: GraphicsContext, clock: Double) {
        var context = context
        context.translateBy(x: rider.start.x + rider.speed.dx * clock, y: rider.start.y + rider.speed.dy * clock)
        context.scaleBy(x: rider.scale, y: rider.scale)
        draw(rider.image, in: rider.box, context)
    }

    private func weather(_ context: GraphicsContext, clock: Double) {
        switch city {
        case .fuji: drift(context, clock: clock, colors: [0xD26989, 0xF593A3, 0xFFC4D2, 0xFFE0E3])
        case .seoul: drift(context, clock: clock, colors: [0xBA3125, 0xE25621, 0xFF9525, 0xFFCC4D])
        case .london:
            var rain = Path()
            for index in 0..<80 {
                let x = 178 + 225 * noise(index, 0)
                let y = (220 * noise(index, 1) + 190 * clock).truncatingRemainder(dividingBy: 220)
                rain.move(to: CGPoint(x: x, y: y))
                rain.addLine(to: CGPoint(x: x - 2, y: y + 9))
            }
            context.stroke(rain, with: .color(Color(rgb: dark ? 0xE4ECFF : 0x657DA9).opacity(0.35)), lineWidth: 0.6)
        case .zurich:
            var snow = Path()
            for index in 0..<80 {
                let x = 178 + 225 * noise(index, 0) + 6 * sin(clock + Double(index))
                let y = (220 * noise(index, 1) + 36 * clock).truncatingRemainder(dividingBy: 220)
                snow.addEllipse(in: CGRect(x: x - 1.3, y: y - 1.3, width: 2.6, height: 2.6))
            }
            context.fill(snow, with: .color(Color(rgb: dark ? 0xFFFFFF : 0x7CA8DB).opacity(0.65)))
        default: birds(context, clock: clock)
        }
    }

    /// Petals or leaves, which thin out over the title.
    private func drift(_ context: GraphicsContext, clock: Double, colors: [UInt32]) {
        for index in 0..<54 {
            let x = 161 + 300 * noise(index, 0) - 28 * clock + 13 * sin(3 * clock + Double(index))
            let y = (210 * noise(index, 1) + clock * (42 + 30 * noise(index, 2))).truncatingRemainder(dividingBy: 234) - 12
            let opacity = min(1, (x - 190) / 32 + (abs(y - 124) - 50) / 24)
            guard opacity > 0 else { continue }
            let width = 1.05 + 1.7 * noise(index, 3)
            let height = 0.36 + abs(cos(Double(index) + 4 * clock))
            let petal = Path(ellipseIn: CGRect(x: -width, y: -height, width: 2 * width, height: 2 * height))
                .applying(CGAffineTransform(translationX: x, y: y).rotated(by: Double(index) + 3 * clock))
            context.fill(petal, with: .color(Color(rgb: colors[index % colors.count]).opacity(opacity)))
        }
    }

    private func birds(_ context: GraphicsContext, clock: Double) {
        var flock = Path()
        for index in 0..<6 {
            let phase = Double(index)
            let scale = 0.48 + 0.41 * noise(index, 2)
            let wing = 3.8 * cos(7 * clock + 3 * phase)
            var bird = Path()
            bird.move(to: CGPoint(x: -6, y: wing))
            bird.addQuadCurve(to: CGPoint(x: 0, y: 1), control: CGPoint(x: -2, y: -1))
            bird.addQuadCurve(to: CGPoint(x: 6, y: wing - 1), control: CGPoint(x: 2, y: -2))
            flock.addPath(bird, transform: CGAffineTransform(translationX: 135 + 35 * clock + 74 * noise(index, 0),
                                                             y: 36 + 48 * noise(index, 1) + 6 * sin(2 * clock + phase))
                    .rotated(by: 0.24 * sin(clock + phase)).scaledBy(x: scale, y: scale))
        }
        context.stroke(flock, with: .color(Color(rgb: dark ? 0xEEFAFF : 0x3F5569)), lineWidth: 0.9)
    }

    /// The same scattered value for an index on every frame.
    private func noise(_ index: Int, _ channel: Int) -> Double {
        let value = sin(Double(index) * 12.9898 + Double(channel) * 78.233) * 43758.5453
        return value - value.rounded(.down)
    }
}

private extension Color {
    init(rgb: UInt32) {
        self.init(red: Double(rgb >> 16 & 0xFF) / 255, green: Double(rgb >> 8 & 0xFF) / 255, blue: Double(rgb & 0xFF) / 255)
    }
}

/// Raises `city` from the water, lowering the one before it.
struct LandscapeView: View {
    static let height = 212.0
    let city: LandscapeCity
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var scene: Landscape?
    @State private var last: (scene: Landscape, pose: Landscape.Pose)?
    @State private var start = Date.distantPast
    @State private var speed = 1.0
    @State private var moving = false
    /// A folded iPhone Duo keeps its clock beside the scene, which fades out before it.
    @State private var beside = false

    private struct Request: Equatable {
        let city: LandscapeCity
        let dark: Bool
    }

    var body: some View {
        TimelineView(.animation(minimumInterval: 1 / 60.0, paused: !moving)) { timeline in
            let elapsed = moving ? max(0, timeline.date.timeIntervalSince(start)) * speed : .infinity
            Canvas(rendersAsynchronously: true) { context, size in
                let scale = Self.height / 252
                let margin = size.width / scale - 400
                context.scaleBy(x: scale, y: scale)
                context.translateBy(x: margin, y: 0)
                scene?.draw(context, margin: margin, pose: Self.pose(elapsed, replacing: last != nil))
                if let last, elapsed < 0.26 {
                    var pose = last.pose
                    pose.sink = 280 * elapsed
                    pose.opacity = 1 - elapsed / 0.26
                    last.scene.draw(context, margin: margin, pose: pose)
                }
                if beside {
                    let edge = CGRect(x: 400 - 40, y: 0, width: 40, height: 252)
                    context.blendMode = .destinationOut
                    context.fill(Path(edge), with: .linearGradient(Gradient(colors: [.clear, .black]), startPoint: edge.origin,
                                                                   endPoint: CGPoint(x: edge.maxX, y: 0)))
                }
            }
        }
        .frame(height: Self.height)
        .onGeometryChange(for: Bool.self) { $0.safeAreaInsets.trailing > 0 } action: { beside = $0 }
        .accessibilityHidden(true)
        .allowsHitTesting(false)
        .task(id: Request(city: city, dark: colorScheme == .dark)) { await show(city, dark: colorScheme == .dark) }
    }

    private func show(_ city: LandscapeCity, dark: Bool) async {
        let next = await Landscape.load(city, dark: dark)
        guard !Task.isCancelled else { return }
        let shown = Self.pose(moving ? max(0, Date.now.timeIntervalSince(start)) * speed : .infinity, replacing: last != nil)
        let travels = !reduceMotion && scene?.city != city
        last = travels ? scene.map { ($0, shown) } : nil
        scene = next
        start = .now
        speed = last == nil ? 1 : 1.4
        moving = travels
        guard travels else { return }
        do { try await Task.sleep(for: .seconds(3.61 / speed)) } catch { return }
        moving = false
        last = nil
    }

    /// Travel slows to a stop after 2.65 s.
    private static func clock(_ elapsed: Double) -> Double {
        let stop = min(1, max(0, (elapsed - 2.65) / 0.96))
        return min(elapsed, 2.65) + 0.48 * stop * (2 - stop)
    }

    private static func pose(_ elapsed: Double, replacing: Bool) -> Landscape.Pose {
        func rise(_ start: Double, _ duration: Double) -> Double { 1 - pow(1 - min(1, max(0, (elapsed - start) / duration)), 3) }
        let delay = replacing ? 0.11 : 0
        return .init(clock: clock(elapsed), back: rise(delay, 0.54), front: rise(delay + 0.18, 0.52))
    }
}

/// A picker under a landscape. A new pick stays open long enough to see its city; scrolling on keeps the sheet open.
struct LandscapeSheet<Rows: View>: View {
    let title: String
    var line: String?
    let city: LandscapeCity
    let selected: String
    let close: () -> Void
    /// Rows call this with their code and how to save it.
    @ViewBuilder let rows: (_ choose: @escaping (String, () -> Void) -> Void) -> Rows
    @Environment(\.settings) private var settings
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.verticalSizeClass) private var heightClass
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var haptics = OnboardingHaptics()
    @State private var pick: Pick?

    private struct Pick: Equatable {
        let id = UUID()
        let hold: Duration
    }

    /// Larger text and a phone on its side need the scene's room.
    private var scenic: Bool { typeSize < .xxLarge && heightClass != .compact }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            VStack(alignment: .leading, spacing: 6) {
                Text(verbatim: title).noahText(NoahTokens.Typography.sheetTitle).accessibilityAddTraits(.isHeader)
                if let line {
                    Text(verbatim: line).noahText(NoahTokens.Typography.sub).foregroundStyle(NoahTokens.Colors.muted)
                        .frame(maxWidth: scenic ? 160 : nil, alignment: .leading)
                }
            }
            .fixedSize(horizontal: false, vertical: true)
            .padding(.top, 8)
            .padding(.horizontal, NoahTokens.Space.screen)
            // A phone's sheet leaves 22 pt above its content, which the sky fills.
            .frame(maxWidth: .infinity, minHeight: scenic ? LandscapeView.height - (settings.wide ? 0 : 22) : nil, alignment: .topLeading)
            .background(alignment: .bottom) { if scenic { LandscapeView(city: city) } }
            list.padding(.top, 10)
        }
        .foregroundStyle(NoahTokens.Colors.foreground)
        .padding(.bottom, NoahTokens.Space.l)
        .onboardingHaptics(haptics)
        .task(id: pick) {
            guard let pick else { return }
            do { try await Task.sleep(for: pick.hold) } catch { return }
            close()
        }
    }

    @ViewBuilder private var list: some View {
        let rows = VStack(spacing: 0) { rows(choose) }.padding(.horizontal, NoahTokens.Space.screen)
        if scenic {
            // The rows scroll under the scene, so a pick far down still shows its city.
            ScrollViewReader { proxy in
                ScrollView { rows }
                    .scrollBounceBehavior(.basedOnSize)
                    .frame(maxHeight: 380)
                    .onScrollPhaseChange { _, phase in if phase == .interacting { pick = nil } }
                    .onAppear { proxy.scrollTo(selected, anchor: .center) }
            }
        } else {
            rows
        }
    }

    private func choose(_ code: String, save: () -> Void) {
        haptics.play(.selection)
        pick = Pick(hold: .milliseconds(code != selected && scenic && !reduceMotion ? 1760 : 260))
        save()
    }
}
