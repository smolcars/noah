import Foundation
@testable import Noah
import Testing

private struct PushJobDurationCase: Decodable { let ms: Int64; let expected: String }
private struct PushJobSummaryExpected: Decodable { let total, succeeded, failed, incomplete, reportFailed: Int }
private struct PushJobSummarySection: Decodable {
    let records: [PushJobRecord]
    let expected: PushJobSummaryExpected
    let filters: [String: [String]]
}
private struct PushJobExpectedHour: Decodable { let hourStartMs: Int64; let ids: [String] }
private struct PushJobTimelineSection: Decodable {
    let nowMs: Int64
    let records: [PushJobRecord]
    let expectedUtcHours: [PushJobExpectedHour]
}
private struct PushJobFixtureFile: Decodable {
    let durations: [PushJobDurationCase]
    let summary: PushJobSummarySection
    let timeline: PushJobTimelineSection
}

struct PushJobHistoryTests {
    private struct SampleError: Error {}

    @Test func sharedFixtureRulesMatchAndroid() throws {
        let fixture = try Fixtures.decode("push-job-history", as: PushJobFixtureFile.self)

        for item in fixture.durations {
            #expect(PushJobReport.formatDuration(ms: item.ms) == item.expected)
        }

        let summary = PushJobReport.summary(of: fixture.summary.records)
        #expect(summary == PushJobReport.Summary(
            total: fixture.summary.expected.total,
            succeeded: fixture.summary.expected.succeeded,
            failed: fixture.summary.expected.failed,
            incomplete: fixture.summary.expected.incomplete,
            reportFailed: fixture.summary.expected.reportFailed))

        for filter in PushJobReport.Filter.allCases {
            let actual = PushJobReport.filter(fixture.summary.records, by: filter).map(\.id)
            #expect(actual == fixture.summary.filters[filter.rawValue])
        }

        let hours = PushJobReport.timelineHours(of: fixture.timeline.records, nowMs: fixture.timeline.nowMs)
        #expect(hours.count == fixture.timeline.expectedUtcHours.count)
        for (actual, expected) in zip(hours, fixture.timeline.expectedUtcHours) {
            #expect(actual.hourStartMs == expected.hourStartMs)
            #expect(actual.records.map(\.id) == expected.ids)
        }
    }

    @Test func historyPersistsPrunesAndMarksTimeouts() throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: "push-history-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let history = PushJobHistory(url: folder.appending(path: "push-job-history.json"))

        for index in 0..<(PushJobHistory.maxRecords + 15) {
            let id = history.recordStarted(jobType: .maintenance, transport: .apns, id: "id-\(index)", atMs: Int64(1_000 + index))
            history.recordFinished(id: id, status: .succeeded, atMs: Int64(2_000 + index))
        }
        let loaded = history.records()
        #expect(loaded.count == PushJobHistory.maxRecords)
        #expect(loaded.first?.id == "id-\(PushJobHistory.maxRecords + 14)")
        #expect(loaded.last?.id == "id-15")

        let stuck = history.recordStarted(jobType: .backupTrigger, transport: .apns, id: "stuck", atMs: 10_000)
        history.markTimedOutIfInProgress(id: stuck, atMs: 35_000)
        let latest = try #require(history.records().first)
        #expect(latest.id == "stuck")
        #expect(latest.status == .timedOut)
        #expect(latest.serverReport == .skipped)
        #expect(latest.durationMs == 25_000)

        let exported = try history.exportJSON(appVersion: "1.1.1", exportedAtMs: 40_000)
        let decoded = try JSONDecoder().decode(PushJobHistory.ExportPayload.self, from: exported)
        #expect(decoded.platform == "ios")
        #expect(decoded.records.first?.id == "stuck")

        history.clear()
        #expect(history.records().isEmpty)
    }

    @Test func pushJobsRecordsSuccessReportFailureAndErrors() async throws {
        let folder = FileManager.default.temporaryDirectory.appending(path: "push-jobs-rec-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: folder) }
        let history = PushJobHistory(url: folder.appending(path: "push-job-history.json"))

        // 1. Maintenance succeeds locally, but server status report fails.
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

        // 2. Heartbeat failure is recorded as failed without throwing.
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
