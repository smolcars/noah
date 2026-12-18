import CryptoKit
import SwiftUI

/// A snapshot, never a clock. Even at the target height, only Bark can unlock the exit.
struct ExitHarbor: Equatable {
    enum Scene: Int { case anchor, pull, bridge, dock, transfer, receipt }
    var scene: Scene
    var confirmed = 0
    var total = 0
    var height: UInt32?
    var wait: Wait?

    struct Wait: Equatable {
        let start: UInt32
        let target: UInt32
        let tip: UInt32
        var span: UInt32 { target - start }
        var elapsed: UInt32 { min(tip, target) - start }

        init?(start: UInt32?, target: UInt32?, tip: UInt32) {
            guard let start, let target, start < target, tip >= start else { return nil }
            self.start = start
            self.target = target
            self.tip = tip
        }

        func added(since previous: UInt32?) -> UInt32? {
            guard let previous, previous >= start, previous < tip else { return nil }
            return tip - previous
        }
    }

    static func of(_ progress: ExitProgress, start: UInt32?, tip: UInt32) -> Self? {
        let scene: Scene
        switch progress.phase {
        case .starting: scene = .anchor
        case .publishing, .sending, .needsFunds, .mempool, .shared, .confirmed: scene = .pull
        case .waiting, .onchain: scene = .bridge
        case .claimable: scene = .dock
        case .claiming: scene = .transfer
        case .claimed: scene = .receipt
        case .canceled, .alreadySpent, .swept: return nil
        }
        let latest = progress.heights.prefix(progress.confirmed).compactMap(\.self).last
        return Self(scene: scene, confirmed: progress.confirmed, total: progress.total, height: scene == .bridge ? start ?? latest : latest,
                    wait: scene == .bridge ? Wait(start: start ?? latest, target: progress.claimableHeight, tip: tip) : nil)
    }

    /// Only adjacent forward changes play. A reopened page, skipped stages or a reorg show the latest still.
    func transition(from old: Self?) -> Bool {
        guard let old else { return false }
        if old.scene == .pull, scene == .pull { return old.confirmed == 0 && confirmed > 0 }
        return scene.rawValue == old.scene.rawValue + 1
    }
}

struct ExitHarborView: View {
    let state: ExitHarbor
    let label: String
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceMotion) private var reduced
    @Environment(\.scenePhase) private var phase
    @Environment(\.locale) private var locale
    @State private var visible = false
    @State private var began: Date?

    var body: some View {
        let sprites = scheme == .dark ? HarborSprite.dark : HarborSprite.light
        let moving = visible && phase == .active && !reduced
        let block = state.height?.formatted(.number.locale(locale))
        TimelineView(.animation(minimumInterval: 1 / 24.0, paused: !moving)) { timeline in
            Canvas { context, size in
                let time = moving ? timeline.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 20 * .pi) : 0
                let age = moving ? began.map { timeline.date.timeIntervalSince($0) } : nil
                let frame = HarborFrame(images: sprites, dark: scheme == .dark, state: state, block: block, time: time, age: age ?? 10)
                frame.draw(&context, size: size)
            }
        }
        .onScrollVisibilityChange(threshold: 0.01) { visible = $0 }
        .onChange(of: state) { old, new in
            if moving, new.transition(from: old) { began = Date() }
            else if old.scene != new.scene || old.confirmed > new.confirmed { began = nil }
        }
        .onChange(of: moving) { if !moving { began = nil } }
        .accessibilityElement().accessibilityLabel(Text(verbatim: label))
    }
}

/// Logical rectangles in the shared 2× atlas. Crop once, never decode artwork on a frame tick.
private enum HarborSprite: CaseIterable {
    case coast, origin, pier, bow, near, far, closed, open, latched, coin, lock, checked, waves, wake, glow, clasp, link, lip

    var bounds: CGRect {
        switch self {
        case .coast: CGRect(x: 0, y: 0, width: 900, height: 190)
        case .origin: CGRect(x: 0, y: 192, width: 420, height: 266)
        case .pier: CGRect(x: 422, y: 192, width: 310, height: 166)
        case .bow: CGRect(x: 734, y: 192, width: 136, height: 112)
        case .near: CGRect(x: 422, y: 360, width: 128, height: 76)
        case .far: CGRect(x: 552, y: 360, width: 106, height: 70)
        case .closed: CGRect(x: 666, y: 361, width: 76, height: 90)
        case .open: CGRect(x: 743, y: 361, width: 76, height: 90)
        case .latched: CGRect(x: 820, y: 361, width: 76, height: 90)
        case .coin: CGRect(x: 736, y: 307, width: 50, height: 50)
        case .lock: CGRect(x: 790, y: 307, width: 38, height: 38)
        case .checked: CGRect(x: 830, y: 307, width: 38, height: 38)
        case .waves: CGRect(x: 0, y: 460, width: 900, height: 120)
        case .wake: CGRect(x: 0, y: 584, width: 154, height: 38)
        case .glow: CGRect(x: 164, y: 584, width: 48, height: 48)
        case .clasp: CGRect(x: 218, y: 584, width: 32, height: 32)
        case .link: CGRect(x: 258, y: 584, width: 24, height: 14)
        case .lip: CGRect(x: 298, y: 584, width: 84, height: 38)
        }
    }

    @MainActor static let dark = load("harbor_dark")
    @MainActor static let light = load("harbor_light")

    @MainActor private static func load(_ name: String) -> [Self: Image] {
        guard let atlas = UIImage(named: name)?.cgImage else { return [:] }
        var images: [Self: Image] = [:]
        for part in allCases {
            if let sprite = atlas.cropping(to: part.bounds.applying(.init(scaleX: 2, y: 2))) {
                images[part] = Image(decorative: sprite, scale: 2)
            }
        }
        return images
    }
}

private struct HarborFrame {
    let images: [HarborSprite: Image]
    let dark: Bool
    let state: ExitHarbor
    let block: String?
    let time: Double
    let age: Double
    private let orange = Color(red: 0.97, green: 0.57, blue: 0.10)
    private var paper: Color { dark ? .black : .white }
    private var ink: Color { dark ? .white : .black }
    private var bob: Double { sin(time * 2) * 1.7 }

    private func ease(_ start: Double, _ end: Double) -> Double {
        let p = min(1, max(0, (age - start) / (end - start)))
        return p * p * (3 - 2 * p)
    }

    private func sprite(_ context: GraphicsContext, _ part: HarborSprite, _ x: Double, _ y: Double, _ scale: Double = 1,
                        angle: Double = 0, opacity: Double = 1) {
        guard let image = images[part], opacity > 0 else { return }
        var c = context
        c.opacity *= opacity
        c.translateBy(x: x, y: y)
        if angle != 0 { c.rotate(by: .radians(angle)) }
        let size = part.bounds.size
        c.draw(image, in: CGRect(x: 0, y: 0, width: scale * size.width, height: scale * size.height))
    }

    private func line(_ c: inout GraphicsContext, _ from: CGPoint, _ to: CGPoint, _ color: Color, _ width: Double) {
        var path = Path()
        path.move(to: from)
        path.addLine(to: to)
        c.stroke(path, with: .color(color), lineWidth: width)
    }

    private func sparks(_ context: GraphicsContext, _ x: Double, _ y: Double, _ p: Double) {
        guard p > 0, p < 1 else { return }
        var c = context
        c.opacity *= sin(.pi * p)
        sprite(c, .glow, x - 48, y - 48, 2)
        for i in 0..<14 {
            let a = Double(i) * 2.4, d = 6 + p * Double(25 + i % 4 * 9)
            line(&c, CGPoint(x: x + cos(a) * d, y: y + sin(a) * d),
                 CGPoint(x: x + cos(a) * (d + 7), y: y + sin(a) * (d + 7)), i.isMultiple(of: 3) ? ink : orange, 2)
        }
    }

    func draw(_ c: inout GraphicsContext, size: CGSize) {
        let scale = min(size.width / 420, size.height / 266)
        c.translateBy(x: (size.width - 420 * scale) / 2, y: (size.height - 266 * scale) / 2)
        c.scaleBy(x: scale, y: scale)
        c.clip(to: Path(CGRect(x: 0, y: 0, width: 420, height: 266)))
        if state.scene.rawValue < ExitHarbor.Scene.bridge.rawValue {
            haul(c, final: false)
        } else {
            let fade = state.scene == .bridge ? ease(1.36, 1.88) : 1
            if fade < 1 { haul(c, final: true) }
            if fade > 0 {
                c.opacity = fade
                sail(c)
            }
        }
    }

    private func haul(_ context: GraphicsContext, final: Bool) {
        var c = context
        sprite(c, .origin, 0, 0)
        let lifted = final ? ease(0.42, 1.4) : 0
        let pull = state.scene == .anchor ? 0 : (state.confirmed > 0 || final ? 1 : ease(0, 0.85))
        let x = 210.0 - 51 * lifted
        let y = 184 + bob - 22 * pull - 14 * ease(0, 0.37) * pull - 68 * lifted
        let top = 40 + bob
        for (u, v) in [(122.0, 49.0), (155.0, 101.0)] {
            line(&c, CGPoint(x: u, y: v + bob), CGPoint(x: x, y: top), paper, 5)
            line(&c, CGPoint(x: u, y: v + bob), CGPoint(x: x, y: top), ink, 2.4)
        }
        sprite(c, .bow, 68, 12 + bob, 0.88)
        let hook = pull == 0 ? 85 + bob : 85 + bob + (y - 104 - bob) * min(1, pull * 3)
        line(&c, CGPoint(x: x, y: top), CGPoint(x: x, y: hook), paper, 5)
        line(&c, CGPoint(x: x, y: top), CGPoint(x: x, y: hook), ink, 2)
        sprite(c, .link, x + 5, top - 9, 0.75, angle: .pi / 2)
        sprite(c, .link, x + 5, hook - 7, 0.7, angle: .pi / 2)
        if state.total != 1 {
            chain(c, side: -1, y: y, taut: pull, final: final)
        }
        chain(c, side: 1, y: y, taut: pull, final: final)
        sprite(c, .coin, x - 25, y - 25)
    }

    private func chain(_ context: GraphicsContext, side: Double, y: Double, taut: Double, final: Bool) {
        let done = final || (side < 0 && state.confirmed > 0)
        let breaking = side < 0 ? !final && state.confirmed > 0 : final
        let c = context
        let end = 210 + side * 99
        let snap = breaking ? ease(0.27, 0.94) : (done ? 1.0 : 0)
        for i in 0..<6 {
            let p = Double(i) / 5
            let slack = 19 * (1 - taut) * sin(p * .pi)
            let u = 210 + side * (27 + p * 56 + (1 - p) * snap * 44)
            let v = (y + (220 - y) * (0.22 + 0.63 * p) + slack) * (1 - snap) + 234 * snap
            var link = context
            link.translateBy(x: u, y: v)
            link.rotate(by: .radians(side * (atan((220 - y) / 99) + cos(p * .pi) * (1 - taut) * 0.66) * (1 - snap)))
            sprite(link, .link, -9, -5, 0.75)
        }
        if breaking { sparks(c, 210 + side * 55, 183, ease(0.21, 1)) }
        if done && snap > 0 {
            let text = side > 0 || !breaking && state.scene == .bridge ? nil : block
            let w: Double = text == nil ? 34 : 84
            let badge = Path(roundedRect: CGRect(x: end - w / 2, y: 204, width: w, height: 32), cornerRadius: 6)
            c.fill(badge, with: .color(paper))
            c.stroke(badge, with: .color(orange), lineWidth: 1.6)
            sprite(c, .checked, end - w / 2 + 1, 208, 0.64)
            if let text {
                c.draw(Text(verbatim: text).font(.system(size: 12, weight: .semibold, design: .rounded)).foregroundColor(ink),
                       at: CGPoint(x: end + 11, y: 220))
            }
        } else {
            sprite(c, .clasp, end - 16, 204)
        }
    }

    private func sail(_ context: GraphicsContext) {
        let waiting = state.scene == .bridge
        let opening = waiting ? 0 : state.scene == .dock ? ease(0.18, 1.42) : 1
        let through = waiting ? 0 : state.scene == .dock ? ease(1.1, 4.65) : 1
        let travel = 480 * through
        var c = context
        c.translateBy(x: -travel, y: 0)
        sprite(c, .coast, 0, 0)
        if travel < 380 { leaf(c, front: false, opening: opening) }

        let x = 86 + 536 * through
        sprite(c, .wake, x - 85, 161 + bob, 0.94, opacity: 0.78 + 0.17 * sin(time * 3))
        sprite(c, .bow, x - 68, 76 + bob)
        treasure(c, x: x)
        sprite(c, .waves, -10 + 8 * sin(time), 158 + 0.7 * bob, 1.024)

        if travel < 240 {
            sprite(c, .pier, -90, 100)
            leaf(c, front: true, opening: opening)
        }
        sprite(c, .lock, 263, 70 - 12 * opening, opacity: max(0, 1 - opening * 3))
        if state.scene == .dock { sparks(c, 282, 89, ease(0, 0.9)) }
    }

    private func leaf(_ context: GraphicsContext, front: Bool, opening: Double) {
        var c = context
        let pivot = front ? CGPoint(x: 201.16, y: 174.57) : CGPoint(x: 360.43, y: 113.51)
        c.translateBy(x: pivot.x, y: pivot.y)
        c.rotate(by: .degrees((front ? -73 : 119) * opening))
        c.translateBy(x: -pivot.x, y: -pivot.y)
        sprite(c, front ? .near : .far, front ? 166 : 268, front ? 118 : 91)
        let lights = state.scene == .bridge ? state.wait.map { Double($0.elapsed) * 12 / Double($0.span) } ?? 0 : 12
        // The sockets are perspective-projected on each half of the drawbridge.
        let sockets = front ? [214.16, 228.26, 241.89, 255.08, 267.83, 280.19] : [297.76, 309.19, 320.28, 331.04, 341.48, 351.62]
        for (index, x) in sockets.enumerated() {
            let amount = min(1, lights - Double(index + (front ? 0 : 6)))
            guard amount > 0 else { continue }
            let y = pivot.y - (x - pivot.x) * 0.3834
            let r = 4.4 - (x - 214) * 0.008
            sprite(c, .glow, x - 12, y - 12, 0.5, opacity: amount)
            let dot = Path(ellipseIn: CGRect(x: x - r, y: y - r, width: r * 2, height: r * 2))
            c.fill(dot, with: .color(orange.opacity(0.25 + 0.75 * amount)))
        }
    }

    private func treasure(_ context: GraphicsContext, x: Double) {
        let claiming = state.scene == .transfer
        let received = state.scene == .receipt
        let flight = claiming ? ease(0, 1.6) : received ? 1 : 0
        let drop = received ? ease(0, 0.8) : 0
        let closed = received ? ease(0.65, 1.05) : 0
        let chest = 749.0
        sprite(context, .closed, chest - 38, 68, opacity: 1 - min(1, flight * 4))
        sprite(context, .open, chest - 38, 68, opacity: min(1, flight * 4) * (1 - closed))
        let coinX = x + 26 + (chest - x - 26) * flight
        let coinY = 151 + bob - 76 * flight - 50 * sin(flight * .pi) + 65 * drop
        sprite(context, .coin, coinX - 16, coinY - 16, 0.64, opacity: 1 - drop)
        if received {
            sprite(context, .lip, chest - 37.8, 126, 0.9, opacity: 1 - closed)
            sprite(context, .latched, chest - 38, 68, opacity: closed)
            sparks(context, chest, 111, ease(0.68, 1.72))
        }
    }
}

/// Only the heights seen on the progress page. Background wallet passes never mark a visit.
struct HarborWaitMeter: View {
    let wait: ExitHarbor.Wait
    let id: String
    let walletID: String
    @Environment(\.locale) private var locale
    @Environment(\.scenePhase) private var phase
    @State private var previous: UInt32?
    @State private var recorded: UInt32?

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let added = wait.added(since: previous) {
                HStack {
                    Image(systemName: "arrow.up.right").accessibilityHidden(true).foregroundStyle(NoahTokens.Colors.orange)
                    Text(verbatim: L10n.plural("{n} new blocks since your last visit", count: Int(added), locale: locale.identifier))
                }
            }
            HStack(spacing: 4) {
                ForEach(0..<12, id: \.self) { index in
                    let fraction = min(1, max(0, CGFloat(wait.elapsed) * 12 / CGFloat(wait.span) - CGFloat(index)))
                    RoundedRectangle(cornerRadius: 2).fill(NoahTokens.Colors.hairline)
                        .overlay(alignment: .leading) {
                            GeometryReader { proxy in
                                RoundedRectangle(cornerRadius: 2).fill(fraction == 1 ? NoahTokens.Colors.foreground : NoahTokens.Colors.orange)
                                    .frame(width: proxy.size.width * fraction)
                            }
                        }
                }
            }
            .frame(height: 7).accessibilityHidden(true)
            let count = L10n.text("{n} of {total} blocks", wait.elapsed.formatted(.number.locale(locale)),
                                  wait.span.formatted(.number.locale(locale)), locale: locale.identifier)
            let target = L10n.text("Unlocks at block {height}", wait.target.formatted(.number.locale(locale)), locale: locale.identifier)
            ViewThatFits(in: .horizontal) {
                HStack { Text(verbatim: count).fixedSize(); Spacer(); Text(verbatim: target).fixedSize() }
                VStack(alignment: .leading) { Text(verbatim: count); Text(verbatim: target) }
            }
        }
        .noahText(NoahTokens.Typography.caption).monospacedDigit().foregroundStyle(NoahTokens.Colors.muted)
        .padding(.vertical, 10)
        .onChange(of: wait, initial: true) { _, _ in visit() }
        .onChange(of: phase) { _, value in
            if value == .background { recorded = nil; previous = nil }
            if value == .active { visit() }
        }
        .onDisappear { recorded = nil; previous = nil }
        .onAppear { visit() }
    }

    private func visit() {
        guard phase == .active, !walletID.isEmpty, recorded != wait.tip else { return }
        let key = "\(walletID)/\(id)/\(wait.start)/\(wait.target)"
        let last = HarborVisits().record(key, tip: wait.tip)
        if recorded == nil { previous = last }
        recorded = wait.tip
    }
}

/// Display-only history is disposable. It must never affect the health of wallet settings.
struct HarborVisits {
    var file = URL.cachesDirectory.appending(path: "native-exit-visits-v1.json")

    private struct Visit: Codable, Equatable {
        let key: Data
        let tip: UInt32
    }

    @discardableResult
    func record(_ key: String, tip: UInt32) -> UInt32? {
        let visit = Visit(key: Data(SHA256.hash(data: Data(key.utf8))), tip: tip)
        var history = (try? JSONDecoder().decode([Visit].self, from: Data(contentsOf: file))) ?? []
        if history.last == visit { return tip }
        let previous = history.first { $0.key == visit.key }?.tip
        history.removeAll { $0.key == visit.key }
        history.append(visit)
        try? JSONEncoder().encode(history.suffix(64)).write(to: file, options: .atomic)
        return previous
    }
}
