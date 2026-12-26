package com.noahwallet.ui.settings

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.noahwallet.localization.tr
import com.noahwallet.ui.PaymentLinks
import com.noahwallet.ui.WalletAlertDialog

/**
 * Which app opens `lightning:` links. Android lets only the user choose a default for a custom scheme (its chooser's
 * Always), so Noah can report the choice and lead to it, never make it.
 */
internal object LightningLinks {
    sealed interface Handler {
        data object Noah : Handler
        /** No default: Android asks which app to use. */
        data object Ask : Handler
        data class Other(val packageName: String, val label: String) : Handler
    }

    /**
     * The probe a browser would send. BROWSABLE matters: Always saves a filter with the probe's categories, and a
     * browser's link carries BROWSABLE, so a choice made without it wouldn't cover browser links.
     */
    fun probe(): Intent = Intent(Intent.ACTION_VIEW, PaymentLinks.defaultCheck.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)

    fun handler(context: Context): Handler {
        val pm = context.packageManager
        val resolved = runCatching { pm.resolveActivity(probe(), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName }.getOrNull()
        val handlers = runCatching { pm.queryIntentActivities(probe(), PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo.packageName } }
            .getOrDefault(emptyList()).toSet()
        return handler(resolved, handlers, context.packageName) { name ->
            runCatching { pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString() }.getOrDefault(name)
        }
    }

    /** A link goes to [resolved] without asking only when it is one of the [handlers]; otherwise it's Android's chooser. */
    fun handler(resolved: String?, handlers: Set<String>, own: String, label: (String) -> String): Handler = when {
        resolved == own -> Handler.Noah
        resolved != null && resolved in handlers -> Handler.Other(resolved, label(resolved))
        else -> Handler.Ask
    }
}

/** The Settings row: who opens Lightning links, and the way to make it Noah. */
@Composable
internal fun LightningLinksRow(divider: Boolean) {
    val context = LocalContext.current
    val toasts = LocalSettingsToasts.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var handler by remember { mutableStateOf(LightningLinks.handler(context)) }
    var dialog by remember { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    // Noah's lightning filter matches closer than other apps', so Android's chooser lists the apps without one on top: pick
    // Noah, then Always. Just once puts Noah on top instead, with Always beside it; so a first pass that didn't stick asks
    // for a second.
    var again by remember { mutableStateOf(false) }
    val nowNoah = tr("Noah now opens Lightning links."); val alreadyNoah = tr("Noah opens Lightning links.")
    LaunchedEffect(lifecycle) {
        // Back from Android's chooser or another app's settings: look again.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            handler = LightningLinks.handler(context)
            if (!choosing) return@repeatOnLifecycle
            choosing = false
            if (handler == LightningLinks.Handler.Noah) { again = false; toasts.show(nowNoah) }
            else if (handler == LightningLinks.Handler.Ask) { again = true; dialog = true }
        }
    }
    val current = handler
    SettingsRow(tr("Lightning links"), SettingsIcons.bolt, value = when (current) {
        LightningLinks.Handler.Noah -> "Noah"
        LightningLinks.Handler.Ask -> tr("Ask each time")
        is LightningLinks.Handler.Other -> current.label
    }, dot = if (current == LightningLinks.Handler.Noah) null else RowDot.attention, divider = divider,
        modifier = Modifier.testTag("settings-lightning-links")) {
        if (current == LightningLinks.Handler.Noah) toasts.show(alreadyNoah) else dialog = true
    }
    if (!dialog) return
    val other = current as? LightningLinks.Handler.Other
    LightningLinksDialog(other, again, close = { dialog = false }, notNow = { dialog = false; again = false }) {
        dialog = false
        if (other != null) runCatching {
            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${other.packageName}".toUri()))
        } else {
            // Android's own chooser, with Always; Noah closes the probe at once.
            choosing = runCatching { context.startActivity(LightningLinks.probe()) }.isSuccess
        }
    }
}

/** How to make Noah the default: clear [other]'s Always first, else Android's chooser (once [again] if a first pass didn't stick). */
@Composable
private fun LightningLinksDialog(other: LightningLinks.Handler.Other?, again: Boolean, close: () -> Unit, notNow: () -> Unit, act: () -> Unit) {
    WalletAlertDialog(onDismissRequest = close,
        title = { Text(when {
            other != null -> tr("{app} opens Lightning links", other.label)
            again -> tr("One more step")
            else -> tr("Open Lightning links in Noah")
        }) },
        text = {
            Text(if (other != null) tr("To use Noah, open {app}'s settings, tap Open by default, then Clear default preferences. Then come back here.",
                other.label)
            else if (again) tr("Tap Choose Noah again. At the top, next to Open with Noah, tap Always.")
            else tr("Tap Choose Noah, pick Noah from the list, then tap Always."))
        },
        confirmButton = {
            TextButton(act, Modifier.testTag("settings-lightning-links-action")) {
                Text(if (other != null) tr("Open {app} settings", other.label) else tr("Choose Noah"))
            }
        },
        dismissButton = { TextButton(notNow) { Text(tr("Not now")) } })
}
