import SwiftUI

/// Advanced → Background jobs: list and hourly timeline of silent pushes and scheduled background jobs.
struct BackgroundJobsView: View {
    private enum Mode: String, CaseIterable, Identifiable {
        case list, timeline
        var id: Self { self }
    }

    private enum Sheet: Identifiable, Equatable {
        case hour(BackgroundJobReport.TimelineHour)
        case clear

        var id: String {
            switch self {
            case .hour(let hour): "hour-\(hour.hourStartMs)"
            case .clear: "clear"
            }
        }
    }

    @Environment(\.locale) private var locale
    @Environment(\.settings) private var settings
    @State private var records: [BackgroundJobRecord] = []
    @State private var refreshedAtMs = BackgroundJobHistory.nowMs()
    @State private var mode: Mode = .list
    @State private var filter: BackgroundJobReport.Filter = .all
    @State private var sheet: Sheet?
    @State private var file: SharedFile?
    @State private var sharing = false
    @State private var error: String?
    @State private var haptics = OnboardingHaptics()

    private var language: String { locale.identifier }
    private var filtered: [BackgroundJobRecord] { BackgroundJobReport.filter(records, by: filter) }
    private var summary: BackgroundJobReport.Summary { BackgroundJobReport.summary(of: filtered) }
    private var staleness: BackgroundJobReport.Staleness {
        BackgroundJobReport.staleness(of: records, nowMs: refreshedAtMs)
    }

    var body: some View {
        SettingsScroll(line: L10n.text("Silent pushes and scheduled jobs on this device.", locale: language)) {
            if let error { SettingsFine(text: L10n.text(error, locale: language), failure: true) }
            if records.isEmpty {
                emptyState
            } else {
                summaryCard
                modePicker
                filterRow
                if filtered.isEmpty {
                    SettingsFine(text: L10n.text("No matching background jobs.", locale: language))
                } else if mode == .list {
                    listContent
                } else {
                    timelineContent
                }
                footerSection
            }
        }
        .settingsChrome("Background jobs") {
            Button(action: reload) {
                if settings.wide {
                    ActivityCircleIcon(systemName: "arrow.clockwise")
                } else {
                    Label(L10n.text("Refresh background jobs", locale: language), systemImage: "arrow.clockwise")
                }
            }
            .accessibilityLabel(Text(verbatim: L10n.text("Refresh background jobs", locale: language)))
            .accessibilityIdentifier("background-jobs-refresh")
            if !records.isEmpty {
                Button(action: share) {
                    if settings.wide {
                        ActivityCircleIcon(systemName: "square.and.arrow.up")
                    } else {
                        Label(L10n.text("Share background jobs", locale: language), systemImage: "square.and.arrow.up")
                    }
                }
                .accessibilityLabel(Text(verbatim: L10n.text("Share background jobs", locale: language)))
                .accessibilityIdentifier("background-jobs-share")
            }
        }
        .onboardingHaptics(haptics)
        .task { reload() }
        .refreshable { reload() }
        .sheet(isPresented: $sharing, onDismiss: { file?.discard(); file = nil }) {
            if let file { FileShareSheet(file: file) }
        }
        .settingsSheet(item: $sheet) { item in
            sheetContent(item)
        }
    }

    @ViewBuilder
    private func sheetContent(_ item: Sheet) -> some View {
        switch item {
        case .hour(let hour):
            SettingsSheetBody(title: hourRangeLabel(hour.hourStartMs)) {
                VStack(spacing: 10) {
                    ForEach(hour.records.reversed()) { record in
                        recordCard(record)
                    }
                }
                .padding(.top, 10)
            } actions: {
                Button(L10n.text("Close", locale: language)) { sheet = nil }
                    .buttonStyle(SettingsActionStyle())
            }
        case .clear:
            SettingsSheetBody(title: L10n.text("Clear job history?", locale: language),
                              line: L10n.text("This removes the local background job report on this device.", locale: language)) {
                EmptyView()
            } actions: {
                SettingsSheetButtons(cancel: L10n.text("Cancel", locale: language), action: L10n.text("Clear", locale: language),
                                     destructive: true, actionID: "background-jobs-clear-confirm", onCancel: { sheet = nil }) {
                    BackgroundJobHistory.shared.clear()
                    records = []
                    refreshedAtMs = BackgroundJobHistory.nowMs()
                    sheet = nil
                    haptics.play(.success)
                }
            }
        }
    }

    private var emptyState: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(verbatim: L10n.text("No background jobs recorded yet.", locale: language))
                .noahText(SettingsText.value)
                .foregroundStyle(NoahTokens.Colors.foreground)
            Text(verbatim: L10n.text("Silent pushes and scheduled background jobs appear here when this device runs them.", locale: language))
                .noahText(SettingsText.line)
                .foregroundStyle(NoahTokens.Colors.muted)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(NoahTokens.Colors.soft, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .padding(.top, 16)
    }

    private var summaryCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                summaryMetric(L10n.text("Recorded", locale: language), count: summary.total, color: NoahTokens.Colors.foreground)
                summaryMetric(L10n.text("Succeeded", locale: language), count: summary.succeeded, color: Self.successColor)
                summaryMetric(
                    L10n.text("Issues", locale: language),
                    count: summary.failed + summary.incomplete,
                    color: (summary.failed + summary.incomplete) > 0 ? NoahTokens.Colors.failure : NoahTokens.Colors.muted)
            }
            if summary.reportFailed > 0 {
                Text(verbatim: L10n.text("Some jobs couldn’t report back to the server.", locale: language))
                    .noahText(HomeText.footnote)
                    .foregroundStyle(NoahTokens.Colors.orangeText)
            }
            if staleness.scheduledStale {
                Text(verbatim: L10n.text("No scheduled background jobs in over 2 days.", locale: language))
                    .noahText(HomeText.footnote)
                    .foregroundStyle(NoahTokens.Colors.orangeText)
            }
            if staleness.remotePushStale {
                Text(verbatim: L10n.text("No remote push jobs in over 2 days.", locale: language))
                    .noahText(HomeText.footnote)
                    .foregroundStyle(NoahTokens.Colors.orangeText)
            }
        }
        .padding(16)
        .background(NoahTokens.Colors.soft, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .padding(.top, 16)
    }

    private func summaryMetric(_ label: String, count: Int, color: Color) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(verbatim: "\(count)")
                .font(.system(size: 22, weight: .semibold).monospacedDigit())
                .foregroundStyle(color)
            Text(verbatim: label)
                .noahText(HomeText.footnote)
                .foregroundStyle(NoahTokens.Colors.muted)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var modePicker: some View {
        HStack(spacing: 6) {
            ForEach(Mode.allCases) { item in
                let selected = mode == item
                Button {
                    haptics.play(.selection)
                    mode = item
                } label: {
                    Text(verbatim: item == .list ? L10n.text("List", locale: language) : L10n.text("Timeline", locale: language))
                        .noahText(HomeText.section)
                        .foregroundStyle(selected ? NoahTokens.Colors.background : NoahTokens.Colors.foreground)
                        .frame(maxWidth: .infinity)
                        .frame(height: 36)
                        .background(
                            selected ? NoahTokens.Colors.foreground : Color.clear,
                            in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityIdentifier("background-jobs-mode-\(item.rawValue)")
            }
        }
        .padding(4)
        .background(NoahTokens.Colors.soft, in: RoundedRectangle(cornerRadius: 15, style: .continuous))
        .padding(.top, 14)
    }

    private var filterRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(BackgroundJobReport.Filter.allCases) { item in
                    let selected = filter == item
                    Button {
                        haptics.play(.selection)
                        filter = item
                    } label: {
                        Text(verbatim: filterTitle(item))
                            .noahText(HomeText.footnote)
                            .foregroundStyle(selected ? NoahTokens.Colors.background : NoahTokens.Colors.foreground)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 7)
                            .background(
                                selected ? NoahTokens.Colors.foreground : NoahTokens.Colors.soft,
                                in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityIdentifier("background-jobs-filter-\(item.rawValue)")
                }
            }
            .padding(.vertical, 2)
        }
        .padding(.top, 12)
    }

    private var listContent: some View {
        LazyVStack(spacing: 10) {
            ForEach(filtered) { record in
                recordCard(record)
            }
        }
        .padding(.top, 14)
    }

    private var timelineContent: some View {
        let hours = BackgroundJobReport.timelineHours(of: filtered, nowMs: refreshedAtMs)
        let days = groupByDay(hours)
        return VStack(alignment: .leading, spacing: 14) {
            Text(verbatim: L10n.text("Empty hours mean this device ran no matching background job.", locale: language))
                .noahText(HomeText.footnote)
                .foregroundStyle(NoahTokens.Colors.muted)
                .padding(.top, 12)
            LazyVStack(alignment: .leading, spacing: 14) {
                ForEach(days, id: \.dayKey) { section in
                    VStack(alignment: .leading, spacing: 6) {
                        Text(verbatim: section.title)
                            .noahText(HomeText.section)
                            .foregroundStyle(NoahTokens.Colors.muted)
                        ForEach(section.hours) { hour in
                            timelineRow(hour)
                        }
                    }
                }
            }
        }
    }

    private func timelineRow(_ hour: BackgroundJobReport.TimelineHour) -> some View {
        let date = Date(timeIntervalSince1970: Double(hour.hourStartMs) / 1_000)
        return Button {
            guard !hour.records.isEmpty else { return }
            haptics.play(.light)
            sheet = .hour(hour)
        } label: {
            HStack(spacing: 8) {
                Text(verbatim: hourLabel(date))
                    .font(.system(size: 11.5, design: .monospaced))
                    .foregroundStyle(NoahTokens.Colors.muted)
                    .frame(width: 44, alignment: .leading)
                if hour.records.isEmpty {
                    RoundedRectangle(cornerRadius: 4, style: .continuous)
                        .fill(NoahTokens.Colors.soft)
                        .frame(height: 22)
                } else {
                    HStack(spacing: 3) {
                        ForEach(hour.records) { record in
                            let duration = record.durationMs.map { " " + BackgroundJobReport.formatDuration(ms: $0) } ?? ""
                            Text(verbatim: "\(jobTitle(record.jobType))\(duration)")
                                .font(.system(size: 10.5, weight: .semibold))
                                .foregroundStyle(.white)
                                .lineLimit(1)
                                .padding(.horizontal, 6)
                                .frame(maxWidth: .infinity, minHeight: 22, maxHeight: 22)
                                .background(statusColor(record), in: RoundedRectangle(cornerRadius: 5, style: .continuous))
                        }
                    }
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(hour.records.isEmpty)
    }

    private func recordCard(_ record: BackgroundJobRecord) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            recordCardHeader(record)
            recordCardMeta(record)
            recordCardDetails(record)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(NoahTokens.Colors.soft, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
    }

    private func recordCardHeader(_ record: BackgroundJobRecord) -> some View {
        HStack(spacing: 8) {
            Circle()
                .fill(statusColor(record))
                .frame(width: 8, height: 8)
            Text(verbatim: jobTitle(record.jobType))
                .noahText(SettingsText.value)
                .foregroundStyle(NoahTokens.Colors.foreground)
            Spacer(minLength: 8)
            Text(verbatim: statusTitle(record.status))
                .noahText(HomeText.footnote)
                .foregroundStyle(statusColor(record))
        }
    }

    private func recordCardMeta(_ record: BackgroundJobRecord) -> some View {
        let duration = record.durationMs.map { BackgroundJobReport.formatDuration(ms: $0) } ?? "—"
        let suffix = record.launchMode.map { " · \(launchModeTitle($0))" } ?? ""
        return Text(verbatim: "\(timestampLabel(record.receivedAtMs)) · \(duration) · \(triggerTitle(record.trigger))\(suffix)")
            .font(.system(size: 12, design: .monospaced))
            .foregroundStyle(NoahTokens.Colors.muted)
    }

    @ViewBuilder
    private func recordCardDetails(_ record: BackgroundJobRecord) -> some View {
        if let delay = record.queueDelayMs, delay >= 1_000 {
            Text(verbatim: L10n.text("Queued {duration}", BackgroundJobReport.formatDuration(ms: delay), locale: language))
                .noahText(HomeText.footnote)
                .foregroundStyle(NoahTokens.Colors.orangeText)
        }
        if record.status == .inProgress {
            Text(verbatim: L10n.text("Still running or interrupted by the system.", locale: language))
                .noahText(HomeText.footnote)
                .foregroundStyle(NoahTokens.Colors.orangeText)
        }
        if record.jobType.expectsServerReport {
            Text(verbatim: serverReportText(record.serverReport))
                .noahText(HomeText.footnote)
                .foregroundStyle(record.serverReport == .failed || record.serverReport == .skipped
                    ? NoahTokens.Colors.orangeText : NoahTokens.Colors.muted)
        }
        if let errorMessage = record.errorMessage, !errorMessage.isEmpty {
            Text(verbatim: errorMessage)
                .font(.system(size: 11.5, design: .monospaced))
                .foregroundStyle(NoahTokens.Colors.failure)
                .textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var footerSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            SettingsFine(text: L10n.text("Exported reports never include your phrase, keys or push tokens.", locale: language))
            Button {
                haptics.play(.light)
                sheet = .clear
            } label: {
                Text(verbatim: L10n.text("Clear history", locale: language))
                    .noahText(HomeText.section)
                    .foregroundStyle(NoahTokens.Colors.failure)
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("background-jobs-clear")
        }
        .padding(.top, 8)
    }

    private func reload() {
        error = nil
        records = BackgroundJobHistory.shared.records()
        refreshedAtMs = BackgroundJobHistory.nowMs()
    }

    private func share() {
        Task {
            do {
                file = try await SharedFile.backgroundJobHistory(appVersion: AppServices.shared.appVersion)
                sharing = true
            } catch {
                self.error = "Couldn't prepare the file for sharing. Please try again."
            }
        }
    }

    private struct DaySection {
        let dayKey: String
        let title: String
        let hours: [BackgroundJobReport.TimelineHour]
    }

    private func groupByDay(_ hours: [BackgroundJobReport.TimelineHour]) -> [DaySection] {
        var sections: [DaySection] = []
        let calendar = Calendar.current
        for hour in hours {
            let date = Date(timeIntervalSince1970: Double(hour.hourStartMs) / 1_000)
            let parts = calendar.dateComponents([.year, .month, .day], from: date)
            let key = "\(parts.year ?? 0)-\(parts.month ?? 0)-\(parts.day ?? 0)"
            if sections.last?.dayKey == key {
                sections[sections.count - 1] = DaySection(dayKey: key, title: sections[sections.count - 1].title,
                                                          hours: sections[sections.count - 1].hours + [hour])
            } else {
                let title = date.formatted(.dateTime.year().month(.wide).day().locale(locale))
                sections.append(DaySection(dayKey: key, title: title, hours: [hour]))
            }
        }
        return sections
    }

    private func hourLabel(_ date: Date) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "HH:mm"
        return formatter.string(from: date)
    }

    private func hourRangeLabel(_ startMs: Int64) -> String {
        let start = Date(timeIntervalSince1970: Double(startMs) / 1_000)
        let end = Date(timeIntervalSince1970: Double(startMs + BackgroundJobReport.hourMs) / 1_000)
        return "\(start.formatted(.dateTime.month(.abbreviated).day().locale(locale))), \(hourLabel(start)) – \(hourLabel(end))"
    }

    private func timestampLabel(_ ms: Int64) -> String {
        Date(timeIntervalSince1970: Double(ms) / 1_000)
            .formatted(.dateTime.month(.abbreviated).day().hour().minute().second().locale(locale))
    }

    private func filterTitle(_ filter: BackgroundJobReport.Filter) -> String {
        switch filter {
        case .all: L10n.text("All", locale: language)
        case .remotePush: L10n.text("Remote push", locale: language)
        case .scheduled: L10n.text("Scheduled", locale: language)
        case .maintenance: L10n.text("Maintenance", locale: language)
        case .backup: L10n.text("Backup", locale: language)
        case .heartbeat: L10n.text("Heartbeat", locale: language)
        case .lightning: L10n.text("Lightning", locale: language)
        case .recurring: L10n.text("Recurring", locale: language)
        }
    }

    private func jobTitle(_ jobType: BackgroundJobType) -> String {
        switch jobType {
        case .maintenance: L10n.text("Maintenance", locale: language)
        case .backupTrigger: L10n.text("Backup", locale: language)
        case .heartbeat: L10n.text("Heartbeat", locale: language)
        case .lightningInvoiceRequest: L10n.text("Lightning invoice", locale: language)
        case .lightningClaimRequest: L10n.text("Lightning claim", locale: language)
        case .recurringPaymentDue: L10n.text("Recurring payment", locale: language)
        case .lightningSendFinished: L10n.text("Lightning send", locale: language)
        case .periodicRefresh: L10n.text("Background refresh", locale: language)
        case .periodicMaintenance: L10n.text("Scheduled maintenance", locale: language)
        }
    }

    private func triggerTitle(_ trigger: BackgroundJobTrigger) -> String {
        switch trigger {
        case .scheduled: L10n.text("Scheduled", locale: language)
        default: trigger.label
        }
    }

    private func launchModeTitle(_ mode: BackgroundJobLaunchMode) -> String {
        switch mode {
        case .foreground: L10n.text("Foreground", locale: language)
        case .minimized: L10n.text("Minimized", locale: language)
        case .headless: L10n.text("Headless", locale: language)
        }
    }

    private func statusTitle(_ status: BackgroundJobStatus) -> String {
        switch status {
        case .queued: L10n.text("Queued", locale: language)
        case .inProgress: L10n.text("In progress", locale: language)
        case .succeeded: L10n.text("Succeeded", locale: language)
        case .failed: L10n.text("Failed", locale: language)
        case .timedOut: L10n.text("Timed out", locale: language)
        }
    }

    private func serverReportText(_ report: BackgroundJobServerReport?) -> String {
        switch report {
        case .reported: L10n.text("Server report: Delivered", locale: language)
        case .failed: L10n.text("Server report: Failed", locale: language)
        case .skipped: L10n.text("Server report: Skipped", locale: language)
        case nil: L10n.text("Server report: Pending", locale: language)
        }
    }

    private func statusColor(_ record: BackgroundJobRecord) -> Color {
        switch record.status {
        case .succeeded:
            record.serverReport == .failed ? NoahTokens.Colors.orange : Self.successColor
        case .failed, .timedOut:
            NoahTokens.Colors.failure
        case .queued, .inProgress:
            NoahTokens.Colors.orange
        }
    }

    private static let successColor = Color(hex: 0x22C55E)
}
