package com.noahwallet.api.generated.models

import kotlin.Long
import kotlin.String
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class UpdateAvatarPayload(
  @SerialName("avatar_seed")
  public val avatarSeed: Long,
  @SerialName("avatar_type")
  public val avatarType: String,
)
