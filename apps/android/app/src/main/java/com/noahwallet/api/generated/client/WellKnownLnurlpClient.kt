package com.noahwallet.api.generated.client

import io.ktor.client.HttpClient
import io.ktor.client.call.NoTransformationFoundException
import io.ktor.client.call.body
import io.ktor.client.plugins.ResponseException
import io.ktor.client.request.`get`
import io.ktor.client.request.`header`
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.ContentConvertException
import kotlin.Long
import kotlin.String
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.json.JsonElement

public class WellKnownLnurlpClient(
  private val httpClient: HttpClient,
) {
  /**
   * Handles LNURL-pay requests.
   * Public endpoint; no bearer token required. Without amount, returns payment parameters; with amount, returns an invoice (pr is empty for negotiated direct Ark payment), or the Ark address as paymentDestination for paymentOption=second.
   *
   * Parameters:
   * 	 @param username Hosted Lightning username
   * 	 @param amount The amount of the payment in millisatoshis.
   * 	 @param ark The payer's Ark server pubkey, used to negotiate a compatible Ark address.
   * 	 @param paymentOption The `id` of the `paymentOptions` entry to pay through (lnurl/luds#303); `lightning` when
   * absent.
   * 	 @param reportMethod `vtxo` with `paymentOption=second`: the wallet will report the VTXOs it paid, so payer data
   * and a comment can reach the recipient.
   *
   * Returns:
   * 	[NetworkResult.Success] with [kotlinx.serialization.json.JsonElement] if the request was successful.
   * 	[NetworkResult.Failure] with a [NetworkError] if the request failed.
   */
  public suspend fun lnurlpRequest(
    username: String,
    amount: Long? = null,
    ark: String? = null,
    paymentOption: String? = null,
    reportMethod: String? = null,
    apiConfiguration: ApiConfiguration = ApiConfiguration(),
  ): NetworkResult<JsonElement> {
    val basePath = apiConfiguration.basePath.trimEnd('/')
    val url = buildString {
      append(basePath)
      append("""/.well-known/lnurlp/${username}""")
      val params = buildList {
        amount?.let { add("amount=${it}") }
        ark?.let { add("ark=${it}") }
        paymentOption?.let { add("paymentOption=${it}") }
        reportMethod?.let { add("reportMethod=${it}") }
      }
      if (params.isNotEmpty()) append("?").append(params.joinToString("&"))
    }

    return try {
      val response = httpClient.`get`(url) {
        `header`("Accept", "application/json")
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
