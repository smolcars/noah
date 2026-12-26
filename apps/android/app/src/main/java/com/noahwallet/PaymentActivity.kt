package com.noahwallet

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.lifecycleScope
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.PaymentSheet
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A separate, translucent task: finishing reveals the caller, including when Noah is already open. */
class PaymentActivity : MainActivity() {
    /** Android's opening animation has finished, so the sheet's scrim can fade in without moving (PaymentSheetFrame). */
    private val entered = mutableStateOf(false)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated (a rotation), it entered long ago; otherwise a second at most, should Android never say.
        if (savedInstanceState != null) entered.value = true else lifecycleScope.launch { delay(1_000); entered.value = true }
        // Settings' probe only needed Android to pick (and remember) Noah; there's nothing to pay.
        if (intent?.dataString.equals(com.noahwallet.ui.PaymentLinks.defaultCheck, ignoreCase = true)) finish()
        // Shared text with no payment request in it has nothing for the sheet: it just opens Noah, as it always has.
        else if (savedInstanceState == null && intent?.action == Intent.ACTION_SEND &&
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(com.noahwallet.ui.PaymentLinks::shared) == null) openApp()
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        entered.value = true
    }

    private fun openApp() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    @Composable
    override fun AppContent(current: AppModel) {
        PaymentSheet(current, entered.value, close = ::finish, openApp = ::openApp)
    }
}
