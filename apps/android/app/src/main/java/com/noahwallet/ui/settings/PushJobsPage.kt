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
import com.noahwallet.services.push.*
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

private enum class PushJobsMode { list, timeline }

private data class PushDaySection(
    val dayKey: String,
    val title: String,
    val hours: List<PushJobReport.TimelineHour>,
)

/** Advanced → Push jobs: list and hourly timeline of silent push jobs received by this device. */
@Composable
internal fun PushJobsPage(model: AppModel, nav: SettingsNav) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val locale = Locale.forLanguageTag(model.localeIdentifier)
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf<List<PushJobRecord>>(emptyList()) }
    var mode by rememberSaveable { mutableStateOf(PushJobsMode.list) }
    var filter by rememberSaveable { mutableStateOf(PushJobReport.Filter.all) }
    var selectedHour by remember { mutableStateOf<PushJobReport.TimelineHour?>(null) }
    var confirmingClear by remember { mutableStateOf(false) }

    suspend fun reload() {
        records = withContext(Dispatchers.IO) { PushJobHistory.shared(context).records() }
    }

    LaunchedEffect(Unit) { reload() }

    val shareReport = rememberPushJobsShare(model)
    val filtered = remember(records, filter) { PushJobReport.filter(records, filter) }
    val summary = remember(filtered) { PushJobReport.summary(filtered) }

    SettingsFrame(
        tr("Push jobs"),
        nav.back,
        line = tr("Silent pushes received by this device and their outcomes."),
        actions = {
            BarButton(SettingsIcons.refresh, tr("Refresh push jobs"), Modifier.testTag("push-jobs-refresh")) {
                haptics.light(); scope.launch { reload() }
            }
            if (records.isNotEmpty()) {
                BarButton(SettingsIcons.share, tr("Share push jobs"), Modifier.testTag("push-jobs-share")) {
                    haptics.light(); shareReport()
                }
            }
        },
    ) {
        PushJobsBody(
            records, filtered, summary, mode, filter, locale,
            onMode = { haptics.selection(); mode = it },
            onFilter = { haptics.selection(); filter = it },
            onHour = { haptics.light(); selectedHour = it },
            onClear = { haptics.light(); confirmingClear = true },
        )
    }

    PushJobsSheets(
        selectedHour, confirmingClear, locale,
        onDismissHour = { selectedHour = null },
        onDismissClear = { confirmingClear = false },
        onConfirmClear = { close ->
            scope.launch {
                withContext(Dispatchers.IO) { PushJobHistory.shared(context).clear() }
                records = emptyList(); haptics.success(); close()
            }
        },
    )
}

@Composable
private fun PushJobsBody(
    records: List<PushJobRecord>,
    filtered: List<PushJobRecord>,
    summary: PushJobReport.Summary,
    mode: PushJobsMode,
    filter: PushJobReport.Filter,
    locale: Locale,
    onMode: (PushJobsMode) -> Unit,
    onFilter: (PushJobReport.Filter) -> Unit,
    onHour: (PushJobReport.TimelineHour) -> Unit,
    onClear: () -> Unit,
) {
    if (records.isEmpty()) {
        PushJobsEmptyState()
        return
    }
    PushJobsSummaryCard(summary)
    PushJobsModePicker(mode, onMode)
    PushJobsFilterRow(filter, onFilter)
    if (filtered.isEmpty()) {
        FinePrint(tr("No matching push jobs."))
    } else if (mode == PushJobsMode.list) {
        Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            filtered.forEach { record -> PushJobRecordCard(record, locale) }
        }
    } else {
        PushJobsTimelineContent(filtered, locale, onHour)
    }
    PushJobsFooter(onClear)
}

@Composable
private fun PushJobsSheets(
    selectedHour: PushJobReport.TimelineHour?,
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
                hour.records.asReversed().forEach { record -> PushJobRecordCard(record, locale) }
            }
            Row(Modifier.fillMaxWidth().padding(top = 18.dp)) {
                FootPill(tr("Close"), onClick = close)
            }
        }
    }

    if (confirmingClear) {
        SettingsSheet(
            onDismissClear,
            tr("Clear push history?"),
            tr("This removes the local push job report on this device."),
        ) { close ->
            SheetActions(
                tr("Cancel"),
                tr("Clear"),
                onCancel = close,
                danger = true,
                confirmTag = "push-jobs-clear-confirm",
                onConfirm = { onConfirmClear(close) },
            )
        }
    }
}

@Composable
private fun rememberPushJobsShare(model: AppModel): () -> Unit {
    val context = LocalContext.current
    val share = rememberFileShare(model, tr("Share push jobs"), "application/json")
    return {
        share {
            val scratch = model.services.scratch
            val folder = scratch.makeFolder("share-push-jobs")
            runCatching {
                val content = PushJobHistory.shared(context).exportJson(BuildConfig.VERSION_NAME)
                val file = File(folder, "noah-push-jobs.json").apply { writeText(content) }
                SharedFile(file) { scratch.discard(folder) }
            }.onFailure { scratch.discard(folder) }.getOrThrow()
        }
    }
}

@Composable
private fun PushJobsEmptyState() {
    val palette = LocalPalette.current
    Column(
        Modifier.padding(top = 16.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(tr("No push jobs recorded yet."), style = SettingsType.row, color = palette.foreground)
        Text(
            tr("Silent pushes from Noah’s server appear here when your device receives them."),
            style = HomeType.line,
            color = palette.muted,
        )
    }
}

@Composable
private fun PushJobsSummaryCard(summary: PushJobReport.Summary) {
    val palette = LocalPalette.current
    val issues = summary.failed + summary.incomplete
    Column(
        Modifier.padding(top = 16.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(18.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SummaryMetric(tr("Received"), summary.total, palette.foreground, Modifier.weight(1f))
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
private fun PushJobsModePicker(mode: PushJobsMode, onSelect: (PushJobsMode) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.padding(top = 14.dp).fillMaxWidth().background(palette.soft, RoundedCornerShape(15.dp)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (item in PushJobsMode.entries) {
            val selected = mode == item
            val label = if (item == PushJobsMode.list) tr("List") else tr("Timeline")
            Box(
                Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (selected) palette.foreground else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(item) }
                    .testTag("push-jobs-mode-${item.name}"),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = HomeType.header, color = if (selected) palette.background else palette.foreground)
            }
        }
    }
}

@Composable
private fun PushJobsFilterRow(selected: PushJobReport.Filter, onSelect: (PushJobReport.Filter) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.padding(top = 12.dp).fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in PushJobReport.Filter.entries) {
            val on = selected == item
            Box(
                Modifier.clip(RoundedCornerShape(50))
                    .background(if (on) palette.foreground else palette.soft)
                    .clickable(role = Role.Button) { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 7.dp)
                    .testTag("push-jobs-filter-${item.name}"),
            ) {
                Text(filterTitle(item), style = HomeType.small, color = if (on) palette.background else palette.foreground)
            }
        }
    }
}

@Composable
private fun PushJobsTimelineContent(
    records: List<PushJobRecord>,
    locale: Locale,
    onHourClick: (PushJobReport.TimelineHour) -> Unit,
) {
    val palette = LocalPalette.current
    val hours = remember(records) { PushJobReport.timelineHours(records, System.currentTimeMillis()) }
    val days = remember(hours, locale) { groupHoursByDay(hours, locale) }
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(
            tr("Empty hours mean this device received no matching push."),
            style = HomeType.small,
            color = palette.muted,
        )
        days.forEach { section ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(section.title, style = HomeType.header, color = palette.muted)
                section.hours.forEach { hour ->
                    PushJobTimelineRow(hour) { onHourClick(hour) }
                }
            }
        }
    }
}

@Composable
private fun PushJobTimelineRow(hour: PushJobReport.TimelineHour, onClick: () -> Unit) {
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
                    val duration = record.durationMs?.let { " " + PushJobReport.formatDuration(it) }.orEmpty()
                    Box(
                        Modifier.weight(1f).height(22.dp)
                            .background(recordStatusColor(record), RoundedCornerShape(5.dp))
                            .padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${record.jobType.shortTitle}$duration",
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
private fun PushJobRecordCard(record: PushJobRecord, locale: Locale) {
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
        val duration = record.durationMs?.let(PushJobReport::formatDuration) ?: "—"
        Text(
            "${formatTimestamp(record.receivedAtMs, locale)} · $duration · ${record.transport.label}",
            style = SettingsType.log.copy(fontFamily = FontFamily.Monospace),
            color = palette.muted,
        )
        val delay = record.queueDelayMs
        if (delay != null && delay >= 1_000L) {
            Text(
                tr("Queued {duration}", PushJobReport.formatDuration(delay)),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (record.status == PushJobStatus.inProgress) {
            Text(
                tr("Still running or interrupted by the system."),
                style = HomeType.small,
                color = palette.orangeText,
            )
        }
        if (record.jobType.expectsServerReport) {
            val reportColor = if (record.serverReport == PushJobServerReport.failed || record.serverReport == PushJobServerReport.skipped) {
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
private fun PushJobsFooter(onClear: () -> Unit) {
    val palette = LocalPalette.current
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        FinePrint(tr("Exported reports never include your phrase, keys or push tokens."))
        Text(
            tr("Clear history"),
            Modifier.clickable(role = Role.Button, onClick = onClear).padding(vertical = 4.dp).testTag("push-jobs-clear"),
            style = HomeType.header,
            color = palette.failure,
        )
    }
}

@Composable
private fun recordStatusColor(record: PushJobRecord): Color {
    val palette = LocalPalette.current
    return when (record.status) {
        PushJobStatus.succeeded -> if (record.serverReport == PushJobServerReport.failed) palette.orange else SuccessGreen
        PushJobStatus.failed, PushJobStatus.timedOut -> palette.failure
        PushJobStatus.queued, PushJobStatus.inProgress -> palette.orange
    }
}

@Composable
private fun filterTitle(filter: PushJobReport.Filter): String = when (filter) {
    PushJobReport.Filter.all -> tr("All")
    PushJobReport.Filter.maintenance -> tr("Maintenance")
    PushJobReport.Filter.backup -> tr("Backup")
    PushJobReport.Filter.heartbeat -> tr("Heartbeat")
    PushJobReport.Filter.lightning -> tr("Lightning")
    PushJobReport.Filter.recurring -> tr("Recurring")
}

@Composable
private fun jobTitle(jobType: PushJobType): String = when (jobType) {
    PushJobType.maintenance -> tr("Maintenance")
    PushJobType.backupTrigger -> tr("Backup")
    PushJobType.heartbeat -> tr("Heartbeat")
    PushJobType.lightningInvoiceRequest -> tr("Lightning invoice")
    PushJobType.lightningClaimRequest -> tr("Lightning claim")
    PushJobType.recurringPaymentDue -> tr("Recurring payment")
    PushJobType.lightningSendFinished -> tr("Lightning send")
}

@Composable
private fun statusTitle(status: PushJobStatus): String = when (status) {
    PushJobStatus.queued -> tr("Queued")
    PushJobStatus.inProgress -> tr("In progress")
    PushJobStatus.succeeded -> tr("Succeeded")
    PushJobStatus.failed -> tr("Failed")
    PushJobStatus.timedOut -> tr("Timed out")
}

@Composable
private fun serverReportTitle(report: PushJobServerReport?): String = when (report) {
    PushJobServerReport.reported -> tr("Server report: Delivered")
    PushJobServerReport.failed -> tr("Server report: Failed")
    PushJobServerReport.skipped -> tr("Server report: Skipped")
    null -> tr("Server report: Pending")
}

private fun groupHoursByDay(hours: List<PushJobReport.TimelineHour>, locale: Locale): List<PushDaySection> {
    val sections = mutableListOf<PushDaySection>()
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
            sections.add(PushDaySection(key, dayFormatter.format(date), listOf(hour)))
        }
    }
    return sections
}

private fun formatHour(ms: Long): String = SimpleDateFormat("HH:00", Locale.US).format(Date(ms))

private fun formatHourRange(startMs: Long, locale: Locale): String {
    val day = DateFormat.getDateInstance(DateFormat.MEDIUM, locale).format(Date(startMs))
    return "$day, ${formatHour(startMs)} – ${formatHour(startMs + PushJobReport.HOUR_MS)}"
}

private fun formatTimestamp(ms: Long, locale: Locale): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM, locale).format(Date(ms))
