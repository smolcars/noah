package com.noahwallet

import android.content.Intent
import androidx.compose.runtime.Composable
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.PaymentSheet

/** A separate, translucent task: finishing reveals the caller, including when Noah is already open. */
class PaymentActivity : MainActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Settings' probe only needed Android to pick (and remember) Noah; there's nothing to pay.
        if (intent?.dataString.equals(com.noahwallet.ui.PaymentLinks.defaultCheck, ignoreCase = true)) finish()
    }

    @Composable
    override fun AppContent(current: AppModel) {
        PaymentSheet(current, close = ::finish, openApp = {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            finish()
        })
    }
}
