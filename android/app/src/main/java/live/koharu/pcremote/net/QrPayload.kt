package live.koharu.pcremote.net

/** Result of decoding a pairing QR code. */
data class PairPayload(
    val host: String,
    val port: Int,
    val pin: String,
    val version: String? = null,
    /**
     * `https` / `wss` for TLS tunnel URLs (`https://xxx.trycloudflare.com`,
     * `wss://remote.koharu.live`); `null` for plain LAN `host:port` payloads.
     */
    val scheme: String? = null,
) {
    /** TLS tunnel URL or `host:port`, ready for the connect screen / [normalizeWsUrl]. */
    val serverAddress: String
        get() {
            val s = scheme
            if (s == null) {
                return if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
            }
            val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            val defaultPort = when (s) {
                "https", "wss" -> 443
                "http", "ws" -> 80
                else -> -1
            }
            val portPart = if (port == defaultPort) "" else ":$port"
            return "$s://$hostPart$portPart"
        }
}

/**
 * Parses pairing QR payloads produced by the PC server:
 *  - `pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver=3.2.0` (LAN)
 *  - `pcremote://pair?url=https%3A%2F%2Fxxx.trycloudflare.com&pin=482913&ver=3.2.0` (external tunnel, v3.2.0)
 *  - `https://xxx.trycloudflare.com/?pin=482913` / `wss://remote.koharu.live/ws?pin=482913`
 *  - `http://192.168.0.12:8765/?pin=482913` (or `?pair=<pcremote uri>`)
 * Pure Kotlin (no android.net.Uri) so it is unit-testable on the JVM.
 */
object QrPayload {
    private const val DEFAULT_LAN_PORT = 8765
    private const val DEFAULT_TLS_PORT = 443
    private val PIN_RE = Regex("\\d{4,12}")

    fun parse(raw: String): PairPayload? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 2048) return null
        val lower = text.lowercase()
        return when {
            lower.startsWith("pcremote://") -> parsePairUri(text)
            lower.startsWith("http://") || lower.startsWith("https://") ||
                lower.startsWith("ws://") || lower.startsWith("wss://") -> parseUrlPayload(text)
            else -> null
        }
    }

    private fun parsePairUri(text: String): PairPayload? {
        // Require the exact scheme+action `pcremote://pair` before the query
        // (rejects e.g. `pcremote://pairing?...`).
        val beforeQuery = text.substringBefore('?')
        if (!beforeQuery.trimEnd('/').equals("pcremote://pair", ignoreCase = true)) return null
        val query = text.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return null
        val params = parseQuery(query)
        val ver = params["ver"]?.let { decodeComponent(it).trim() }?.takeIf { it.isNotEmpty() }

        // v3.2.0 external tunnel form: pcremote://pair?url=<percent-encoded https://...>&pin=<PIN>&ver=...
        params["url"]?.let { rawUrl ->
            val url = decodeComponent(rawUrl).trim()
            val parts = parseUrlParts(url) ?: return null
            val outerPin = decodeComponent(params["pin"]?.trim().orEmpty()).trim()
            val pin = outerPin.ifEmpty { parts.pin.orEmpty() }
            if (!validPin(pin)) return null
            return PairPayload(parts.host, parts.port, pin, ver ?: parts.version, parts.scheme)
        }

        val host = decodeComponent(params["host"]?.trim().orEmpty()).trim()
        val portRaw = decodeComponent(params["port"]?.trim().orEmpty()).trim()
        val port = if (portRaw.isEmpty()) DEFAULT_LAN_PORT else portRaw.toIntOrNull() ?: return null
        val pin = decodeComponent(params["pin"]?.trim().orEmpty()).trim()
        if (!validHost(host) || port !in 1..65535 || !validPin(pin)) return null
        return PairPayload(host = host.removeSurrounding("[", "]"), port = port, pin = pin, version = ver)
    }

    private fun parseUrlPayload(text: String): PairPayload? {
        val parts = parseUrlParts(text) ?: return null
        val pin = parts.pin ?: return null
        if (!validPin(pin)) return null
        return PairPayload(parts.host, parts.port, pin, parts.version, parts.scheme)
    }

    private data class UrlParts(
        val host: String,
        val port: Int,
        val scheme: String?,
        val pin: String?,
        val version: String?,
    )

    private fun parseUrlParts(text: String): UrlParts? {
        val lower = text.lowercase()
        val scheme = when {
            lower.startsWith("https://") -> "https"
            lower.startsWith("http://") -> "http"
            lower.startsWith("wss://") -> "wss"
            lower.startsWith("ws://") -> "ws"
            else -> return null
        }
        val rest = text.substringAfter("://")
        val authority = rest.substringBefore("/").substringBefore("?").substringBefore("#")
        if (authority.isEmpty()) return null
        val query = rest.substringAfter("?", "").substringBefore("#")
        val params = if (query.isEmpty()) HashMap() else parseQuery(query)
        val ver = params["ver"]?.let { decodeComponent(it).trim() }?.takeIf { it.isNotEmpty() }
        // TLS (https / wss) URLs keep their scheme and default to port 443;
        // plain http/ws keeps the legacy LAN default (:8765, host:port address).
        val tlsScheme = if (scheme == "https" || scheme == "wss") scheme else null
        val defaultPort = if (tlsScheme != null) DEFAULT_TLS_PORT else DEFAULT_LAN_PORT

        // ?pair=<pcremote://pair?...> or ?pair=123456 (bare PIN)
        params["pair"]?.let { rawNested ->
            val decoded = decodeComponent(rawNested).trim()
            if (decoded.lowercase().startsWith("pcremote://")) {
                val nested = parsePairUri(decoded) ?: return null
                return UrlParts(nested.host, nested.port, nested.scheme, nested.pin, nested.version ?: ver)
            }
            if (PIN_RE.matches(decoded)) {
                val hostPort = splitHostPort(authority, defaultPort) ?: return null
                return UrlParts(hostPort.first, hostPort.second, tlsScheme, decoded, ver)
            }
            return null
        }

        val pin = decodeComponent(params["pin"]?.trim().orEmpty()).trim().takeIf { it.isNotEmpty() }
        val hostPort = splitHostPort(authority, defaultPort) ?: return null
        return UrlParts(hostPort.first, hostPort.second, tlsScheme, pin, ver)
    }

    private fun splitHostPort(authority: String, defaultPort: Int): Pair<String, Int>? {
        // IPv6 literal: [::1]:8765
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end < 0) return null
            val host = authority.substring(1, end)
            val portPart = authority.substring(end + 1)
            // After ']' only an optional ":port" is allowed.
            if (portPart.isNotEmpty() && !portPart.startsWith(":")) return null
            val port = if (portPart.isEmpty()) {
                defaultPort
            } else {
                portPart.removePrefix(":").toIntOrNull() ?: return null
            }
            if (!validHost(host) || port !in 1..65535) return null
            return host to port
        }
        val idx = authority.lastIndexOf(':')
        if (idx > 0) {
            val host = authority.substring(0, idx)
            val port = authority.substring(idx + 1).toIntOrNull() ?: return null
            if (!validHost(host) || port !in 1..65535) return null
            return host to port
        }
        if (!validHost(authority)) return null
        return authority to defaultPort
    }

    /** Splits `a=1&b=2` into raw (still percent-encoded) key/value pairs. */
    private fun parseQuery(query: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val i = part.indexOf('=')
            val key = if (i >= 0) part.substring(0, i) else part
            val value = if (i >= 0) part.substring(i + 1) else ""
            if (key.isNotEmpty()) out[key] = value
        }
        return out
    }

    private fun decodeComponent(value: String): String = try {
        java.net.URLDecoder.decode(value, "UTF-8")
    } catch (e: Exception) {
        value
    }

    private fun validHost(host: String): Boolean {
        val h = host.removeSurrounding("[", "]")
        if (h.isEmpty() || h.length > 253) return false
        return h.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' || it == ':' }
    }

    private fun validPin(pin: String): Boolean {
        if (pin.isEmpty() || pin.length > 32) return false
        return pin.none { it.isWhitespace() } && pin.all { it.isLetterOrDigit() || it == '-' }
    }
}
