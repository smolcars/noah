package com.noahwallet

import android.content.Intent
import android.net.Uri
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.noahwallet.ui.AppModel
import com.noahwallet.ui.PaymentLinks
import com.noahwallet.ui.PaymentSheet
import com.noahwallet.ui.SharedImageDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A separate, translucent task: finishing reveals the caller, including when Noah is already open. */
class PaymentActivity : MainActivity() {
    /** Android's opening animation has finished, so the sheet's scrim can fade in without moving (PaymentSheetFrame). */
    private val entered = mutableStateOf(false)
    private val links: PaymentLinks by viewModels()

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated (a rotation), it entered long ago; otherwise a second at most, should Android never say.
        if (savedInstanceState != null) entered.value = true else lifecycleScope.launch { delay(1_000); entered.value = true }
        // Settings' probe only needed Android to pick (and remember) Noah; there's nothing to pay.
        if (intent?.dataString.equals(PaymentLinks.defaultCheck, ignoreCase = true)) finish()
        else if (savedInstanceState == null && intent?.action == Intent.ACTION_SEND) share(intent)
    }

    /** Text's payment request opens the sheet ([PaymentLinks.receive] has it); else an image's QR code is read for one. */
    private fun share(intent: Intent) {
        if (sharedTextHasRequest(intent)) return
        // Nothing for the sheet: it just opens Noah, as shared text without a request always has.
        val image = sharedImage(intent) ?: return openApp()
        read(image, openAppWithoutRequest = true)
    }

    /**
     * A share reaching this sheet while it's kept alive (its unlock prompt was up, or it holds a payment): text already
     * reaches [PaymentLinks.receive], and an image's request is read too. Like a link, it waits until the sheet can take
     * it (after unlocking). One without a request leaves the sheet as it is: opening Noah would close it.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_SEND && !sharedTextHasRequest(intent)) sharedImage(intent)?.let { read(it, openAppWithoutRequest = false) }
    }

    private fun sharedTextHasRequest(intent: Intent) = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(PaymentLinks::shared) != null

    private fun sharedImage(intent: Intent): Uri? =
        if (intent.type?.startsWith("image/") == true) IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) else null

    private fun read(image: Uri, openAppWithoutRequest: Boolean) {
        val context = applicationContext
        links.readImage(openAppWithoutRequest) { withContext(Dispatchers.IO) { SharedImageDecoder.read(context, image) } }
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
