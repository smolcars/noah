package com.noahwallet.api.generated.models

import kotlin.String
import kotlin.collections.List
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The VTXOs an Ark payment created for its recipient, which the payer reports.
 */
@Serializable
public data class LnurlPayReportPayload(
  /**
   * Each VTXO the payment created for the recipient, as `<txid>:<vout>`.
   */
  @SerialName("vtxoIds")
  public val vtxoIds: List<String>,
)
