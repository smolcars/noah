package com.noahwallet.services.push

import com.noahwallet.api.generated.models.*
import com.noahwallet.services.background.AppProcessState
import com.noahwallet.services.background.BackgroundJobHistory
import com.noahwallet.services.background.BackgroundJobLaunchMode
import com.noahwallet.services.background.BackgroundJobServerReport
import com.noahwallet.services.background.BackgroundJobStatus
import com.noahwallet.services.background.BackgroundJobTrigger
import com.noahwallet.services.background.BackgroundJobType
import com.noahwallet.services.logging.SafeErrorDescription
import com.noahwallet.services.wallet.WalletExecutionBudget
import com.noahwallet.services.wallet.checkWalletAdmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext

/** The two transports share routing, including status reporting when wallet open fails. */
class PushJobs(
    private val dependencies: Dependencies,
    private val reportAllowanceMillis: Long = REPORT_ALLOWANCE_MILLIS,
    private val history: BackgroundJobHistory? = null,
) {
    companion object {
        /** A settled backup's report may run this long, past the budget if need be: room for its 404 backoff (0.25 + 1 + 2 s); push workers get minutes. */
        const val REPORT_ALLOWANCE_MILLIS = 5_000L
    }

    data class Dependencies(
        val ensureWalletOpen: suspend () -> Unit,
        val maintenance: suspend () -> Unit,
        val createInvoice: suspend (ULong) -> String,
        val submitInvoice: suspend (String, String) -> Unit,
        val claimLightning: suspend () -> Unit,
        val reportMaintenance: suspend (String, Boolean) -> Unit,
        val heartbeat: suspend (String) -> Unit,
        val announceReceived: (Long, String?, String) -> Unit,
        /** [admitted] throws once the caller or budget is revoked; check it between reads and before writing. */
        val refreshWidget: suspend (admitted: () -> Unit) -> Unit,
        val log: (String) -> Unit,
        val backup: suspend () -> Unit,
        val reportBackup: suspend (String, Boolean) -> Unit,
        val recurring: suspend (com.noahwallet.recurring.RecurringBudget) -> Unit = {},
        /** Pending exits' progress; never throws but for cancellation. */
        val progressExits: suspend () -> Unit = {},
        /** Send's journal holds a Lightning payment of Send's own that bark was still paying. Opens nothing. */
        val lightningSendPending: suspend () -> Boolean = { false },
        /** Checks that payment's status once; never pays. True once it is no longer pending. [admitted] as for [refreshWidget]. */
        val checkLightningSend: suspend (admitted: () -> Unit) -> Boolean = { false },
        /** Shows the payment's result in place of the pending-payment service's notification. */
        val showLightningSend: () -> Unit = {},
    )

    suspend fun handle(
        notification: NotificationData,
        recordId: String? = null,
        trigger: BackgroundJobTrigger = BackgroundJobTrigger.fcm,
        launchMode: BackgroundJobLaunchMode = AppProcessState.currentLaunchMode(),
    ) = withContext(
        currentCoroutineContext()[WalletExecutionBudget] ?: WalletExecutionBudget(com.noahwallet.recurring.RecurringBudget.push())
    ) {
        val id = history?.recordStarted(
            id = recordId ?: java.util.UUID.randomUUID().toString(),
            jobType = BackgroundJobType.from(notification),
            trigger = trigger,
            launchMode = launchMode,
        )
        try {
            val softFailure = com.noahwallet.services.wallet.WalletBackgroundActivity.exclusive { handleNotification(notification, id) }
            if (id != null) {
                if (softFailure != null) {
                    history.recordFinished(id, BackgroundJobStatus.failed, SafeErrorDescription.of(softFailure))
                } else {
                    history.recordFinished(id, BackgroundJobStatus.succeeded)
                }
            }
        } catch (cancelled: CancellationException) {
            if (id != null) history.recordFinished(id, BackgroundJobStatus.timedOut)
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // recorded locally, then rethrown
            if (id != null) history.recordFinished(id, BackgroundJobStatus.failed, SafeErrorDescription.of(failure))
            throw failure
        }
    }

    private suspend fun handleNotification(notification: NotificationData, recordId: String?): Exception? {
        val caller = currentCoroutineContext()
        caller.checkWalletAdmission()
        when (notification) {
            is NotificationDataMaintenance -> maintenance(caller, notification, recordId)
            is NotificationDataLightningInvoiceRequest -> invoiceRequest(caller, notification)
            is NotificationDataLightningClaimRequest -> claimRequest(caller, notification)
            is NotificationDataHeartbeat -> return heartbeat(notification, recordId)
            is NotificationDataBackupTrigger -> backupTrigger(caller, notification, recordId)
            is NotificationDataRecurringPaymentDue -> recurringDue(caller)
            is NotificationDataLightningSendFinished -> lightningSendFinished(caller)
        }
        return null
    }

    private suspend fun heartbeat(notification: NotificationDataHeartbeat, recordId: String?): Exception? {
        currentCoroutineContext().checkWalletAdmission()
        return try {
            dependencies.heartbeat(notification.notificationId)
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.reported)
            null
        } catch (cancelled: CancellationException) {
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.skipped)
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // heartbeat is best-effort; record failure locally
            dependencies.log("Failed to answer heartbeat")
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.failed, SafeErrorDescription.of(failure))
            failure
        }
    }

    private suspend fun maintenance(caller: CoroutineContext, notification: NotificationDataMaintenance, recordId: String?) {
        val d = dependencies
        val failure = failureOf {
            d.ensureWalletOpen()
            caller.checkWalletAdmission()
            d.maintenance()
        }
        reportBestEffort("Failed to report maintenance status", recordId) {
            d.reportMaintenance(notification.notificationK1, failure == null)
        }
        if (failure != null) throw failure
        bestEffort("Failed to refresh widget") { d.refreshWidget { caller.checkWalletAdmission() } }
        // Last: exits move only through Noah's own progress (bark's daemon never runs).
        caller.checkWalletAdmission()
        d.progressExits()
    }

    private suspend fun invoiceRequest(caller: CoroutineContext, notification: NotificationDataLightningInvoiceRequest) {
        val d = dependencies
        require(notification.amount >= 0)
        d.ensureWalletOpen()
        caller.checkWalletAdmission()
        val invoice = d.createInvoice(notification.amount.toULong() / 1000u)
        caller.checkWalletAdmission()
        d.submitInvoice(notification.transactionId, invoice)
    }

    private suspend fun claimRequest(caller: CoroutineContext, notification: NotificationDataLightningClaimRequest) {
        val d = dependencies
        require(notification.amountSat >= 0)
        d.ensureWalletOpen()
        caller.checkWalletAdmission()
        d.claimLightning()
        bestEffort("Failed to announce Lightning receive") {
            d.announceReceived(notification.amountSat, notification.amountUsd, notification.paymentHash)
        }
        bestEffort("Failed to refresh widget") { d.refreshWidget { caller.checkWalletAdmission() } }
    }

    private suspend fun backupTrigger(caller: CoroutineContext, notification: NotificationDataBackupTrigger, recordId: String?) {
        val d = dependencies
        var attempted = false
        val failure = failureOf {
            d.ensureWalletOpen()
            caller.checkWalletAdmission()
            attempted = true
            d.backup()
        }
        // A backup that settled is reported even after the budget; only its report gets the allowance.
        if (!attempted) caller.checkWalletAdmission()
        withReportAllowance("Failed to report backup status", recordId) { d.reportBackup(notification.notificationK1, failure == null) }
        if (failure != null) throw failure
    }

    private suspend fun recurringDue(caller: CoroutineContext) = com.noahwallet.recurring.RecurringPushDeadline().run { budget ->
        val d = dependencies
        currentCoroutineContext().ensureActive()
        caller.checkWalletAdmission()
        requireBudget(budget)
        d.ensureWalletOpen()
        currentCoroutineContext().ensureActive()
        caller.checkWalletAdmission()
        requireBudget(budget)
        d.recurring(budget)
        caller.checkWalletAdmission()
        requireBudget(budget)
        bestEffort("Failed to refresh widget") {
            d.refreshWidget {
                caller.checkWalletAdmission()
                requireBudget(budget)
            }
        }
    }

    private suspend fun lightningSendFinished(caller: CoroutineContext) {
        val d = dependencies
        // Nothing of Send's own is being paid (a recurring payment, or a result already recorded).
        if (!d.lightningSendPending()) return
        d.ensureWalletOpen()
        caller.checkWalletAdmission()
        if (!d.checkLightningSend { caller.checkWalletAdmission() }) return
        bestEffort("Failed to show the payment result") { d.showLightningSend() }
        bestEffort("Failed to refresh widget") { d.refreshWidget { caller.checkWalletAdmission() } }
    }

    private fun requireBudget(budget: com.noahwallet.recurring.RecurringBudget) {
        if (!budget.available) throw CancellationException()
    }

    /** What [block] threw, so it can be reported before it's rethrown; cancellation propagates. */
    private suspend fun failureOf(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // reported to the server, then rethrown
        failure
    }

    /** Bounded by its own timeout instead of the push budget; caller cancellation still stops it. */
    private suspend fun withReportAllowance(message: String, recordId: String?, block: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        try {
            withTimeout(reportAllowanceMillis) { block() }
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.reported)
        } catch (timeout: TimeoutCancellationException) {
            dependencies.log(message)
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.failed, SafeErrorDescription.of(timeout))
        } catch (cancelled: CancellationException) {
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.skipped)
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // report failure is logged and recorded locally
            dependencies.log(message)
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.failed, SafeErrorDescription.of(failure))
        }
    }

    private suspend fun reportBestEffort(message: String, recordId: String?, block: suspend () -> Unit) {
        currentCoroutineContext().checkWalletAdmission()
        try {
            block()
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.reported)
        } catch (cancelled: CancellationException) {
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.skipped)
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // report failure is logged and recorded locally
            dependencies.log(message)
            if (recordId != null) history?.recordServerReport(recordId, BackgroundJobServerReport.failed, SafeErrorDescription.of(failure))
        }
    }

    private suspend fun bestEffort(message: String, block: suspend () -> Unit) {
        currentCoroutineContext().checkWalletAdmission()
        try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (@Suppress("TooGenericExceptionCaught") _: Exception) { dependencies.log(message) }
    }
}
