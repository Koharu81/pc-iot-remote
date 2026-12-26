package live.koharu.pcremote.net

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

fun optDoubleOrNull(o: JSONObject, key: String): Double? {
    if (!o.has(key) || o.isNull(key)) return null
    val v = o.optDouble(key, Double.NaN)
    return if (v.isNaN()) null else v
}

fun optIntOrNull(o: JSONObject, key: String): Int? {
    if (!o.has(key) || o.isNull(key)) return null
    return o.optInt(key)
}

fun optLongOrNull(o: JSONObject, key: String): Long? {
    if (!o.has(key) || o.isNull(key)) return null
    return o.optLong(key)
}

fun optStringOrNull(o: JSONObject, key: String): String? {
    if (!o.has(key) || o.isNull(key)) return null
    val v = o.optString(key)
    return v.takeIf { it.isNotEmpty() && it != "null" }
}

data class CpuInfo(val percent: Double, val cores: Int, val freqMhz: Int?)

data class MemInfo(val percent: Double, val used: Long, val total: Long)

data class NetInfo(val upKbps: Double, val downKbps: Double)

data class GpuInfo(
    val name: String,
    val util: Double?,
    val memUsedMb: Double?,
    val memTotalMb: Double?,
    val tempC: Double?,
    val powerW: Double?,
    val fan: Double?,
)

data class VolumeState(val level: Int, val muted: Boolean)

/** One scheduled power action tracked by the server (v2). */
data class ScheduledActionInfo(
    val id: String,
    val action: String,
    val delaySec: Long,
    val executeAtUnix: Double,
    val remainingSec: Long,
    val reason: String? = null,
) {
    companion object {
        fun parse(o: JSONObject): ScheduledActionInfo = ScheduledActionInfo(
            id = o.optString("id", ""),
            action = o.optString("action", ""),
            delaySec = o.optLong("delay_sec", 0L),
            executeAtUnix = o.optDouble("execute_at_unix", 0.0),
            remainingSec = o.optLong("remaining_sec", 0L),
            reason = optStringOrNull(o, "reason"),
        )

        fun parseList(arr: JSONArray?): List<ScheduledActionInfo> {
            if (arr == null) return emptyList()
            val out = ArrayList<ScheduledActionInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(parse(o))
            }
            return out
        }
    }
}

data class Telemetry(
    val ts: Double,
    val hostname: String,
    val osLabel: String?,
    val cpu: CpuInfo,
    val ram: MemInfo,
    val disk: MemInfo,
    val net: NetInfo,
    val uptime: Long,
    val gpu: GpuInfo?,
    val gpuError: String?,
    val volume: VolumeState?,
    val volumeError: String?,
    val scheduled: List<ScheduledActionInfo> = emptyList(),
) {
    companion object {
        fun parse(o: JSONObject): Telemetry {
            val cpu = o.optJSONObject("cpu") ?: JSONObject()
            val ram = o.optJSONObject("ram") ?: JSONObject()
            val disk = o.optJSONObject("disk") ?: JSONObject()
            val net = o.optJSONObject("net") ?: JSONObject()
            val gpu = o.optJSONObject("gpu")
            val volume = o.optJSONObject("volume")
            return Telemetry(
                ts = o.optDouble("ts", 0.0),
                hostname = o.optString("hostname", ""),
                osLabel = optStringOrNull(o, "os"),
                cpu = CpuInfo(
                    percent = cpu.optDouble("percent", 0.0),
                    cores = cpu.optInt("cores", 0),
                    freqMhz = optIntOrNull(cpu, "freq_mhz"),
                ),
                ram = MemInfo(
                    percent = ram.optDouble("percent", 0.0),
                    used = ram.optLong("used", 0L),
                    total = ram.optLong("total", 0L),
                ),
                disk = MemInfo(
                    percent = disk.optDouble("percent", 0.0),
                    used = disk.optLong("used", 0L),
                    total = disk.optLong("total", 0L),
                ),
                net = NetInfo(
                    upKbps = net.optDouble("up_kbps", 0.0),
                    downKbps = net.optDouble("down_kbps", 0.0),
                ),
                uptime = o.optLong("uptime", 0L),
                gpu = gpu?.let {
                    GpuInfo(
                        name = it.optString("name", "GPU"),
                        util = optDoubleOrNull(it, "util"),
                        memUsedMb = optDoubleOrNull(it, "mem_used_mb"),
                        memTotalMb = optDoubleOrNull(it, "mem_total_mb"),
                        tempC = optDoubleOrNull(it, "temp_c"),
                        powerW = optDoubleOrNull(it, "power_w"),
                        fan = optDoubleOrNull(it, "fan"),
                    )
                },
                gpuError = optStringOrNull(o, "gpu_error"),
                volume = volume?.let {
                    VolumeState(it.optInt("level", 0), it.optBoolean("muted", false))
                },
                volumeError = optStringOrNull(o, "volume_error"),
                scheduled = ScheduledActionInfo.parseList(o.optJSONArray("scheduled")),
            )
        }
    }
}

data class AuthResult(
    val ok: Boolean,
    val hostname: String? = null,
    val osLabel: String? = null,
    val version: String? = null,
    val code: String? = null,
    val error: String? = null,
    val attemptsLeft: Int? = null,
    val features: JSONObject? = null,
    val updateRepo: String? = null,
) {
    fun supports(key: String): Boolean = features?.optBoolean(key, false) ?: false
}

data class CmdResult(
    val ok: Boolean,
    val data: JSONObject? = null,
    val code: String? = null,
    val error: String? = null,
) {
    fun volume(): VolumeState? {
        val d = data ?: return null
        if (!d.has("level")) return null
        return VolumeState(d.optInt("level"), d.optBoolean("muted", false))
    }

    companion object {
        fun failure(code: String?, error: String?): CmdResult = CmdResult(false, null, code, error)
    }
}

/** Screen stream settings negotiated with the server (`screen.start` / `screen.config`). */
data class ScreenConfig(
    val fps: Int = 8,
    val quality: Int = 70,
    val scale: Float = 0.75f,
    val monitor: Int = 0,
) {
    fun toArgs(): JSONObject = JSONObject()
        .put("fps", fps)
        .put("quality", quality)
        .put("scale", scale.toDouble())
        .put("monitor", monitor)

    companion object {
        fun parse(o: JSONObject?): ScreenConfig {
            if (o == null) return ScreenConfig()
            return ScreenConfig(
                fps = o.optInt("fps", 8).coerceIn(1, 15),
                quality = o.optInt("quality", 70).coerceIn(10, 95),
                scale = o.optDouble("scale", 0.75).toFloat().coerceIn(0.25f, 1.0f),
                monitor = o.optInt("monitor", 0).coerceAtLeast(0),
            )
        }
    }
}

data class MonitorInfo(
    val index: Int,
    val name: String,
    val originX: Int,
    val originY: Int,
    val width: Int,
    val height: Int,
    val primary: Boolean,
) {
    fun label(): String = buildString {
        append("모니터 ")
        append(index + 1)
        if (width > 0 && height > 0) append(" · ${width}×$height")
        if (primary) append(" (주)")
    }

    companion object {
        fun parseList(arr: JSONArray?): List<MonitorInfo> {
            if (arr == null) return emptyList()
            val out = ArrayList<MonitorInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    MonitorInfo(
                        index = o.optInt("index", i),
                        name = o.optString("name", "DISPLAY${i + 1}"),
                        // v3 monitors carry origin_x/origin_y; older servers used x/y.
                        originX = if (o.has("origin_x")) o.optInt("origin_x", 0) else o.optInt("x", 0),
                        originY = if (o.has("origin_y")) o.optInt("origin_y", 0) else o.optInt("y", 0),
                        width = o.optInt("width", 0),
                        height = o.optInt("height", 0),
                        primary = o.optBoolean("primary", false),
                    )
                )
            }
            return out
        }
    }
}

/** Bounding box of the whole virtual desktop (all monitors) in virtual-screen pixels. */
data class VirtualDesktop(val x: Int, val y: Int, val width: Int, val height: Int) {
    val usable: Boolean get() = width > 0 && height > 0

    companion object {
        fun parse(o: JSONObject?): VirtualDesktop? {
            if (o == null) return null
            val w = o.optInt("width", 0)
            val h = o.optInt("height", 0)
            if (w <= 0 || h <= 0) return null
            return VirtualDesktop(o.optInt("x", 0), o.optInt("y", 0), w, h)
        }
    }
}

/**
 * Binary WebSocket frame from the PC server.
 *
 * v3 (format 0x02, 46-byte header):
 * `0x01 | format | seq u64le | width u32le | height u32le | ts_ms u64le | jpeg_len u32le |
 *  origin_x i32le | origin_y i32le | monitor_width u32le | monitor_height u32le | JPEG`
 *
 * Legacy v2 (format 0x01, 30-byte header) is still accepted (origin 0,0).
 */
class ScreenFrameData(
    val seq: Long,
    val width: Int,
    val height: Int,
    val tsMs: Long,
    val jpeg: ByteArray,
    val originX: Int = 0,
    val originY: Int = 0,
    val monitorWidth: Int = 0,
    val monitorHeight: Int = 0,
    val legacy: Boolean = true,
) {
    companion object {
        const val HEADER_LEN = 46
        const val LEGACY_HEADER_LEN = 30
        const val MAGIC: Byte = 0x01
        const val FORMAT_JPEG: Byte = 0x02
        const val FORMAT_LEGACY: Byte = 0x01

        fun parse(bytes: ByteArray): ScreenFrameData? {
            if (bytes.size < LEGACY_HEADER_LEN) return null
            if (bytes[0] != MAGIC) return null
            val format = bytes[1]
            val legacy = when (format) {
                FORMAT_JPEG -> false
                FORMAT_LEGACY -> true
                else -> return null
            }
            val headerLen = if (legacy) LEGACY_HEADER_LEN else HEADER_LEN
            if (bytes.size < headerLen) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buf.position(2)
            val seq = buf.long
            val w = buf.int
            val h = buf.int
            val ts = buf.long
            val len = buf.int
            if (w <= 0 || h <= 0 || len <= 0 || headerLen + len > bytes.size) return null
            var originX = 0
            var originY = 0
            var monitorW = w
            var monitorH = h
            if (!legacy) {
                originX = buf.int
                originY = buf.int
                monitorW = buf.int
                monitorH = buf.int
                if (monitorW <= 0 || monitorH <= 0) {
                    monitorW = w
                    monitorH = h
                }
            }
            return ScreenFrameData(
                seq = seq,
                width = w,
                height = h,
                tsMs = ts,
                jpeg = bytes.copyOfRange(headerLen, headerLen + len),
                originX = originX,
                originY = originY,
                monitorWidth = monitorW,
                monitorHeight = monitorH,
                legacy = legacy,
            )
        }
    }
}
