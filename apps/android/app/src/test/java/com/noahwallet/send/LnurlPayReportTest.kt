package com.noahwallet.send

import com.noahwallet.fixtures.SharedFixtures
import io.github.niteshbalusu11.bark.Movement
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

    @Test fun answerFixture() {
        val cases = SharedFixtures.load("lnurl-pay-report-answer")
        assertEquals(12, cases.size)
        for (case in cases) {
            val body = case.input.jsonObject.getValue("body").jsonPrimitive.contentOrNull
            assertEquals(case.name, case.expected.jsonObject.getValue("retry").jsonPrimitive.boolean, LnurlPayReport.retries(body))
        }
    }

    /** Reports kept in memory, a service answering with [answering] in turn (null: no answer), and a clock. */
    private class Service(answering: List<String?>) {
        private val answers = answering.toMutableList()
        var pending = emptyList<LnurlPayReports.Pending>()
        val posted = mutableListOf<Pair<HttpUrl, List<String>>>()
        var clock = 1_000_000_000L
        val reports = LnurlPayReports({ pending }, { pending = it }, post = { url, body ->
            posted += url to Json.parseToJsonElement(body).jsonObject.getValue("vtxoIds").jsonArray.map { it.jsonPrimitive.content }
            answers.removeFirstOrNull() ?: throw java.io.IOException("no answer")
        }, warn = {}, now = { clock })
    }

    private val report = "https://example.com/v0/lnurlp/report/token"
    private val accepted = """{"status":"OK"}"""
    private val refused = """{"status":"ERROR","reason":"Unknown or expired report"}"""
    private fun payment(method: String = "ark", report: String? = this.report) = SendPayment("tark-recipient", method, 1000, arkReport = report)
    private val receipt = SendReceipt(1000, movementID = 7u, proof = SendReceipt.Proof.submitReturnedArkSuccess, reportVtxoIds = listOf("a:0", "b:1"))

    @Test fun paidReportPostsTheJournaledVtxos() = runBlocking {
        val service = Service(listOf(accepted))
        service.reports.paid(payment(), receipt)
        assertEquals(listOf(report.toHttpUrl() to listOf("a:0", "b:1")), service.posted)
        assertTrue(service.pending.isEmpty())
    }

    /** Send shows a paid payment once [LnurlPayReports.report] returns, and Done then discards the journal: the report is saved by
     *  then, while its post is still out. */
    @Test fun reportIsSavedBeforeItIsPosted() = runBlocking {
        val answered = CompletableDeferred<String?>()
        val pending = java.util.concurrent.atomic.AtomicReference(emptyList<LnurlPayReports.Pending>())
        val reports = LnurlPayReports({ pending.get() }, { pending.set(it) }, post = { _, _ -> answered.await() }, warn = {})
        reports.report(payment(), receipt)
        assertEquals(listOf(listOf("a:0", "b:1")), pending.get().map { it.vtxoIds })
        answered.complete(accepted)
        withTimeout(5_000) { while (pending.get().isNotEmpty()) delay(10) }
    }

    /** Only the body settles a report (LUD-01): no answer and a body that isn't one keep it for the next pass. */
    @Test fun failedReportIsPostedAgainUntilTheServiceAnswers() = runBlocking {
        val service = Service(listOf("<html>502 Bad Gateway</html>", null, refused))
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
        val service = Service(listOf("Too Many Requests"))
        service.reports.paid(payment(), receipt)
        service.clock += LnurlPayReport.LIFETIME_MS
        service.reports.flush()
        assertTrue(service.pending.isEmpty()); assertEquals(1, service.posted.size)
    }

    /** Restoring a paid attempt saves its report again: a report already saved isn't saved twice. */
    @Test fun reportIsSavedOnce() = runBlocking {
        val service = Service(listOf(null, null))
        service.reports.paid(payment(), receipt)
        service.reports.paid(payment(), receipt)
        assertEquals(1, service.pending.size); assertEquals(2, service.posted.size)
    }

    /** Nothing is saved or posted without an Ark payment, its report URL and the VTXOs journaled with its receipt. */
    @Test fun onlyAnArkPaymentWithAReportAndItsVtxosIsReported() = runBlocking {
        for ((payment, receipt) in listOf(payment(method = "lnurl") to receipt, payment(report = null) to receipt,
            payment() to receipt.copy(reportVtxoIds = null))) {
            val service = Service(listOf(accepted))
            service.reports.paid(payment, receipt)
            assertTrue(service.pending.isEmpty()); assertTrue(service.posted.isEmpty())
        }
    }

    private fun movement(id: UInt, metadata: String) = Movement(id, "successful", "bark.arkoor", "send", metadata, -1_000, -1_000, 0uL, emptyList(),
        emptyList(), emptyList(), emptyList(), emptyList(), "2026-11-30T09:12:00Z", "2026-11-30T09:12:00Z", null, null, null, null)

    /** The VTXOs come from the paid payment's own movement, and only for a payment with a report URL. */
    @Test fun receiptJournalsTheVtxosOfItsOwnMovement() = runBlocking {
        val movements = listOf(movement(6u, """{"destination_vtxos":["x:0"]}"""), movement(7u, """{"destination_vtxos":["a:0","b:1"]}"""))
        val paid = receipt.copy(reportVtxoIds = null)
        assertEquals(listOf("a:0", "b:1"), LnurlPayReport.withReportVtxos(paid, payment()) { movements }.reportVtxoIds)
        assertNull(LnurlPayReport.withReportVtxos(paid, payment(report = null)) { movements }.reportVtxoIds)
        assertNull(LnurlPayReport.withReportVtxos(paid, payment()) { emptyList() }.reportVtxoIds)
        assertNull(LnurlPayReport.withReportVtxos(paid, payment()) { throw java.io.IOException("busy") }.reportVtxoIds)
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
