import CoreImage
import Foundation
import ImageIO
import Vision

/// A share can only pay one fixed, whole-satoshi Lightning invoice. The full Send flow
/// handles requests that require a choice of destination, amount or payment method.
struct SharedInvoice: Sendable {
    let payment: SendPayment
    let hash: String
    let expires: Date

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

    init(_ input: String, network: String = AppVariant.current.rawValue, now: Date = Date()) throws {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard text.utf8.count <= 8192 else { throw Failure.unsupported }
        let parsed = SendDestination.parse(text, network: network)
        guard parsed.error == nil else { throw Failure.unsupported }
        let bolt: String
        switch parsed.destinationType {
        case "lightning":
            bolt = SendDestination.cleaned(text)
        case "bip321":
            guard let value = parsed.bip321?["lightningInvoice"],
                  let fields = URLComponents(string: text)?.queryItems,
                  !fields.contains(where: { $0.name.lowercased() == "req-ark" }),
                  parsed.amount != nil || !fields.contains(where: { ["amount", "req-amount"].contains($0.name.lowercased()) }),
                  fields.count(where: { $0.name.lowercased() == "lightning" }) == 1 else { throw Failure.unsupported }
            bolt = SendDestination.cleaned(value)
        default: throw Failure.unsupported
        }
        guard let invoice = PaymentEncoding.invoice(bolt), let hash = invoice.hash,
              let amount = invoice.sats, amount > 0, amount <= 2100000000000000,
              parsed.amount == nil || parsed.amount == amount,
              let sats = UInt64(amount.description), Decimal(sats) == amount else { throw Failure.unsupported }
        guard invoice.expires > now else { throw Failure.expired }
        payment = SendPayment(destination: bolt.lowercased(), method: "lightning", amount: sats)
        self.hash = hash
        expires = invoice.expires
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
/// Keep just the validated invoice until the user opens Noah, never a payment approval.
struct PendingSharedInvoice {
    let root: URL
    private var file: URL { root.appending(path: ".noah-share-invoice") }
    private struct Request: Codable {
        let invoice: String
        let created: Date
    }

    func save(_ invoice: SharedInvoice, now: Date = Date()) throws {
        let handle = try WalletHandoff(root: root).lock()
        defer { try? handle.close() }
        #if NOAH_SHARE
            // Wallet deletion clears both the seed and any saved invoice. Don't recreate it after deletion.
            guard KeychainPassword.mnemonic(for: .current).exists else { throw SharedInvoice.Failure.unavailable }
        #endif
        let location = WalletDataLocation(variant: .current, documentsDirectory: root)
        guard !FileManager.default.fileExists(atPath: location.directory.path), !location.restorePending,
              !FileManager.default.fileExists(atPath: location.deletionMarker.path),
              !FileManager.default.fileExists(atPath: location.deletionDirectory.path) else { throw SharedInvoice.Failure.unavailable }
        guard invoice.expires > now else { throw SharedInvoice.Failure.expired }
        let request = Request(invoice: invoice.payment.destination, created: now)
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
            let invoice: SharedInvoice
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
                      let invoice = try? SharedInvoice(request.invoice, network: network, now: now) else {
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
