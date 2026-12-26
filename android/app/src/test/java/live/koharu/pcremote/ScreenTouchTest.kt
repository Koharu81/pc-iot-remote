package live.koharu.pcremote

import live.koharu.pcremote.net.MonitorInfo
import live.koharu.pcremote.net.ScreenTouch
import live.koharu.pcremote.net.VirtualDesktop
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTouchTest {

    private val dualDesktop = VirtualDesktop(0, 0, 3840, 1080)

    @Test
    fun secondaryMonitorToTheRightMapsIntoItsVirtualDesktopRegion() {
        // Secondary monitor 1920×1080 at origin (1920, 0); desktop 3840×1080.
        val (cx, cy) = ScreenTouch.toVirtualDesktop(0.5f, 0.5f, 1920, 0, 1920, 1080, dualDesktop)
        assertEquals(0.75, cx, 1e-6) // 1920 + 960 = 2880 → 2880 / 3840
        assertEquals(0.5, cy, 1e-6)

        val (tlx, tly) = ScreenTouch.toVirtualDesktop(0f, 0f, 1920, 0, 1920, 1080, dualDesktop)
        assertEquals(0.5, tlx, 1e-6)
        assertEquals(0.0, tly, 1e-6)

        val (brx, bry) = ScreenTouch.toVirtualDesktop(1f, 1f, 1920, 0, 1920, 1080, dualDesktop)
        assertEquals(1.0, brx, 1e-6)
        assertEquals(1.0, bry, 1e-6)
    }

    @Test
    fun primaryMonitorOnlyCoversItsShareOfTheVirtualDesktop() {
        val (x, y) = ScreenTouch.toVirtualDesktop(0.5f, 0.5f, 0, 0, 1920, 1080, dualDesktop)
        assertEquals(0.25, x, 1e-6)
        assertEquals(0.5, y, 1e-6)
    }

    @Test
    fun negativeOriginMonitorMapsCorrectly() {
        // Left monitor at (-1920, -200); desktop (-1920, -200) 3840×1080.
        val vd = VirtualDesktop(-1920, -200, 3840, 1080)
        val (x, y) = ScreenTouch.toVirtualDesktop(0.5f, 0.5f, -1920, -200, 1920, 1080, vd)
        assertEquals(0.25, x, 1e-6)
        assertEquals(0.5, y, 1e-6)
    }

    @Test
    fun scaledFramesUseNormalizedCoordinatesWithFullMonitorSize() {
        // Frame is 50% scaled (960×540 JPEG) but the monitor is 1920×1080:
        // normalized tap coordinates are identical before/after scaling.
        val (x, y) = ScreenTouch.toVirtualDesktop(0.25f, 0.75f, 1920, 0, 1920, 1080, dualDesktop)
        assertEquals((1920.0 + 0.25 * 1920.0) / 3840.0, x, 1e-6)
        assertEquals((0.75 * 1080.0) / 1080.0, y, 1e-6)
    }

    @Test
    fun legacyOrMissingMetadataFallsBackToFrameNormalizedTap() {
        val legacy = ScreenTouch.toVirtualDesktop(0.3f, 0.4f, 1920, 0, 1920, 1080, dualDesktop, legacy = true)
        assertEquals(0.3, legacy.first, 1e-6)
        assertEquals(0.4, legacy.second, 1e-6)

        val noMeta = ScreenTouch.toVirtualDesktop(0.3f, 0.4f, 0, 0, 0, 0, dualDesktop)
        assertEquals(0.3, noMeta.first, 1e-6)
        assertEquals(0.4, noMeta.second, 1e-6)

        val noDesktop = ScreenTouch.toVirtualDesktop(0.3f, 0.4f, 1920, 0, 1920, 1080, null)
        assertEquals(0.3, noDesktop.first, 1e-6)
        assertEquals(0.4, noDesktop.second, 1e-6)
    }

    @Test
    fun clampsOutOfRangeInputAndOutput() {
        val (x, y) = ScreenTouch.toVirtualDesktop(5f, -2f, 1920, 0, 1920, 1080, dualDesktop)
        assertEquals(1.0, x, 1e-6)
        assertEquals(0.0, y, 1e-6)
    }

    @Test
    fun virtualDesktopParsingRejectsDegenerateBounds() {
        assertEquals(VirtualDesktop(0, 0, 3840, 1080), VirtualDesktop.parse(JSONObject("""{"x":0,"y":0,"width":3840,"height":1080}""")))
        assertNull(VirtualDesktop.parse(JSONObject("""{"x":0,"y":0,"width":0,"height":1080}""")))
        assertNull(VirtualDesktop.parse(null))
        assertFalse(VirtualDesktop(0, 0, 0, 0).usable)
    }

    @Test
    fun monitorInfoParsesOriginFromV3AndLegacyFields() {
        val arr = JSONArray(
            """[{"index":0,"name":"\\\\.\\DISPLAY1","origin_x":1920,"origin_y":-200,"width":1920,"height":1080,"primary":false},
                {"index":1,"name":"\\\\.\\DISPLAY2","x":5,"y":6,"width":2560,"height":1440,"primary":true}]"""
        )
        val list = MonitorInfo.parseList(arr)
        assertEquals(2, list.size)
        assertEquals(1920, list[0].originX)
        assertEquals(-200, list[0].originY)
        assertEquals(1920, list[0].width)
        assertEquals(5, list[1].originX)
        assertEquals(6, list[1].originY)
        assertTrue(list[0].label().contains("모니터 1"))
        assertTrue(list[1].label().contains("(주)"))
        assertNotNull(list[0])
    }
}
