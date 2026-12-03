package com.noahwallet.api.generated.models

import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The answer to a report.
 */
@Serializable
public data class LnurlPayReportResponse(
  /**
   * Always `OK`: the report is recorded, or it was already.
   */
  @SerialName("status")
  public val status: String,
)
