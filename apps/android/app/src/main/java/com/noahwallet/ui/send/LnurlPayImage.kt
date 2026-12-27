package com.noahwallet.ui.send

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

/** Key the state itself so changing recipients clears the old picture before the next frame. */
@Composable
internal fun rememberLnurlPayImage(metadata: String?) = rememberPicture(metadata, LnurlPayImage::decode)

@Composable
internal fun rememberAvatar(encoded: String?) = rememberPicture(encoded, LnurlPayImage::decodeBase64)

@Composable
private fun rememberPicture(source: String?, decode: (String) -> ImageBitmap?): ImageBitmap? {
    if (source == null) return null
    return key(source) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.Default) { decode(source) }
        }.value
    }
}

/** LUD-06 permits a single inline PNG or JPEG. An unusable thumbnail never invalidates the recipient. */
internal object LnurlPayImage {
    private const val MAX_CHARACTERS = 136_536
    private const val MAX_BYTES = 100 * 1024
    private const val MAX_SIDE = 4096
    private const val THUMBNAIL = 256
    private val types = setOf("image/png;base64", "image/jpeg;base64")

    fun decode(metadata: String): ImageBitmap? = runCatching {
        val entries = Json.parseToJsonElement(metadata) as? JsonArray ?: return null
        // Other metadata types can carry arbitrary JSON values.
        val entry = entries.filterIsInstance<JsonArray>().singleOrNull { it.text(0) in types } ?: return null
        decodeBase64(entry.text(1) ?: return null)
    }.getOrNull()

    fun decodeBase64(encoded: String): ImageBitmap? = runCatching {
        if (encoded.length !in 1..MAX_CHARACTERS) return null
        val bytes = Base64.decode(encoded)
        if (bytes.size > MAX_BYTES) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        // ZBD labels JPEGs as PNG. Require a supported label and a supported image independently.
        if (options.outMimeType != "image/png" && options.outMimeType != "image/jpeg") return null
        if (options.outWidth !in 1..MAX_SIDE || options.outHeight !in 1..MAX_SIDE) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) > THUMBNAIL * options.inSampleSize) options.inSampleSize *= 2
        val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val size = minOf(image.width, image.height)
        Bitmap.createBitmap(image, (image.width - size) / 2, (image.height - size) / 2, size, size).asImageBitmap()
    }.getOrNull()

    private fun JsonArray.text(index: Int) = (getOrNull(index) as? JsonPrimitive)?.takeIf { it.isString }?.content
}
