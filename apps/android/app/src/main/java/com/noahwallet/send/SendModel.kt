package com.noahwallet.send

import androidx.compose.runtime.*
import com.noahwallet.formatting.FiatCurrency
import com.noahwallet.history.RepeatPayment
import com.noahwallet.services.server.ServerEndpoint
import kotlinx.coroutines.*

@Suppress("LongParameterList") // dependency seams: tests inject recipient, quote, discard and offer fakes
class SendModel(val controller: SendController, private val network: String,
    private val resolveRecipient: suspend (String) -> SendRecipientRoute,
    private val quotePayment: suspend (SendPayment) -> SendQuote,
    private val discardQuote: suspend (SendQuote) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** The amount a BOLT12 offer fixes, or null; the quote checks it again. */
    private val offerAmount: suspend (String) -> Long? = { null },
    /** What Noah can send as LUD-18 payer data; the quote reads it again when it calls the address's callback. */
    private val payerIdentity: () -> LnurlPayerIdentity = { LnurlPayerIdentity() },
    /** Where to pay a Lightning address over Ark, for an amount in sats, a note and the payer data To showed. */
    private val arkDestination: suspend (SendArkRail, SendRecipientRoute, Long, String, Map<String, String>) -> SendArkDestination = { rail, _, _, _, _ ->
        SendArkDestination((rail as? SendArkRail.Address)?.address ?: throw SendFailure(SendFailure.Reason.invalid))
    }) {
    private var amountText by mutableStateOf("")
    /** A valid amount clears Next's zero-amount error at once; any other error stays. */
    var amount: String
        get() = amountText
        set(value) {
            amountText = value
            if (errorSource == zeroAmount && sats in validSats) errorSource = null
            if (errorSource == amountLimit && acceptsAmount) errorSource = null
        }
    var destination by mutableStateOf("")
        private set
    val recipientAddress get() = ServerEndpoint.shortPayment(destination)?.address ?: destination
    private var linkAmount: Long? = null
    private var recipientRevision = 0
    /** Stopped on To for a note after Amount's paste or scan: To's Next then keeps the keypad's turn, as the paste would have. */
    private var keypadAfterNote = false
    private var reviewGeneration = 0
    var comment by mutableStateOf("")
    var useFiat by mutableStateOf(false)
    var btcPrice by mutableStateOf<Double?>(null)
    var fiatCurrency by mutableStateOf("USD")
    var stage by mutableStateOf(SendStage.amount)
    var progress by mutableStateOf(SendProgress())
    var parsed by mutableStateOf(SendDestination())
    private var routeState by mutableStateOf<SendRecipientRoute?>(null)
    /** The LUD-18 payer data this Lightning address will be sent, or why it can't be paid. */
    private var payerData by mutableStateOf<Result<Map<String, String>>?>(null)
    var route: SendRecipientRoute?
        get() = routeState
        set(value) {
            // Read once per lookup: To's notice, its error and the payment's payer data all come from this.
            routeState = value; payerData = value?.let { runCatching { LnurlPayerData.build(it.payerData, payerIdentity().fields) } }
        }
    var source by mutableStateOf<SendSource?>(null)
    var pendingLightningHashes by mutableStateOf<Set<String>>(emptySet())
    var arkBalance by mutableLongStateOf(0)
    var onchainBalance by mutableLongStateOf(0)
    var suggestions by mutableStateOf<List<String>>(emptyList())
    var destinationError by mutableStateOf<SendDestinationError?>(null)
    private var errorSource by mutableStateOf<String?>(null)
    var error: String?
        get() = destinationError?.message ?: errorSource
        set(value) { destinationError = null; errorSource = value }
    var busy by mutableStateOf(false)
    var resolvingRecipient by mutableStateOf(false)
    var quote by mutableStateOf<SendQuote?>(null); private set
    var payment by mutableStateOf<SendPayment?>(null); private set
    var showReview by mutableStateOf(false)
    val isMax get() = progress.entry == "max"
    val sats: Long get() = if (isMax) SendFlow.maxBalance(source, onchainBalance, arkBalance)
    else if (useFiat) btcPrice?.let { FiatCurrency.fiatToSats(amount.toDoubleOrNull() ?: Double.NaN, it) } ?: 0 else amount.toLongOrNull() ?: 0
    val matchingRoute get() = route?.takeIf { parsed.destinationType == "lnurl" && it.destination == SendDestination.cleaned(destination).lowercase() }
    /** Whether an LNURL-pay recipient's limits take this amount; true for every other recipient. */
    val acceptsAmount get() = matchingRoute?.let { it.acceptedSats?.contains(sats) == true } ?: true
    /** For Amount's error, the limit an amount outside an LNURL-pay recipient's limits broke: (true, minimum) below it, else (false, maximum). */
    val brokenLimit: Pair<Boolean, Long>? get() {
        val accepted = matchingRoute?.acceptedSats?.takeIf { errorSource == amountLimit } ?: return null
        return if ((linkAmount ?: sats) < accepted.first) true to accepted.first else false to accepted.last
    }
    /** What To's notice says Noah will share with this Lightning address (LUD-18); null when it asks for nothing Noah has saved,
     *  or for something Noah can't send. */
    val payerShare: LnurlPayerData.Share? get() = matchingRoute?.let { payerData?.getOrNull() }?.let(LnurlPayerData::share)
    /** Why this Lightning address can't be paid: it requires payer data Noah can't send. */
    private val payerDataFailure get() = matchingRoute?.let { payerData?.exceptionOrNull() }
    /** What To showed this Lightning address will be sent. */
    private val sharedPayerData get() = payerData?.getOrNull().orEmpty()
    private val offersArkRail get() = parsed.destinationType == "lnurl" && matchingRoute?.arkRail(sats, comment, sharedPayerData) != null
    val rails get() = if (offersArkRail) listOf(SendRail.ark, SendRail.lightning) else SendFlow.rails(parsed.destinationType, parsed.bip321)
    /** The note takes Ark away: Ark pays without it, but only an option that reports the payment carries a note. */
    val noteSendsOverLightning get() = comment.isNotEmpty() && parsed.destinationType == "lnurl" &&
        matchingRoute?.let { it.arkRail(sats, "", sharedPayerData) != null && it.arkRail(sats, comment, sharedPayerData) == null } == true
    val availability: Map<String, Boolean> get() {
        val invoice = parsed.bip321?.get("lightningInvoice") ?: destination
        val pending = PaymentEncoding.invoice(invoice)?.hash in pendingLightningHashes
        return mapOf("ark" to (sats > 0 && arkBalance >= sats),
            "lightning" to (sats > 0 && (arkBalance >= sats || pending || parsed.destinationType == "lnurl")),
            "onchain" to (isMax || (sats > 0 && (arkBalance >= sats || onchainBalance >= sats))))
    }
    val sources get() = SendSource.entries.filter {
        val balance = if (it == SendSource.offchain) arkBalance else onchainBalance
        if (isMax) balance > 0 else sats > 0 && balance >= sats
    }
    fun setRecipient(value: String) {
        destination = value; linkAmount = null; recipientRevision++; keypadAfterNote = false
        if (parsed.amount != null) amount = ""
        parsed = SendDestination(); route = null; comment = ""; suggestions = emptyList(); error = null; resolvingRecipient = false
        progress = progress.copy(recipientConfirmed = false, railConfirmed = false, selectedRail = null, rails = emptyList(), selectedRailAvailable = null,
            amountConfirmed = progress.amountConfirmed && amount.isNotEmpty(), sourceConfirmed = isMax && progress.sourceConfirmed)
        if (!isMax) source = null
        discardReview(); payment = null
    }
    fun discardReview() {
        reviewGeneration++; quote?.let { old -> scope.launch { runCatching { discardQuote(old) } } }; quote = null; showReview = false
    }
    fun maxSend() {
        if (controller.locked) return
        reset(); progress = SendProgress(entry = "max"); stage = SendStage.source
    }
    fun recipientFirst() { progress = progress.copy(entry = "recipient-first"); stage = SendStage.recipient }
    /** Scan, paste and recents. [stay]: Amount's Paste keeps you on Amount until the recipient is accepted, so one it can't accept shows today's error there.
     *  From Amount only a request's own amount skips the keypad; a typed one waits for Next (send-receive.md, Amount). */
    suspend fun importRecipient(value: String, stay: Boolean = false) {
        setRecipient(SendDestination.imported(value))
        val keypad = stage == SendStage.amount
        if (keypad) progress = progress.copy(entry = if (sats > 0) "amount-first" else "recipient-first", amountConfirmed = false)
        if (!stay) stage = SendStage.recipient
        acceptRecipient(keypad)
    }
    suspend fun previewRecipient() {
        val revision = recipientRevision; val candidate = destination
        // One already looked up keeps what To made of it, such as a fixed amount.
        if (SendDestination.parse(candidate, network).destinationType != "lnurl" || matchingRoute != null) return
        parsed = SendDestination.parse(candidate, network)
        resolvingRecipient = true
        val resolved = runCatching { resolveRecipient(SendDestination.cleaned(candidate).lowercase()) }.getOrNull()
        if (revision != recipientRevision || !currentCoroutineContext().isActive) return
        // Next may have looked the recipient up meanwhile; what it applied (a fixed amount, say) stands, and a later lookup
        // can't add payer data To didn't show.
        if (matchingRoute == null) route = resolved
        resolvingRecipient = false
    }
    suspend fun acceptRecipient(keypad: Boolean = false) {
        if (busy || controller.locked) return
        ServerEndpoint.shortPayment(destination)?.let { link ->
            setRecipient(link.address)
            linkAmount = link.sats
        }
        busy = true; error = null
        val revision = recipientRevision; val reviewAtStart = reviewGeneration
        val unchanged = { revision == recipientRevision && reviewAtStart == reviewGeneration }
        try {
            if (!recipientAccepted(keypad || keypadAfterNote, unchanged)) return
        } catch (failure: SendFailure) {
            // A service that refused says why; anything else is the recipient's lookup failing.
            if (revision == recipientRevision) lookupFailed(failure.message.takeIf { failure.reason == SendFailure.Reason.refused })
            return
        } catch (_: Exception) {
            if (revision == recipientRevision) lookupFailed(null)
            return
        } finally { busy = false }
        if (unchanged()) advance()
    }
    private fun lookupFailed(message: String?) {
        error = message ?: "Unable to resolve this recipient. Please check the address."
        destinationError = parsed.error
    }
    /** A payment request's own amount replaces the typed one. */
    private fun applyRequestAmount() = parsed.amount?.let { fixed ->
        requireSend(fixed <= 2_100_000_000_000_000L.toBigDecimal() && runCatching { fixed.longValueExact() }.isSuccess)
        amount = fixed.longValueExact().toString(); useFiat = false; progress = progress.copy(amountConfirmed = true)
    }
    /** False when MAX can't pay this recipient or the recipient or review changed while resolving it. */
    private suspend fun recipientAccepted(keypad: Boolean, unchanged: () -> Boolean): Boolean {
        parsed = SendDestination.parse(destination, network)
        requireSend(parsed.destinationType != null && parsed.error == null)
        if (isMax && (!SendFlow.canMax(parsed.destinationType, parsed.bip321) || parsed.amount != null)) {
            error = "MAX requires an on-chain address without a fixed amount."; return false
        }
        if (parsed.destinationType == "offer") {
            val fixed = offerAmount(SendDestination.cleaned(destination))
            if (!unchanged()) return false
            // An offer that fixes its amount behaves like an invoice with one.
            fixed?.let { parsed = parsed.copy(amount = it.toBigDecimal(), isAmountEditable = false) }
        }
        if (parsed.destinationType == "lnurl") { if (!lnurlRoute(keypad, unchanged)) return false } else applyRequestAmount()
        confirmRecipient(keypad)
        return true
    }
    /** Confirms the recipient, and the amount typed first unless this recipient doesn't accept it: then it goes back to Amount, kept for
     *  editing. */
    private fun confirmRecipient(keypad: Boolean) {
        keypadAfterNote = false
        val confirmed = progress.amountConfirmed || (sats > 0 && !keypad)
        if (confirmed && !acceptsAmount) error = amountLimit
        progress = progress.copy(recipientConfirmed = true, amountConfirmed = confirmed && acceptsAmount,
            selectedRail = if (isMax) SendRail.onchain else SendFlow.recommend(rails, availability))
    }
    /** An LNURL-pay recipient, looked up unless the preview already has. One whose limits leave a single whole-sat amount behaves like
     *  an invoice with one. False when the recipient changed meanwhile, when no whole-sat amount fits (with its error), or when To
     *  stays: with an error while the address requires payer data Noah can't send, or after a lookup To hasn't shown yet (a scan,
     *  paste or tapped result) that takes a note or will be sent payer data. */
    private suspend fun lnurlRoute(keypad: Boolean, unchanged: () -> Boolean): Boolean {
        val resolvingNow = matchingRoute == null
        if (resolvingNow) {
            val resolved = resolveRecipient(SendDestination.cleaned(destination).lowercase())
            if (!unchanged()) return false
            route = resolved; requireSend(matchingRoute != null)
        }
        if (!applyLnurlAmount()) return false
        val failure = payerDataFailure
        failure?.let { error = it.message }
        val unseen = resolvingNow && (((matchingRoute?.commentAllowed ?: 0) > 0 && comment.isEmpty()) || payerShare != null)
        if (failure == null && !unseen) return true
        keypadAfterNote = keypad; stage = SendStage.recipient
        return false
    }
    private fun applyLnurlAmount(): Boolean {
        val accepted = matchingRoute?.acceptedSats ?: run { error = subSatoshi; return false }
        val fixed = linkAmount ?: accepted.first.takeIf { it == accepted.last }
        if (fixed != null && fixed !in accepted) { error = amountLimit; return false }
        if (fixed != null) parsed = parsed.copy(amount = fixed.toBigDecimal(), isAmountEditable = false)
        applyRequestAmount()
        return true
    }
    suspend fun continueStage() {
        if (busy || controller.locked) return
        error = null
        if (stage == SendStage.recipient) { acceptRecipient(); return }
        if (confirmStage()) advance()
    }
    /** Confirms the current stage's choice; false, with an error, when it can't pay. */
    private fun confirmStage(): Boolean {
        when (stage) {
            SendStage.amount -> {
                val problem = if (sats !in validSats) zeroAmount else amountLimit.takeUnless { acceptsAmount }
                if (problem != null) { error = problem; return false }
                progress = progress.copy(amountConfirmed = true)
            }
            SendStage.method -> {
                if (availability[progress.selectedRail?.name] != true) { error = "Insufficient funds for this payment method."; return false }
                progress = progress.copy(railConfirmed = true)
            }
            SendStage.source -> {
                if (source !in sources || source == null) { error = "Choose a balance with sufficient funds."; return false }
                progress = progress.copy(sourceConfirmed = true, selectedRail = if (isMax) SendRail.onchain else progress.selectedRail)
            }
            SendStage.recipient, SendStage.review -> Unit
        }
        return true
    }
    private suspend fun advance() {
        if (source !in sources) { source = null; progress = progress.copy(sourceConfirmed = false) }
        if (sources.size == 1 && source == null) source = sources.first()
        val selected = if (!progress.railConfirmed && !isMax) SendFlow.recommend(rails, availability) else progress.selectedRail
        progress = progress.copy(rails = rails, sourceOptions = sources, selectedRail = selected, selectedRailAvailable = availability[selected?.name])
        stage = progress.next
        if (stage == SendStage.review) review()
    }
    suspend fun review() {
        // The previous rail's payment would show its target while this one is quoted.
        discardReview(); payment = null; busy = true; val generation = reviewGeneration
        try {
            val rail = progress.selectedRail ?: throw SendFailure(SendFailure.Reason.invalid)
            val payment = reviewedPayment(rail)
            val reviewed = quotePayment(payment)
            if (generation != reviewGeneration || !currentCoroutineContext().isActive) { withContext(NonCancellable) { discardQuote(reviewed) }; return }
            quote = reviewed; this.payment = payment; showReview = true
        } catch (_: OutsideLimits) {
            if (generation == reviewGeneration && currentCoroutineContext().isActive) {
                progress = progress.copy(amountConfirmed = false); error = amountLimit; stage = SendStage.amount
            }
        } catch (failure: SendFailure) {
            reviewFailed(generation, failure.message)
        } catch (_: Exception) {
            reviewFailed(generation, null)
        } finally { busy = false }
    }
    private suspend fun reviewFailed(generation: Int, message: String?) {
        if (generation == reviewGeneration && currentCoroutineContext().isActive) {
            error = message ?: "Unable to prepare this payment. Check the destination and available funds."; stage = SendStage.recipient
        }
    }
    /** The payment the chosen rail sends: a payment request's rail-specific target, or a Lightning address's Ark one. */
    private suspend fun reviewedPayment(rail: SendRail): SendPayment {
        // One amount throughout: in fiat, sats follow the price, which can move while the callback answers.
        val sats = this.sats
        var (method, target) = railTarget(rail)
        var arkReport: String? = null
        if (method == "lnurl") {
            val route = matchingRoute ?: throw SendFailure(SendFailure.Reason.invalid)
            // A fiat amount can drift out of the limits Amount checked.
            if (route.acceptedSats?.contains(sats) != true) throw OutsideLimits()
            val msat = Math.multiplyExact(sats, 1000); requireSend(msat in route.minMsat..route.maxMsat && comment.length <= route.commentAllowed)
            val ark = route.arkRail(sats, comment, sharedPayerData)
            if (rail == SendRail.ark && ark != null) {
                // As on Lightning, the callback gets only what To showed.
                val destination = arkDestination(ark, route, sats, comment, if (route.arkReports(sats)) payerData?.getOrThrow().orEmpty() else emptyMap())
                method = "ark"; target = destination.address; arkReport = destination.report
            }
        }
        if (method == "lightning") requireInvoiceAmount(target, sats)
        // The quote sends only what To showed.
        val shared = if (method == "lnurl") payerData?.getOrThrow()?.takeIf { it.isNotEmpty() } else null
        val payment = SendPayment(target, method, sats, if (rail == SendRail.onchain) source else null, isMax, comment, repeatMetadata(), shared,
            arkReport)
        requireSend(!isMax || (method == "onchain" && source != null))
        return payment
    }
    private fun requireInvoiceAmount(invoice: String, sats: Long) {
        PaymentEncoding.invoice(invoice)?.sats?.takeIf { it.signum() > 0 }?.let { requireSend(it.compareTo(sats.toBigDecimal()) == 0) }
    }
    /** What Repeat needs to send to a Lightning address again. */
    private fun repeatMetadata() = if (parsed.destinationType == "lnurl" && SendDestination.isLightningAddress(destination)) {
        SendPayment.metadata(destination, comment, amount, if (useFiat) fiatCurrency else null)
    } else null
    private fun railTarget(rail: SendRail): Pair<String, String> {
        var method = parsed.destinationType ?: ""; var target = SendDestination.cleaned(destination)
        if (method == "lnurl") target = target.lowercase()
        parsed.bip321?.let { request -> method = SendFlow.method(rail, request) ?: throw SendFailure(SendFailure.Reason.invalid)
            target = request.getValue(mapOf("ark" to "arkAddress", "lightning" to "lightningInvoice", "offer" to "offer",
                "onchain" to "onchainAddress").getValue(method)) }
        return method to target
    }
    fun reset() {
        if (controller.locked) return
        discardReview(); amount = ""; setRecipient(""); comment = ""; useFiat = false; progress = SendProgress(); source = null; stage = SendStage.amount
        payment = null; error = null
    }
    fun prefill(repeat: RepeatPayment, currency: String) {
        if (controller.locked) return
        reset(); setRecipient(repeat.destination)
        val prefill = repeat.prefill(currency)
        amount = prefill.amountInput; useFiat = prefill.amountMode == "FIAT"; comment = repeat.comment
        progress = SendProgress(entry = "recipient-first"); stage = SendStage.recipient
    }
    /**
     * A recent recipient's shortcut or an assistant's Pay: [recipient] taken as a scan takes it and, with [sats], the
     * amount already confirmed, so Send goes on as far as its review. Only holding to send pays.
     */
    suspend fun importPayment(recipient: String, sats: Long?) {
        if (controller.locked) return
        reset()
        if (sats != null) { amount = sats.toString(); progress = SendProgress(entry = "recipient-first"); stage = SendStage.recipient }
        importRecipient(recipient)
    }
    fun toggleCurrency() {
        // A fixed amount stays in sats: a fiat round trip could round it away from what the request asks for.
        val price = btcPrice?.takeIf { parsed.isAmountEditable } ?: return; val value = sats
        // The currency first, so amount's setter checks the converted text in it.
        useFiat = !useFiat
        amount = if (value == 0L) {
            ""
        } else {
            val converted = if (useFiat) FiatCurrency.satsToFiat(value, price, fiatCurrency) else value.toString()
            // Leave empty when the amount rounds to zero (e.g. 1 sat -> "0.00") so typing doesn't append to "0.00".
            if ((converted.toDoubleOrNull() ?: 0.0) == 0.0) "" else converted
        }
    }
    private class OutsideLimits : Exception()
    private companion object {
        const val zeroAmount = "Enter an amount greater than zero."
        /** Amount shows it with the limit the amount broke ([brokenLimit]); this is the text without one. */
        const val amountLimit = "Enter an amount this recipient accepts."
        const val subSatoshi = "This recipient asks for a fraction of a satoshi, which can't be sent."
        val validSats = 1..2_100_000_000_000_000L
    }
}
