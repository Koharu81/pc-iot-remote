package live.koharu.pcremote

import java.util.Locale
import kotlin.math.roundToInt

fun fmtPct(v: Double?): String = if (v == null) "–" else "${v.roundToInt()}%"

fun fmtBytes(n: Long?): String {
    if (n == null) return "–"
    return when {
        n >= 1_073_741_824L -> String.format(Locale.US, "%.1f GB", n / 1_073_741_824.0)
        n >= 1_048_576L -> "${n / 1_048_576L} MB"
        else -> "${n / 1024L} KB"
    }
}

fun fmtRate(kbps: Double?): String {
    if (kbps == null) return "–"
    return if (kbps >= 1024.0) String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
    else String.format(Locale.US, "%.1f KB/s", kbps)
}

fun fmtUptime(seconds: Long): String {
    val d = seconds / 86400
    val h = (seconds % 86400) / 3600
    val m = (seconds % 3600) / 60
    return when {
        d > 0 -> "${d}일 ${h}시간"
        h > 0 -> "${h}시간 ${m}분"
        else -> "${m}분"
    }
}

fun fmtGhz(mhz: Int?): String? = mhz?.let { String.format(Locale.US, "%.1f GHz", it / 1000.0) }

/** v7.1.1: fs.write step card summary — always show the exact path the server actually wrote to. */
fun fmtWriteSummary(path: String, bytes: Int, message: String = ""): String {
    val p = path.trim()
    val m = message.trim()
    return when {
        m.isNotEmpty() -> m
        p.isNotEmpty() -> "$p · $bytes bytes 저장"
        else -> "$bytes bytes 저장"
    }
}
