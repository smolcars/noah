import SwiftUI

/// Stand-ins for wallet reads in the opt-in Send and Receive screenshot fixtures
/// (`NoahTests/SendReceiveShotTests`). Never set in the app.
struct SendReceiveFixture {
    var summary: WalletSession.Summary?
    var tip: UInt32?
    /// Whether a failed Lightning send's refund is recorded.
    var refunded: Bool? // swiftlint:disable:this discouraged_optional_boolean - fixture JSON omits it
    var history: [HistoryTransaction] = []
    var chain: (@Sendable (String) async throws -> ReceiveChainSnapshot)?
    var fees: [SendRail: UInt64] = [:]
    /// Receive opens on this format, and with this sheet ("formats" or "amount").
    var receiveFormat: ReceiveFormat?
    var receiveSheet: String?
    /// Send's To card opens with the whole invoice shown.
    var invoiceExpanded = false
    /// Receive's fiat rate, in place of the server's.
    var btcPrice: Double?
    /// Receive's Lightning address and Send's Noah domain, in place of the live server state.
    var address: String?
    var ownDomain: String?
    var suggestions: [String] = []
}

extension EnvironmentValues {
    @Entry var sendReceiveFixture: SendReceiveFixture?
}
