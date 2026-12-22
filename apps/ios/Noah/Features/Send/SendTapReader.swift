import CoreNFC

/// Reads a payment request from a phone or tag through Apple's scan sheet (send-receive.md, "Tap to pay: paying").
/// Core NFC calls its delegate on one serial queue, which alone touches `continuation` once the session begins.
final class SendTapReader: NSObject, NFCNDEFReaderSessionDelegate, @unchecked Sendable {
    /// False on iPads and simulators.
    static var available: Bool { NFCNDEFReaderSession.readingAvailable }

    private let retry: String
    private var continuation: CheckedContinuation<String?, any Error>?

    private init(retry: String) { self.retry = retry }

    /// The request, or nil when the user cancels or the sheet's minute runs out. `retry` shows on the sheet for a tag without one.
    static func read(prompt: String, retry: String) async throws -> String? {
        let reader = SendTapReader(retry: retry)
        // The session keeps only a weak reference to its delegate.
        defer { withExtendedLifetime(reader) {} }
        return try await withCheckedThrowingContinuation { continuation in
            reader.continuation = continuation
            let session = NFCNDEFReaderSession(delegate: reader, queue: nil, invalidateAfterFirstRead: false)
            session.alertMessage = prompt
            session.begin()
        }
    }

    func readerSession(_ session: NFCNDEFReaderSession, didDetectNDEFs messages: [NFCNDEFMessage]) {
        guard let request = Self.request(in: messages.flatMap(\.records)) else {
            session.alertMessage = retry
            return
        }
        finish(.success(request))
        session.invalidate()
    }

    func readerSession(_: NFCNDEFReaderSession, didInvalidateWithError error: any Error) {
        switch (error as? NFCReaderError)?.code {
        case .readerSessionInvalidationErrorUserCanceled, .readerSessionInvalidationErrorSessionTimeout: finish(.success(nil))
        default: finish(.failure(error))
        }
    }

    private func finish(_ result: Result<String?, any Error>) {
        continuation?.resume(with: result)
        continuation = nil
    }

    /// The first record that is a payment request: a link Noah opens, or text that is one. Send parses it as it parses a scan.
    static func request(in records: [NFCNDEFPayload]) -> String? {
        records.lazy.compactMap { record in
            if let url = record.wellKnownTypeURIPayload() { return PaymentLinkRoute.destination(for: url.absoluteString) }
            guard let text = record.wellKnownTypeTextPayload().0?.trimmingCharacters(in: .whitespacesAndNewlines) else { return nil }
            if let link = PaymentLinkRoute.destination(for: text) { return link }
            // Another network's request goes to Send too, which says so.
            let parsed = SendDestination.parse(text, network: "mainnet")
            return parsed.destinationType != nil || parsed.error?.isWrongNetwork == true ? text : nil
        }.first
    }
}
