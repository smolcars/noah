package com.noahwallet.api.generated.client

import com.noahwallet.api.generated.models.LnurlPayReportPayload
import com.noahwallet.api.generated.models.LnurlPayReportResponse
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
import kotlin.String
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException

public class V0LnurlpReportClient(
  private val httpClient: HttpClient,
) {
  /**
   * Takes the VTXOs an Ark payment created for its recipient, from the payer who called back with
   * `reportMethod=vtxo`. The URL is the capability, and outer middleware keeps its token out of
   * logs. The record becomes ready once the mailbox has delivered exactly these VTXOs.
   * Public endpoint; no bearer token required. The token comes from the report URL an LNURL-pay callback with reportMethod=vtxo returned. Sending the same report again is accepted.
   *
   * Parameters:
   * 	 @param lnurlPayReportPayload
   * 	 @param token The report URL's token
   *
   * Returns:
   * 	[NetworkResult.Success] with [com.noahwallet.api.generated.models.LnurlPayReportResponse] if the request was successful.
   * 	[NetworkResult.Failure] with a [NetworkError] if the request failed.
   */
  public suspend fun lnurlpReport(
    lnurlPayReportPayload: LnurlPayReportPayload,
    token: String,
    apiConfiguration: ApiConfiguration = ApiConfiguration(),
  ): NetworkResult<LnurlPayReportResponse> {
    val basePath = apiConfiguration.basePath.trimEnd('/')
    val url = basePath + """/v0/lnurlp/report/${token}"""

    return try {
      val response = httpClient.post(url) {
        `header`("Accept", "application/json")
        `header`("Content-Type", "application/json")
        setBody(lnurlPayReportPayload)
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
