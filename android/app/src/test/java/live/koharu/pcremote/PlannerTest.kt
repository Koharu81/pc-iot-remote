package live.koharu.pcremote

import live.koharu.pcremote.ai.AiPlanner
import live.koharu.pcremote.ai.localStatusSummary
import live.koharu.pcremote.net.CpuInfo
import live.koharu.pcremote.net.GpuInfo
import live.koharu.pcremote.net.MemInfo
import live.koharu.pcremote.net.NetInfo
import live.koharu.pcremote.net.Telemetry
import live.koharu.pcremote.net.VolumeState
import live.koharu.pcremote.net.normalizeWsUrl
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {

    private fun sampleTelemetry() = Telemetry(
        ts = 1.0,
        hostname = "DESKTOP-ACA5T4H",
        osLabel = "Windows 11",
        cpu = CpuInfo(23.4, 6, 2900),
        ram = MemInfo(45.2, 7_616_000_000L, 16_800_000_000L),
        disk = MemInfo(61.0, 250_000_000_000L, 470_000_000_000L),
        net = NetInfo(12.3, 2048.0),
        uptime = 93_784,
        gpu = GpuInfo("NVIDIA GeForce GTX 1050 Ti", 12.0, 512.0, 4096.0, 41.0, 22.1, 30.0),
        gpuError = null,
        volume = VolumeState(37, false),
        volumeError = null,
    )

    @Test
    fun promptEmbedsTelemetryRulesAndUserText() {
        val prompt = AiPlanner.buildPrompt("볼륨 30으로 줄이고 음소거 풀어줘", sampleTelemetry())
        assertTrue(prompt.contains("NVIDIA GeForce GTX 1050 Ti"))
        assertTrue(prompt.contains("볼륨 30으로 줄이고 음소거 풀어줘"))
        assertTrue(prompt.contains("volume.set"))
        assertTrue(prompt.contains("power.restart"))
        assertTrue(prompt.contains("actions"))
        assertTrue(prompt.contains("DESKTOP-ACA5T4H"))
        assertTrue(prompt.contains("볼륨: 37%"))
    }

    @Test
    fun promptHandlesMissingTelemetry() {
        val prompt = AiPlanner.buildPrompt("상태 알려줘", null)
        assertTrue(prompt.contains("상태 정보가 없다"))
    }

    @Test
    fun parsesFencedJsonWithMultipleActions() {
        val raw = """
            ```json
            {"reply":"볼륨을 30%로 낮추고 음소거를 풉니다.","actions":[{"cmd":"volume.set","value":30},{"cmd":"volume.mute","value":false}]}
            ```
        """.trimIndent()
        val plan = AiPlanner.parseResponse(raw)
        assertTrue(plan.parsedFromJson)
        assertEquals("볼륨을 30%로 낮추고 음소거를 풉니다.", plan.reply)
        assertEquals(2, plan.actions.size)
        assertEquals("volume.set", plan.actions[0].cmd)
        assertEquals(30, plan.actions[0].args.getInt("value"))
        assertFalse(plan.actions[0].needsConfirm)
        assertEquals("volume.mute", plan.actions[1].cmd)
        assertFalse(plan.actions[1].args.getBoolean("value"))
        assertEquals("음소거 해제", plan.actions[1].label)
    }

    @Test
    fun clampsNumbersAndDropsInvalidActions() {
        val raw = """
            {"reply":"정리","actions":[
              {"cmd":"volume.set","value":150},
              {"cmd":"volume.step","delta":0},
              {"cmd":"volume.step","delta":"+5"},
              {"cmd":"launch.missiles"},
              {"cmd":"power.restart"},
              {"cmd":"power.shutdown"},
              {"cmd":"clipboard.set","text":"안녕 코하루"}
            ]}
        """.trimIndent()
        val plan = AiPlanner.parseResponse(raw)
        assertTrue(plan.parsedFromJson)
        assertEquals(5, plan.actions.size)
        assertEquals(100, plan.actions[0].args.getInt("value"))
        assertEquals(5, plan.actions[1].args.getInt("delta"))
        assertEquals("볼륨 +5%", plan.actions[1].label)
        assertTrue(plan.actions[2].needsConfirm)
        assertEquals("restart", plan.actions[2].powerAction)
        assertTrue(plan.actions[3].needsConfirm)
        assertEquals("shutdown", plan.actions[3].powerAction)
        assertEquals("clipboard.set", plan.actions[4].cmd)
        assertEquals("안녕 코하루", plan.actions[4].args.getString("text"))
    }

    @Test
    fun powerLockAndCancelDoNotNeedConfirm() {
        val plan = AiPlanner.parseResponse("""{"reply":"취소","actions":[{"cmd":"power.cancel"},{"cmd":"power.lock"}]}""")
        assertEquals(2, plan.actions.size)
        assertFalse(plan.actions[0].needsConfirm)
        assertFalse(plan.actions[1].needsConfirm)
    }

    @Test
    fun proseOnlyAnswerIsKeptAsReply() {
        val raw = "지금 CPU는 23%이고 RAM은 45% 사용 중입니다. 발열은 정상입니다."
        val plan = AiPlanner.parseResponse(raw)
        assertFalse(plan.parsedFromJson)
        assertTrue(plan.actions.isEmpty())
        assertEquals(raw, plan.reply)
    }

    @Test
    fun brokenJsonFallsBackToReplyText() {
        val plan = AiPlanner.parseResponse("{reply: broken")
        assertFalse(plan.parsedFromJson)
        assertTrue(plan.actions.isEmpty())
        assertTrue(plan.reply.isNotEmpty())
    }

    @Test
    fun emptyReplyFallsBackWhenActionsPresent() {
        val plan = AiPlanner.parseResponse("""{"reply":"","actions":[{"cmd":"media.next"}]}""")
        assertEquals(1, plan.actions.size)
        assertEquals("media.next", plan.actions[0].cmd)
        assertEquals("다음 트랙", plan.actions[0].label)
    }

    @Test
    fun localSummaryOffline() {
        val summary = localStatusSummary(sampleTelemetry())
        assertTrue(summary.contains("DESKTOP-ACA5T4H"))
        assertTrue(summary.contains("CPU 23%"))
        assertTrue(summary.contains("GTX 1050 Ti"))
        assertTrue(localStatusSummary(null).contains("연결"))
    }

    @Test
    fun telemetryJsonParsesAllFields() {
        val json = JSONObject(
            """
            {"type":"telemetry","ts":1766700000.5,"hostname":"DESKTOP-ACA5T4H","os":"Windows 11","cpu":{"percent":23.4,"cores":6,"freq_mhz":2900},
             "ram":{"percent":45.2,"used":7616000000,"total":16800000000},
             "disk":{"percent":61.0,"used":250000000000,"total":470000000000},
             "net":{"up_kbps":12.3,"down_kbps":2048.0},"uptime":93784,
             "gpu":{"name":"NVIDIA GeForce GTX 1050 Ti","util":12.0,"mem_used_mb":512.0,"mem_total_mb":4096.0,"temp_c":41.0,"power_w":22.1,"fan":30.0},
             "gpu_error":null,"volume":{"level":37,"muted":false},"volume_error":null}
            """.trimIndent()
        )
        val t = Telemetry.parse(json)
        assertEquals("DESKTOP-ACA5T4H", t.hostname)
        assertEquals(6, t.cpu.cores)
        assertEquals(2900, t.cpu.freqMhz)
        assertEquals(2048.0, t.net.downKbps, 0.001)
        assertNotNull(t.gpu)
        assertEquals("NVIDIA GeForce GTX 1050 Ti", t.gpu!!.name)
        assertEquals(41.0, t.gpu!!.tempC!!, 0.001)
        assertNotNull(t.volume)
        assertEquals(37, t.volume!!.level)
        assertNull(t.gpuError)
    }

    @Test
    fun telemetryJsonWithNullGpuAndVolume() {
        val json = JSONObject(
            """{"type":"telemetry","ts":1,"hostname":"web","cpu":{"percent":1},"ram":{},"disk":{},"net":{},"uptime":0,
                "gpu":null,"gpu_error":"nvidia-smi를 찾을 수 없습니다","volume":null,"volume_error":"볼륨 제어는 Windows에서만 지원됩니다."}"""
        )
        val t = Telemetry.parse(json)
        assertNull(t.gpu)
        assertEquals("nvidia-smi를 찾을 수 없습니다", t.gpuError)
        assertNull(t.volume)
        assertTrue(t.volumeError!!.contains("Windows"))
    }

    @Test
    fun normalizesServerAddresses() {
        assertEquals("ws://192.168.0.12:8765/ws", normalizeWsUrl("192.168.0.12:8765"))
        assertEquals("ws://192.168.0.12:8765/ws", normalizeWsUrl("  http://192.168.0.12:8765/  "))
        assertEquals("ws://192.168.0.12:8765/ws", normalizeWsUrl("ws://192.168.0.12:8765/ws"))
        assertEquals("wss://pc.example.com:8765/ws", normalizeWsUrl("https://pc.example.com:8765"))
        // v3.2.0: bare LAN IP defaults to the server port 8765 (no scheme input).
        assertEquals("ws://192.168.0.12:8765/ws", normalizeWsUrl("192.168.0.12"))
        assertEquals("ws://[::1]:8765/ws", normalizeWsUrl("[::1]:8765"))
        assertNull(normalizeWsUrl("   "))
        assertNull(normalizeWsUrl("ftp://example.com"))
        assertNull(normalizeWsUrl("http://"))
    }
}
