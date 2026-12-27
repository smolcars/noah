package com.noahwallet.services.background

import android.content.Context
import com.noahwallet.api.generated.models.*
import com.noahwallet.services.logging.LogFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Background job kinds handled by push jobs and scheduled background workers. */
@Serializable
enum class BackgroundJobType {
    @SerialName("maintenance")
    maintenance,

    @SerialName("backup_trigger")
    backupTrigger,

    @SerialName("heartbeat")
    heartbeat,

    @SerialName("lightning_invoice_request")
    lightningInvoiceRequest,

    @SerialName("lightning_claim_request")
    lightningClaimRequest,

    @SerialName("recurring_payment_due")
    recurringPaymentDue,

    @SerialName("lightning_send_finished")
    lightningSendFinished,

    @SerialName("periodic_refresh")
    periodicRefresh,

    @SerialName("periodic_maintenance")
    periodicMaintenance,
    ;

    val expectsServerReport: Boolean
        get() = this == maintenance || this == backupTrigger || this == heartbeat

    companion object {
        fun from(notification: NotificationData): BackgroundJobType = when (notification) {
            is NotificationDataMaintenance -> maintenance
            is NotificationDataBackupTrigger -> backupTrigger
            is NotificationDataHeartbeat -> heartbeat
            is NotificationDataLightningInvoiceRequest -> lightningInvoiceRequest
            is NotificationDataLightningClaimRequest -> lightningClaimRequest
            is NotificationDataRecurringPaymentDue -> recurringPaymentDue
            is NotificationDataLightningSendFinished -> lightningSendFinished
        }

        fun from(kind: PeriodicWork.Kind): BackgroundJobType = when (kind) {
            PeriodicWork.Kind.refresh -> periodicRefresh
            PeriodicWork.Kind.maintenance -> periodicMaintenance
        }
    }
}

@Serializable
enum class BackgroundJobTrigger(val wireName: String, val label: String) {
    @SerialName("apns")
    apns("apns", "APNs"),

    @SerialName("fcm")
    fcm("fcm", "FCM"),

    @SerialName("unified_push")
    unifiedPush("unified_push", "UnifiedPush"),

    @SerialName("scheduled")
    scheduled("scheduled", "Scheduled"),
    ;

    companion object {
        fun fromWire(value: String): BackgroundJobTrigger? = entries.firstOrNull { it.wireName == value }
    }
}

@Serializable
enum class BackgroundJobStatus {
    @SerialName("queued")
    queued,

    @SerialName("in_progress")
    inProgress,

    @SerialName("succeeded")
    succeeded,

    @SerialName("failed")
    failed,

    @SerialName("timed_out")
    timedOut,
}

@Serializable
enum class BackgroundJobServerReport {
    @SerialName("reported")
    reported,

    @SerialName("failed")
    failed,

    @SerialName("skipped")
    skipped,
}

@Serializable
enum class BackgroundJobLaunchMode {
    @SerialName("foreground")
    foreground,

    @SerialName("minimized")
    minimized,

    @SerialName("headless")
    headless,
}

/** Tracks whether any UI activity has run in this process so background jobs distinguish headless vs minimized runs. */
object AppProcessState {
    private var hasCreatedActivity = false
    private var startedActivities = 0

    @Synchronized fun onActivityCreated() {
        hasCreatedActivity = true
    }

    @Synchronized fun onActivityStarted() {
        hasCreatedActivity = true
        startedActivities++
    }

    @Synchronized fun onActivityStopped() {
        if (startedActivities > 0) startedActivities--
    }

    @Synchronized fun currentLaunchMode(): BackgroundJobLaunchMode = when {
        startedActivities > 0 -> BackgroundJobLaunchMode.foreground
        hasCreatedActivity -> BackgroundJobLaunchMode.minimized
        else -> BackgroundJobLaunchMode.headless
    }

    @Synchronized internal fun resetForTest() {
        hasCreatedActivity = false
        startedActivities = 0
    }
}

/** One locally observed background job, stored without secrets, correlation k1s or payment hashes. */
@Serializable
data class BackgroundJobRecord(
    val id: String,
    val jobType: BackgroundJobType,
    val trigger: BackgroundJobTrigger,
    val receivedAtMs: Long,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val status: BackgroundJobStatus,
    val serverReport: BackgroundJobServerReport? = null,
    val errorMessage: String? = null,
    val workKey: String? = null,
    val launchMode: BackgroundJobLaunchMode? = null,
) {
    val durationMs: Long?
        get() = finishedAtMs?.let { (it - (startedAtMs ?: receivedAtMs)).coerceAtLeast(0L) }

    val queueDelayMs: Long?
        get() = startedAtMs?.let { (it - receivedAtMs).takeIf { delay -> delay > 0L } }
}

/** Pure formatting, filtering, summary and hourly timeline rules shared with iOS (`apps/fixtures/background-job-history.json`). */
object BackgroundJobReport {
    const val HOUR_MS = 3_600_000L
    const val STALE_THRESHOLD_MS = 48L * HOUR_MS
    const val DEFAULT_MAX_TIMELINE_HOURS = 336

    enum class Filter {
        all, remotePush, scheduled, maintenance, backup, heartbeat, lightning, recurring;

        fun matches(record: BackgroundJobRecord): Boolean = when (this) {
            all -> true
            remotePush -> record.trigger != BackgroundJobTrigger.scheduled
            scheduled -> record.trigger == BackgroundJobTrigger.scheduled
            maintenance -> record.jobType == BackgroundJobType.maintenance || record.jobType == BackgroundJobType.periodicMaintenance
            backup -> record.jobType == BackgroundJobType.backupTrigger
            heartbeat -> record.jobType == BackgroundJobType.heartbeat
            lightning -> record.jobType == BackgroundJobType.lightningInvoiceRequest ||
                record.jobType == BackgroundJobType.lightningClaimRequest ||
                record.jobType == BackgroundJobType.lightningSendFinished
            recurring -> record.jobType == BackgroundJobType.recurringPaymentDue
        }
    }

    data class Summary(
        val total: Int,
        val succeeded: Int,
        val failed: Int,
        val incomplete: Int,
        val reportFailed: Int,
    )

    data class Staleness(
        val scheduledStale: Boolean,
        val remotePushStale: Boolean,
    )

    data class TimelineHour(
        val hourStartMs: Long,
        val records: List<BackgroundJobRecord>,
    )

    fun formatDuration(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        if (clamped < 1_000L) return "${clamped}ms"
        val tenths = (clamped + 50L) / 100L
        if (tenths < 600L) return "${tenths / 10L}.${tenths % 10L}s"
        val totalSeconds = (clamped + 500L) / 1_000L
        return "${totalSeconds / 60L}m ${totalSeconds % 60L}s"
    }

    fun filter(records: List<BackgroundJobRecord>, filter: Filter): List<BackgroundJobRecord> =
        records.filter { filter.matches(it) }

    fun summary(records: List<BackgroundJobRecord>): Summary {
        var succeeded = 0
        var failed = 0
        var incomplete = 0
        var reportFailed = 0
        for (record in records) {
            when (record.status) {
                BackgroundJobStatus.succeeded -> succeeded++
                BackgroundJobStatus.failed -> failed++
                BackgroundJobStatus.timedOut, BackgroundJobStatus.inProgress, BackgroundJobStatus.queued -> incomplete++
            }
            if (record.serverReport == BackgroundJobServerReport.failed) reportFailed++
        }
        return Summary(records.size, succeeded, failed, incomplete, reportFailed)
    }

    /** Flags when scheduled jobs or remote pushes haven't been observed for at least [thresholdMs] (default 48 h). */
    fun staleness(records: List<BackgroundJobRecord>, nowMs: Long, thresholdMs: Long = STALE_THRESHOLD_MS): Staleness {
        if (records.isEmpty()) return Staleness(scheduledStale = false, remotePushStale = false)
        var earliest = Long.MAX_VALUE
        var lastScheduled: Long? = null
        var lastPush: Long? = null
        for (record in records) {
            if (record.receivedAtMs < earliest) earliest = record.receivedAtMs
            if (record.trigger == BackgroundJobTrigger.scheduled) {
                lastScheduled = maxOf(lastScheduled ?: Long.MIN_VALUE, record.receivedAtMs)
            } else {
                lastPush = maxOf(lastPush ?: Long.MIN_VALUE, record.receivedAtMs)
            }
        }
        return Staleness(
            scheduledStale = (nowMs - (lastScheduled ?: earliest)) >= thresholdMs,
            remotePushStale = (nowMs - (lastPush ?: earliest)) >= thresholdMs,
        )
    }

    /** Hourly buckets from the earliest record's hour up to `max(latestRecord, nowMs)`'s hour, newest first. */
    fun timelineHours(records: List<BackgroundJobRecord>, nowMs: Long, maxHours: Int = DEFAULT_MAX_TIMELINE_HOURS): List<TimelineHour> {
        if (records.isEmpty() || maxHours <= 0) return emptyList()
        var earliest = Long.MAX_VALUE
        var latest = nowMs
        val byHour = mutableMapOf<Long, MutableList<BackgroundJobRecord>>()
        for (record in records) {
            val bucket = floorToHour(record.receivedAtMs)
            if (bucket < earliest) earliest = bucket
            if (bucket > latest) latest = bucket
            byHour.getOrPut(bucket) { mutableListOf() }.add(record)
        }
        val endHour = floorToHour(latest)
        val clampedStart = maxOf(earliest, endHour - (maxHours - 1).toLong() * HOUR_MS)
        val hours = mutableListOf<TimelineHour>()
        var cursor = endHour
        while (cursor >= clampedStart) {
            val bucketRecords = byHour[cursor]?.sortedBy { it.receivedAtMs }.orEmpty()
            hours.add(TimelineHour(cursor, bucketRecords))
            cursor -= HOUR_MS
        }
        return hours
    }

    private fun floorToHour(ms: Long): Long {
        val remainder = ms % HOUR_MS
        return if (remainder >= 0L) ms - remainder else ms - (remainder + HOUR_MS)
    }
}

/** Bounded local history of background jobs (silent pushes and scheduled tasks), persisted atomically. */
class BackgroundJobHistory(private val file: File) {
    @Serializable
    data class ExportPayload(
        val platform: String,
        val appVersion: String,
        val exportedAtMs: Long,
        val records: List<BackgroundJobRecord>,
    )

    private val lock = Any()

    fun recordQueued(
        jobType: BackgroundJobType,
        trigger: BackgroundJobTrigger,
        workKey: String? = null,
        launchMode: BackgroundJobLaunchMode? = null,
        atMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        if (workKey != null) {
            val existing = stored.lastOrNull {
                it.workKey == workKey && (it.status == BackgroundJobStatus.queued || it.status == BackgroundJobStatus.inProgress)
            }
            if (existing != null) return existing.id
        }
        val id = UUID.randomUUID().toString()
        stored.add(
            BackgroundJobRecord(
                id = id,
                jobType = jobType,
                trigger = trigger,
                receivedAtMs = atMs,
                status = BackgroundJobStatus.queued,
                workKey = workKey,
                launchMode = launchMode,
            ),
        )
        val trimmed = if (stored.size > MAX_RECORDS) stored.takeLast(MAX_RECORDS) else stored
        saveUnsafe(trimmed)
        id
    }

    fun releaseWorkKey(workKey: String) = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        var changed = false
        for (index in stored.indices) {
            if (stored[index].workKey == workKey) {
                stored[index] = stored[index].copy(workKey = null)
                changed = true
            }
        }
        if (changed) saveUnsafe(stored)
    }

    fun recordStarted(
        id: String = UUID.randomUUID().toString(),
        jobType: BackgroundJobType,
        trigger: BackgroundJobTrigger = BackgroundJobTrigger.fcm,
        launchMode: BackgroundJobLaunchMode? = null,
        atMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        val index = stored.indexOfFirst { it.id == id }
        if (index >= 0) {
            val current = stored[index]
            stored[index] = current.copy(
                startedAtMs = current.startedAtMs ?: atMs,
                launchMode = launchMode ?: current.launchMode,
                status = if (current.status == BackgroundJobStatus.queued) BackgroundJobStatus.inProgress else current.status,
            )
        } else {
            stored.add(
                BackgroundJobRecord(
                    id = id,
                    jobType = jobType,
                    trigger = trigger,
                    receivedAtMs = atMs,
                    startedAtMs = atMs,
                    status = BackgroundJobStatus.inProgress,
                    launchMode = launchMode,
                ),
            )
        }
        val trimmed = if (stored.size > MAX_RECORDS) stored.takeLast(MAX_RECORDS) else stored
        saveUnsafe(trimmed)
        id
    }

    fun recordServerReport(id: String, report: BackgroundJobServerReport, errorMessage: String? = null) = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        val index = stored.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized
        val current = stored[index]
        stored[index] = current.copy(
            serverReport = report,
            errorMessage = current.errorMessage ?: errorMessage?.let(LogFile::redact),
        )
        saveUnsafe(stored)
    }

    fun recordFinished(
        id: String,
        status: BackgroundJobStatus,
        errorMessage: String? = null,
        atMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        val index = stored.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized
        val current = stored[index]
        val finalReport = if (status == BackgroundJobStatus.timedOut && current.jobType.expectsServerReport && current.serverReport == null) {
            BackgroundJobServerReport.skipped
        } else {
            current.serverReport
        }
        stored[index] = current.copy(
            status = status,
            finishedAtMs = atMs,
            serverReport = finalReport,
            errorMessage = errorMessage?.let(LogFile::redact) ?: current.errorMessage,
            workKey = null,
        )
        saveUnsafe(stored)
    }

    /** Recorded jobs, newest first. */
    fun records(): List<BackgroundJobRecord> = synchronized(lock) { loadUnsafe().reversed() }

    fun exportJson(appVersion: String, exportedAtMs: Long = System.currentTimeMillis()): String =
        prettyJson.encodeToString(
            ExportPayload(
                platform = "android",
                appVersion = appVersion,
                exportedAtMs = exportedAtMs,
                records = records().map { it.copy(workKey = null) },
            ),
        )

    fun clear() = synchronized(lock) {
        file.delete()
        Unit
    }

    private fun loadUnsafe(): List<BackgroundJobRecord> {
        if (!file.exists()) return emptyList()
        @Suppress("TooGenericExceptionCaught") // corrupted diagnostic file must never fail background jobs
        return try {
            compactJson.decodeFromString<List<BackgroundJobRecord>>(file.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveUnsafe(records: List<BackgroundJobRecord>) {
        @Suppress("TooGenericExceptionCaught") // diagnostic write failure must never fail background jobs
        try {
            file.parentFile?.mkdirs()
            val pending = File(file.path + ".tmp")
            pending.writeText(compactJson.encodeToString(records))
            if (!pending.renameTo(file)) {
                file.writeText(pending.readText())
                pending.delete()
            }
        } catch (_: Exception) {
            // Best-effort diagnostics only.
        }
    }

    companion object {
        const val MAX_RECORDS = 200
        private val compactJson = Json { ignoreUnknownKeys = true }
        private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }

        @Volatile private var instance: BackgroundJobHistory? = null

        fun shared(context: Context): BackgroundJobHistory = instance ?: synchronized(this) {
            instance ?: BackgroundJobHistory(File(context.applicationContext.filesDir, "background-job-history.json")).also { instance = it }
        }
    }
}
