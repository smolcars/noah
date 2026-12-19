package com.noahwallet.assistant

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Context
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionDeniedException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import com.noahwallet.BuildConfig
import com.noahwallet.assistant.AssistantReplies.Refusal
import com.noahwallet.history.HistoryTransaction
import com.noahwallet.history.RepeatPayment
import com.noahwallet.send.SendDestination
import com.noahwallet.services.logging.AppLog
import com.noahwallet.ui.PayRoute
import com.noahwallet.ui.activity.ActivityRules
import com.noahwallet.ui.home.HomeRow
import com.noahwallet.ui.routeIntent
import com.noahwallet.ui.send.SendWhoRules
import com.noahwallet.widgets.WidgetViews
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App-side implementation behind `:appfunctions`'s [NoahAppFunctions], loaded reflectively so KSP only runs on the
 * tiny `:appfunctions` module instead of scanning all `:app` sources.
 */
@RequiresApi(36)
@Suppress("unused")
internal class NoahAppFunctionsImpl(private val context: Context) : NoahAppFunctionsDelegate {
    private val wallet by lazy { AssistantWallet.current(context.applicationContext) }

    override suspend fun getBalance(): Balance = answer("getBalance") {
        val sats = wallet.balance()
        val fiat = wallet.fiat(sats)
        Balance(sats, fiat, AssistantReplies.balance(context, sats, fiat))
    }

    override suspend fun createPaymentRequest(amountSats: Long, note: String?): PaymentRequest = answer("createPaymentRequest") {
        requireAmount(amountSats)
        val memo = note?.trim()?.takeIf { it.isNotEmpty() }
        if ((memo?.length ?: 0) > NOTE_LIMIT) {
            throw AppFunctionInvalidArgumentException(refusal(Refusal.longNote))
        }
        PaymentRequest(wallet.invoice(amountSats, memo), amountSats, AssistantReplies.request(context, amountSats))
    }

    override suspend fun createArkAddress(): ArkAddress = answer("createArkAddress") {
        ArkAddress(wallet.arkAddress(), AssistantReplies.arkAddress(context))
    }

    override suspend fun getLightningAddress(): LightningAddress = answer("getLightningAddress") {
        val address = wallet.lightningAddress()
        LightningAddress(address, AssistantReplies.lightningAddress(context, address))
    }

    override suspend fun getRecentActivity(limit: Int): RecentActivity = answer("getRecentActivity") {
        val count = if (limit <= 0) DEFAULT_ACTIVITY else limit.coerceAtMost(MAX_ACTIVITY)
        val ownDomain = wallet.lightningAddress()?.substringAfter('@', "")?.takeIf { it.isNotEmpty() }
        val payments = wallet.activity().mapNotNull { payment(it, ownDomain) }.take(count)
        val now = System.currentTimeMillis()
        val newest = payments.firstOrNull()?.let {
            AssistantReplies.Payment(it.direction == INCOMING, it.amountSats, it.counterparty,
                AssistantReplies.relative(it.time?.toEpochMilli() ?: now, now, appLocale(context)))
        }
        RecentActivity(payments, AssistantReplies.lastPayment(context, newest))
    }

    override suspend fun openSend(recipient: String?, amountSats: Long): SendScreen = answer("openSend") {
        val to = recipient?.trim()?.takeIf { it.isNotEmpty() }
        if (amountSats != 0L) requireAmount(amountSats)
        if (to != null && SendDestination.parse(to, BuildConfig.APP_VARIANT).let { it.error != null || it.destinationType == null }) {
            throw AppFunctionInvalidArgumentException(refusal(Refusal.recipient))
        }
        val uri = to?.let { PayRoute(it, amountSats.takeIf { sats -> sats > 0 }).uri() }
            ?: WidgetViews.uri(BuildConfig.APP_VARIANT, WidgetViews.Route.send)
        SendScreen(PendingIntent.getActivity(context, 0, routeIntent(context, uri), PendingIntent.FLAG_IMMUTABLE),
            AssistantReplies.pay(context, to?.let(::spoken)))
    }

    /**
     * Every function needs an unlocked device and runs off the main thread, where the generated service calls it;
     * failures reach the agent as a sentence that says what to do next. The failure leaves the IO dispatcher as a value
     * and is thrown here: an AppFunctionException thrown across a dispatcher is copied by coroutines' stack-trace
     * recovery, which loads the optional sidecar library's classes (absent on most devices) and kills the coroutine.
     */
    private suspend fun <T> answer(function: String, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            if (context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == true) {
                throw AppFunctionDeniedException(refusal(Refusal.locked))
            }
            Result.success(block())
        } catch (failure: AppFunctionException) {
            Result.failure(failure)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: AssistantWallet.NotReady) {
            Result.failure(AppFunctionElementNotFoundException(refusal(Refusal.notReady)))
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) { // reported to the agent in words, never rethrown raw
            AppLog(context, "assistant").w("$function failed (${failure::class.simpleName})")
            Result.failure(AppFunctionAppUnknownException(AssistantReplies.unreachable(context)))
        }
    }.getOrThrow()

    private fun refusal(refusal: Refusal) = AssistantReplies.refusal(context, refusal)

    private fun requireAmount(sats: Long) {
        if (sats < 1) throw AppFunctionInvalidArgumentException(refusal(Refusal.tooLittle))
        if (sats > MAX_SATS) throw AppFunctionInvalidArgumentException(refusal(Refusal.tooMuch))
    }

    /** A payment as Activity shows it, or null for one that moved nothing or only moved the user's own coins. */
    private fun payment(record: HistoryTransaction, ownDomain: String?): Payment? {
        val row = HomeRow.of(record, ownDomain)
        val amount = row.amount
        val ownMove = record.isRenewal || record.isInternalTransfer || record.movementKind == "exit" || record.exitFeeFor != null
        val moved = !row.failed && !row.canceled && !row.refunded
        if (!moved || ownMove || amount == null) return null
        return Payment(if (row.incoming) INCOMING else OUTGOING, amount,
            ActivityRules.recipient(record)?.takeIf(ActivityRules::readable), row.date?.toInstant(), row.pending)
    }

    /** A Lightning address reads in full; any other recipient is shortened as Send shows it. */
    private fun spoken(recipient: String) =
        SendDestination.cleaned(recipient).let { if (RepeatPayment.normalizeLightningAddress(it) != null) it else SendWhoRules.short(it) }

    private companion object {
        const val INCOMING = "incoming"
        const val OUTGOING = "outgoing"
        const val NOTE_LIMIT = 639
        const val MAX_SATS = 2_100_000_000_000_000L
        const val DEFAULT_ACTIVITY = 5
        const val MAX_ACTIVITY = 20
    }
}
