package com.noahwallet.api.generated.client

import com.noahwallet.api.generated.models.LnurlPayReceiveMetadataListPayload
import com.noahwallet.api.generated.models.LnurlPayReceiveMetadataListResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.NoTransformationFoundException
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.`header`
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.ContentConvertException
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException

public class V0LnurlpReceiveMetadataListClient(
  private val httpClient: HttpClient,
) {
  /**
   * Lists the caller's settled LNURL-pay receives, with the payer data and comment sent with them.
   * Requires a bearer JWT and a registered user (user-exists middleware). Email verification is not required. Returns at most 100 items per page, newest first, with `next_cursor` when older items remain. Each is listed until it expires, seven days after the payer's callback.
   *
   * Parameters:
   * 	 @param lnurlPayReceiveMetadataListPayload
   *
   * Returns:
   * 	[NetworkResult.Success] with [com.noahwallet.api.generated.models.LnurlPayReceiveMetadataListResponse] if the request was successful.
   * 	[NetworkResult.Failure] with a [NetworkError] if the request failed.
   */
  public suspend fun listLnurlPayReceiveMetadata(lnurlPayReceiveMetadataListPayload: LnurlPayReceiveMetadataListPayload, apiConfiguration: ApiConfiguration = ApiConfiguration()): NetworkResult<LnurlPayReceiveMetadataListResponse> {
    val basePath = apiConfiguration.basePath.trimEnd('/')
    val url = basePath + """/v0/lnurlp/receive_metadata/list"""

    return try {
      val response = httpClient.post(url) {
        `header`("Accept", "application/json")
        `header`("Content-Type", "application/json")
        setBody(lnurlPayReceiveMetadataListPayload)
        headers {
          apiConfiguration.customHeaders.forEach { (name, value) ->
            remove(name)
            append(name, value)
          }
        }
      }

      if (response.status.isSuccess()) {
        NetworkResult.Success(response.body())
      } else {
        val errorBody = response.bodyAsText().ifBlank { null }
        NetworkResult.Failure(NetworkError.Http(statusCode = response.status.value, statusDescription = response.status.description, body = errorBody))
      }
    } catch (e: ResponseException) {
      val status = e.response.status
      val body = runCatching { e.response.bodyAsText() }.getOrNull()?.ifBlank { null }
      NetworkResult.Failure(NetworkError.Http(status.value, status.description, body))
    } catch (e: IOException) {
      NetworkResult.Failure(NetworkError.Network(e))
    } catch (e: ContentConvertException) {
      NetworkResult.Failure(NetworkError.Serialization(e))
    } catch (e: NoTransformationFoundException) {
      NetworkResult.Failure(NetworkError.Serialization(e))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      NetworkResult.Failure(NetworkError.Unknown(e))
    }
  }
}
