package live.koharu.pcremote

import live.koharu.pcremote.qr.PhotoQrResult
import live.koharu.pcremote.qr.classifyPhotoBarcodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoQrResultTest {

    @Test
    fun findsFirstValidPairingPayload() {
        val result = classifyPhotoBarcodes(
            listOf(
                null,
                "https://www.youtube.com/watch?v=abc",
                "pcremote://pair?url=https%3A%2F%2Fabc.trycloudflare.com&pin=482913&ver=3.2.0",
            )
        )
        assertTrue(result is PhotoQrResult.Found)
        val found = result as PhotoQrResult.Found
        assertEquals("https://abc.trycloudflare.com", found.payload.serverAddress)
        assertEquals("482913", found.payload.pin)
        assertEquals("https", found.payload.scheme)

        val https = classifyPhotoBarcodes(listOf("https://abc.trycloudflare.com/?pin=123456"))
        assertTrue(https is PhotoQrResult.Found)
        assertEquals("https://abc.trycloudflare.com", (https as PhotoQrResult.Found).payload.serverAddress)
    }

    @Test
    fun reportsNoQrWhenEmptyOrAllBlank() {
        assertEquals(PhotoQrResult.NoQr, classifyPhotoBarcodes(emptyList()))
        assertEquals(PhotoQrResult.NoQr, classifyPhotoBarcodes(listOf(null, "   ")))
    }

    @Test
    fun reportsInvalidPayloadWhenQrIsNotPairing() {
        val result = classifyPhotoBarcodes(listOf("https://www.youtube.com/watch?v=abc"))
        assertTrue(result is PhotoQrResult.InvalidPayload)
        assertEquals("https://www.youtube.com/watch?v=abc", (result as PhotoQrResult.InvalidPayload).raw)
    }
}
