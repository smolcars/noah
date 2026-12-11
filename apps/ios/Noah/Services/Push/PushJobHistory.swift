import Foundation

/// Silent push job kinds handled by `PushJobs`.
enum PushJobType: String, Codable, CaseIterable, Sendable {
    case maintenance
    case backupTrigger = "backup_trigger"
    case heartbeat
    case lightningInvoiceRequest = "lightning_invoice_request"
    case lightningClaimRequest = "lightning_claim_request"
    case recurringPaymentDue = "recurring_payment_due"
    case lightningSendFinished = "lightning_send_finished"

    init(_ notification: Components.Schemas.NotificationData) {
        switch notification {
        case .maintenance: self = .maintenance
        case .backupTrigger: self = .backupTrigger
        case .heartbeat: self = .heartbeat
        case .lightningInvoiceRequest: self = .lightningInvoiceRequest
        case .lightningClaimRequest: self = .lightningClaimRequest
        case .recurringPaymentDue: self = .recurringPaymentDue
        case .lightningSendFinished: self = .lightningSendFinished
        }
    }

    var expectsServerReport: Bool {
        switch self {
        case .maintenance, .backupTrigger, .heartbeat: true
        default: false
        }
    }

    var title: String {
        switch self {
        case .maintenance: "Maintenance"
        case .backupTrigger: "Backup"
        case .heartbeat: "Heartbeat"
        case .lightningInvoiceRequest: "Lightning invoice"
        case .lightningClaimRequest: "Lightning claim"
        case .recurringPaymentDue: "Recurring payment"
        case .lightningSendFinished: "Lightning send"
        }
    }

    var shortTitle: String {
        switch self {
        case .maintenance: "Maint"
        case .backupTrigger: "Backup"
        case .heartbeat: "Heart"
        case .lightningInvoiceRequest: "Invoice"
        case .lightningClaimRequest: "Claim"
        case .recurringPaymentDue: "Recur"
        case .lightningSendFinished: "Send"
        }
    }
}

enum PushJobTransport: String, Codable, Sendable {
    case apns
    case fcm
    case unifiedPush = "unified_push"

    var label: String {
        switch self {
        case .apns: "APNs"
        case .fcm: "FCM"
        case .unifiedPush: "UnifiedPush"
        }
    }
}

enum PushJobStatus: String, Codable, Sendable {
    case queued
    case inProgress = "in_progress"
    case succeeded
    case failed
    case timedOut = "timed_out"

    var title: String {
        switch self {
        case .queued: "Queued"
        case .inProgress: "In progress"
        case .succeeded: "Succeeded"
        case .failed: "Failed"
        case .timedOut: "Timed out"
        }
    }
}

enum PushJobServerReport: String, Codable, Sendable {
    case reported
    case failed
    case skipped

    var title: String {
        switch self {
        case .reported: "Delivered"
        case .failed: "Failed"
        case .skipped: "Skipped"
        }
    }
}

/// One locally observed push notification job, stored without secrets, correlation k1s or payment hashes.
struct PushJobRecord: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let jobType: PushJobType
    let transport: PushJobTransport
    let receivedAtMs: Int64
    var startedAtMs: Int64?
    var finishedAtMs: Int64?
    var status: PushJobStatus
    var serverReport: PushJobServerReport?
    var errorMessage: String?

    var durationMs: Int64? {
        guard let finishedAtMs else { return nil }
        return max(0, finishedAtMs - (startedAtMs ?? receivedAtMs))
    }

    var queueDelayMs: Int64? {
        guard let startedAtMs else { return nil }
        let delay = startedAtMs - receivedAtMs
        return delay > 0 ? delay : nil
    }
}

/// Pure formatting, filtering, summary and hourly timeline rules shared with Android (`apps/fixtures/push-job-history.json`).
enum PushJobReport {
    static let hourMs: Int64 = 3_600_000
    static let defaultMaxTimelineHours = 336

    enum Filter: String, CaseIterable, Identifiable, Sendable {
        case all, maintenance, backup, heartbeat, lightning, recurring

        var id: Self { self }

        var title: String {
            switch self {
            case .all: "All"
            case .maintenance: "Maintenance"
            case .backup: "Backup"
            case .heartbeat: "Heartbeat"
            case .lightning: "Lightning"
            case .recurring: "Recurring"
            }
        }

        func matches(_ jobType: PushJobType) -> Bool {
            switch self {
            case .all: true
            case .maintenance: jobType == .maintenance
            case .backup: jobType == .backupTrigger
            case .heartbeat: jobType == .heartbeat
            case .lightning:
                jobType == .lightningInvoiceRequest || jobType == .lightningClaimRequest || jobType == .lightningSendFinished
            case .recurring: jobType == .recurringPaymentDue
            }
        }
    }

    struct Summary: Equatable, Sendable {
        let total: Int
        let succeeded: Int
        let failed: Int
        let incomplete: Int
        let reportFailed: Int
    }

    struct TimelineHour: Identifiable, Equatable, Sendable {
        let hourStartMs: Int64
        let records: [PushJobRecord]
        var id: Int64 { hourStartMs }
    }

    static func formatDuration(ms: Int64) -> String {
        let clamped = max(0, ms)
        if clamped < 1_000 { return "\(clamped)ms" }
        let tenths = (clamped + 50) / 100
        if tenths < 600 {
            return "\(tenths / 10).\(tenths % 10)s"
        }
        let totalSeconds = (clamped + 500) / 1_000
        return "\(totalSeconds / 60)m \(totalSeconds % 60)s"
    }

    static func filter(_ records: [PushJobRecord], by filter: Filter) -> [PushJobRecord] {
        records.filter { filter.matches($0.jobType) }
    }

    static func summary(of records: [PushJobRecord]) -> Summary {
        var succeeded = 0
        var failed = 0
        var incomplete = 0
        var reportFailed = 0
        for record in records {
            switch record.status {
            case .succeeded: succeeded += 1
            case .failed: failed += 1
            case .timedOut, .inProgress, .queued: incomplete += 1
            }
            if record.serverReport == .failed { reportFailed += 1 }
        }
        return Summary(total: records.count, succeeded: succeeded, failed: failed, incomplete: incomplete, reportFailed: reportFailed)
    }

    /// Hourly buckets from the earliest record's hour up to `max(latestRecord, nowMs)`'s hour, newest first.
    static func timelineHours(of records: [PushJobRecord], nowMs: Int64, maxHours: Int = defaultMaxTimelineHours) -> [TimelineHour] {
        guard !records.isEmpty, maxHours > 0 else { return [] }
        var earliest = Int64.max
        var latest = nowMs
        var byHour: [Int64: [PushJobRecord]] = [:]
        for record in records {
            let bucket = floorToHour(record.receivedAtMs)
            earliest = min(earliest, bucket)
            latest = max(latest, bucket)
            byHour[bucket, default: []].append(record)
        }
        let endHour = floorToHour(latest)
        let clampedStart = max(earliest, endHour - Int64(maxHours - 1) * hourMs)
        var hours: [TimelineHour] = []
        var cursor = endHour
        while cursor >= clampedStart {
            let bucketRecords = (byHour[cursor] ?? []).sorted { $0.receivedAtMs < $1.receivedAtMs }
            hours.append(TimelineHour(hourStartMs: cursor, records: bucketRecords))
            cursor -= hourMs
        }
        return hours
    }

    private static func floorToHour(_ ms: Int64) -> Int64 {
        let remainder = ms % hourMs
        if remainder >= 0 { return ms - remainder }
        return ms - (remainder + hourMs)
    }
}

/// Bounded local history of received silent push jobs, persisted atomically so crashes and OS kills still leave a trace.
final class PushJobHistory: Sendable {
    static let maxRecords = 200
    static let shared = PushJobHistory(url: .applicationSupportDirectory.appending(path: "push-job-history.json"))

    struct ExportPayload: Codable, Sendable {
        let platform: String
        let appVersion: String
        let exportedAtMs: Int64
        let records: [PushJobRecord]
    }

    private let url: URL
    private let lock = NSLock()

    init(url: URL) { self.url = url }

    static func nowMs(_ date: Date = Date()) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1_000).rounded())
    }

    @discardableResult
    func recordStarted(jobType: PushJobType, transport: PushJobTransport = .apns,
                       id: String = UUID().uuidString, atMs: Int64 = PushJobHistory.nowMs()) -> String {
        lock.withLock {
            var stored = loadUnsafe()
            if let index = stored.firstIndex(where: { $0.id == id }) {
                stored[index].startedAtMs = stored[index].startedAtMs ?? atMs
                if stored[index].status == .queued { stored[index].status = .inProgress }
            } else {
                let record = PushJobRecord(
                    id: id,
                    jobType: jobType,
                    transport: transport,
                    receivedAtMs: atMs,
                    startedAtMs: atMs,
                    finishedAtMs: nil,
                    status: .inProgress,
                    serverReport: nil,
                    errorMessage: nil)
                stored.append(record)
                if stored.count > Self.maxRecords {
                    stored = Array(stored.suffix(Self.maxRecords))
                }
            }
            saveUnsafe(stored)
            return id
        }
    }

    func recordServerReport(id: String, report: PushJobServerReport, errorMessage: String? = nil) {
        lock.withLock {
            var stored = loadUnsafe()
            guard let index = stored.firstIndex(where: { $0.id == id }) else { return }
            stored[index].serverReport = report
            if let errorMessage, stored[index].errorMessage == nil {
                stored[index].errorMessage = LogFile.redact(errorMessage)
            }
            saveUnsafe(stored)
        }
    }

    func recordFinished(id: String, status: PushJobStatus, errorMessage: String? = nil, atMs: Int64 = PushJobHistory.nowMs()) {
        lock.withLock {
            var stored = loadUnsafe()
            guard let index = stored.firstIndex(where: { $0.id == id }) else { return }
            stored[index].status = status
            stored[index].finishedAtMs = atMs
            if let errorMessage {
                stored[index].errorMessage = LogFile.redact(errorMessage)
            }
            if status == .timedOut, stored[index].jobType.expectsServerReport, stored[index].serverReport == nil {
                stored[index].serverReport = .skipped
            }
            saveUnsafe(stored)
        }
    }

    func markSucceededIfInProgress(id: String, atMs: Int64 = PushJobHistory.nowMs()) {
        lock.withLock {
            var stored = loadUnsafe()
            guard let index = stored.firstIndex(where: { $0.id == id }),
                  stored[index].status == .inProgress || stored[index].status == .queued
            else { return }
            stored[index].status = .succeeded
            stored[index].finishedAtMs = atMs
            saveUnsafe(stored)
        }
    }

    func markTimedOutIfInProgress(id: String, atMs: Int64 = PushJobHistory.nowMs()) {
        lock.withLock {
            var stored = loadUnsafe()
            guard let index = stored.firstIndex(where: { $0.id == id }),
                  stored[index].status == .inProgress || stored[index].status == .queued
            else { return }
            stored[index].status = .timedOut
            stored[index].finishedAtMs = atMs
            if stored[index].jobType.expectsServerReport, stored[index].serverReport == nil {
                stored[index].serverReport = .skipped
            }
            saveUnsafe(stored)
        }
    }

    /// Recorded jobs, newest first.
    func records() -> [PushJobRecord] {
        lock.withLock {
            loadUnsafe().reversed()
        }
    }

    func exportJSON(appVersion: String, exportedAtMs: Int64 = PushJobHistory.nowMs()) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(ExportPayload(
            platform: "ios",
            appVersion: appVersion,
            exportedAtMs: exportedAtMs,
            records: records()))
    }

    func clear() {
        lock.withLock { try? FileManager.default.removeItem(at: url) }
    }

    private func loadUnsafe() -> [PushJobRecord] {
        (try? Data(contentsOf: url)).flatMap { try? JSONDecoder().decode([PushJobRecord].self, from: $0) } ?? []
    }

    private func saveUnsafe(_ records: [PushJobRecord]) {
        guard let data = try? JSONEncoder().encode(records) else { return }
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
