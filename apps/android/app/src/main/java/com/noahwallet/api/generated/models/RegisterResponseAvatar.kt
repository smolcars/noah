package com.noahwallet.api.generated.models

import kotlin.Long
import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class RegisterResponseAvatar(
  @SerialName("avatar_seed")
  public val avatarSeed: Long,
  @SerialName("avatar_type")
  public val avatarType: String,
  /**
   * A square 128 px PNG in standard base64.
   */
  @SerialName("image_base64")
  public val imageBase64: String,
)
