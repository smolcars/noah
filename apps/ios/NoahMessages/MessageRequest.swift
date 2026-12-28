import Messages
import SwiftUI

/// What a Noah bubble carries: the standard `bitcoin:` request any wallet can read. Messages only takes web links, so it
/// goes after the #, which browsers never send to the server. Without Noah, the link opens the server's page for it.
struct MessageRequest: Equatable {
    private static let paidPrefix = "paid:"

    let uri: String
    /// Only the payer's word for it.
    var paid = false

    /// `address` names the requester in any wallet, and on the web page.
    init(uri: String, address: String?) {
        let label = address?.addingPercentEncoding(withAllowedCharacters: .alphanumerics)
        self.uri = uri + (label.map { "&label=\($0)" } ?? "")
    }

    init?(url: URL) {
        guard url.lastPathComponent == "pay", let request = url.fragment(percentEncoded: true) else { return nil }
        paid = request.hasPrefix(Self.paidPrefix)
        uri = paid ? String(request.dropFirst(Self.paidPrefix.count)) : request
    }

    var url: URL? {
        URL(string: "\(ServerEndpoint.baseURL(for: .current).appending(path: "pay"))#\(paid ? Self.paidPrefix : "")\(uri)")
    }

    /// Without one, the payer enters it.
    var hasAmount: Bool { URLComponents(string: uri)?.queryItems?.contains { $0.name.lowercased() == "amount" } == true }

    /// Messages of one session replace each other, so "Paid" takes the request's place in the chat.
    @MainActor func message(amount: String, profile: WalletHandoff.Profile?, language: String, session: MSSession?) -> MSMessage {
        let title = L10n.text(paid ? "Paid" : "Payment request", locale: language)
        let layout = MSMessageTemplateLayout()
        let card = ImageRenderer(content: MessageCard(title: title, amount: amount, paid: paid, name: profile?.name,
                                                      picture: profile?.avatarBase64.flatMap(LnurlPayImage.decodeBase64)))
        card.scale = 3
        layout.image = card.uiImage
        // Messages hides an unknown sender's picture, so the text needs the amount too.
        layout.caption = "\(paid ? title : L10n.text("Tap to pay", locale: language)) · \(amount)"
        let message = MSMessage(session: session ?? MSSession())
        message.layout = layout
        message.url = url
        message.summaryText = "\(title) · \(amount)"
        message.accessibilityLabel = message.summaryText
        return message
    }
}

extension WalletHandoff.Profile {
    var name: String { displayName ?? address.split(separator: "@").first.map(String.init) ?? address }
}

/// The requester's boat on Noah's orange sea, or the payer's once it's paid.
struct MessageCard: View {
    let title: String
    let amount: String
    let paid: Bool
    let name: String?
    let picture: UIImage?

    private let orange = NoahTokens.Colors.orange

    var body: some View {
        ZStack(alignment: .topLeading) {
            LinearGradient(colors: [Color(white: 0.05), Color(red: 0.17, green: 0.09, blue: 0.02)], startPoint: .top, endPoint: .bottom)
            RadialGradient(colors: [orange.opacity(0.35), .clear], center: UnitPoint(x: 0.82, y: 0.6), startRadius: 4, endRadius: 130)
            wave(0.05, height: 54).foregroundStyle(orange.opacity(0.28))
            wave(0.42, height: 38).foregroundStyle(orange.opacity(0.55))
            boat.frame(width: 84, height: 84).position(x: 246, y: 104)
            wave(0.75, height: 24).foregroundStyle(orange)
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: title).noahText(NoahTokens.Typography.control).foregroundStyle(.white.opacity(0.65))
                if let name { Text(verbatim: name).noahText(NoahTokens.Typography.button) }
                Text(verbatim: amount).noahText(NoahTokens.Typography.amount).minimumScaleFactor(0.4).padding(.top, 2)
            }
            .lineLimit(1).foregroundStyle(.white)
            .frame(width: 176, alignment: .leading)
            // Messages draws Noah's icon in the top corner.
            .padding(.leading, 18).padding(.top, 40)
        }
        .frame(width: 300, height: 180).clipped()
        // A picture in the chat can't follow the reader's text size.
        .environment(\.dynamicTypeSize, .large)
    }

    private var boat: some View {
        Group {
            if let picture {
                Image(uiImage: picture).resizable().interpolation(.high).scaledToFill()
                    .clipShape(Circle()).overlay { Circle().strokeBorder(orange, lineWidth: 3) }
                    .accessibilityHidden(true)
            } else {
                // Noah's logo is on black, which this leaves out.
                Image(.boat).resizable().frame(width: 110, height: 110).blendMode(.screen)
                    .accessibilityHidden(true)
            }
        }
        .overlay(alignment: .bottomTrailing) {
            if paid {
                Image(systemName: "checkmark.circle.fill").font(.system(size: 28))
                    .symbolRenderingMode(.palette).foregroundStyle(.black, .white).accessibilityHidden(true)
            }
        }
    }

    private func wave(_ phase: Double, height: CGFloat) -> some View {
        Swell(phase: phase).frame(height: height).frame(maxHeight: .infinity, alignment: .bottom)
    }
}

private struct Swell: Shape {
    let phase: Double

    func path(in rect: CGRect) -> Path {
        Path { path in
            path.move(to: CGPoint(x: rect.minX, y: rect.maxY))
            for x in stride(from: rect.minX, through: rect.maxX, by: 2) {
                path.addLine(to: CGPoint(x: x, y: rect.minY + 6 * (1 + sin((x / rect.width * 1.6 + phase) * 2 * .pi))))
            }
            path.addLine(to: CGPoint(x: rect.maxX, y: rect.maxY))
        }
    }
}
