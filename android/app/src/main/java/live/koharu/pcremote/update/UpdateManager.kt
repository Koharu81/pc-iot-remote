package live.koharu.pcremote.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import live.koharu.pcremote.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val current: String,
    val latest: String,
    val available: Boolean,
    val tag: String,
    val notes: String,
    val htmlUrl: String,
    val downloadUrl: String?,
    val assetSize: Long?,
    val sha256: String?,
) {
    val verifiedSource: Boolean get() = !sha256.isNullOrEmpty()
}

/**
 * GitHub Releases based auto-update for the Android app:
 * `https://api.github.com/repos/<owner>/<repo>/releases/latest` →
 * asset `pc-iot-remote.apk` (+ optional `SHA256SUMS.txt`).
 * Pure parsing helpers are unit-tested on the JVM.
 */
object UpdateManager {
    const val DEFAULT_REPO = "Koharu81/pc-iot-remote"
    const val APK_ASSET = "pc-iot-remote.apk"
    const val SUMS_ASSET = "SHA256SUMS.txt"
    private const val API_BASE = "https://api.github.com"

    fun isValidRepo(repo: String): Boolean {
        val r = repo.trim()
        val parts = r.split('/')
        if (parts.size != 2) return false
        val ok = { s: String -> s.isNotEmpty() && s.length <= 100 && s.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' } }
        return ok(parts[0]) && ok(parts[1])
    }

    fun releasesUrl(repo: String): String = "$API_BASE/repos/${repo.trim()}/releases/latest"

    private fun versionParts(v: String): List<Long> =
        v.trim().trimStart('v', 'V').split('-', '+').first().split('.')
            .map { part -> part.takeWhile { it.isDigit() }.toLongOrNull() ?: 0L }

    fun compareVersions(a: String, b: String): Int {
        val pa = versionParts(a)
        val pb = versionParts(b)
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0L }
            val y = pb.getOrElse(i) { 0L }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    fun parseSums(text: String, assetName: String): String? {
        for (line in text.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 2) continue
            val hash = parts[0]
            val name = parts[1].trimStart('*')
            if (name == assetName && hash.length == 64 && hash.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                return hash.lowercase(Locale.US)
            }
        }
        return null
    }

    fun parseRelease(jsonText: String, current: String, sumsText: String? = null): UpdateInfo {
        val obj = JSONObject(jsonText)
        if (obj.has("message") && !obj.has("tag_name")) {
            throw IllegalStateException(obj.optString("message"))
        }
        val tag = obj.optString("tag_name", "").trim()
        if (tag.isEmpty()) throw IllegalStateException("릴리스 응답에 tag_name 이 없습니다.")
        val latest = tag.trimStart('v', 'V')
        val available = compareVersions(latest, current) > 0
        val notes = obj.optString("body", "").take(4000)
        val htmlUrl = obj.optString("html_url", "")
        var downloadUrl: String? = null
        var assetSize: Long? = null
        var sumsUrl: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "")
                val url = a.optString("browser_download_url", "")
                when (name) {
                    APK_ASSET -> {
                        downloadUrl = url.ifEmpty { null }
                        assetSize = a.optLong("size", 0L).takeIf { it > 0 }
                    }
                    SUMS_ASSET -> sumsUrl = url.ifEmpty { null }
                }
            }
        }
        val sha = if (available && sumsUrl != null && sumsText != null) parseSums(sumsText, APK_ASSET) else null
        return UpdateInfo(
            current = current,
            latest = latest,
            available = available,
            tag = tag,
            notes = notes,
            htmlUrl = htmlUrl,
            downloadUrl = downloadUrl,
            assetSize = assetSize,
            sha256 = sha,
        )
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
    }

    fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun fetchText(client: OkHttpClient, url: String, maxBytes: Long = 2L * 1024 * 1024): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "pc-iot-remote-android/${BuildConfig.VERSION_NAME}")
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val body = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                val msg = runCatching { JSONObject(body).optString("message", "") }.getOrDefault("").ifBlank { "HTTP ${resp.code}" }
                throw IllegalStateException(if (resp.code == 404) "저장소/릴리스를 찾지 못했습니다 ($msg)" else "GitHub 오류: $msg")
            }
            val stream = resp.body?.byteStream() ?: throw IllegalStateException("빈 응답")
            val out = stream.readNBytes(maxBytes.toInt())
            return String(out, Charsets.UTF_8)
        }
    }

    /** Blocking network call — invoke from Dispatchers.IO. */
    fun check(repo: String, current: String = BuildConfig.VERSION_NAME, client: OkHttpClient = httpClient()): Result<UpdateInfo> {
        return runCatching {
            if (!isValidRepo(repo)) throw IllegalArgumentException("저장소 형식이 올바르지 않습니다 (owner/repo).")
            val releaseJson = fetchText(client, releasesUrl(repo))
            val probe = parseRelease(releaseJson, current)
            var sums: String? = null
            if (probe.available) {
                val sumsUrl = findAssetUrl(releaseJson, SUMS_ASSET)
                if (sumsUrl != null) sums = runCatching { fetchText(client, sumsUrl) }.getOrNull()
            }
            parseRelease(releaseJson, current, sums)
        }
    }

    private fun findAssetUrl(releaseJson: String, assetName: String): String? {
        val assets = runCatching { JSONObject(releaseJson).optJSONArray("assets") }.getOrNull() ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name") == assetName) return a.optString("browser_download_url").ifEmpty { null }
        }
        return null
    }

    /** Blocking download with SHA-256 verification — invoke from Dispatchers.IO. */
    fun downloadAndVerify(
        url: String,
        dest: File,
        expectedSha: String?,
        client: OkHttpClient = httpClient(),
        onProgress: (Float?) -> Unit = {},
    ): Result<File> {
        return runCatching {
            dest.parentFile?.mkdirs()
            if (dest.exists()) dest.delete()
            val req = Request.Builder().url(url).header("User-Agent", "pc-iot-remote-android/${BuildConfig.VERSION_NAME}").build()
            val digest = MessageDigest.getInstance("SHA-256")
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("다운로드 실패: HTTP ${resp.code}")
                val body = resp.body ?: throw IllegalStateException("빈 응답")
                val total = body.contentLength().takeIf { it > 0 }
                val input = body.byteStream()
                var done = 0L
                var lastPct = -1
                dest.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        if (total != null) {
                            val pct = ((done * 100) / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(done.toFloat() / total)
                            }
                        }
                    }
                }
                val actual = digest.digest().joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
                if (!expectedSha.isNullOrEmpty() && !expectedSha.equals(actual, ignoreCase = true)) {
                    dest.delete()
                    throw IllegalStateException("SHA-256 불일치 — 다운로드 파일을 삭제했습니다.")
                }
            }
            onProgress(1f)
            dest
        }
    }

    fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
