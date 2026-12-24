package com.noahwallet.services.background

import com.noahwallet.api.generated.models.NotificationDataBackupTrigger
import com.noahwallet.api.generated.models.NotificationDataHeartbeat
import com.noahwallet.api.generated.models.NotificationDataMaintenance
import com.noahwallet.fixtures.SharedFixtures
import com.noahwallet.recurring.RecurringBudget
import com.noahwallet.services.push.PushJobs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackgroundJobHistoryTest {
    @Serializable
    private data class DurationCase(val ms: Long, val expected: String)

    @Serializable
    private data class SummaryExpected(val total: Int, val succeeded: Int, val failed: Int, val incomplete: Int, val reportFailed: Int)

    @Serializable
    private data class SummarySection(
        val records: List<BackgroundJobRecord>,
        val expected: SummaryExpected,
        val filters: Map<String, List<String>>,
    )

    @Serializable
    private data class ExpectedHour(val hourStartMs: Long, val ids: List<String>)

    @Serializable
    private data class TimelineSection(
        val nowMs: Long,
        val records: List<BackgroundJobRecord>,
        val expectedUtcHours: List<ExpectedHour>,
    )

    @Serializable
    private data class StalenessExpected(val scheduledStale: Boolean, val remotePushStale: Boolean)

    @Serializable
    private data class StalenessCase(
        val name: String,
        val nowMs: Long,
        val records: List<BackgroundJobRecord>,
        val expected: StalenessExpected,
    )

    @Serializable
    private data class FixtureFile(
        val durations: List<DurationCase>,
        val summary: SummarySection,
        val timeline: TimelineSection,
        val staleness: List<StalenessCase>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Test fun sharedFixtureRulesMatchIos() {
        val fixture = json.decodeFromString(FixtureFile.serializer(), SharedFixtures.document("background-job-history").toString())

        fixture.durations.forEach { item ->
            assertEquals(item.expected, BackgroundJobReport.formatDuration(item.ms))
        }

        val summary = BackgroundJobReport.summary(fixture.summary.records)
        assertEquals(
            BackgroundJobReport.Summary(
                total = fixture.summary.expected.total,
                succeeded = fixture.summary.expected.succeeded,
                failed = fixture.summary.expected.failed,
                incomplete = fixture.summary.expected.incomplete,
                reportFailed = fixture.summary.expected.reportFailed,
            ),
            summary,
        )

        BackgroundJobReport.Filter.entries.forEach { filter ->
            val actual = BackgroundJobReport.filter(fixture.summary.records, filter).map { it.id }
            assertEquals(fixture.summary.filters[filter.name], actual)
        }

        val hours = BackgroundJobReport.timelineHours(fixture.timeline.records, fixture.timeline.nowMs)
        assertEquals(fixture.timeline.expectedUtcHours.size, hours.size)
        hours.zip(fixture.timeline.expectedUtcHours).forEach { (actual, expected) ->
            assertEquals(expected.hourStartMs, actual.hourStartMs)
            assertEquals(expected.ids, actual.records.map { it.id })
        }

        fixture.staleness.forEach { item ->
            val actual = BackgroundJobReport.staleness(item.records, item.nowMs)
            assertEquals(
                item.name,
                BackgroundJobReport.Staleness(item.expected.scheduledStale, item.expected.remotePushStale),
                actual,
            )
        }
    }

    @Test fun historyTracksQueueDelayDeduplicatesWorkKeysAndPrunes() {
        val folder = kotlin.io.path.createTempDirectory("bg-history-").toFile()
        try {
            val file = File(folder, "background-job-history.json")
            val history = BackgroundJobHistory(file)
            val firstId = history.recordQueued(
                BackgroundJobType.maintenance,
                BackgroundJobTrigger.fcm,
                workKey = "push-a",
                launchMode = BackgroundJobLaunchMode.foreground,
                atMs = 1_000L,
            )
            // Simulate a process restart (new instance reading the persisted history) receiving a duplicate delivery while still queued.
            val restarted = BackgroundJobHistory(file)
            val duplicateId = restarted.recordQueued(BackgroundJobType.maintenance, BackgroundJobTrigger.fcm, workKey = "push-a", atMs = 1_500L)
            assertEquals(firstId, duplicateId)
            assertEquals(1, restarted.records().size)
            assertEquals(BackgroundJobStatus.queued, restarted.records().first().status)
            assertEquals(BackgroundJobLaunchMode.foreground, restarted.records().first().launchMode)

            // When the worker actually starts after a restart, execution-time launch mode replaces the enqueue-time mode.
            history.recordStarted(
                id = firstId,
                jobType = BackgroundJobType.maintenance,
                trigger = BackgroundJobTrigger.fcm,
                launchMode = BackgroundJobLaunchMode.headless,
                atMs = 13_000L,
            )
            history.recordServerReport(firstId, BackgroundJobServerReport.reported)
            history.recordFinished(firstId, BackgroundJobStatus.succeeded, atMs = 16_500L)
            history.releaseWorkKey("push-a")

            val record = history.records().first()
            assertEquals(12_000L, record.queueDelayMs)
            assertEquals(3_500L, record.durationMs)
            assertEquals(BackgroundJobStatus.succeeded, record.status)
            assertEquals(BackgroundJobServerReport.reported, record.serverReport)
            assertEquals(BackgroundJobLaunchMode.headless, record.launchMode)

            AppProcessState.resetForTest()
            assertEquals(BackgroundJobLaunchMode.headless, AppProcessState.currentLaunchMode())
            AppProcessState.onActivityCreated()
            assertEquals(BackgroundJobLaunchMode.minimized, AppProcessState.currentLaunchMode())
            AppProcessState.onActivityStarted()
            assertEquals(BackgroundJobLaunchMode.foreground, AppProcessState.currentLaunchMode())
            AppProcessState.onActivityStopped()
            assertEquals(BackgroundJobLaunchMode.minimized, AppProcessState.currentLaunchMode())
            AppProcessState.resetForTest()

            for (index in 0 until BackgroundJobHistory.MAX_RECORDS + 10) {
                val id = history.recordStarted(id = "p-$index", jobType = BackgroundJobType.heartbeat, atMs = 20_000L + index)
                history.recordFinished(id, BackgroundJobStatus.succeeded, atMs = 20_500L + index)
            }
            val pruned = history.records()
            assertEquals(BackgroundJobHistory.MAX_RECORDS, pruned.size)
            assertEquals("p-${BackgroundJobHistory.MAX_RECORDS + 9}", pruned.first().id)

            val exported = json.decodeFromString(BackgroundJobHistory.ExportPayload.serializer(), history.exportJson("1.1.1", 50_000L))
            assertEquals("android", exported.platform)
            assertEquals(BackgroundJobHistory.MAX_RECORDS, exported.records.size)

            history.clear()
            assertTrue(history.records().isEmpty())
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun pushJobsRecordOutcomes() = runBlocking {
        val folder = kotlin.io.path.createTempDirectory("bg-jobs-rec-").toFile()
        try {
            val history = BackgroundJobHistory(File(folder, "background-job-history.json"))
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

            jobs.handle(NotificationDataMaintenance("k1"), trigger = BackgroundJobTrigger.fcm)
            val maintenance = history.records().first()
            assertEquals(BackgroundJobStatus.succeeded, maintenance.status)
            assertEquals(BackgroundJobServerReport.failed, maintenance.serverReport)
            assertEquals("IllegalStateException", maintenance.errorMessage)

            jobs.handle(NotificationDataHeartbeat("h1"), trigger = BackgroundJobTrigger.unifiedPush)
            val heartbeat = history.records().first()
            assertEquals(BackgroundJobTrigger.unifiedPush, heartbeat.trigger)
            assertEquals(BackgroundJobStatus.failed, heartbeat.status)
            assertEquals(BackgroundJobServerReport.failed, heartbeat.serverReport)

            cancelBackup = true
            assertTrue(runCatching { jobs.handle(NotificationDataBackupTrigger("k2")) }.exceptionOrNull() is CancellationException)
            val backup = history.records().first()
            assertEquals(BackgroundJobStatus.timedOut, backup.status)
            assertEquals(BackgroundJobServerReport.skipped, backup.serverReport)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun periodicJobsRecordScheduledOutcomes() = runBlocking {
        val folder = kotlin.io.path.createTempDirectory("bg-periodic-rec-").toFile()
        try {
            val history = BackgroundJobHistory(File(folder, "background-job-history.json"))
            val periodic = PeriodicJobs(
                PeriodicJobs.Dependencies(
                    eligible = { true },
                    recurringDue = { false },
                    ensureWalletOpen = {},
                    sync = {},
                    recurring = {},
                    widgetSummary = {},
                    widgetExpiry = {},
                    publishWidget = {},
                    maintenance = {},
                    backupEnabled = { false },
                    backup = {},
                ),
                history = history,
            )
            periodic.run(PeriodicWork.Kind.maintenance, RecurringBudget.push())
            val scheduled = history.records().first()
            assertEquals(BackgroundJobType.periodicMaintenance, scheduled.jobType)
            assertEquals(BackgroundJobTrigger.scheduled, scheduled.trigger)
            assertEquals(BackgroundJobStatus.succeeded, scheduled.status)
        } finally {
            folder.deleteRecursively()
        }
    }
}
