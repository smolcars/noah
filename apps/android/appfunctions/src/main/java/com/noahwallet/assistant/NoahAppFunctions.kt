package com.noahwallet.assistant

import android.app.PendingIntent
import android.content.Context
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionSerializable
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import java.time.Instant

/** App-side implementation of [NoahAppFunctions], loaded by [NoahAppFunctions] so KSP stays isolated from `:app`. */
interface NoahAppFunctionsDelegate {
    suspend fun getBalance(): Balance
    suspend fun createPaymentRequest(amountSats: Long, note: String?): PaymentRequest
    suspend fun createArkAddress(): ArkAddress
    suspend fun getLightningAddress(): LightningAddress
    suspend fun getRecentActivity(limit: Int): RecentActivity
    suspend fun openSend(recipient: String?, amountSats: Long): SendScreen
}

/**
 * Noah's AppFunctions (docs/native-rewrite/design/voice-assistants.md): what Gemini and other callers holding
 * EXECUTE_APP_FUNCTIONS may run. Reads and receive requests go through the wallet in the background; Pay only
 * hands back a way to open Send. Nothing here sends money. KSP generates [NoahAppFunctionService] from this class, and
 * the manifest enables that service on Android 16 and newer only.
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(serviceName = "NoahAppFunctionService", appFunctionXmlFileName = "noah_app_functions")
abstract class NoahAppFunctions : AppFunctionService() {
    private val delegate: NoahAppFunctionsDelegate by lazy {
        Class.forName(DELEGATE_CLASS)
            .getDeclaredConstructor(Context::class.java)
            .newInstance(this) as NoahAppFunctionsDelegate
    }

    /**
     * Gets the user's Noah balance: all their bitcoin in the wallet (Ark, Lightning and on-chain), in sats, after
     * syncing with the Ark server. Read-only.
     *
     * @return The balance in sats, its value in the user's currency when Noah shows one, and a sentence to tell the user.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getBalance(): Balance = delegate.getBalance()

    /**
     * Creates a Lightning invoice for someone to pay the user. Receiving only: it never sends or moves money.
     *
     * @param amountSats The amount to request, in sats (1 bitcoin is 100,000,000 sats). At least 1.
     * @param note A note for the payer, shown with the invoice; at most 639 characters. Null for none.
     * @return The BOLT11 invoice, its amount in sats, and a sentence to tell the user.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun createPaymentRequest(amountSats: Long, note: String? = null): PaymentRequest = delegate.createPaymentRequest(amountSats, note)

    /**
     * Creates a new Ark address for receiving bitcoin into Noah. Receiving only: it never sends or moves money.
     *
     * @return The address and a sentence to tell the user.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun createArkAddress(): ArkAddress = delegate.createArkAddress()

    /**
     * Gets the user's Lightning address (like sam@noahwallet.com), which anyone can pay at any time. Read-only.
     *
     * @return The address, null when the user hasn't picked one, and a sentence to tell the user.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getLightningAddress(): LightningAddress = delegate.getLightningAddress()

    /**
     * Lists the user's latest payments in and out of Noah, newest first, after syncing with the Ark server. Failed and
     * canceled payments and the wallet's own moves (renewals, boarding, exits) are left out. Read-only.
     *
     * @param limit How many payments to return, from 1 to 20. 0 returns 5.
     * @return The payments and a sentence about the newest one.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun getRecentActivity(limit: Int = 0): RecentActivity = delegate.getRecentActivity(limit)

    /**
     * Opens Noah's Send screen with the recipient and amount filled in, for the user to check and confirm in Noah. It
     * never pays: only the user sends, by holding the send button in Noah.
     *
     * @param recipient Who to pay: a Lightning address, Ark address, bitcoin address, Lightning invoice or offer. Null
     *     opens Send as it is.
     * @param amountSats The amount to pay, in sats, used with a recipient. 0 leaves the amount for the user to enter.
     * @return A PendingIntent that opens Send, and a sentence to tell the user.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true)
    suspend fun openSend(recipient: String? = null, amountSats: Long = 0): SendScreen = delegate.openSend(recipient, amountSats)

    private companion object {
        const val DELEGATE_CLASS = "com.noahwallet.assistant.NoahAppFunctionsImpl"
    }
}

/** The user's Noah balance. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class Balance(
    /** All the user's bitcoin in Noah (Ark, Lightning and on-chain), in sats. */
    val sats: Long,
    /** The balance in the user's currency, like "$412.50"; null when Noah has no price or the user hides the balance. */
    val fiat: String?,
    /** A sentence for the user in the app's language, like "You have 694,375 sats." */
    val reply: String,
)

/** A Lightning invoice someone can pay to send the user bitcoin. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class PaymentRequest(
    /** The BOLT11 invoice. */
    val invoice: String,
    /** The amount it asks for, in sats. */
    val amountSats: Long,
    /** A sentence for the user in the app's language. */
    val reply: String,
)

/** A new Ark address for receiving into Noah. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ArkAddress(
    /** The Ark address. */
    val address: String,
    /** A sentence for the user in the app's language. */
    val reply: String,
)

/** The user's Lightning address. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LightningAddress(
    /** The Lightning address, like sam@noahwallet.com; null when the user hasn't picked one in Noah. */
    val address: String?,
    /** A sentence for the user in the app's language. */
    val reply: String,
)

/** The user's latest payments. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RecentActivity(
    /** The payments, newest first. */
    val payments: List<Payment>,
    /** A sentence about the newest payment, in the app's language. */
    val reply: String,
)

/** One payment in or out of Noah. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class Payment(
    /** "incoming" for money the user received, "outgoing" for money they sent. */
    val direction: String,
    /** The amount, in sats. */
    val amountSats: Long,
    /** The Lightning address an outgoing payment went to; null for incoming payments and other recipients. */
    val counterparty: String?,
    /** When it happened; null when Noah has no time for it yet. */
    val time: Instant?,
    /** True while the payment is still settling. */
    val pending: Boolean,
)

/** A way to open Noah's Send screen, filled in. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SendScreen(
    /** Opens Send in Noah; the user checks the payment and sends it there. */
    val intent: PendingIntent,
    /** A sentence for the user in the app's language, like "Opening Send to sam@noahwallet.com." */
    val reply: String,
)
