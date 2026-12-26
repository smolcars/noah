package com.noahwallet.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noahwallet.BuildConfig
import com.noahwallet.localization.tr
import com.noahwallet.services.background.*
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.activity.BarButton
import com.noahwallet.ui.home.HomeType
import com.noahwallet.ui.onboarding.LocalPalette
import com.noahwallet.ui.onboarding.rememberHaptics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val SuccessGreen = Color(0xFF22C55E)

private enum class BackgroundJobsMode { list, timeline }

private data class BackgroundDaySection(
    val dayKey: String,
    val title: String,
    val hours: List<BackgroundJobReport.TimelineHour>,
)

/** Advanced → Background jobs: list and hourly timeline of silent pushes and scheduled background jobs. */
@Composable
internal fun BackgroundJobsPage(model: AppModel, nav: SettingsNav) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val locale = Locale.forLanguageTag(model.localeIdentifier)
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf<List<BackgroundJobRecord>>(emptyList()) }
    var refreshedAtMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var mode by rememberSaveable { mutableStateOf(BackgroundJobsMode.list) }
    var filter by rememberSaveable { mutableStateOf(BackgroundJobReport.Filter.all) }
    var selectedHour by remember { mutableStateOf<BackgroundJobReport.TimelineHour?>(null) }
    var confirmingClear by remember { mutableStateOf(false) }

    suspend fun reload() {
        records = withContext(Dispatchers.IO) { BackgroundJobHistory.shared(context).records() }
        refreshedAtMs = System.currentTimeMillis()
    }

    LaunchedEffect(Unit) { reload() }

    val shareReport = rememberBackgroundJobsShare(model)
    val filtered = remember(records, filter) { BackgroundJobReport.filter(records, filter) }
    val summary = remember(filtered) { BackgroundJobReport.summary(filtered) }
    val staleness = remember(records, refreshedAtMs) { BackgroundJobReport.staleness(records, refreshedAtMs) }

    SettingsFrame(
        tr("Background jobs"),
        nav.back,
        line = tr("Silent pushes and scheduled jobs on this device."),
        actions = {
            BarButton(SettingsIcons.refresh, tr("Refresh background jobs"), Modifier.testTag("background-jobs-refresh")) {
                haptics.light(); scope.launch { reload() }
            }
            if (records.isNotEmpty()) {
                BarButton(SettingsIcons.share, tr("Share background jobs"), Modifier.testTag("background-jobs-share")) {
                    haptics.light(); shareReport()
                }
            }
        },
    ) {
        BackgroundJobsBody(
            records, filtered, summary, staleness, refreshedAtMs, mode, filter, locale,
            onMode = { haptics.selection(); mode = it },
            onFilter = { haptics.selection(); filter = it },
            onHour = { haptics.light(); selectedHour = it },
            onClear = { haptics.light(); confirmingClear = true },
        )
    }

    BackgroundJobsSheets(
        selectedHour, confirmingClear, locale,
        onDismissHour = { selectedHour = null },
        onDismissClear = { confirmingClear = false },
        onConfirmClear = { close ->
            scope.launch {
                withContext(Dispatchers.IO) { BackgroundJobHistory.shared(context).clear() }
                records = emptyList(); refreshedAtMs = System.currentTimeMillis(); haptics.success(); close()
            }
        },
    )
}

@Composable
private fun BackgroundJobsBody(
    records: List<BackgroundJobRecord>,
    filtered: List<BackgroundJobRecord>,
    summary: BackgroundJobReport.Summary,
    staleness: BackgroundJobReport.Staleness,
    refreshedAtMs: Long,
    mode: BackgroundJobsMode,
    filter: BackgroundJobReport.Filter,
    locale: Locale,
    onMode: (BackgroundJobsMode) -> Unit,
    onFilter: (BackgroundJobReport.Filter) -> Unit,
    onHour: (BackgroundJobReport.TimelineHour) -> Unit,
    onClear: () -> Unit,
) {
    if (records.isEmpty()) {
        BackgroundJobsEmptyState()
        return
    }
    BackgroundJobsSummaryCard(summary, staleness)
    BackgroundJobsModePicker(mode, onMode)
    BackgroundJobsFilterRow(filter, onFilter)
    if (filtered.isEmpty()) {
        FinePrint(tr("No matching background jobs."))
    } else if (mode == BackgroundJobsMode.list) {
        Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            filtered.forEach { record -> BackgroundJobRecordCard(record, locale) }
        }
    } else {
        BackgroundJobsTimelineContent(filtered, refreshedAtMs, locale, onHour)
    }
    BackgroundJobsFooter(onClear)
}

@Composable
private fun BackgroundJobsSheets(
    selectedHour: BackgroundJobReport.TimelineHour?,
    confirmingClear: Boolean,
    locale: Locale,
    onDismissHour: () -> Unit,
    onDismissClear: () -> Unit,
    onConfirmClear: (() -> Unit) -> Unit,
) {
    selectedHour?.let { hour ->
        SettingsSheet(onDismissHour, formatHourRange(hour.hourStartMs, locale), null) { close ->
            Column(
                Modifier.padding(top = 10.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                hour.records.asReversed().forEach { record -> BackgroundJobRecordCard(record, locale) }
            }
            Row(Modifier.fillMaxWidth().padding(top = 18.dp)) {
                FootPill(tr("Close"), onClick = close)
            }
        }
    }

    if (confirmingClear) {
        SettingsSheet(
            onDismissClear,
            tr("Clear job history?"),
            tr("This removes the local background job report on this device."),
        ) { close ->
            SheetActions(
                tr("Cancel"),
                tr("Clear"),
                onCancel = close,
                danger = true,
                confirmTag = "background-jobs-clear-confirm",
                onConfirm = { onConfirmClear(close) },
            )
        }
    }
}

@Composable
private fun rememberBackgroundJobsShare(model: AppModel): () -> Unit {
    val context = LocalContext.current
    val share = rememberFileShare(model, tr("Share background jobs"), "application/json")
    return {
        share {
            val scratch = model.services.scratch
            val folder = scratch.makeFolder("share-background-jobs")
            runCatching {
                val content = BackgroundJobHistory.shared(context).exportJson(BuildConfig.VERSION_NAME)
                val file = File(folder, "noah-background-jobs.json").apply { writeText(content) }
                SharedFile(file) { scratch.discard(folder) }
            }.onFailure { scratch.discard(folder) }.getOrThrow()
        }
    }
}

@Composable
private fun BackgroundJobsEmptyState() {
    val palette = LocalPalette.current
    Column(
        Modifier.padding(top = 16.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tr("No background jobs recorded yet."), style = SettingsType.row, color = palette.foreground)
        Text(
            tr("Silent pushes and scheduled background jobs appear here when this device runs them."),
            style = HomeType.line,
            color = palette.muted,
        )
    }
}

@Composable
private fun BackgroundJobsSummaryCard(summary: BackgroundJobReport.Summary, staleness: BackgroundJobReport.Staleness) {
    val palette = LocalPalette.current
    val issues = summary.failed + summary.incomplete
    Column(
        Modifier.padding(top = 16.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SummaryMetric(tr("Recorded"), summary.total, palette.foreground, Modifier.weight(1f))
            SummaryMetric(tr("Succeeded"), summary.succeeded, SuccessGreen, Modifier.weight(1f))
            SummaryMetric(
                tr("Issues"),
                issues,
                if (issues > 0) palette.failure else palette.muted,
                Modifier.weight(1f),
            )
        }
        if (summary.reportFailed > 0) {
            Text(
                tr("Some jobs couldn’t report back to the server."),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (staleness.scheduledStale) {
            Text(
                tr("No scheduled background jobs in over 2 days."),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (staleness.remotePushStale) {
            Text(
                tr("No remote push jobs in over 2 days."),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
    }
}

@Composable
private fun SummaryMetric(label: String, count: Int, color: Color, modifier: Modifier = Modifier) {
    val palette = LocalPalette.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            count.toString(),
            style = SettingsType.name.copy(fontFeatureSettings = "tnum"),
            color = color,
        )
        Text(label, style = HomeType.small, color = palette.muted)
    }
}

@Composable
private fun BackgroundJobsModePicker(mode: BackgroundJobsMode, onSelect: (BackgroundJobsMode) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.padding(top = 14.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(15.dp)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (item in BackgroundJobsMode.entries) {
            val selected = mode == item
            val label = if (item == BackgroundJobsMode.list) tr("List") else tr("Timeline")
            Box(
                Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (selected) palette.foreground else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(item) }
                    .testTag("background-jobs-mode-${item.name}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = HomeType.header, color = if (selected) palette.background else palette.foreground)
            }
        }
    }
}

@Composable
private fun BackgroundJobsFilterRow(selected: BackgroundJobReport.Filter, onSelect: (BackgroundJobReport.Filter) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.padding(top = 12.dp).fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in BackgroundJobReport.Filter.entries) {
            val on = selected == item
            Box(
                Modifier.clip(RoundedCornerShape(50))
                    .background(if (on) palette.foreground else palette.soft)
                    .clickable(role = Role.Button) { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 7.dp)
                    .testTag("background-jobs-filter-${item.name}"),
            ) {
                Text(filterTitle(item), style = HomeType.small, color = if (on) palette.background else palette.foreground)
            }
        }
    }
}

@Composable
private fun BackgroundJobsTimelineContent(
    records: List<BackgroundJobRecord>,
    nowMs: Long,
    locale: Locale,
    onHourClick: (BackgroundJobReport.TimelineHour) -> Unit,
) {
    val palette = LocalPalette.current
    val hours = remember(records, nowMs) { BackgroundJobReport.timelineHours(records, nowMs) }
    val days = remember(hours, locale) { groupHoursByDay(hours, locale) }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            tr("Empty hours mean this device ran no matching background job."),
            style = HomeType.small,
            color = palette.muted,
        )
        days.forEach { section ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(section.title, style = HomeType.header, color = palette.muted)
                section.hours.forEach { hour ->
                    BackgroundJobTimelineRow(hour) { onHourClick(hour) }
                }
            }
        }
    }
}

@Composable
private fun BackgroundJobTimelineRow(hour: BackgroundJobReport.TimelineHour, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val hasRecords = hour.records.isNotEmpty()
    Row(
        Modifier.fillMaxWidth()
            .then(if (hasRecords) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            formatHour(hour.hourStartMs),
            Modifier.width(44.dp),
            style = SettingsType.log,
            color = palette.muted,
        )
        if (!hasRecords) {
            Box(Modifier.weight(1f).height(22.dp).background(palette.soft, RoundedCornerShape(4.dp)))
        } else {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                hour.records.forEach { record ->
                    val duration = record.durationMs?.let { " " + BackgroundJobReport.formatDuration(it) }.orEmpty()
                    Box(
                        Modifier.weight(1f).height(22.dp)
                            .background(recordStatusColor(record), RoundedCornerShape(5.dp))
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${jobTitle(record.jobType)}$duration",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BackgroundJobRecordCard(record: BackgroundJobRecord, locale: Locale) {
    val palette = LocalPalette.current
    val statusColor = recordStatusColor(record)
    Column(
        Modifier.fillMaxWidth().background(palette.soft, RoundedCornerShape(16.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).background(statusColor, CircleShape))
            Text(jobTitle(record.jobType), Modifier.weight(1f), style = SettingsType.row, color = palette.foreground)
            Text(statusTitle(record.status), style = HomeType.small, color = statusColor)
        }
        val duration = record.durationMs?.let(BackgroundJobReport::formatDuration) ?: "—"
        val modeSuffix = record.launchMode?.let { " · ${launchModeTitle(it)}" }.orEmpty()
        Text(
            "${formatTimestamp(record.receivedAtMs, locale)} · $duration · ${triggerTitle(record.trigger)}$modeSuffix",
            style = SettingsType.log.copy(fontFamily = FontFamily.Monospace),
            color = palette.muted,
        )
        val delay = record.queueDelayMs
        if (delay != null && delay >= 1_000L) {
            Text(
                tr("Queued {duration}", BackgroundJobReport.formatDuration(delay)),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (record.status == BackgroundJobStatus.inProgress) {
            Text(
                tr("Still running or interrupted by the system."),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (record.jobType.expectsServerReport) {
            val reportColor = if (record.serverReport == BackgroundJobServerReport.failed || record.serverReport == BackgroundJobServerReport.skipped) {
                palette.orangeText
            } else {
                palette.muted
            }
            Text(serverReportTitle(record.serverReport), style = HomeType.small, color = reportColor)
        }
        val error = record.errorMessage
        if (!error.isNullOrEmpty()) {
            SelectionContainer {
                Text(error, style = SettingsType.log, color = palette.failure)
            }
        }
    }
}

@Composable
private fun BackgroundJobsFooter(onClear: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FinePrint(tr("Exported reports never include your phrase, keys or push tokens."))
        Text(
            tr("Clear history"),
            Modifier.clickable(role = Role.Button, onClick = onClear).padding(vertical = 4.dp).testTag("background-jobs-clear"),
            style = HomeType.header,
            color = palette.failure,
        )
    }
}

@Composable
private fun recordStatusColor(record: BackgroundJobRecord): Color {
    val palette = LocalPalette.current
    return when (record.status) {
        BackgroundJobStatus.succeeded -> if (record.serverReport == BackgroundJobServerReport.failed) palette.orange else SuccessGreen
        BackgroundJobStatus.failed, BackgroundJobStatus.timedOut -> palette.failure
        BackgroundJobStatus.queued, BackgroundJobStatus.inProgress -> palette.orange
    }
}

@Composable
private fun filterTitle(filter: BackgroundJobReport.Filter): String = when (filter) {
    BackgroundJobReport.Filter.all -> tr("All")
    BackgroundJobReport.Filter.remotePush -> tr("Remote push")
    BackgroundJobReport.Filter.scheduled -> tr("Scheduled")
    BackgroundJobReport.Filter.maintenance -> tr("Maintenance")
    BackgroundJobReport.Filter.backup -> tr("Backup")
    BackgroundJobReport.Filter.heartbeat -> tr("Heartbeat")
    BackgroundJobReport.Filter.lightning -> tr("Lightning")
    BackgroundJobReport.Filter.recurring -> tr("Recurring")
}

@Composable
private fun jobTitle(jobType: BackgroundJobType): String = when (jobType) {
    BackgroundJobType.maintenance -> tr("Maintenance")
    BackgroundJobType.backupTrigger -> tr("Backup")
    BackgroundJobType.heartbeat -> tr("Heartbeat")
    BackgroundJobType.lightningInvoiceRequest -> tr("Lightning invoice")
    BackgroundJobType.lightningClaimRequest -> tr("Lightning claim")
    BackgroundJobType.recurringPaymentDue -> tr("Recurring payment")
    BackgroundJobType.lightningSendFinished -> tr("Lightning send")
    BackgroundJobType.periodicRefresh -> tr("Background refresh")
    BackgroundJobType.periodicMaintenance -> tr("Scheduled maintenance")
}

@Composable
private fun triggerTitle(trigger: BackgroundJobTrigger): String = when (trigger) {
    BackgroundJobTrigger.scheduled -> tr("Scheduled")
    else -> trigger.label
}

@Composable
private fun launchModeTitle(mode: BackgroundJobLaunchMode): String = when (mode) {
    BackgroundJobLaunchMode.foreground -> tr("Foreground")
    BackgroundJobLaunchMode.minimized -> tr("Minimized")
    BackgroundJobLaunchMode.headless -> tr("Headless")
}

@Composable
private fun statusTitle(status: BackgroundJobStatus): String = when (status) {
    BackgroundJobStatus.queued -> tr("Queued")
    BackgroundJobStatus.inProgress -> tr("In progress")
    BackgroundJobStatus.succeeded -> tr("Succeeded")
    BackgroundJobStatus.failed -> tr("Failed")
    BackgroundJobStatus.timedOut -> tr("Timed out")
}

@Composable
private fun serverReportTitle(report: BackgroundJobServerReport?): String = when (report) {
    BackgroundJobServerReport.reported -> tr("Server report: Delivered")
    BackgroundJobServerReport.failed -> tr("Server report: Failed")
    BackgroundJobServerReport.skipped -> tr("Server report: Skipped")
    null -> tr("Server report: Pending")
}

private fun groupHoursByDay(hours: List<BackgroundJobReport.TimelineHour>, locale: Locale): List<BackgroundDaySection> {
    val sections = mutableListOf<BackgroundDaySection>()
    val calendar = Calendar.getInstance()
    val dayFormatter = DateFormat.getDateInstance(DateFormat.LONG, locale)
    for (hour in hours) {
        val date = Date(hour.hourStartMs)
        calendar.time = date
        val key = "${calendar.get(Calendar.YEAR)}-${calendar.get(Calendar.MONTH)}-${calendar.get(Calendar.DAY_OF_MONTH)}"
        val last = sections.lastOrNull()
        if (last != null && last.dayKey == key) {
            sections[sections.lastIndex] = last.copy(hours = last.hours + hour)
        } else {
            sections.add(BackgroundDaySection(key, dayFormatter.format(date), listOf(hour)))
        }
    }
    return sections
}

private fun formatHour(ms: Long): String = SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))

private fun formatHourRange(startMs: Long, locale: Locale): String {
    val day = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date(startMs))
    return "$day, ${formatHour(startMs)} – ${formatHour(startMs + BackgroundJobReport.HOUR_MS)}"
}

private fun formatTimestamp(ms: Long, locale: Locale): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, locale).format(Date(ms))
