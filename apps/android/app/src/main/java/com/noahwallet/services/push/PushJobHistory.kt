package com.noahwallet.services.push

import android.content.Context
import com.noahwallet.api.generated.models.*
import com.noahwallet.services.logging.LogFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Silent push job kinds handled by [PushJobs]. */
@Serializable
enum class PushJobType {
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
    ;

    val expectsServerReport: Boolean
        get() = this == maintenance || this == backupTrigger || this == heartbeat

    val shortTitle: String
        get() = when (this) {
            maintenance -> "Maint"
            backupTrigger -> "Backup"
            heartbeat -> "Heart"
            lightningInvoiceRequest -> "Invoice"
            lightningClaimRequest -> "Claim"
            recurringPaymentDue -> "Recur"
            lightningSendFinished -> "Send"
        }

    companion object {
        fun from(notification: NotificationData): PushJobType = when (notification) {
            is NotificationDataMaintenance -> maintenance
            is NotificationDataBackupTrigger -> backupTrigger
            is NotificationDataHeartbeat -> heartbeat
            is NotificationDataLightningInvoiceRequest -> lightningInvoiceRequest
            is NotificationDataLightningClaimRequest -> lightningClaimRequest
            is NotificationDataRecurringPaymentDue -> recurringPaymentDue
            is NotificationDataLightningSendFinished -> lightningSendFinished
        }
    }
}

@Serializable
enum class PushJobTransport(val wireName: String, val label: String) {
    @SerialName("apns")
    apns("apns", "APNs"),

    @SerialName("fcm")
    fcm("fcm", "FCM"),

    @SerialName("unified_push")
    unifiedPush("unified_push", "UnifiedPush"),
    ;

    companion object {
        fun fromWire(value: String): PushJobTransport? = entries.firstOrNull { it.wireName == value }
    }
}

@Serializable
enum class PushJobStatus {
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
enum class PushJobServerReport {
    @SerialName("reported")
    reported,

    @SerialName("failed")
    failed,

    @SerialName("skipped")
    skipped,
}

/** One locally observed push notification job, stored without secrets, correlation k1s or payment hashes. */
@Serializable
data class PushJobRecord(
    val id: String,
    val jobType: PushJobType,
    val transport: PushJobTransport,
    val receivedAtMs: Long,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val status: PushJobStatus,
    val serverReport: PushJobServerReport? = null,
    val errorMessage: String? = null,
) {
    val durationMs: Long?
        get() = finishedAtMs?.let { (it - (startedAtMs ?: receivedAtMs)).coerceAtLeast(0L) }

    val queueDelayMs: Long?
        get() = startedAtMs?.let { (it - receivedAtMs).takeIf { delay -> delay > 0L } }
}

/** Pure formatting, filtering, summary and hourly timeline rules shared with iOS (`apps/fixtures/push-job-history.json`). */
object PushJobReport {
    const val HOUR_MS = 3_600_000L
    const val DEFAULT_MAX_TIMELINE_HOURS = 336

    enum class Filter {
        all, maintenance, backup, heartbeat, lightning, recurring;

        fun matches(jobType: PushJobType): Boolean = when (this) {
            all -> true
            maintenance -> jobType == PushJobType.maintenance
            backup -> jobType == PushJobType.backupTrigger
            heartbeat -> jobType == PushJobType.heartbeat
            lightning -> jobType == PushJobType.lightningInvoiceRequest ||
                jobType == PushJobType.lightningClaimRequest ||
                jobType == PushJobType.lightningSendFinished
            recurring -> jobType == PushJobType.recurringPaymentDue
        }
    }

    data class Summary(
        val total: Int,
        val succeeded: Int,
        val failed: Int,
        val incomplete: Int,
        val reportFailed: Int,
    )

    data class TimelineHour(
        val hourStartMs: Long,
        val records: List<PushJobRecord>,
    )

    fun formatDuration(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        if (clamped < 1_000L) return "${clamped}ms"
        val tenths = (clamped + 50L) / 100L
        if (tenths < 600L) return "${tenths / 10L}.${tenths % 10L}s"
        val totalSeconds = (clamped + 500L) / 1_000L
        return "${totalSeconds / 60L}m ${totalSeconds % 60L}s"
    }

    fun filter(records: List<PushJobRecord>, filter: Filter): List<PushJobRecord> =
        records.filter { filter.matches(it.jobType) }

    fun summary(records: List<PushJobRecord>): Summary {
        var succeeded = 0
        var failed = 0
        var incomplete = 0
        var reportFailed = 0
        for (record in records) {
            when (record.status) {
                PushJobStatus.succeeded -> succeeded++
                PushJobStatus.failed -> failed++
                PushJobStatus.timedOut, PushJobStatus.inProgress, PushJobStatus.queued -> incomplete++
            }
            if (record.serverReport == PushJobServerReport.failed) reportFailed++
        }
        return Summary(records.size, succeeded, failed, incomplete, reportFailed)
    }

    /** Hourly buckets from the earliest record's hour up to `max(latestRecord, nowMs)`'s hour, newest first. */
    fun timelineHours(records: List<PushJobRecord>, nowMs: Long, maxHours: Int = DEFAULT_MAX_TIMELINE_HOURS): List<TimelineHour> {
        if (records.isEmpty() || maxHours <= 0) return emptyList()
        var earliest = Long.MAX_VALUE
        var latest = nowMs
        val byHour = mutableMapOf<Long, MutableList<PushJobRecord>>()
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

/** Bounded local history of received silent push jobs, persisted atomically so crashes and OS kills still leave a trace. */
class PushJobHistory(private val file: File) {
    @Serializable
    data class ExportPayload(
        val platform: String,
        val appVersion: String,
        val exportedAtMs: Long,
        val records: List<PushJobRecord>,
    )

    private val lock = Any()
    private val activeWorkKeys = mutableMapOf<String, String>()

    fun recordQueued(
        jobType: PushJobType,
        transport: PushJobTransport,
        workKey: String? = null,
        id: String = UUID.randomUUID().toString(),
        atMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        if (workKey != null) {
            val existing = activeWorkKeys[workKey]
            if (existing != null) return existing
        }
        val stored = loadUnsafe().toMutableList()
        stored.add(
            PushJobRecord(
                id = id,
                jobType = jobType,
                transport = transport,
                receivedAtMs = atMs,
                status = PushJobStatus.queued,
            ),
        )
        val trimmed = if (stored.size > MAX_RECORDS) stored.takeLast(MAX_RECORDS) else stored
        saveUnsafe(trimmed)
        if (workKey != null) activeWorkKeys[workKey] = id
        id
    }

    fun releaseWorkKey(workKey: String) = synchronized(lock) {
        activeWorkKeys.remove(workKey)
        Unit
    }

    fun recordStarted(
        id: String = UUID.randomUUID().toString(),
        jobType: PushJobType,
        transport: PushJobTransport = PushJobTransport.fcm,
        atMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        val index = stored.indexOfFirst { it.id == id }
        if (index >= 0) {
            val current = stored[index]
            stored[index] = current.copy(
                startedAtMs = current.startedAtMs ?: atMs,
                status = if (current.status == PushJobStatus.queued) PushJobStatus.inProgress else current.status,
            )
        } else {
            stored.add(
                PushJobRecord(
                    id = id,
                    jobType = jobType,
                    transport = transport,
                    receivedAtMs = atMs,
                    startedAtMs = atMs,
                    status = PushJobStatus.inProgress,
                ),
            )
        }
        val trimmed = if (stored.size > MAX_RECORDS) stored.takeLast(MAX_RECORDS) else stored
        saveUnsafe(trimmed)
        id
    }

    fun recordServerReport(id: String, report: PushJobServerReport, errorMessage: String? = null) = synchronized(lock) {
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
        status: PushJobStatus,
        errorMessage: String? = null,
        atMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val stored = loadUnsafe().toMutableList()
        val index = stored.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized
        val current = stored[index]
        val finalReport = if (status == PushJobStatus.timedOut && current.jobType.expectsServerReport && current.serverReport == null) {
            PushJobServerReport.skipped
        } else {
            current.serverReport
        }
        stored[index] = current.copy(
            status = status,
            finishedAtMs = atMs,
            serverReport = finalReport,
            errorMessage = errorMessage?.let(LogFile::redact) ?: current.errorMessage,
        )
        saveUnsafe(stored)
    }

    /** Recorded jobs, newest first. */
    fun records(): List<PushJobRecord> = synchronized(lock) { loadUnsafe().reversed() }

    fun exportJson(appVersion: String, exportedAtMs: Long = System.currentTimeMillis()): String =
        prettyJson.encodeToString(
            ExportPayload(
                platform = "android",
                appVersion = appVersion,
                exportedAtMs = exportedAtMs,
                records = records(),
            ),
        )

    fun clear() = synchronized(lock) {
        activeWorkKeys.clear()
        file.delete()
        Unit
    }

    private fun loadUnsafe(): List<PushJobRecord> {
        if (!file.exists()) return emptyList()
        @Suppress("TooGenericExceptionCaught") // corrupted diagnostic file must never fail push handling
        return try {
            compactJson.decodeFromString<List<PushJobRecord>>(file.readText())
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveUnsafe(records: List<PushJobRecord>) {
        @Suppress("TooGenericExceptionCaught") // diagnostic write failure must never fail push handling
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

        @Volatile private var instance: PushJobHistory? = null

        fun shared(context: Context): PushJobHistory = instance ?: synchronized(this) {
            instance ?: PushJobHistory(File(context.applicationContext.filesDir, "push-job-history.json")).also { instance = it }
        }
    }
}
