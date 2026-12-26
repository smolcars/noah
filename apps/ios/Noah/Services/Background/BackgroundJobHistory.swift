import Foundation

/// Background job kinds handled by `PushJobs` and scheduled background workers.
enum BackgroundJobType: String, Codable, CaseIterable, Sendable {
    case maintenance
    case backupTrigger = "backup_trigger"
    case heartbeat
    case lightningInvoiceRequest = "lightning_invoice_request"
    case lightningClaimRequest = "lightning_claim_request"
    case recurringPaymentDue = "recurring_payment_due"
    case lightningSendFinished = "lightning_send_finished"
    case periodicRefresh = "periodic_refresh"
    case periodicMaintenance = "periodic_maintenance"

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
}

enum BackgroundJobTrigger: String, Codable, Sendable {
    case apns
    case fcm
    case unifiedPush = "unified_push"
    case scheduled

    var label: String {
        switch self {
        case .apns: "APNs"
        case .fcm: "FCM"
        case .unifiedPush: "UnifiedPush"
        case .scheduled: "Scheduled"
        }
    }
}

enum BackgroundJobStatus: String, Codable, Sendable {
    case queued
    case inProgress = "in_progress"
    case succeeded
    case failed
    case timedOut = "timed_out"
}

enum BackgroundJobServerReport: String, Codable, Sendable {
    case reported
    case failed
    case skipped
}

enum BackgroundJobLaunchMode: String, Codable, Sendable {
    case foreground
    case minimized
    case headless
}

/// One locally observed background job, stored without secrets, correlation k1s or payment hashes.
struct BackgroundJobRecord: Codable, Equatable, Identifiable, Sendable {
    let id: String
    let jobType: BackgroundJobType
    let trigger: BackgroundJobTrigger
    let receivedAtMs: Int64
    var startedAtMs: Int64?
    var finishedAtMs: Int64?
    var status: BackgroundJobStatus
    var serverReport: BackgroundJobServerReport?
    var errorMessage: String?
    var launchMode: BackgroundJobLaunchMode?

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

/// Pure formatting, filtering, summary and hourly timeline rules shared with Android (`apps/fixtures/background-job-history.json`).
enum BackgroundJobReport {
    static let hourMs: Int64 = 3_600_000
    static let staleThresholdMs: Int64 = 48 * hourMs
    static let defaultMaxTimelineHours = 336

    enum Filter: String, CaseIterable, Identifiable, Sendable {
        case all, remotePush, scheduled, maintenance, backup, heartbeat, lightning, recurring

        var id: Self { self }

        func matches(_ record: BackgroundJobRecord) -> Bool {
            switch self {
            case .all: true
            case .remotePush:
                record.trigger != .scheduled
            case .scheduled:
                record.trigger == .scheduled
            case .maintenance:
                record.jobType == .maintenance || record.jobType == .periodicMaintenance
            case .backup:
                record.jobType == .backupTrigger
            case .heartbeat:
                record.jobType == .heartbeat
            case .lightning:
                record.jobType == .lightningInvoiceRequest ||
                    record.jobType == .lightningClaimRequest ||
                    record.jobType == .lightningSendFinished
            case .recurring:
                record.jobType == .recurringPaymentDue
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

    struct Staleness: Equatable, Sendable {
        let scheduledStale: Bool
        let remotePushStale: Bool
    }

    struct TimelineHour: Identifiable, Equatable, Sendable {
        let hourStartMs: Int64
        let records: [BackgroundJobRecord]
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

    static func filter(_ records: [BackgroundJobRecord], by filter: Filter) -> [BackgroundJobRecord] {
        records.filter { filter.matches($0) }
    }

    static func summary(of records: [BackgroundJobRecord]) -> Summary {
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

    /// Flags when scheduled jobs or remote pushes haven't been observed for at least `thresholdMs` (default 48 h).
    static func staleness(of records: [BackgroundJobRecord], nowMs: Int64, thresholdMs: Int64 = staleThresholdMs) -> Staleness {
        guard !records.isEmpty else { return Staleness(scheduledStale: false, remotePushStale: false) }
        var earliest = Int64.max
        var lastScheduled: Int64?
        var lastPush: Int64?
        for record in records {
            earliest = min(earliest, record.receivedAtMs)
            if record.trigger == .scheduled {
                lastScheduled = max(lastScheduled ?? Int64.min, record.receivedAtMs)
            } else {
                lastPush = max(lastPush ?? Int64.min, record.receivedAtMs)
            }
        }
        let scheduledStale = (nowMs - (lastScheduled ?? earliest)) >= thresholdMs
        let remotePushStale = (nowMs - (lastPush ?? earliest)) >= thresholdMs
        return Staleness(scheduledStale: scheduledStale, remotePushStale: remotePushStale)
    }

    /// Hourly buckets from the earliest record's hour up to `max(latestRecord, nowMs)`'s hour, newest first.
    static func timelineHours(of records: [BackgroundJobRecord], nowMs: Int64, maxHours: Int = defaultMaxTimelineHours) -> [TimelineHour] {
        guard !records.isEmpty, maxHours > 0 else { return [] }
        var earliest = Int64.max
        var latest = nowMs
        var byHour: [Int64: [BackgroundJobRecord]] = [:]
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

/// Bounded local history of background jobs (silent pushes and scheduled tasks), persisted atomically.
final class BackgroundJobHistory: Sendable {
    static let maxRecords = 200
    static let shared = BackgroundJobHistory(url: .applicationSupportDirectory.appending(path: "background-job-history.json"))

    struct ExportPayload: Codable, Sendable {
        let platform: String
        let appVersion: String
        let exportedAtMs: Int64
        let records: [BackgroundJobRecord]
    }

    private let url: URL
    private let lock = NSLock()

    init(url: URL) { self.url = url }

    static func nowMs(_ date: Date = Date()) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1_000).rounded())
    }

    @discardableResult
    func recordStarted(jobType: BackgroundJobType, trigger: BackgroundJobTrigger = .apns,
                       launchMode: BackgroundJobLaunchMode? = nil,
                       id: String = UUID().uuidString, atMs: Int64 = BackgroundJobHistory.nowMs()) -> String {
        lock.withLock {
            var stored = loadUnsafe()
            if let index = stored.firstIndex(where: { $0.id == id }) {
                stored[index].startedAtMs = stored[index].startedAtMs ?? atMs
                if let launchMode { stored[index].launchMode = launchMode }
                if stored[index].status == .queued { stored[index].status = .inProgress }
            } else {
                let record = BackgroundJobRecord(
                    id: id,
                    jobType: jobType,
                    trigger: trigger,
                    receivedAtMs: atMs,
                    startedAtMs: atMs,
                    finishedAtMs: nil,
                    status: .inProgress,
                    serverReport: nil,
                    errorMessage: nil,
                    launchMode: launchMode)
                stored.append(record)
                if stored.count > Self.maxRecords {
                    stored = Array(stored.suffix(Self.maxRecords))
                }
            }
            saveUnsafe(stored)
            return id
        }
    }

    func recordServerReport(id: String, report: BackgroundJobServerReport, errorMessage: String? = nil) {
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

    func recordFinished(id: String, status: BackgroundJobStatus, errorMessage: String? = nil, atMs: Int64 = BackgroundJobHistory.nowMs()) {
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

    func markSucceededIfInProgress(id: String, atMs: Int64 = BackgroundJobHistory.nowMs()) {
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

    func markTimedOutIfInProgress(id: String, atMs: Int64 = BackgroundJobHistory.nowMs()) {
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
    func records() -> [BackgroundJobRecord] {
        lock.withLock {
            loadUnsafe().reversed()
        }
    }

    func exportJSON(appVersion: String, exportedAtMs: Int64 = BackgroundJobHistory.nowMs()) throws -> Data {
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

    private func loadUnsafe() -> [BackgroundJobRecord] {
        (try? Data(contentsOf: url)).flatMap { try? JSONDecoder().decode([BackgroundJobRecord].self, from: $0) } ?? []
    }

    private func saveUnsafe(_ records: [BackgroundJobRecord]) {
        guard let data = try? JSONEncoder().encode(records) else { return }
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
