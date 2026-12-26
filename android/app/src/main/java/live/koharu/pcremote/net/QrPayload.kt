package live.koharu.pcremote.net

/** Result of decoding a pairing QR code. */
data class PairPayload(
    val host: String,
    val port: Int,
    val pin: String,
    val version: String? = null,
) {
    /** `host:port` ready for the connect screen / [normalizeWsUrl]. */
    val serverAddress: String
        get() = if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
}

/**
 * Parses pairing QR payloads produced by the PC server:
 *  - `pcremote://pair?host=192.168.0.12&port=8765&pin=482913&ver=3.0.0`
 *  - `http://192.168.0.12:8765/?pin=482913` (or `?pair=<pcremote uri>`)
 * Pure Kotlin (no android.net.Uri) so it is unit-testable on the JVM.
 */
object QrPayload {
    private const val DEFAULT_PORT = 8765

    fun parse(raw: String): PairPayload? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 2048) return null
        val lower = text.lowercase()
        return when {
            lower.startsWith("pcremote://") -> parsePairUri(text)
            lower.startsWith("http://") || lower.startsWith("https://") -> parseHttp(text)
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
        val host = decodeComponent(params["host"]?.trim().orEmpty()).trim()
        val portRaw = decodeComponent(params["port"]?.trim().orEmpty()).trim()
        val port = if (portRaw.isEmpty()) DEFAULT_PORT else portRaw.toIntOrNull() ?: return null
        val pin = decodeComponent(params["pin"]?.trim().orEmpty()).trim()
        val ver = params["ver"]?.let { decodeComponent(it).trim() }?.takeIf { it.isNotEmpty() }
        if (!validHost(host) || port !in 1..65535 || !validPin(pin)) return null
        return PairPayload(host = host.removeSurrounding("[", "]"), port = port, pin = pin, version = ver)
    }

    private fun parseHttp(text: String): PairPayload? {
        val rest = text.substringAfter("://")
        val authority = rest.substringBefore("/").substringBefore("?").substringBefore('#')
        if (authority.isEmpty()) return null
        val query = rest.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return null
        val params = parseQuery(query)
        // ?pair=<pcremote://pair?...> (percent-encoded once)
        params["pair"]?.let { rawNested ->
            val decoded = decodeComponent(rawNested).trim()
            if (decoded.lowercase().startsWith("pcremote://")) return parsePairUri(decoded)
            if (Regex("\\d{4,12}").matches(decoded)) {
                // bare PIN in ?pair=
                val hostPort = splitHostPort(authority) ?: return null
                return PairPayload(hostPort.first, hostPort.second, decoded)
            }
        }
        val pin = decodeComponent(params["pin"]?.trim().orEmpty()).trim()
        if (!validPin(pin)) return null
        val hostPort = splitHostPort(authority) ?: return null
        val ver = params["ver"]?.let { decodeComponent(it).trim() }?.takeIf { it.isNotEmpty() }
        return PairPayload(host = hostPort.first, port = hostPort.second, pin = pin, version = ver)
    }

    private fun splitHostPort(authority: String): Pair<String, Int>? {
        // IPv6 literal: [::1]:8765
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end < 0) return null
            val host = authority.substring(1, end)
            val portPart = authority.substring(end + 1)
            // After ']' only an optional ":port" is allowed.
            if (portPart.isNotEmpty() && !portPart.startsWith(":")) return null
            val port = if (portPart.isEmpty()) {
                DEFAULT_PORT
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
        return authority to DEFAULT_PORT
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
