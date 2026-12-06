package com.noahwallet.api.generated.models

import kotlin.String
import kotlin.collections.List
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class LnurlPayReceiveMetadataListResponse(
  @SerialName("items")
  public val items: List<LnurlPayReceiveMetadata>,
  /**
   * Pass as `cursor` on the next call to fetch older ready records. Omitted on the last page.
   */
  @SerialName("next_cursor")
  public val nextCursor: String? = null,
)
