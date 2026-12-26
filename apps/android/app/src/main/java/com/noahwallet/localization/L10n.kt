package com.noahwallet.localization

import android.content.Context
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.noahwallet.services.storage.LegacyLocale
import java.security.MessageDigest
import java.util.Locale

/** Source-keyed GT resources. Background callers always resolve persisted state afresh. */
object L10n {
    fun resourceName(source: String): String = "gt_" + MessageDigest.getInstance("SHA-256")
        .digest(source.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    /** Resources are keyed by their source text's hash, so lookups go by name; 0 when the catalog lacks it. */
    @android.annotation.SuppressLint("DiscouragedApi")
    internal fun id(resources: android.content.res.Resources, source: String, type: String, packageName: String): Int =
        resources.getIdentifier(resourceName(source), type, packageName)

    fun context(context: Context, locale: String = LegacyLocale.resolved(context)): Context =
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(locale)) })

    fun text(context: Context, source: String, vararg arguments: Any): String {
        val localized = context(context)
        val id = id(localized.resources, source, "string", context.packageName)
        return if (id == 0) source else if (arguments.isEmpty()) localized.getString(id) else localized.getString(id, *arguments)
    }

    /** [tr] outside composition: [resources] are already in the app's language. */
    fun text(resources: android.content.res.Resources, source: String): String {
        val id = id(resources, source, "string", com.noahwallet.BuildConfig.APPLICATION_ID)
        return if (id == 0) source else resources.getString(id)
    }

    fun plural(context: Context, source: String, count: Int, vararg arguments: Any): String = plural(context, source, count.toLong(), *arguments)

    /** A count past Int (a balance in sats) takes Int.MAX_VALUE's form, as [trPlural]'s does, and is written in full. */
    fun plural(context: Context, source: String, count: Long, vararg arguments: Any): String {
        val localized = context(context)
        val id = id(localized.resources, source, "plurals", context.packageName)
        require(id != 0) { """Missing plural resource: $source""" }
        return localized.resources.getQuantityString(id, count.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
            java.text.NumberFormat.getIntegerInstance(localized.resources.configuration.locales[0]).format(count), *arguments)
    }
}

@Composable
fun tr(source: String, vararg arguments: Any): String {
    val resources = LocalResources.current
    val id = L10n.id(resources, source, "string", com.noahwallet.BuildConfig.APPLICATION_ID)
    return if (id == 0) source else if (arguments.isEmpty()) stringResource(id) else stringResource(id, *arguments)
}

@Composable
fun trPlural(source: String, count: Int, vararg arguments: Any): String = trPlural(source, count.toLong(), *arguments)

/** A count past Int (a migrated schedule's billions) takes Int.MAX_VALUE's form: "other" in every language Noah ships. */
@Composable
fun trPlural(source: String, count: Long, vararg arguments: Any): String {
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val id = L10n.id(resources, source, "plurals", com.noahwallet.BuildConfig.APPLICATION_ID)
    val quantity = count.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    return String.format(locale, resources.getQuantityString(id, quantity), java.text.NumberFormat.getIntegerInstance(locale).format(count), *arguments)
}
