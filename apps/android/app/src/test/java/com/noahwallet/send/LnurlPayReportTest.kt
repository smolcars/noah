package com.noahwallet.send

import com.noahwallet.fixtures.SharedFixtures
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

/** The payer's side of Ark payment reports (docs/lnurl_pay.md, "Report"). */
class LnurlPayReportTest {
    @Test fun destinationVtxosFixture() {
        val cases = SharedFixtures.load("lnurl-pay-report-vtxos")
        assertEquals(11, cases.size)
        for (case in cases) {
            val expected = case.expected.jsonObject.getValue("vtxoIds").jsonArray.map { it.jsonPrimitive.content }
            assertEquals(case.name, expected, LnurlPayReport.destinationVtxos(case.input.jsonObject.getValue("metadata").jsonPrimitive.content))
        }
    }

    @Test fun statusFixture() {
        val cases = SharedFixtures.load("lnurl-pay-report-status")
        assertEquals(10, cases.size)
        for (case in cases) {
            val status = case.input.jsonObject.getValue("status").jsonPrimitive.intOrNull
            assertEquals(case.name, case.expected.jsonObject.getValue("retry").jsonPrimitive.boolean, LnurlPayReport.retries(status))
        }
    }

    /** Reports kept in memory, a service answering with [answers] in turn (null: no answer), and a clock. */
    private class Service(answering: List<Int?>, private val movementMetadata: String = """{"destination_vtxos":["a:0","b:1"]}""") {
        private val answers = answering.toMutableList()
        var pending = emptyList<LnurlPayReports.Pending>()
        val posted = mutableListOf<Pair<HttpUrl, List<String>>>()
        var clock = 1_000_000_000L
        val reports = LnurlPayReports({ pending }, { pending = it }, metadata = { if (it == 7u) movementMetadata else null }, post = { url, body ->
            posted += url to Json.parseToJsonElement(body).jsonObject.getValue("vtxoIds").jsonArray.map { it.jsonPrimitive.content }
            answers.removeFirstOrNull() ?: throw java.io.IOException("no answer")
        }, warn = {}, now = { clock })
    }

    private val report = "https://example.com/v0/lnurlp/report/token"
    private fun payment(method: String = "ark", report: String? = this.report) = SendPayment("tark-recipient", method, 1000, arkReport = report)
    private val receipt = SendReceipt(1000, movementID = 7u, proof = SendReceipt.Proof.submitReturnedArkSuccess)

    @Test fun paidReportPostsTheDestinationVtxos() = runBlocking {
        val service = Service(listOf(200))
        service.reports.paid(payment(), receipt)
        assertEquals(listOf(report.toHttpUrl() to listOf("a:0", "b:1")), service.posted)
        assertTrue(service.pending.isEmpty())
    }

    @Test fun failedReportIsPostedAgainUntilTheServiceSettlesIt() = runBlocking {
        val service = Service(listOf(503, null, 409))
        service.reports.paid(payment(), receipt)
        assertEquals(1, service.pending.size)
        service.reports.flush()
        assertEquals(1, service.pending.size)
        service.reports.flush()
        assertTrue(service.pending.isEmpty()); assertEquals(3, service.posted.size)
        service.reports.flush()
        assertEquals(3, service.posted.size)
    }

    @Test fun expiredReportIsDroppedUnposted() = runBlocking {
        val service = Service(listOf(503))
        service.reports.paid(payment(), receipt)
        service.clock += LnurlPayReport.LIFETIME_MS
        service.reports.flush()
        assertTrue(service.pending.isEmpty()); assertEquals(1, service.posted.size)
    }

    @Test fun reportIsSavedOnce() = runBlocking {
        val service = Service(listOf(503, 503))
        service.reports.paid(payment(), receipt)
        service.reports.paid(payment(), receipt)
        assertEquals(1, service.pending.size); assertEquals(2, service.posted.size)
    }

    /** Nothing is saved or posted without an Ark payment, its report URL and destination VTXOs from its own movement. */
    @Test fun onlyAnArkPaymentWithAReportAndItsVtxosIsReported() = runBlocking {
        for ((service, payment, receipt) in listOf(
            Triple(Service(listOf(200)), payment(method = "lnurl"), receipt),
            Triple(Service(listOf(200)), payment(report = null), receipt),
            Triple(Service(listOf(200)), payment(), receipt.copy(movementID = 8u)),
            Triple(Service(listOf(200), """{"noah":{}}"""), payment(), receipt),
        )) {
            service.reports.paid(payment, receipt)
            assertTrue(service.pending.isEmpty()); assertTrue(service.posted.isEmpty())
        }
    }

    /** The callback's query and the destination, for an option taking [reportMethod] that answers with [report]. */
    private suspend fun destination(reportMethod: String?, report: String): Pair<Map<String, String>, SendArkDestination> {
        val requests = mutableListOf<HttpUrl>()
        val service = SendRecipientService("regtest", fetch = { url ->
            requests += url
            buildJsonObject { put("paymentOption", "second"); put("paymentDestination", "tark-ours"); put("report", report) }
        }, validateArk = { it == "tark-ours" })
        val route = SendRecipientRoute("alice@example.com", 1000, 10_000_000, 100, null, "https://example.com/callback?token=keep".toHttpUrl(), null,
            mapOf("name" to false), SendArkOption("second", 1000, 10_000_000, reportMethod))
        val destination = service.arkDestination(SendArkRail.Option("second"), route, 330, "Lunch", mapOf("name" to "Ada", "identifier" to "ada@noahwallet.io"))
        val params = requests.single().let { url -> url.queryParameterNames.associateWith { url.queryParameter(it).orEmpty() } }
        return params to destination
    }

    /** An option that takes a report gets `reportMethod`, the note and the payer data asked for, and its report URL comes back. */
    @Test fun reportingOptionCallbackCarriesTheNoteAndReturnsTheReport() = runBlocking {
        val (params, destination) = destination("vtxo", report)
        assertEquals(mapOf("token" to "keep", "amount" to "330000", "comment" to "Lunch", "payerdata" to """{"name":"Ada"}""",
            "paymentOption" to "second", "reportMethod" to "vtxo"), params)
        assertEquals(SendArkDestination("tark-ours", report), destination)
        // A report URL Noah wouldn't call back counts as none.
        assertNull(destination("vtxo", "http://example.com/report").second.report)
    }

    /** Any other option gets neither the note nor the payer data, and a report it returns is ignored. */
    @Test fun otherOptionsGetNoNoteAndNoReport() = runBlocking {
        for (method in listOf(null, "tx")) {
            val (params, destination) = destination(method, report)
            assertEquals(mapOf("token" to "keep", "amount" to "330000", "paymentOption" to "second"), params)
            assertEquals(SendArkDestination("tark-ours"), destination)
        }
    }
}
