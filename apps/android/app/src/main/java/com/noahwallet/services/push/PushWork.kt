package com.noahwallet.services.push

import android.content.Context
import androidx.work.*
import com.noahwallet.api.generated.models.NotificationData
import com.noahwallet.services.AppServices
import com.noahwallet.services.logging.AppLog
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

object PushWork {
    internal const val PAYLOAD = "payload"
    internal const val RECORD_ID = "record_id"
    internal const val TRANSPORT = "transport"
    internal const val WORK_KEY = "work_key"
    fun enqueue(
        context: Context,
        notification: NotificationData,
        expedited: Boolean,
        transport: PushJobTransport = PushJobTransport.fcm,
    ) {
        val payload = PushPayload.encode(notification)
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }
        val workKey = "push-$digest"
        val recordId = PushJobHistory.shared(context).recordQueued(
            jobType = PushJobType.from(notification),
            transport = transport,
            workKey = workKey,
        )
        val work = OneTimeWorkRequestBuilder<PushWorker>().addTag("noah-push")
            .setInputData(workDataOf(PAYLOAD to payload, RECORD_ID to recordId, TRANSPORT to transport.wireName, WORK_KEY to workKey))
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
        val history = PushJobHistory.shared(applicationContext)
        val workKey = inputData.getString(PushWork.WORK_KEY)
        return try {
            val payload = inputData.getString(PushWork.PAYLOAD) ?: return Result.failure()
            val recordId = inputData.getString(PushWork.RECORD_ID)
            val transport = inputData.getString(PushWork.TRANSPORT)?.let(PushJobTransport::fromWire) ?: PushJobTransport.fcm
            PushRuntime(applicationContext, AppServices.shared(applicationContext)).jobs.handle(
                PushPayload.decode(payload),
                recordId = recordId,
                transport = transport,
            )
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
