package com.noahwallet.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.noahwallet.send.SendController

/** In-memory ownership survives rotation, but never restores a payment link after process death. */
internal class PaymentSheetRequest : ViewModel() {
    var accepted by mutableStateOf(false)
        private set
    var destination by mutableStateOf<String?>(null)
    /** The accepted request, kept so "Pay again anyway" can read it again; never saved. */
    var link by mutableStateOf<String?>(null)
        private set

    fun deliver(links: PaymentLinks, send: SendController) {
        if (links.pending == null || send.loading) return
        // Taking this link ends any earlier refusal (another review was open then); only a second link is refused here.
        if (accepted) {
            links.drop(); links.blocked = true
        } else links.deliver(send, PaymentReviews.count) { links.blocked = false; accepted = true; destination = it; link = it }
    }
}
