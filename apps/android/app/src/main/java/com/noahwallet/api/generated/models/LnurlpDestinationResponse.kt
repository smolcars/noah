package com.noahwallet.api.generated.models

import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The callback response for a `paymentOption` paid without an invoice (lnurl/luds#303).
 */
@Serializable
public data class LnurlpDestinationResponse(
  /**
   * Where to pay: for `second`, the user's Ark address.
   */
  @SerialName("paymentDestination")
  public val paymentDestination: String,
  /**
   * The `paymentOption` the wallet chose.
   */
  @SerialName("paymentOption")
  public val paymentOption: String,
  /**
   * With `reportMethod=vtxo`: where to post the VTXOs the payment created for the recipient,
   * after paying. A capability: keep it, and what is reported to it, out of logs.
   */
  @SerialName("report")
  public val report: String? = null,
  /**
   * Private read-only URL for checking whether this report matched a mailbox delivery.
   */
  @SerialName("verify")
  public val verify: String? = null,
) : LnurlpResponse
