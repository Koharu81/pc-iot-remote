package live.koharu.pcremote

import live.koharu.pcremote.update.UpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateManagerTest {

    @Test
    fun semverComparisonForV6Upgrade() {
        // 3.x / v6 / v7.0.0 / v7.1.0 / v7.1.1 installs must see the 7.1.2 release as newer (launch-time update prompt).
        assertTrue(UpdateManager.compareVersions("3.0.0", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("3.2.0", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("5.9.9", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("6.0.0", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("7.0.0", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("7.1.0", "7.1.2") < 0)
        assertTrue(UpdateManager.compareVersions("7.1.1", "7.1.2") < 0)
        // v7.1.2 is the latest itself.
        assertEquals(0, UpdateManager.compareVersions("7.1.2", "7.1.2"))
        assertEquals(0, UpdateManager.compareVersions("v7.1.2", "7.1.2"))
        // A later release is newer.
        assertTrue(UpdateManager.compareVersions("7.1.3", "7.1.2") > 0)
        assertTrue(UpdateManager.compareVersions("7.2.0", "7.1.2") > 0)
        assertTrue(UpdateManager.compareVersions("8.0.0", "7.1.2") > 0)
        assertTrue(UpdateManager.compareVersions("7.1.2", "7.1.1") > 0)
        assertTrue(UpdateManager.compareVersions("7.1.1", "7.1.0") > 0)
        assertTrue(UpdateManager.compareVersions("7.1.0", "7.0.0") > 0)
        // Numeric, not lexical: 6.10.0 > 6.9.0.
        assertTrue(UpdateManager.compareVersions("6.10.0", "6.9.0") > 0)
    }

    @Test
    fun parseReleaseFlagsAvailableUpdateAndAsset() {
        val json = """
            {
              "tag_name": "v7.1.2",
              "name": "PC IoT Remote v7.1.2",
              "body": "실제 바탕화면 경로 수정 릴리스",
              "html_url": "https://github.com/Koharu81/pc-iot-remote/releases/tag/v7.1.2",
              "assets": [
                {"name": "pc-iot-remote.apk", "browser_download_url": "https://example.invalid/pc-iot-remote.apk", "size": 1234},
                {"name": "SHA256SUMS.txt", "browser_download_url": "https://example.invalid/SHA256SUMS.txt", "size": 90}
              ]
            }
        """.trimIndent()
        val sums = "a".repeat(64) + "  pc-iot-remote.apk\n"

        // Old 3.2.0 install → update available, download URL + verified checksum.
        val fromV3 = UpdateManager.parseRelease(json, "3.2.0", sums)
        assertTrue(fromV3.available)
        assertEquals("7.1.2", fromV3.latest)
        assertEquals("https://example.invalid/pc-iot-remote.apk", fromV3.downloadUrl)
        assertEquals("a".repeat(64), fromV3.sha256)
        assertTrue(fromV3.verifiedSource)

        // v6 install → 7.1.2 is available.
        val fromV6 = UpdateManager.parseRelease(json, "6.0.0", sums)
        assertTrue(fromV6.available)
        assertEquals("7.1.2", fromV6.latest)

        // v7.1.1 install → 7.1.2 is available (the live v7.1.1 auto-update path).
        val fromV711 = UpdateManager.parseRelease(json, "7.1.1", sums)
        assertTrue(fromV711.available)
        assertEquals("7.1.2", fromV711.latest)

        // Already on 7.1.2 → nothing to prompt.
        val onLatest = UpdateManager.parseRelease(json, "7.1.2", sums)
        assertFalse(onLatest.available)
        assertNull(onLatest.sha256)

        // Older release published as "latest" → no downgrade prompt.
        val older = UpdateManager.parseRelease("""{"tag_name":"v5.0.0","assets":[]}""", "6.0.0")
        assertFalse(older.available)
    }

    @Test
    fun releaseNotFoundMessageIsRejected() {
        val failed = runCatching { UpdateManager.parseRelease("""{"message":"Not Found"}""", "6.0.0") }
        assertTrue(failed.isFailure)
    }

    @Test
    fun parseSumsPicksOnlyMatchingAsset() {
        val apkHash = "b".repeat(64)
        val sums = "c".repeat(64) + "  pc-iot-remote.exe\n" + apkHash + " *pc-iot-remote.apk\n"
        assertEquals(apkHash, UpdateManager.parseSums(sums, "pc-iot-remote.apk"))
        assertNull(UpdateManager.parseSums(sums, "other.apk"))
    }
}
