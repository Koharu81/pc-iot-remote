package live.koharu.pcremote.net

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class ConnState { DISCONNECTED, CONNECTING, AUTHENTICATING, CONNECTED, RECONNECTING }

/**
 * Normalize user input into a WebSocket URL pointing at `/ws`:
 *  - `192.168.0.12:8765` / `192.168.0.12` → `ws://192.168.0.12:8765/ws` (LAN default :8765)
 *  - `http://host:port` → `ws://host:port/ws`
 *  - `https://xxx.trycloudflare.com` → `wss://xxx.trycloudflare.com/ws` (TLS, no :8765)
 *  - `wss://host[:port][/ws]` → `wss://host[:port]/ws`
 *  - bare domain `remote.koharu.live` → `wss://remote.koharu.live/ws`
 * Returns null when it cannot be parsed.
 */
fun normalizeWsUrl(input: String): String? {
    var s = input.trim()
    if (s.isEmpty()) return null
    if (!s.contains("://")) {
        val sep = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (sep >= 0) s.substring(0, sep) else s
        val tail = if (sep >= 0) s.substring(sep) else ""
        if (authority.isEmpty()) return null
        val looksLikeDomain = !isIpLiteral(authority) && authority.contains('.') &&
            authority.substringAfterLast('.').any { it.isLetter() }
        s = if (looksLikeDomain) {
            "https://$s"
        } else {
            "ws://" + authority + (if (hasExplicitPort(authority)) "" else ":8765") + tail
        }
    }
    s = when {
        s.startsWith("http://", ignoreCase = true) -> "ws://" + s.substring(7)
        s.startsWith("https://", ignoreCase = true) -> "wss://" + s.substring(8)
        s.startsWith("ws://", ignoreCase = true) || s.startsWith("wss://", ignoreCase = true) -> s
        else -> return null
    }
    val secure = s.startsWith("wss://", ignoreCase = true)
    val rest = s.substring(s.indexOf("://") + 3)
    val authority = rest.substringBefore("/").substringBefore("?")
    if (authority.isEmpty()) return null
    val path = rest.substringAfter(authority, "").substringBefore("?").let { p ->
        if (p.isEmpty() || p == "/") "/ws" else p
    }
    val probe = (if (secure) "https://" else "http://") + authority
    val parsed = probe.toHttpUrlOrNull() ?: return null
    val host = parsed.host
    val hostPart = if (host.contains(":")) "[$host]" else host
    val scheme = if (secure) "wss" else "ws"
    val defaultPort = if (secure) 443 else 80
    val portPart = if (parsed.port == defaultPort) "" else ":${parsed.port}"
    return "$scheme://$hostPart$portPart$path"
}

private fun hasExplicitPort(authority: String): Boolean {
    if (authority.startsWith("[")) return authority.substringAfter(']', "").startsWith(":")
    return authority.count { it == ':' } == 1
}

private fun isIpLiteral(authority: String): Boolean {
    val host = if (authority.startsWith("[")) {
        authority.substringBefore(']').removePrefix("[")
    } else {
        authority.substringBefore(':')
    }
    if (host.contains(':')) return true
    val parts = host.split('.')
    return parts.size == 4 && parts.all { p ->
        p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && p.toInt() in 0..255
    }
}

/**
 * WebSocket client for the Rust server: PIN auth, telemetry stream, app-level
 * ping for latency, command futures with timeouts, scheduled-action events,
 * binary screen frames and auto-reconnect with exponential backoff.
 * `onState/onAuth/onTelemetry/onPong/onScheduled...` run on the main thread;
 * `onFrame` / `onScreenError` are delivered on OkHttp's reader thread so the
 * JPEG can be decoded off the main thread.
 */
class RemoteClient(private val listener: Listener) {

    interface Listener {
        fun onState(state: ConnState, detail: String?)
        fun onAuth(result: AuthResult)
        fun onTelemetry(t: Telemetry)
        fun onPong(rttMs: Long)

        fun onScheduled(actions: List<ScheduledActionInfo>) {}
        fun onScheduledExecuted(id: String, action: String, ok: Boolean, message: String?) {}
        fun onFrame(frame: ScreenFrameData) {}
        fun onScreenError(message: String) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val pending = ConcurrentHashMap<String, CompletableDeferred<CmdResult>>()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var wsUrl: String? = null
    @Volatile private var pin: String? = null
    @Volatile private var manualClose = false
    @Volatile private var authenticated = false
    @Volatile private var reconnectAttempt = 0
    @Volatile var lastAuth: AuthResult? = null
        private set

    private val pingRunnable = object : Runnable {
        override fun run() {
            if (!authenticated) return
            val t = SystemClock.elapsedRealtime()
            if (sendRaw(JSONObject().put("type", "ping").put("t", t))) {
                main.postDelayed(this, PING_INTERVAL_MS)
            }
        }
    }

    private val reconnectRunnable = Runnable { openSocket() }

    fun connect(urlInput: String, pin: String) {
        val url = normalizeWsUrl(urlInput)
        if (url == null) {
            main.post {
                listener.onAuth(
                    AuthResult(ok = false, code = "bad_url", error = "서버 주소 형식이 올바르지 않습니다. 예: 192.168.0.12:8765 또는 https://xxx.trycloudflare.com")
                )
            }
            return
        }
        this.wsUrl = url
        this.pin = pin
        this.manualClose = false
        this.reconnectAttempt = 0
        main.removeCallbacks(reconnectRunnable)
        closeSocket()
        openSocket()
    }

    fun disconnect() {
        manualClose = true
        authenticated = false
        lastAuth = null
        main.removeCallbacks(reconnectRunnable)
        main.removeCallbacks(pingRunnable)
        closeSocket()
        failPending("연결이 끊겼습니다.")
        emitState(ConnState.DISCONNECTED, null)
    }

    fun isAuthenticated(): Boolean = authenticated

    private fun closeSocket() {
        val s = socket
        socket = null
        if (s != null) {
            runCatching { s.close(1000, null) }
        }
    }

    private fun openSocket() {
        val url = wsUrl ?: return
        if (manualClose) return
        emitState(if (reconnectAttempt > 0) ConnState.RECONNECTING else ConnState.CONNECTING, null)
        val request = Request.Builder().url(url).build()
        val newSocket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (socket !== webSocket) return
                main.post {
                    if (socket !== webSocket) return@post
                    emitState(ConnState.AUTHENTICATING, null)
                    val p = pin ?: ""
                    if (!sendRaw(JSONObject().put("type", "auth").put("pin", p))) {
                        runCatching { webSocket.close(4000, "send failed") }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                val msg = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return
                }
                main.post { if (socket === webSocket) handleMessage(webSocket, msg) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (socket !== webSocket) return
                val frame = try {
                    ScreenFrameData.parse(bytes.toByteArray())
                } catch (e: Exception) {
                    null
                } ?: return
                listener.onFrame(frame)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(1000, null) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleClosed(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handleClosed(webSocket)
            }
        })
        socket = newSocket
    }

    private fun handleClosed(ws: WebSocket) {
        if (socket !== ws) return
        socket = null
        authenticated = false
        lastAuth = null
        main.removeCallbacks(pingRunnable)
        main.removeCallbacks(reconnectRunnable)
        failPending("PC와의 연결이 끊겼습니다.")
        if (manualClose) {
            emitState(ConnState.DISCONNECTED, null)
            return
        }
        reconnectAttempt += 1
        val delay = minOf(5000L, 800L shl minOf(reconnectAttempt - 1, 3))
        emitState(ConnState.RECONNECTING, null)
        main.postDelayed(reconnectRunnable, delay)
    }

    private fun handleMessage(ws: WebSocket, msg: JSONObject) {
        when (msg.optString("type")) {
            "auth_result" -> {
                val ok = msg.optBoolean("ok", false)
                val result = AuthResult(
                    ok = ok,
                    hostname = optStringOrNull(msg, "hostname"),
                    osLabel = optStringOrNull(msg, "os"),
                    version = optStringOrNull(msg, "version"),
                    code = optStringOrNull(msg, "code"),
                    error = optStringOrNull(msg, "error"),
                    attemptsLeft = optIntOrNull(msg, "attempts_left"),
                    features = msg.optJSONObject("features"),
                    updateRepo = optStringOrNull(msg, "update_repo"),
                )
                if (ok) {
                    authenticated = true
                    lastAuth = result
                    reconnectAttempt = 0
                    emitState(ConnState.CONNECTED, result.hostname)
                    listener.onAuth(result)
                    main.removeCallbacks(pingRunnable)
                    main.postDelayed(pingRunnable, 400)
                } else {
                    // Wrong PIN / lockout / timeout: stop reconnecting so the
                    // user can see the error and enter the PIN again.
                    authenticated = false
                    lastAuth = null
                    manualClose = true
                    main.removeCallbacks(reconnectRunnable)
                    main.removeCallbacks(pingRunnable)
                    listener.onAuth(result)
                    runCatching { ws.close(1000, null) }
                    emitState(ConnState.DISCONNECTED, null)
                }
            }

            "telemetry" -> {
                runCatching { listener.onTelemetry(Telemetry.parse(msg)) }
            }

            "pong" -> {
                if (msg.has("t") && !msg.isNull("t")) {
                    val sentAt = msg.optLong("t", -1L)
                    if (sentAt > 0) listener.onPong(maxOf(0L, SystemClock.elapsedRealtime() - sentAt))
                }
            }

            "scheduled_action" -> {
                listener.onScheduled(ScheduledActionInfo.parseList(msg.optJSONArray("actions")))
            }

            "scheduled_executed" -> {
                listener.onScheduledExecuted(
                    id = msg.optString("id", ""),
                    action = msg.optString("action", ""),
                    ok = msg.optBoolean("ok", false),
                    message = optStringOrNull(msg, "error"),
                )
            }

            "screen_error" -> {
                listener.onScreenError(msg.optString("error", "화면을 가져오지 못했습니다."))
            }

            "result" -> {
                val id = msg.optString("id", "")
                val result = CmdResult(
                    ok = msg.optBoolean("ok", false),
                    data = msg.optJSONObject("data"),
                    code = optStringOrNull(msg, "code"),
                    error = optStringOrNull(msg, "error"),
                )
                pending.remove(id)?.complete(result)
            }
        }
    }

    private fun sendRaw(payload: JSONObject): Boolean {
        val ws = socket ?: return false
        return runCatching { ws.send(payload.toString()) }.getOrDefault(false)
    }

    private fun failPending(message: String) {
        val keys = pending.keys.toList()
        for (key in keys) {
            pending.remove(key)?.complete(CmdResult.failure("disconnected", message))
        }
    }

    private fun emitState(state: ConnState, detail: String?) {
        listener.onState(state, detail)
    }

    /** Send a command and await its `result` frame. Never throws. */
    suspend fun sendCommand(cmd: String, args: JSONObject = JSONObject(), timeoutMs: Long = 8000L): CmdResult {
        if (!authenticated) return CmdResult.failure("not_connected", "PC와 연결되어 있지 않습니다.")
        val id = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<CmdResult>()
        pending[id] = deferred
        val payload = JSONObject().put("type", "cmd").put("id", id).put("cmd", cmd)
        val keys = args.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            payload.put(k, args.get(k))
        }
        if (!sendRaw(payload)) {
            pending.remove(id)
            return CmdResult.failure("not_connected", "메시지를 보내지 못했습니다.")
        }
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return result ?: CmdResult.failure("timeout", "응답 시간 초과")
    }

    companion object {
        private const val PING_INTERVAL_MS = 4000L
    }
}
