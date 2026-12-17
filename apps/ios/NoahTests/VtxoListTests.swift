@testable import Noah
import Testing

/// Settings → VTXOs: grouped Expiring / Spendable / Locked, the ⋯ filter, and the renew selection.
struct VtxoListTests {
    static func vtxo(_ id: String, _ amount: UInt64, expiry: UInt32, state: String = "Spendable", expiring: Bool = false,
                     tip: UInt32 = 1_000, inPendingRound: Bool = false) -> VtxoModel {
        VtxoModel(id: id, amount: amount, expiry: expiry, state: state, kind: "Arkoor", exitDepth: 1, exitWeight: 500, registered: true,
                  serverPubkey: "02", exitDelta: 144, anchorPoint: "a:0", point: "\(id):0", expiring: expiring, tip: tip,
                  inPendingRound: inPendingRound)
    }

    static let vtxos = [
        vtxo("soon", 4_200, expiry: 1_120, expiring: true),
        vtxo("later", 31_000, expiry: 4_000),
        vtxo("held", 1_000, expiry: 1_100, state: "Locked", expiring: true),
        vtxo("gone", 500, expiry: 990),
        vtxo("next", 24_500, expiry: 3_800),
    ]

    @Test func groupsAreExpiringSpendableLockedSoonestFirst() {
        let groups = VtxoList.groups(Self.vtxos, filter: .all)
        #expect(groups.map(\.group) == [.expiring, .spendable, .locked])
        #expect(groups[0].rows.map(\.id) == ["gone", "soon"])
        #expect(groups[1].rows.map(\.id) == ["next", "later"])
        // A locked VTXO is never "expiring": it can't be renewed from here.
        #expect(groups[2].rows.map(\.id) == ["held"])
        #expect(VtxoList.due(Self.vtxos).map(\.id) == ["soon", "gone"])
    }

    @Test func todaysFiltersEachKeepOneStatus() {
        func ids(_ filter: VtxoList.Filter) -> [String] { VtxoList.groups(Self.vtxos, filter: filter).flatMap(\.rows).map(\.id).sorted() }
        #expect(ids(.all) == ["gone", "held", "later", "next", "soon"])
        #expect(ids(.active) == ["later", "next"], "active leaves out expiring and expired ones")
        #expect(ids(.expiring) == ["soon"])
        #expect(ids(.expired) == ["gone"], "expired ones can be isolated")
        #expect(ids(.locked) == ["held"])
        #expect(VtxoList.groups(Self.vtxos, filter: .expired).map(\.group) == [.expiring])
        #expect(VtxoList.groups([], filter: .all).isEmpty)
    }

    @Test func selectionStartsWithTheExpiringOnesAndNeverTakesALockedOne() {
        var selection = VtxoList.preselected(Self.vtxos)
        #expect(selection == ["soon", "gone"])
        selection = VtxoList.toggle("held", in: selection, vtxos: Self.vtxos)
        #expect(selection == ["soon", "gone"])
        selection = VtxoList.toggle("later", in: selection, vtxos: Self.vtxos)
        selection = VtxoList.toggle("soon", in: selection, vtxos: Self.vtxos)
        #expect(selection == ["gone", "later"])
        // One locks while the list is open: it leaves the renewal.
        let locked = Self.vtxos.map { $0.id == "later" ? Self.vtxo("later", 31_000, expiry: 4_000, state: "Locked") : $0 }
        #expect(VtxoList.renewable(selection, in: locked) == ["gone"])
    }

    @Test func bulkSelectionTakesWhatTheFilterShowsOrTheExpiringOnes() {
        #expect(VtxoList.visibleSelection(Self.vtxos, filter: .all) == ["soon", "later", "gone", "next"], "never the locked one")
        #expect(VtxoList.visibleSelection(Self.vtxos, filter: .active) == ["later", "next"])
        #expect(VtxoList.visibleSelection(Self.vtxos, filter: .locked).isEmpty)
        #expect(VtxoList.preselected(Self.vtxos) == ["soon", "gone"])
    }

    @Test func expiryWords() {
        #expect(VtxoList.expiresIn(0, locale: "en") == "Expired")
        #expect(VtxoList.expiresIn(4, locale: "en") == "Expires in under an hour")
        #expect(VtxoList.expiresIn(120, locale: "en") == "Expires in 20 hours")
        #expect(VtxoList.expiresIn(6, locale: "en") == "Expires in 1 hour")
        #expect(VtxoList.expiresIn(4_176, locale: "en") == "Expires in 29 days")
        #expect(VtxoList.span(1_008, span: 4032, locale: "en") == "1 wk")
        #expect(VtxoList.span(144, span: 144, locale: "en") == "24 h")
        #expect(VtxoList.expiresIn(1395, locale: "en") == "Expires in 10 days")
        #expect(VtxoList.timeLeft(1395, locale: "en") == "10 days")
    }

    @Test func expiryAxisFollowsTheServerAndOutstandingOutputs() throws {
        struct Input: Decodable {
            let lifetime: Int64?
            let longest: Int64
            let threshold: Int64
        }
        struct Expected: Decodable {
            let span: Int64
            let ticks: [Int64]
        }
        for example in try Fixtures.load("vtxo-tide", input: Input.self, expected: Expected.self) {
            let input = example.input
            let scale = TideScale(lifetime: input.lifetime, longest: input.longest, threshold: input.threshold)
            #expect(scale.span == example.expected.span)
            #expect(TideScale.ticks(scale.span) == example.expected.ticks)
        }
    }

    @Test func everyOutputSharingAnExpiryCanBeInspected() {
        let coins = (0..<12).map { Self.vtxo(String($0), 1000, expiry: 1120) }
        let scale = TideScale(lifetime: 144, longest: 120, threshold: 12)
        for hidden in [true, false] {
            let plot = TidePlot(coins: coins, scale: scale, hidden: hidden, width: 320)
            var seen = Set<String>()
            for dot in plot.dots {
                var selected: String?
                for output in dot.outputs {
                    let coin = output.coin
                    selected = plot.closest(dot.point, after: selected)
                    #expect(coin.id == selected)
                    seen.insert(coin.id)
                }
                #expect(plot.closest(dot.point, after: selected) == nil)
            }
            #expect(seen == Set(coins.map(\.id)))
        }
    }

    @Test func sharedMarkerPreservesTheLaterOutputTime() throws {
        let coins = (0..<4).map { Self.vtxo(String($0), 1000, expiry: 1120) }
            + [Self.vtxo("later", 1000, expiry: 1128)]
        let scale = TideScale(lifetime: 144, longest: 128, threshold: 12)
        let plot = TidePlot(coins: coins, scale: scale, hidden: false, width: 320)
        let marker = try #require(plot.dots.first { $0.outputs.count > 1 })
        #expect(marker.point.x == 250)
        #expect(marker.outputs.first { $0.coin.id == "later" }?.axisX == 265)
    }

    @Test func expiringVtxoQueuedInPendingRoundIsNotDueOrExpiring() {
        let queued = Self.vtxo("queued", 1_500, expiry: 1_126, expiring: true, inPendingRound: true)
        #expect(!queued.refreshable)
        #expect(!VtxoList.isDue(queued))
        #expect(VtxoList.due([queued]).isEmpty)
        #expect(VtxoList.group(queued) == .spendable)
        #expect(queued.statusID == .active)
        #expect(VtxoList.preselected([queued]).isEmpty)
        #expect(VtxoList.visibleSelection([queued], filter: .all).isEmpty)
        #expect(VtxoList.toggle("queued", in: [], vtxos: [queued]).isEmpty)
    }
}
