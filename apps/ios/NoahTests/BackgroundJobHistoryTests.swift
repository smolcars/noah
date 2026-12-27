import Foundation
@testable import Noah
import Testing

private struct BackgroundJobDurationCase: Decodable { let ms: Int64; let expected: String }
private struct BackgroundJobSummaryExpected: Decodable { let total, succeeded, failed, incomplete, reportFailed: Int }
private struct BackgroundJobSummarySection: Decodable {
    let records: [BackgroundJobRecord]
    let expected: BackgroundJobSummaryExpected
    let filters: [String: [String]]
}
private struct BackgroundJobExpectedHour: Decodable { let hourStartMs: Int64; let ids: [String] }
private struct BackgroundJobTimelineSection: Decodable {
    let nowMs: Int64
    let records: [BackgroundJobRecord]
    let expectedUtcHours: [BackgroundJobExpectedHour]
}
private struct BackgroundJobStalenessExpected: Decodable { let scheduledStale, remotePushStale: Bool }
private struct BackgroundJobStalenessCase: Decodable {
    let name: String
    let nowMs: Int64
    let records: [BackgroundJobRecord]
    let expected: BackgroundJobStalenessExpected
}
private struct BackgroundJobFixtureFile: Decodable {
    let durations: [BackgroundJobDurationCase]
    let summary: BackgroundJobSummarySection
    let timeline: BackgroundJobTimelineSection
    let staleness: [BackgroundJobStalenessCase]
}

struct BackgroundJobHistoryTests {
    private struct SampleError: Error {}

    @Test func sharedFixtureRulesMatchAndroid() throws {
        let fixture = try Fixtures.decode("background-job-history", as: BackgroundJobFixtureFile.self)

        for item in fixture.durations {
            #expect(BackgroundJobReport.formatDuration(ms: item.ms) == item.expected)
        }

        let summary = BackgroundJobReport.summary(of: fixture.summary.records)
        #expect(summary == BackgroundJobReport.Summary(
            total: fixture.summary.expected.total,
            succeeded: fixture.summary.expected.succeeded,
            failed: fixture.summary.expected.failed,
            incomplete: fixture.summary.expected.incomplete,
            reportFailed: fixture.summary.expected.reportFailed))

        for filter in BackgroundJobReport.Filter.allCases {
            let actual = BackgroundJobReport.filter(fixture.summary.records, by: filter).map(\.id)
            #expect(actual == fixture.summary.filters[filter.rawValue])
        }

        let hours = BackgroundJobReport.timelineHours(of: fixture.timeline.records, nowMs: fixture.timeline.nowMs)
        #expect(hours.count == fixture.timeline.expectedUtcHours.count)
        for (actual, expected) in zip(hours, fixture.timeline.expectedUtcHours) {
            #expect(actual.hourStartMs == expected.hourStartMs)
            #expect(actual.records.map(\.id) == expected.ids)
        }

        for item in fixture.staleness {
            let actual = BackgroundJobReport.staleness(of: item.records, nowMs: item.nowMs)
            #expect(actual == BackgroundJobReport.Staleness(
                scheduledStale: item.expected.scheduledStale,
                remotePushStale: item.expected.remotePushStale))
        }
    }

    @Test func historyPersistsPrunesAndMarksTimeouts() throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: "bg-history-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let history = BackgroundJobHistory(url: folder.appending(path: "background-job-history.json"))

        for index in 0..<(BackgroundJobHistory.maxRecords + 15) {
            let id = history.recordStarted(jobType: .maintenance, trigger: .apns, id: "id-\(index)", atMs: Int64(1_000 + index))
            history.recordFinished(id: id, status: .succeeded, atMs: Int64(2_000 + index))
        }
        let loaded = history.records()
        #expect(loaded.count == BackgroundJobHistory.maxRecords)
        #expect(loaded.first?.id == "id-\(BackgroundJobHistory.maxRecords + 14)")
        #expect(loaded.last?.id == "id-15")

        let stuck = history.recordStarted(jobType: .backupTrigger, trigger: .apns, launchMode: .headless, id: "stuck", atMs: 10_000)
        history.markTimedOutIfInProgress(id: stuck, atMs: 35_000)
        let latest = try #require(history.records().first)
        #expect(latest.id == "stuck")
        #expect(latest.status == .timedOut)
        #expect(latest.serverReport == .skipped)
        #expect(latest.durationMs == 25_000)
        #expect(latest.launchMode == .headless)

        let exported = try history.exportJSON(appVersion: "1.1.1", exportedAtMs: 40_000)
        let decoded = try JSONDecoder().decode(BackgroundJobHistory.ExportPayload.self, from: exported)
        #expect(decoded.platform == "ios")
        #expect(decoded.records.first?.id == "stuck")
        #expect(decoded.records.first?.launchMode == .headless)

        history.clear()
        #expect(history.records().isEmpty)
    }

    @Test func pushJobsRecordsSuccessReportFailureAndErrors() async throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: "bg-jobs-rec-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let history = BackgroundJobHistory(url: folder.appending(path: "background-job-history.json"))

        let reportFailsJobs = PushJobs(
            dependencies: .init(
                ensureWalletOpen: {},
                maintenance: {},
                createInvoice: { _ in "lnbc1" },
                submitInvoice: { _, _ in },
                claimLightning: {},
                backup: {},
                reportJob: { _, _, _ in throw SampleError() },
                heartbeat: { _ in },
                announceReceived: { _, _, _ in },
                refreshWidget: {}),
            history: history)
        let maintenance = try JSONDecoder().decode(
            PushPayload.NotificationData.self,
            from: Data(#"{"notification_type":"maintenance","notification_k1":"k1"}"#.utf8))
        try await reportFailsJobs.handle(maintenance)
        let first = try #require(history.records().first)
        #expect(first.jobType == .maintenance)
        #expect(first.status == .succeeded)
        #expect(first.serverReport == .failed)
        #expect(first.errorMessage == "SampleError")

        let heartbeatFailsJobs = PushJobs(
            dependencies: .init(
                ensureWalletOpen: {},
                maintenance: {},
                createInvoice: { _ in "lnbc1" },
                submitInvoice: { _, _ in },
                claimLightning: {},
                backup: {},
                reportJob: { _, _, _ in },
                heartbeat: { _ in throw SampleError() },
                announceReceived: { _, _, _ in },
                refreshWidget: {}),
            history: history)
        let heartbeat = try JSONDecoder().decode(
            PushPayload.NotificationData.self,
            from: Data(#"{"notification_type":"heartbeat","notification_id":"h1"}"#.utf8))
        try await heartbeatFailsJobs.handle(heartbeat)
        let second = try #require(history.records().first)
        #expect(second.jobType == .heartbeat)
        #expect(second.status == .failed)
        #expect(second.serverReport == .failed)
        #expect(second.errorMessage == "SampleError")
    }
}
