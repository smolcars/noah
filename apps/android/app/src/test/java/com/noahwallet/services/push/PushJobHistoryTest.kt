package com.noahwallet.services.push

import com.noahwallet.api.generated.models.NotificationDataBackupTrigger
import com.noahwallet.api.generated.models.NotificationDataHeartbeat
import com.noahwallet.api.generated.models.NotificationDataMaintenance
import com.noahwallet.fixtures.SharedFixtures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PushJobHistoryTest {
    @Serializable
    private data class DurationCase(val ms: Long, val expected: String)

    @Serializable
    private data class SummaryExpected(val total: Int, val succeeded: Int, val failed: Int, val incomplete: Int, val reportFailed: Int)

    @Serializable
    private data class SummarySection(
        val records: List<PushJobRecord>,
        val expected: SummaryExpected,
        val filters: Map<String, List<String>>,
    )

    @Serializable
    private data class ExpectedHour(val hourStartMs: Long, val ids: List<String>)

    @Serializable
    private data class TimelineSection(
        val nowMs: Long,
        val records: List<PushJobRecord>,
        val expectedUtcHours: List<ExpectedHour>,
    )

    @Serializable
    private data class FixtureFile(
        val durations: List<DurationCase>,
        val summary: SummarySection,
        val timeline: TimelineSection,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Test fun sharedFixtureRulesMatchIos() {
        val fixture = json.decodeFromString(FixtureFile.serializer(), SharedFixtures.document("push-job-history").toString())

        fixture.durations.forEach { item ->
            assertEquals(item.expected, PushJobReport.formatDuration(item.ms))
        }

        val summary = PushJobReport.summary(fixture.summary.records)
        assertEquals(
            PushJobReport.Summary(
                total = fixture.summary.expected.total,
                succeeded = fixture.summary.expected.succeeded,
                failed = fixture.summary.expected.failed,
                incomplete = fixture.summary.expected.incomplete,
                reportFailed = fixture.summary.expected.reportFailed,
            ),
            summary,
        )

        PushJobReport.Filter.entries.forEach { filter ->
            val actual = PushJobReport.filter(fixture.summary.records, filter).map { it.id }
            assertEquals(fixture.summary.filters[filter.name], actual)
        }

        val hours = PushJobReport.timelineHours(fixture.timeline.records, fixture.timeline.nowMs)
        assertEquals(fixture.timeline.expectedUtcHours.size, hours.size)
        hours.zip(fixture.timeline.expectedUtcHours).forEach { (actual, expected) ->
            assertEquals(expected.hourStartMs, actual.hourStartMs)
            assertEquals(expected.ids, actual.records.map { it.id })
        }
    }

    @Test fun historyTracksQueueDelayDeduplicatesWorkKeysAndPrunes() {
        val folder = kotlin.io.path.createTempDirectory("push-history-").toFile()
        try {
            val history = PushJobHistory(File(folder, "push-job-history.json"))
            val firstId = history.recordQueued(PushJobType.maintenance, PushJobTransport.fcm, workKey = "push-a", id = "q1", atMs = 1_000L)
            val duplicateId = history.recordQueued(PushJobType.maintenance, PushJobTransport.fcm, workKey = "push-a", id = "q2", atMs = 1_500L)
            assertEquals(firstId, duplicateId)
            assertEquals(1, history.records().size)
            assertEquals(PushJobStatus.queued, history.records().first().status)

            history.recordStarted(id = firstId, jobType = PushJobType.maintenance, transport = PushJobTransport.fcm, atMs = 13_000L)
            history.recordServerReport(firstId, PushJobServerReport.reported)
            history.recordFinished(firstId, PushJobStatus.succeeded, atMs = 16_500L)
            history.releaseWorkKey("push-a")

            val record = history.records().first()
            assertEquals(12_000L, record.queueDelayMs)
            assertEquals(3_500L, record.durationMs)
            assertEquals(PushJobStatus.succeeded, record.status)
            assertEquals(PushJobServerReport.reported, record.serverReport)

            for (index in 0 until PushJobHistory.MAX_RECORDS + 10) {
                val id = history.recordStarted(id = "p-$index", jobType = PushJobType.heartbeat, atMs = 20_000L + index)
                history.recordFinished(id, PushJobStatus.succeeded, atMs = 20_500L + index)
            }
            val pruned = history.records()
            assertEquals(PushJobHistory.MAX_RECORDS, pruned.size)
            assertEquals("p-${PushJobHistory.MAX_RECORDS + 9}", pruned.first().id)

            val exported = json.decodeFromString(PushJobHistory.ExportPayload.serializer(), history.exportJson("1.1.1", 50_000L))
            assertEquals("android", exported.platform)
            assertEquals(PushJobHistory.MAX_RECORDS, exported.records.size)

            history.clear()
            assertTrue(history.records().isEmpty())
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun pushJobsRecordsReportFailuresTimeoutsAndHeartbeats() = runBlocking {
        val folder = kotlin.io.path.createTempDirectory("push-jobs-rec-").toFile()
        try {
            val history = PushJobHistory(File(folder, "push-job-history.json"))
            var cancelBackup = false
            val jobs = PushJobs(
                PushJobs.Dependencies(
                    ensureWalletOpen = {},
                    maintenance = {},
                    createInvoice = { "bolt11" },
                    submitInvoice = { _, _ -> },
                    claimLightning = {},
                    reportMaintenance = { _, _ -> error("network down") },
                    heartbeat = { error("offline") },
                    announceReceived = { _, _, _ -> },
                    refreshWidget = {},
                    log = {},
                    backup = { if (cancelBackup) throw CancellationException() },
                    reportBackup = { _, _ -> },
                ),
                history = history,
            )

            jobs.handle(NotificationDataMaintenance("k1"), transport = PushJobTransport.fcm)
            val maintenance = history.records().first()
            assertEquals(PushJobStatus.succeeded, maintenance.status)
            assertEquals(PushJobServerReport.failed, maintenance.serverReport)
            assertEquals("IllegalStateException", maintenance.errorMessage)

            jobs.handle(NotificationDataHeartbeat("h1"), transport = PushJobTransport.unifiedPush)
            val heartbeat = history.records().first()
            assertEquals(PushJobTransport.unifiedPush, heartbeat.transport)
            assertEquals(PushJobStatus.failed, heartbeat.status)
            assertEquals(PushJobServerReport.failed, heartbeat.serverReport)

            cancelBackup = true
            assertTrue(runCatching { jobs.handle(NotificationDataBackupTrigger("k2")) }.exceptionOrNull() is CancellationException)
            val backup = history.records().first()
            assertEquals(PushJobStatus.timedOut, backup.status)
            assertEquals(PushJobServerReport.skipped, backup.serverReport)
        } finally {
            folder.deleteRecursively()
        }
    }
}
