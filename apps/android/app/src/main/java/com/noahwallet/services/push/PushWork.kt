package com.noahwallet.services.push

import android.content.Context
import androidx.work.*
import com.noahwallet.api.generated.models.NotificationData
import com.noahwallet.services.AppServices
import com.noahwallet.services.background.AppProcessState
import com.noahwallet.services.background.BackgroundJobHistory
import com.noahwallet.services.background.BackgroundJobTrigger
import com.noahwallet.services.background.BackgroundJobType
import com.noahwallet.services.logging.AppLog
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object PushWork {
    internal const val PAYLOAD = "payload"
    internal const val RECORD_ID = "record_id"
    internal const val TRIGGER = "trigger"
    internal const val WORK_KEY = "work_key"
    fun enqueue(
        context: Context,
        notification: NotificationData,
        expedited: Boolean,
        trigger: BackgroundJobTrigger = BackgroundJobTrigger.fcm,
    ) {
        val payload = PushPayload.encode(notification)
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }
        val workKey = "push-$digest"
        val recordId = BackgroundJobHistory.shared(context).recordQueued(
            jobType = BackgroundJobType.from(notification),
            trigger = trigger,
            workKey = workKey,
            launchMode = AppProcessState.currentLaunchMode(),
        )
        val work = OneTimeWorkRequestBuilder<PushWorker>().addTag("noah-push")
            .setInputData(workDataOf(PAYLOAD to payload, RECORD_ID to recordId, TRIGGER to trigger.wireName, WORK_KEY to workKey))
        if (expedited) work.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        // Coalesce duplicate deliveries while the same job is pending/running.
        WorkManager.getInstance(context).enqueueUniqueWork(workKey, ExistingWorkPolicy.KEEP, work.build())
    }

    fun register(context: Context) {
        val work = OneTimeWorkRequestBuilder<PushRegistrationWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        // An endpoint/token callback arriving during registration must get its own turn.
        WorkManager.getInstance(context).enqueueUniqueWork("push-registration", ExistingWorkPolicy.APPEND_OR_REPLACE, work)
    }
}

class PushWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val log = AppLog(applicationContext, "push")
        val history = BackgroundJobHistory.shared(applicationContext)
        val workKey = inputData.getString(PushWork.WORK_KEY)
        return try {
            val payload = inputData.getString(PushWork.PAYLOAD) ?: return Result.failure()
            val recordId = inputData.getString(PushWork.RECORD_ID)
            val trigger = inputData.getString(PushWork.TRIGGER)?.let(BackgroundJobTrigger::fromWire) ?: BackgroundJobTrigger.fcm
            PushRuntime(applicationContext, AppServices.shared(applicationContext)).jobs.handle(PushPayload.decode(payload), recordId, trigger)
            log.i("Push job finished")
            Result.success()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            // Don't replay an ambiguously completed wallet operation. The server coordinates later work.
            log.w("Push job failed")
            Result.failure()
        } finally {
            if (workKey != null) history.releaseWorkKey(workKey)
        }
    }

    // WorkManager uses a foreground service for expedited work on Android < 12.
    override suspend fun getForegroundInfo(): ForegroundInfo = PushNotifications.foreground(applicationContext)
}

class PushRegistrationWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        PushRuntime(applicationContext, AppServices.shared(applicationContext)).register()
        Result.success()
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) {
        AppLog(applicationContext, "push").w("Push registration failed; queued for retry")
        Result.retry()
    }
}
