package com.noahwallet.api.generated.models

import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class LnurlPayReceiveMetadataListPayload(
  /**
   * Opaque cursor returned as `next_cursor` by the previous page.
   */
  @SerialName("cursor")
  public val cursor: String? = null,
)
