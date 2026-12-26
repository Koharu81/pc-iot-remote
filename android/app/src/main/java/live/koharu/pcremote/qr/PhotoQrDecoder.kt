package live.koharu.pcremote.qr

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import live.koharu.pcremote.net.PairPayload
import live.koharu.pcremote.net.QrPayload
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Outcome of reading a pairing QR code from a gallery photo. */
sealed interface PhotoQrResult {
    data class Found(val raw: String, val payload: PairPayload) : PhotoQrResult
    data object NoQr : PhotoQrResult
    data class InvalidPayload(val raw: String) : PhotoQrResult
    data class LoadFailed(val reason: String? = null) : PhotoQrResult
}

/**
 * Pure classification of decoded barcode strings (JVM unit-testable).
 * The first raw value that [QrPayload.parse] accepts wins.
 */
fun classifyPhotoBarcodes(rawValues: List<String?>): PhotoQrResult {
    val raws = rawValues.mapNotNull { it?.trim() }.filter { it.isNotEmpty() }
    if (raws.isEmpty()) return PhotoQrResult.NoQr
    for (raw in raws) {
        val payload = QrPayload.parse(raw)
        if (payload != null) return PhotoQrResult.Found(raw, payload)
    }
    return PhotoQrResult.InvalidPayload(raws.first())
}

/**
 * Decode a QR code from a photo chosen with the Android Photo Picker
 * (`ActivityResultContracts.PickVisualMedia`, zero storage permissions).
 *
 * Image loading and ML Kit barcode scanning (FORMAT_QR_CODE) run off the main
 * thread (`Dispatchers.Default` / `Dispatchers.IO`). Never throws.
 */
suspend fun decodeQrFromImage(context: Context, uri: Uri): PhotoQrResult = withContext(Dispatchers.Default) {
    val appContext = context.applicationContext
    val image = try {
        withContext(Dispatchers.IO) { InputImage.fromFilePath(appContext, uri) }
    } catch (e: Exception) {
        return@withContext PhotoQrResult.LoadFailed(e.message)
    }
    val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()
    val scanner = BarcodeScanning.getClient(options)
    try {
        val barcodes: List<Barcode> = suspendCancellableCoroutine { cont ->
            scanner.process(image)
                .addOnCompleteListener { task ->
                    if (!cont.isActive) return@addOnCompleteListener
                    if (task.isSuccessful) {
                        cont.resume(task.result ?: emptyList())
                    } else {
                        cont.resumeWithException(task.exception ?: RuntimeException("QR 분석 실패"))
                    }
                }
        }
        classifyPhotoBarcodes(barcodes.map { it.rawValue })
    } catch (e: Exception) {
        PhotoQrResult.LoadFailed(e.message)
    } finally {
        runCatching { scanner.close() }
    }
}
