package com.noahwallet.send

import com.noahwallet.fixtures.FixtureCase
import com.noahwallet.fixtures.SharedFixtures
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** LUD-06 error responses, shared with iOS through `lnurl-error-responses.json`. */
@RunWith(Parameterized::class)
class SendLnurlErrorTest(private val case: FixtureCase) {
    @Test fun matchesSharedFixture() {
        val input = case.input.jsonObject; val expected = case.expected.jsonObject
        val result = runCatching {
            SendRecipientService.response(input.getValue("status").jsonPrimitive.int, input.getValue("body").jsonPrimitive.content,
                input.getValue("host").jsonPrimitive.content)
        }
        val failure = result.exceptionOrNull() as? SendFailure
        when {
            "ok" in expected -> assertEquals(case.name, Json.parseToJsonElement(input.getValue("body").jsonPrimitive.content), result.getOrNull())
            "invalid" in expected -> assertEquals(case.name, SendFailure.Reason.invalid, failure?.reason)
            else -> {
                assertEquals(case.name, SendFailure.Reason.refused, failure?.reason)
                val message = expected.getValue("refused").jsonPrimitive.contentOrNull ?: SendFailure.Reason.refused.message
                assertEquals(case.name, message, failure?.message)
            }
        }
    }
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{index}")
        fun fixtures() = SharedFixtures.load("lnurl-error-responses").map { arrayOf(it) }
    }
}

class SendLnurlRefusalTest {
    private val payRequest = buildJsonObject {
        put("tag", "payRequest"); put("callback", "https://pay.example.com/callback"); put("minSendable", 1000); put("maxSendable", 2000000)
        put("commentAllowed", 100)
    }
    private val refusal = buildJsonObject { put("status", "ERROR"); put("reason", "Please include a comment") }

    @Test fun aCallbackRefusalNamesTheCallbackHostAndItsReason() = runBlocking {
        val service = SendRecipientService("regtest", fetch = { url -> if (url.encodedPath == "/callback") refusal else payRequest })
        val failure = runCatching { service.invoice(SendPayment("alice@example.com", "lnurl", 1000)) }.exceptionOrNull() as SendFailure
        assertEquals(SendFailure.Reason.refused, failure.reason)
        assertEquals("pay.example.com: Please include a comment", failure.message)
    }
    @Test fun anEndpointRefusalNamesTheAddressDomain() = runBlocking {
        val service = SendRecipientService("regtest", fetch = { refusal })
        val failure = runCatching { service.resolve("alice@example.com") }.exceptionOrNull() as SendFailure
        assertEquals("example.com: Please include a comment", failure.message)
    }
}
