package com.noahwallet.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.noahwallet.localization.tr
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable fun SendScanner(onClose: () -> Unit, onScan: (String) -> Unit) {
    val context = LocalContext.current
    var permitted by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var denied by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed -> permitted = allowed; denied = !allowed }
    LaunchedEffect(Unit) { if (!permitted) permission.launch(Manifest.permission.CAMERA) }
    BackHandler(onBack = onClose)
    val scroll = rememberScrollState()
    Column(Modifier.fillMaxSize().readableWidth().then(if (!permitted) Modifier.verticalScroll(scroll) else Modifier).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(tr("Scan QR code"), Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
            TextButton(onClick = onClose) { Text(tr("Close")) }
        }
        if (permitted) {
            CameraScan(onScan) { cameraError = it }
            Text(tr("Point your camera at a payment QR code."))
        }
        cameraError?.let { Text(tr(it), color = MaterialTheme.colorScheme.error) }
        if (denied) CameraDenied { permission.launch(Manifest.permission.CAMERA) }
    }
}

/** The back camera's preview, decoding each frame until one holds a code; [failed] says why the camera can't start. */
@Composable
private fun ColumnScope.CameraScan(onScan: (String) -> Unit, failed: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = androidx.compose.ui.platform.LocalView.current
    val scan by rememberUpdatedState(onScan)
    val preview = remember { PreviewView(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(owner, preview) {
        val active = AtomicBoolean(true); val scanned = AtomicBoolean(false)
        val future = ProcessCameraProvider.getInstance(context)
        val main = ContextCompat.getMainExecutor(context)
        val rotation = view.display?.rotation ?: android.view.Surface.ROTATION_0
        val analysis = ImageAnalysis.Builder().setTargetRotation(rotation).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        val cameraPreview = Preview.Builder().setTargetRotation(rotation).build().also { it.surfaceProvider = preview.surfaceProvider }
        val displays = context.getSystemService(android.content.Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        val displayListener = rotationFollower(view, analysis, cameraPreview)
        displays.registerDisplayListener(displayListener, android.os.Handler(android.os.Looper.getMainLooper()))
        val reader = QRFrameDecoder.newReader()
        analysis.setAnalyzer(executor) { image ->
            try {
                if (!active.get() || scanned.get()) return@setAnalyzer
                val value = decodeFrame(image, reader)
                if (value != null && scanned.compareAndSet(false, true)) main.execute { if (active.get()) scan(value) }
            } catch (_: Exception) { /* Unreadable frames are expected; never log a scanned payload. */ }
            finally { image.close(); reader.reset() }
        }
        future.addListener({
            if (active.get()) try {
                val provider = future.get()
                if (!provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) failed("No camera is available. You can paste the payment request instead.")
                else provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, cameraPreview, analysis)
            } catch (_: Exception) { failed("Camera unavailable. Close the scanner and try again.") }
        }, main)
        onDispose {
            active.set(false); analysis.clearAnalyzer(); displays.unregisterDisplayListener(displayListener)
            if (future.isDone) runCatching { future.get().unbind(cameraPreview, analysis) }
            executor.shutdown()
        }
    }
    AndroidView(factory = { preview }, modifier = Modifier.weight(1f).fillMaxWidth())
}

/** Keeps the camera's frames upright as the display turns. */
private fun rotationFollower(view: android.view.View, analysis: ImageAnalysis, preview: Preview) =
    object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (view.display?.displayId == displayId) {
                val current = view.display?.rotation ?: android.view.Surface.ROTATION_0
                analysis.targetRotation = current
                preview.targetRotation = current
            }
        }
    }

/** A frame's luminance (its Y plane, by row and pixel stride), decoded upright. */
private fun decodeFrame(image: androidx.camera.core.ImageProxy, reader: MultiFormatReader): String? {
    val plane = image.planes[0]; val buffer = plane.buffer; val origin = buffer.position()
    val luminance = ByteArray(image.width * image.height)
    for (y in 0 until image.height) {
        for (x in 0 until image.width) luminance[y * image.width + x] = buffer.get(origin + y * plane.rowStride + x * plane.pixelStride)
    }
    return QRFrameDecoder.decode(luminance, image.width, image.height, image.imageInfo.rotationDegrees, reader)
}

/** Without the camera: ask again, or open the app's settings. */
@Composable
private fun CameraDenied(ask: () -> Unit) {
    val context = LocalContext.current
    Text(tr("Permission required"), style = MaterialTheme.typography.titleLarge)
    Text(tr("Camera permission is required to scan QR codes."))
    NoahButton("Allow camera", onClick = ask)
    TextButton(onClick = {
        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
    }) { Text(tr("Open settings")) }
}

/** Y-plane only; respect row/pixel strides before calling. Rotation is testable without a camera. */
internal object QRFrameDecoder {
    fun newReader() = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE, BarcodeFormat.EAN_13),
            DecodeHintType.TRY_HARDER to true
        ))
    }

    fun decode(bytes: ByteArray, width: Int, height: Int, rotation: Int, reader: MultiFormatReader = newReader()): String? {
        require(width > 0 && height > 0 && bytes.size == width * height)
        val turns = ((rotation % 360 + 360) % 360) / 90
        var data = bytes; var w = width; var h = height
        repeat(turns) {
            val next = ByteArray(data.size)
            for (y in 0 until h) for (x in 0 until w) next[x * h + (h - 1 - y)] = data[y * w + x]
            data = next; val old = w; w = h; h = old
        }
        val source = PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)
        return reader.decodeLightOrDark(source)
    }
}

/** Invert the luminance before binarizing so ZXing recomputes local thresholds for light-on-dark codes. */
private fun MultiFormatReader.decodeLightOrDark(source: LuminanceSource): String? {
    fun read(candidate: LuminanceSource) = runCatching { decodeWithState(BinaryBitmap(HybridBinarizer(candidate))).text }.getOrNull()
    return read(source) ?: read(source.invert())
}

/** The QR code in an image shared with Noah ([PaymentLinks.readImage]). Never log what it reads. */
internal object SharedImageDecoder {
    /** Fits a phone screenshot whole; a camera photo is halved until it fits, which a QR code it holds survives. */
    private const val LONGEST_SIDE = 2400

    /** Null for an image Noah can't open or read, or one with no QR code. Blocks: call it off the main thread. */
    fun read(context: android.content.Context, uri: android.net.Uri): String? = try {
        val resolver = context.contentResolver
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > LONGEST_SIDE) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }?.let { bitmap ->
            val width = bitmap.width; val height = bitmap.height
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            bitmap.recycle()
            decode(pixels, width, height)
        }
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) { null } // revoked access, a deleted file, a broken image

    /**
     * [pixels]: ARGB, row by row. A light-on-dark code (a dark-mode screenshot) is read too, and so is one drawn on a
     * transparent background, which ZXing (reading colour only) would otherwise see as whatever colour those pixels store.
     */
    fun decode(pixels: IntArray, width: Int, height: Int): String? {
        val reader = MultiFormatReader().apply {
            setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true))
        }
        val opaque = pixels.all { it ushr 24 == 0xFF }
        val backgrounds = if (opaque) listOf(pixels) else listOf(WHITE, BLACK).map { under -> IntArray(pixels.size) { over(pixels[it], under) } }
        return backgrounds.firstNotNullOfOrNull { reader.decodeLightOrDark(RGBLuminanceSource(width, height, it)) }
    }

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()

    /** [pixel] drawn over the opaque colour [under]. */
    private fun over(pixel: Int, under: Int): Int {
        val alpha = pixel ushr 24
        fun channel(shift: Int) = ((pixel shr shift and 0xFF) * alpha + (under shr shift and 0xFF) * (255 - alpha)) / 255
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
