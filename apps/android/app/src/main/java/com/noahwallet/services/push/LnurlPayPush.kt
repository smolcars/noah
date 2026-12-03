package com.noahwallet.services.push

import android.content.Context
import com.noahwallet.formatting.BitcoinAmountUnit
import com.noahwallet.history.LnurlPayReceive
import com.noahwallet.localization.NotificationCopy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.longOrNull

/**
 * The payer data an LNURL-pay payment's push carries in `lnurl_pay_receive` (docs/lnurl_pay.md,
 * apps/fixtures/lnurl-pay-receive-notification.json). Payer-provided and unverified.
 */
internal object LnurlPayPush {
    @Serializable
    data class PayerData(val name: String? = null, val identifier: String? = null)

    @Serializable
    data class Content(
        @SerialName("amount_sat") val amountSat: Long,
        @SerialName("payer_data") val payerData: PayerData? = null,
        val comment: String? = null,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** The content in a push's data JSON, or null when there is none or it isn't version 2. */
    fun open(data: String?): Content? = try {
        open((json.parseToJsonElement(data ?: return null) as? JsonObject)?.get("lnurl_pay_receive"))
    } catch (_: Exception) { null }

    /** Version 2 of `lnurl_pay_receive`: the amount, and the payer data and comment when the payer sent them. As on iOS, a
     *  field of the wrong type spoils the whole content; numbers in quotes, which this decoder would take, don't count. */
    fun open(field: JsonElement?): Content? = try {
        (field as? JsonObject)?.takeIf { it.number("v") == 2L && it.number("amount_sat") != null }
            ?.let { json.decodeFromJsonElement<Content>(it) }?.takeIf { it.amountSat >= 0 }
    } catch (_: Exception) { null }

    private fun JsonObject.number(name: String) = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    /** The payer as the title, as a message's sender would be; their comment under the amount. */
    fun copy(context: Context, content: Content, unit: BitcoinAmountUnit): NotificationCopy {
        val payer = LnurlPayReceive.of(content.payerData?.name, content.payerData?.identifier, content.comment)
        return NotificationCopy.lnurlPayReceived(context, content.amountSat, unit, payer.payerLabel, payer.comment)
    }
}
