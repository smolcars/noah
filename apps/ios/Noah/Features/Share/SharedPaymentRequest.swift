import CoreImage
import Foundation
import ImageIO
import Vision

/// One off-chain payment destination. Both text and QR shares take this path before
/// opening a wallet, saving an upgrade handoff or contacting a recipient.
struct SharedPaymentRequest: Sendable {
    private var shortLink: String?
    let destination: String
    let method: String
    let amount: UInt64?
    /// The invoice's, also for a bubble, which is paid over Ark.
    let hash: String?
    let expires: Date
    /// An iMessage bubble's Ark address takes one payment. Nothing else stops a second one.
    let singleUse: Bool
    static let amounts: ClosedRange<UInt64> = 1...2_100_000_000_000_000

    enum Failure: Error, Equatable {
        case unsupported, expired, paid, pending, unavailable, authentication
        case failed(String)
    }

    /// Called just before the SDK can submit. At this point a revoked approval proves
    /// nothing was sent, unlike a cancellation reported by an in-flight payment.
    func checkApproval(budget: RecurringSubmissionBudget, deadline: ContinuousClock.Instant, now: Date = Date()) throws {
        guard now < expires else { throw SendNotSubmitted(reason: .expired) }
        guard !Task.isCancelled, budget.isAvailable, ContinuousClock.now < deadline else {
            throw SendNotSubmitted(reason: .shareStopped)
        }
    }

    init(_ input: String, bubble: Bool = false, network: String = AppVariant.current.rawValue, now: Date = Date()) throws {
        guard input.utf8.count <= 8192 else { throw Failure.unsupported }
        let trimmed = input.trimmingCharacters(in: .whitespacesAndNewlines)
        let original = SendDestination.link(trimmed) ?? trimmed
        if let variant = AppVariant(rawValue: network), let link = ServerEndpoint.shortPayment(original, variant: variant) {
            shortLink = String(original.prefix { $0 != "#" && $0 != "?" })
            destination = link.address
            method = "lnurl"
            amount = link.sats
            singleUse = false
            hash = nil
            expires = .distantFuture
            return
        }
        let parsed = SendDestination.parse(original, network: network)
        guard parsed.error == nil, let type = parsed.destinationType else { throw Failure.unsupported }
        let target = try Self.target(original, type: type, parsed: parsed, prefersArk: bubble)
        method = target.method
        singleUse = bubble && method == "ark"
        let value = SendDestination.cleaned(target.value)
        destination = method == "offer" ? value : value.lowercased()
        let invoice = PaymentEncoding.invoice(destination)
        if method == "lightning", invoice?.hash == nil { throw Failure.unsupported }
        if let fixed = invoice?.sats, let requested = parsed.amount, fixed != requested { throw Failure.unsupported }
        if let fixed = invoice?.sats ?? parsed.amount {
            guard let sats = UInt64(fixed.description), Decimal(sats) == fixed, Self.amounts.contains(sats) else { throw Failure.unsupported }
            amount = sats
        } else {
            amount = nil
        }
        hash = invoice?.hash ?? (singleUse ? parsed.bip321?["lightningInvoice"].flatMap(PaymentEncoding.invoice)?.hash : nil)
        expires = invoice?.expires ?? .distantFuture
        guard expires > now else { throw Failure.expired }
    }

    /// The statuses of this wallet's earlier payments to a single-use address.
    static func checkUnpaid(_ statuses: [String]) throws {
        if statuses.contains("successful") { throw Failure.paid }
        if statuses.contains("pending") { throw Failure.pending }
    }

    /// Preserve a URI's fixed amount even for destinations without one of their own.
    /// Send must not treat that constraint as an editable keypad prefill.
    var handoff: String {
        if let shortLink { return shortLink }
        guard let amount, PaymentEncoding.invoice(destination)?.sats == nil else { return destination }
        let key = method == "offer" ? "lno" : method
        return "bitcoin:?amount=\(Decimal(amount) / 100_000_000)&\(key)=\(destination)"
    }

    /// Prefer the invoice as before, so sharing the same unified request twice still
    /// checks the same payment hash. Never switch rails after a refusal or a failed quote.
    /// A bubble is from Noah, so its Ark address works and doesn't need the requester's phone to claim the payment.
    private static func target(_ text: String, type: String, parsed: SendDestination, prefersArk: Bool) throws -> (method: String, value: String) {
        guard let methods = parsed.bip321 else {
            guard ["ark", "lightning", "offer", "lnurl"].contains(type) else { throw Failure.unsupported }
            return (type, text)
        }
        guard let fields = URLComponents(string: text)?.queryItems else { throw Failure.unsupported }
        let names = fields.map { $0.name.lowercased() }
        let keys = names.filter { ["lightning", "lno", "ark", "req-ark"].contains($0) }.map { $0 == "req-ark" ? "ark" : $0 }
        guard Set(keys).count == keys.count,
              parsed.amount != nil || !names.contains(where: { ["amount", "req-amount"].contains($0) }) else { throw Failure.unsupported }
        if names.contains("req-ark") || (prefersArk && names.contains("ark")) {
            guard let ark = methods["arkAddress"] else { throw Failure.unsupported }
            return ("ark", ark)
        }
        if names.contains("lightning") {
            guard let bolt = methods["lightningInvoice"] else { throw Failure.unsupported }
            return ("lightning", bolt)
        }
        if names.contains("lno") {
            guard let offer = methods["offer"] else { throw Failure.unsupported }
            return ("offer", offer)
        }
        guard let ark = methods["arkAddress"] else { throw Failure.unsupported }
        return ("ark", ark)
    }

    static func read(_ data: Data) throws -> Self {
        guard data.count <= 12 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil), CGImageSourceGetCount(source) == 1,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true,
                  kCGImageSourceCreateThumbnailWithTransform: true,
                  kCGImageSourceThumbnailMaxPixelSize: 2048,
              ] as CFDictionary) else { throw Failure.unsupported }
        return try Self(payload(in: image))
    }

    private static func payload(in image: CGImage) throws -> String {
        let request = VNDetectBarcodesRequest()
        request.symbologies = [.qr]
        do {
            try VNImageRequestHandler(cgImage: image).perform([request])
        } catch {
            // Vision can fail to initialize on the simulator. Core Image also works in software.
            let context = CIContext(options: [.useSoftwareRenderer: true])
            guard let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: context, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]),
                  let codes = detector.features(in: CIImage(cgImage: image)) as? [CIQRCodeFeature],
                  codes.count == 1, let text = codes.first?.messageString else { throw Failure.unsupported }
            return text
        }
        guard let codes = request.results, codes.count == 1, let text = codes.first?.payloadStringValue else { throw Failure.unsupported }
        return text
    }
}

/// The extension cannot open a pre-upgrade wallet in the app's private Documents.
/// Keep just the validated request until the user opens Noah, never a payment approval.
struct PendingSharedInvoice {
    let root: URL
    private var file: URL { root.appending(path: ".noah-share-invoice") }
    private struct Request: Codable {
        let invoice: String
        let created: Date
    }

    func save(_ invoice: SharedPaymentRequest, now: Date = Date()) throws {
        let handle = try WalletHandoff(root: root).lock()
        defer { try? handle.close() }
        #if NOAH_SHARE
            // Wallet deletion clears both the seed and any saved invoice. Don't recreate it after deletion.
            guard KeychainPassword.mnemonic(for: .current).exists else { throw SharedPaymentRequest.Failure.unavailable }
        #endif
        let location = WalletDataLocation(variant: .current, documentsDirectory: root)
        guard !FileManager.default.fileExists(atPath: location.directory.path), !location.restorePending,
              !FileManager.default.fileExists(atPath: location.deletionMarker.path),
              !FileManager.default.fileExists(atPath: location.deletionDirectory.path) else { throw SharedPaymentRequest.Failure.unavailable }
        guard invoice.expires > now else { throw SharedPaymentRequest.Failure.expired }
        let request = Request(invoice: invoice.handoff, created: now)
        try JSONEncoder().encode(request).write(to: file, options: [.atomic, .completeFileProtection])
        do {
            var item = file
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try item.setResourceValues(values)
        } catch {
            try? FileManager.default.removeItem(at: file)
            throw error
        }
    }

    #if !NOAH_SHARE
        struct Saved {
            let invoice: SharedPaymentRequest
            let data: Data
        }

        /// A share can still hold the file lock as Noah becomes active. Retry only contention.
        @MainActor func load(network: String = AppVariant.current.rawValue, now: Date? = nil,
                             while canResume: () -> Bool = { true }) async -> Saved? {
            for attempt in 0...5 {
                guard !Task.isCancelled, canResume() else { return nil }
                do { return try read(network: network, now: now ?? Date()) }
                catch WalletSession.OpenError.busy where attempt < 5 {
                    do { try await Task.sleep(for: .milliseconds(100)) } catch { return nil }
                } catch { return nil }
            }
            return nil
        }

        private func read(network: String, now: Date) throws -> Saved? {
            var result: Saved?
            try WalletHandoff(root: root).withOwnership {
                let data = try Data(contentsOf: file)
                guard let request = try? JSONDecoder().decode(Request.self, from: data),
                      (0..<600).contains(now.timeIntervalSince(request.created)),
                      let invoice = try? SharedPaymentRequest(request.invoice, network: network, now: now) else {
                    try FileManager.default.removeItem(at: file)
                    return
                }
                result = Saved(invoice: invoice, data: data)
            }
            return result
        }

        /// Send can finish importing after a newer share replaced the request.
        func acknowledge(_ saved: Saved) {
            try? WalletHandoff(root: root).withOwnership {
                guard try Data(contentsOf: file) == saved.data else { return }
                try FileManager.default.removeItem(at: file)
            }
        }

        func discard() throws {
            try WalletHandoff(root: root).withOwnership {
                if FileManager.default.fileExists(atPath: file.path) { try FileManager.default.removeItem(at: file) }
            }
        }
    #endif
}
