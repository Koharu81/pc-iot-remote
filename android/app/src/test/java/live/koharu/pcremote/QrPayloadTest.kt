package live.koharu.pcremote

import live.koharu.pcremote.net.QrPayload
import live.koharu.pcremote.net.ScreenFrameData
import live.koharu.pcremote.update.UpdateManager
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class QrPayloadTest {

    @Test
    fun parsesPcRemotePairingUri() {
        val p = QrPayload.parse("pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver=2.0.0")
        assertNotNull(p)
        assertEquals("192.168.0.12", p!!.host)
        assertEquals(8765, p.port)
        assertEquals("482913", p.pin)
        assertEquals("2.0.0", p.version)
        assertEquals("192.168.0.12:8765", p.serverAddress)

        val v3 = QrPayload.parse("PCREMOTE://PAIR?host=192.168.0.12&port=8765&pin=482913&ver=3.0.0")
        assertNotNull(v3)
        assertEquals("3.0.0", v3!!.version)

        // percent-encoded values are decoded exactly once
        val encoded = QrPayload.parse("pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver=3.0.0&ignored=a%26b#frag")
        assertNotNull(encoded)
        assertEquals("482913", encoded!!.pin)
        assertEquals("3.0.0", encoded.version)
    }

    @Test
    fun rejectsPairUrisWithWrongActionOrControlCharacters() {
        assertNull(QrPayload.parse("pcremote://pairing?host=192.168.0.12&port=8765&pin=1234"))
        assertNull(QrPayload.parse("pcremote://pairx?host=192.168.0.12&pin=1234"))
        assertNull(QrPayload.parse("pcremote://pair?host=192.168.0.12&port=abc&pin=1234"))
        assertNull(QrPayload.parse("pcremote://pair?host=192.168.0.12&pin=12%2034"))
        assertNull(QrPayload.parse("pcremote://pair?host=192.168.0.12&port=8765&pin="))
        // IPv6 pair payload
        val v6 = QrPayload.parse("pcremote://pair?host=%5B%3A%3A1%5D&port=8765&pin=1234")
        assertNotNull(v6)
        assertEquals("::1", v6!!.host)
        assertEquals("[::1]:8765", v6.serverAddress)
    }

    @Test
    fun parsesHttpFallbackPayload() {
        val p = QrPayload.parse("http://192.168.1.20:8765/?pin=123456")
        assertNotNull(p)
        assertEquals("192.168.1.20", p!!.host)
        assertEquals(8765, p.port)
        assertEquals("123456", p.pin)
        assertEquals("192.168.1.20:8765", p.serverAddress)

        val withPair = QrPayload.parse("http://192.168.1.20:9000/?pair=pcremote%3A%2F%2Fpair%3Fhost%3D192.168.1.20%26port%3D8765%26pin%3D654321")
        assertNotNull(withPair)
        assertEquals("654321", withPair!!.pin)
        assertEquals(8765, withPair.port)

        val bare = QrPayload.parse("http://10.0.0.7/?pin=5555")
        assertEquals("10.0.0.7", bare!!.host)
        assertEquals(8765, bare.port)
        assertEquals("10.0.0.7:8765", bare.serverAddress)
    }

    @Test
    fun rejectsInvalidPayloads() {
        assertNull(QrPayload.parse(""))
        assertNull(QrPayload.parse("https://www.youtube.com/watch?v=abc"))
        assertNull(QrPayload.parse("pcremote://pair?host=192.168.0.12&port=8765")) // no pin
        assertNull(QrPayload.parse("pcremote://pair?host=192.168.0.12&port=99999&pin=1234")) // bad port
        assertNull(QrPayload.parse("pcremote://pair?host=&port=8765&pin=1234"))
        assertNull(QrPayload.parse("pcremote://other?host=192.168.0.12&pin=1234"))
        assertNull(QrPayload.parse("ftp://192.168.0.1/?pin=1234"))
        assertNull(QrPayload.parse("just some random text"))
        assertNull(QrPayload.parse("http://192.168.0.1:8765/"))
    }

    @Test
    fun parsesBinaryScreenFrameHeader() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x01, 0x02)
        // Legacy v2 header (format 0x01, 30 bytes)
        val legacyBuf = ByteBuffer.allocate(30 + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
        legacyBuf.put(0x01)
        legacyBuf.put(0x01)
        legacyBuf.putLong(42L)
        legacyBuf.putInt(1280)
        legacyBuf.putInt(720)
        legacyBuf.putLong(1_700_000_000_123L)
        legacyBuf.putInt(jpeg.size)
        legacyBuf.put(jpeg)
        val legacy = ScreenFrameData.parse(legacyBuf.array())
        assertNotNull(legacy)
        assertEquals(42L, legacy!!.seq)
        assertEquals(1280, legacy.width)
        assertEquals(720, legacy.height)
        assertEquals(1_700_000_000_123L, legacy.tsMs)
        assertTrue(legacy.legacy)
        assertEquals(0, legacy.originX)
        assertEquals(0, legacy.originY)
        assertArrayEquals(jpeg, legacy.jpeg)

        // v3 header (format 0x02, 46 bytes) carries monitor origin + full size
        val v3Buf = ByteBuffer.allocate(ScreenFrameData.HEADER_LEN + jpeg.size).order(ByteOrder.LITTLE_ENDIAN)
        v3Buf.put(0x01)
        v3Buf.put(0x02)
        v3Buf.putLong(7L)
        v3Buf.putInt(960)
        v3Buf.putInt(540)
        v3Buf.putLong(1_700_000_000_456L)
        v3Buf.putInt(jpeg.size)
        v3Buf.putInt(1920)   // origin_x
        v3Buf.putInt(-200)   // origin_y
        v3Buf.putInt(1920)   // monitor_width
        v3Buf.putInt(1080)   // monitor_height
        v3Buf.put(jpeg)
        val v3 = ScreenFrameData.parse(v3Buf.array())
        assertNotNull(v3)
        assertEquals(7L, v3!!.seq)
        assertEquals(960, v3.width)
        assertEquals(540, v3.height)
        assertEquals(1_700_000_000_456L, v3.tsMs)
        assertEquals(1920, v3.originX)
        assertEquals(-200, v3.originY)
        assertEquals(1920, v3.monitorWidth)
        assertEquals(1080, v3.monitorHeight)
        assertFalse(v3.legacy)
        assertArrayEquals(jpeg, v3.jpeg)

        // truncated / bad magic / unknown format
        assertNull(ScreenFrameData.parse(v3Buf.array().copyOf(20)))
        assertNull(ScreenFrameData.parse(v3Buf.array().copyOf(40)))
        val bad = v3Buf.array()
        bad[0] = 0x02
        assertNull(ScreenFrameData.parse(bad))
        val badFormat = v3Buf.array()
        badFormat[1] = 0x09
        assertNull(ScreenFrameData.parse(badFormat))
        val badMagicLegacy = legacyBuf.array()
        badMagicLegacy[0] = 0x02
        assertNull(ScreenFrameData.parse(badMagicLegacy))
    }

    @Test
    fun updateLogicParsing() {
        assertEquals(0, UpdateManager.compareVersions("2.0.0", "v2.0.0"))
        assertEquals(-1, UpdateManager.compareVersions("2.0.0", "2.1.0"))
        assertEquals(1, UpdateManager.compareVersions("2.10.0", "2.9.9"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UpdateManager.sha256Hex("abc".toByteArray()))
        assertTrue(UpdateManager.isValidRepo("Koharu81/pc-iot-remote"))
        assertTrue(!UpdateManager.isValidRepo("no-slash"))
        assertTrue(!UpdateManager.isValidRepo("owner/"))
        assertTrue(!UpdateManager.isValidRepo("ow ner/repo"))

        val sums = "a".repeat(64) + "  pc-iot-remote.apk\n"
        assertEquals("a".repeat(64), UpdateManager.parseSums(sums, "pc-iot-remote.apk"))
        assertNull(UpdateManager.parseSums(sums, "other.apk"))

        val release = JSONObject(
            mapOf(
                "tag_name" to "v2.1.0",
                "body" to "## 변경 사항\n- 동적 추천 칩",
                "html_url" to "https://github.com/Koharu81/pc-iot-remote/releases/tag/v2.1.0",
                "assets" to org.json.JSONArray().put(
                    JSONObject(
                        mapOf(
                            "name" to "pc-iot-remote.apk",
                            "browser_download_url" to "https://example.com/pc-iot-remote.apk",
                            "size" to 9_000_000,
                        )
                    )
                ).put(
                    JSONObject(
                        mapOf(
                            "name" to "SHA256SUMS.txt",
                            "browser_download_url" to "https://example.com/SHA256SUMS.txt",
                            "size" to 100,
                        )
                    )
                ),
            )
        ).toString()
        val info = UpdateManager.parseRelease(release, "2.0.0", sums)
        assertTrue(info.available)
        assertEquals("2.1.0", info.latest)
        assertEquals("https://example.com/pc-iot-remote.apk", info.downloadUrl)
        assertEquals("a".repeat(64), info.sha256)
        assertEquals("동적 추천 칩", info.notes.lines().last().removePrefix("- "))

        val old = UpdateManager.parseRelease(release.replace("v2.1.0", "v2.0.0"), "2.0.0", sums)
        assertTrue(!old.available)
        assertNull(old.sha256)
    }
    @Test
    fun parsesExternalTunnelUrlInPairUri() {
        val p = QrPayload.parse("pcremote://pair?url=https%3A%2F%2Fbrave-tiger-4821.trycloudflare.com&pin=482913&ver=3.2.0")
        assertNotNull(p)
        assertEquals("brave-tiger-4821.trycloudflare.com", p!!.host)
        assertEquals(443, p.port)
        assertEquals("482913", p.pin)
        assertEquals("3.2.0", p.version)
        assertEquals("https", p.scheme)
        assertEquals("https://brave-tiger-4821.trycloudflare.com", p.serverAddress)

        // Custom port + named tunnel domain
        val named = QrPayload.parse("pcremote://pair?url=https%3A%2F%2Fremote.koharu.live%3A8443&pin=123456&ver=3.2.0")
        assertNotNull(named)
        assertEquals("remote.koharu.live", named!!.host)
        assertEquals(8443, named.port)
        assertEquals("https://remote.koharu.live:8443", named.serverAddress)

        // wss:// URL inside url=
        val wss = QrPayload.parse("pcremote://pair?url=wss%3A%2F%2Fremote.koharu.live%2Fws&pin=123456")
        assertNotNull(wss)
        assertEquals("wss", wss!!.scheme)
        assertEquals("wss://remote.koharu.live", wss.serverAddress)

        // PIN can come from inside the url= query when the outer pin is absent
        val innerPin = QrPayload.parse("pcremote://pair?url=https%3A%2F%2Fabc.trycloudflare.com%2F%3Fpin%3D654321")
        assertNotNull(innerPin)
        assertEquals("654321", innerPin!!.pin)
        assertEquals("https://abc.trycloudflare.com", innerPin.serverAddress)

        // url= without any PIN is rejected
        assertNull(QrPayload.parse("pcremote://pair?url=https%3A%2F%2Fabc.trycloudflare.com"))
        assertNull(QrPayload.parse("pcremote://pair?url=ftp%3A%2F%2Fabc.trycloudflare.com&pin=123456"))
    }

    @Test
    fun parsesDirectHttpsAndWssUrlsWithPin() {
        val https = QrPayload.parse("https://brave-tiger-4821.trycloudflare.com/?pin=482913")
        assertNotNull(https)
        assertEquals("brave-tiger-4821.trycloudflare.com", https!!.host)
        assertEquals(443, https.port)
        assertEquals("https", https.scheme)
        assertEquals("482913", https.pin)
        assertEquals("https://brave-tiger-4821.trycloudflare.com", https.serverAddress)

        val customPort = QrPayload.parse("https://remote.koharu.live:8443/ws?pin=123456")
        assertNotNull(customPort)
        assertEquals(8443, customPort!!.port)
        assertEquals("https://remote.koharu.live:8443", customPort.serverAddress)

        val wss = QrPayload.parse("wss://remote.koharu.live/ws?pin=123456")
        assertNotNull(wss)
        assertEquals("wss", wss!!.scheme)
        assertEquals(443, wss.port)
        assertEquals("wss://remote.koharu.live", wss.serverAddress)

        val barePairPin = QrPayload.parse("https://abc.trycloudflare.com/?pair=123456")
        assertNotNull(barePairPin)
        assertEquals("123456", barePairPin!!.pin)
        assertEquals("https", barePairPin.scheme)

        // https URL without any PIN is not a pairing payload
        assertNull(QrPayload.parse("https://abc.trycloudflare.com/"))
        assertNull(QrPayload.parse("wss://remote.koharu.live/ws"))
    }

}
