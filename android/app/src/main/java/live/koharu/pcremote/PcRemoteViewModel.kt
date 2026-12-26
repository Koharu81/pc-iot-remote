package live.koharu.pcremote

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.mlkit.genai.common.DownloadStatus
import live.koharu.pcremote.ai.AiPlanner
import live.koharu.pcremote.ai.AiStatus
import live.koharu.pcremote.ai.AutonomyMode
import live.koharu.pcremote.ai.ChatTurn
import live.koharu.pcremote.ai.Conversation
import live.koharu.pcremote.ai.ConversationStore
import live.koharu.pcremote.ai.DelayParser
import live.koharu.pcremote.ai.LocalAi
import live.koharu.pcremote.ai.LocalIntent
import live.koharu.pcremote.ai.LocalIntentRouter
import live.koharu.pcremote.ai.PlannedAction
import live.koharu.pcremote.ai.StepExchange
import live.koharu.pcremote.ai.StepLog
import live.koharu.pcremote.ai.localStatusSummary
import live.koharu.pcremote.net.AuthResult
import live.koharu.pcremote.net.CmdResult
import live.koharu.pcremote.net.ConnState
import live.koharu.pcremote.net.MonitorInfo
import live.koharu.pcremote.net.PairPayload
import live.koharu.pcremote.net.RemoteClient
import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.ScreenConfig
import live.koharu.pcremote.net.ScreenFrameData
import live.koharu.pcremote.net.ScreenTouch
import live.koharu.pcremote.net.Telemetry
import live.koharu.pcremote.net.VirtualDesktop
import live.koharu.pcremote.net.optStringOrNull
import live.koharu.pcremote.notif.NotificationAccess
import live.koharu.pcremote.notif.NotificationFilter
import live.koharu.pcremote.notif.NotificationStore
import live.koharu.pcremote.notif.RemoteNotificationListener
import live.koharu.pcremote.qr.PhotoQrResult
import live.koharu.pcremote.qr.decodeQrFromImage
import live.koharu.pcremote.update.UpdateInfo
import live.koharu.pcremote.update.UpdateManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class ExecutedAction(val label: String, val ok: Boolean, val message: String)

enum class TouchMode { TOUCHPAD, DIRECT }

data class ScreenUi(
    val viewing: Boolean = false,
    val starting: Boolean = false,
    val config: ScreenConfig = ScreenConfig(),
    val monitors: List<MonitorInfo> = emptyList(),
    /** Virtual desktop bounds (all monitors) for direct-touch coordinate mapping. */
    val desktop: VirtualDesktop? = null,
    val width: Int = 0,
    val height: Int = 0,
    // Metadata of the latest frame: captured monitor origin + full (unscaled) monitor size.
    val originX: Int = 0,
    val originY: Int = 0,
    val monitorWidth: Int = 0,
    val monitorHeight: Int = 0,
    val legacyFrame: Boolean = false,
    val fps: Int = 0,
    val lastFrameBytes: Int = 0,
    val mode: TouchMode = TouchMode.TOUCHPAD,
    val error: String? = null,
    val supported: Boolean = true,
)

data class UpdateUi(
    val repo: String = UpdateManager.DEFAULT_REPO,
    val currentVersion: String = BuildConfig.VERSION_NAME,
    val checking: Boolean = false,
    val info: UpdateInfo? = null,
    val error: String? = null,
    val downloading: Boolean = false,
    val progress: Float? = null,
    val installing: Boolean = false,
    val notice: String? = null,
    /** v6: newer release found by the launch-time check — drives the one-tap update dialog. */
    val autoPrompt: UpdateInfo? = null,
)

/** v6 fixed domain: prefilled PC address on a fresh install (LAN IP / QR still override it). */
const val DEFAULT_SERVER_URL = "https://remote.koharu.live"

data class UiState(
    val serverUrl: String = "",
    val pin: String = "",
    val connState: ConnState = ConnState.DISCONNECTED,
    val authenticated: Boolean = false,
    val everConnected: Boolean = false,
    val hostname: String? = null,
    val osLabel: String? = null,
    val serverVersion: String? = null,
    val features: Set<String> = emptySet(),
    val latencyMs: Long? = null,
    val telemetry: Telemetry? = null,
    val lastTelemetryAt: Long = 0L,
    val stale: Boolean = false,
    val scheduled: List<ScheduledActionInfo> = emptyList(),
    val authError: String? = null,
    // --- on-device Gemini Nano ---
    val aiStatus: AiStatus = AiStatus.Unknown,
    val aiModelName: String? = null,
    val aiDownloadProgress: Float? = null,
    val aiBusy: Boolean = false,
    val aiInput: String = "",
    val aiError: String? = null,
    val autonomy: AutonomyMode = AutonomyMode.SAFE,
    // --- conversations ---
    val conversations: List<Conversation> = emptyList(),
    val activeConversationId: String? = null,
    val aiRunningSteps: List<StepLog> = emptyList(),
    val pendingAction: PlannedAction? = null,
    val suggestions: List<String> = emptyList(),
    val suggestionsLoading: Boolean = false,
    // --- notifications (local, on-device) ---
    val notificationsGranted: Boolean = false,
    val notificationsConnected: Boolean = false,
    val notificationCount: Int = 0,
    // --- update / settings ---
    val update: UpdateUi = UpdateUi(),
    // --- QR pairing ---
    val showQrScanner: Boolean = false,
    // --- transient toast ---
    val message: String? = null,
)

private data class ToolOutcome(val ok: Boolean, val display: String, val forModel: String)

/** Prompts shorter than this are always assumed to fit Gemini Nano's ~4,000-token window. */
private const val SAFE_PROMPT_CHARS = 1400

class PcRemoteViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("pc_remote_prefs", Context.MODE_PRIVATE)
    private val ai = LocalAi()
    private val convStore = ConversationStore(File(app.filesDir, "conversations.json"))

    private val _ui = MutableStateFlow(
        UiState(
            serverUrl = prefs.getString("server_url", "")?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL,
            pin = prefs.getString("pin", "") ?: "",
            autonomy = AutonomyMode.fromKey(prefs.getString("autonomy", AutonomyMode.SAFE.key)),
            update = UpdateUi(repo = prefs.getString("update_repo", UpdateManager.DEFAULT_REPO) ?: UpdateManager.DEFAULT_REPO),
            conversations = emptyList(),
        )
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    // Screen state is kept in separate flows so a 10 fps frame stream does not
    // recompose the whole app (only the screen tab collects these).
    private val _screen = MutableStateFlow(ScreenUi())
    val screen: StateFlow<ScreenUi> = _screen.asStateFlow()
    private val _frame = MutableStateFlow<ImageBitmap?>(null)
    val frame: StateFlow<ImageBitmap?> = _frame.asStateFlow()

    private val frameChannel = Channel<ScreenFrameData>(Channel.CONFLATED)
    private val frameTimes = ArrayDeque<Long>()

    private var aiJob: Job? = null
    private var pendingDecision: CompletableDeferred<Boolean>? = null
    private var suggestionJob: Job? = null
    private var lastSuggestionAt = 0L
    private var lastBigChangeAt = 0L
    private var lastRunSummary = ""
    private var aiTabVisible = false
    private var turnSeq = 1L
    private var tokenLimitLoaded = false
    private var tokenLimitValue: Int? = null

    // touchpad relative-move accumulator (16 ms send throttle)
    private var relAccX = 0f
    private var relAccY = 0f
    private var lastRelSent = 0L

    private val client = RemoteClient(object : RemoteClient.Listener {
        override fun onState(state: ConnState, detail: String?) {
            _ui.update { it.copy(connState = state) }
            if (state == ConnState.DISCONNECTED && _screen.value.viewing) resetScreenUi()
        }

        override fun onAuth(result: AuthResult) {
            if (result.ok) {
                prefs.edit()
                    .putString("server_url", _ui.value.serverUrl.trim())
                    .putString("pin", _ui.value.pin.trim())
                    .apply()
                val features = HashSet<String>()
                result.features?.let { f ->
                    val keys = f.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (f.optBoolean(k, false)) features.add(k)
                    }
                }
                _ui.update {
                    it.copy(
                        authenticated = true,
                        everConnected = true,
                        authError = null,
                        hostname = result.hostname?.takeIf { h -> h.isNotEmpty() } ?: it.hostname,
                        osLabel = result.osLabel,
                        serverVersion = result.version,
                        features = features,
                        update = it.update.copy(
                            // use the server's configured repo only when the user has no local override
                            repo = if (prefs.contains("update_repo")) it.update.repo
                            else (result.updateRepo?.takeIf { r -> UpdateManager.isValidRepo(r) } ?: it.update.repo),
                        ),
                    )
                }
                _screen.update { it.copy(supported = "screen" in features) }
            } else {
                _ui.update {
                    it.copy(
                        authenticated = false,
                        authError = result.error ?: "인증에 실패했습니다.",
                    )
                }
            }
        }

        override fun onTelemetry(t: Telemetry) {
            val prev = _ui.value.telemetry
            val scheduledChanged = prev?.scheduled?.map { it.id } != t.scheduled.map { it.id }
            _ui.update {
                it.copy(
                    telemetry = t,
                    lastTelemetryAt = System.currentTimeMillis(),
                    stale = false,
                    hostname = t.hostname.ifEmpty { it.hostname },
                    scheduled = t.scheduled,
                )
            }
            if (prev != null && !_ui.value.aiBusy) {
                val big = abs(t.cpu.percent - prev.cpu.percent) >= 15.0 ||
                    abs(t.ram.percent - prev.ram.percent) >= 10.0 ||
                    scheduledChanged ||
                    (t.volume != null && prev.volume != null && (t.volume.muted != prev.volume.muted || abs(t.volume.level - prev.volume.level) >= 20))
                if (big) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastBigChangeAt >= 120_000L) {
                        lastBigChangeAt = now
                        if (aiTabVisible) scheduleSuggestions("telemetry", force = false)
                    }
                }
            }
        }

        override fun onPong(rttMs: Long) {
            _ui.update { it.copy(latencyMs = rttMs) }
        }

        override fun onScheduled(actions: List<ScheduledActionInfo>) {
            _ui.update { it.copy(scheduled = actions) }
        }

        override fun onScheduledExecuted(id: String, action: String, ok: Boolean, message: String?) {
            val label = powerLabel(action)
            toast(if (ok) "${label} 예약을 실행했습니다." else "${label} 예약 실패: ${message ?: "알 수 없는 오류"}")
        }

        override fun onFrame(frame: ScreenFrameData) {
            if (!_screen.value.viewing) return
            frameChannel.trySend(frame)
        }

        override fun onScreenError(message: String) {
            resetScreenUi()
            _screen.update { it.copy(error = message) }
            toast(message)
        }
    })

    init {
        _ui.update { it.copy(conversations = convStore.load().sortedByDescending { c -> c.updatedAt }) }
        refreshNotificationState()
        // Decode screen frames off the main thread, one at a time (latest wins).
        viewModelScope.launch(Dispatchers.Default) {
            for (f in frameChannel) {
                if (!_screen.value.viewing) continue
                val bmp = runCatching { BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size) }.getOrNull() ?: continue
                val now = SystemClock.elapsedRealtime()
                withContext(Dispatchers.Main) {
                    if (!_screen.value.viewing) return@withContext
                    _frame.value = bmp.asImageBitmap()
                    frameTimes.addLast(now)
                    while (frameTimes.isNotEmpty() && now - frameTimes.first() > 1000L) frameTimes.removeFirst()
                    _screen.update {
                        it.copy(
                            width = f.width,
                            height = f.height,
                            fps = frameTimes.size,
                            lastFrameBytes = f.jpeg.size,
                            originX = f.originX,
                            originY = f.originY,
                            monitorWidth = f.monitorWidth,
                            monitorHeight = f.monitorHeight,
                            legacyFrame = f.legacy,
                        )
                    }
                }
            }
        }
        // Slow FPS decay when the desktop stops changing (server skips identical frames).
        viewModelScope.launch {
            while (isActive) {
                delay(1000)
                if (_screen.value.viewing) {
                    val now = SystemClock.elapsedRealtime()
                    val alive = frameTimes.count { now - it <= 1000L }
                    if (alive != _screen.value.fps) _screen.update { it.copy(fps = alive) }
                }
                val s = _ui.value
                if (s.authenticated && s.lastTelemetryAt > 0) {
                    val stale = System.currentTimeMillis() - s.lastTelemetryAt > 4000
                    if (stale != s.stale) _ui.update { it.copy(stale = stale) }
                }
            }
        }
        // Notification ring-buffer listener (in-memory only).
        NotificationStore.addListener {
            viewModelScope.launch(Dispatchers.Main) {
                _ui.update { it.copy(notificationCount = NotificationStore.count(), notificationsGranted = NotificationAccess.isEnabled(app)) }
            }
        }
        val s = _ui.value
        if (s.serverUrl.isNotBlank() && s.pin.isNotBlank()) {
            client.connect(s.serverUrl, s.pin)
        }
        refreshAiStatus()
        // v6: always check GitHub Releases once per launch (non-blocking; offline never throws).
        checkUpdate(manual = false, startup = true)
    }

    // ------------------------------------------------------------ connection
    fun onServerUrlChange(value: String) {
        _ui.update { it.copy(serverUrl = value) }
    }

    fun onPinChange(value: String) {
        val digits = value.filter { it.isDigit() }.take(12)
        _ui.update { it.copy(pin = digits) }
    }

    fun connect() {
        val s = _ui.value
        if (s.serverUrl.isBlank()) {
            _ui.update { it.copy(authError = "PC 주소를 입력하세요. 예: $DEFAULT_SERVER_URL 또는 192.168.0.12:8765") }
            return
        }
        if (s.pin.isBlank()) {
            _ui.update { it.copy(authError = "PIN을 입력하세요.") }
            return
        }
        _ui.update { it.copy(authError = null, authenticated = false) }
        client.connect(s.serverUrl, s.pin.trim())
    }

    fun logout() {
        prefs.edit().remove("pin").apply()
        stopAi()
        stopScreen()
        client.disconnect()
        _ui.update {
            it.copy(
                pin = "",
                authenticated = false,
                connState = ConnState.DISCONNECTED,
                authError = null,
                telemetry = null,
                latencyMs = null,
                stale = false,
                scheduled = emptyList(),
                features = emptySet(),
            )
        }
    }

    // ------------------------------------------------------------ QR pairing
    fun openQrScanner() {
        _ui.update { it.copy(showQrScanner = true) }
    }

    fun closeQrScanner() {
        _ui.update { it.copy(showQrScanner = false) }
    }

    fun onQrParsed(payload: PairPayload) {
        val address = payload.serverAddress
        prefs.edit().putString("server_url", address).putString("pin", payload.pin).apply()
        _ui.update {
            it.copy(
                showQrScanner = false,
                serverUrl = address,
                pin = payload.pin,
                authError = null,
                authenticated = false,
            )
        }
        toast("QR 인식: $address 연결 중…")
        client.connect(address, payload.pin)
    }

    private var photoQrJob: Job? = null

    /** Decode a pairing QR code from a photo picked with the Android Photo Picker, then auto-connect. */
    fun onPhotoQrSelected(uri: Uri) {
        if (photoQrJob?.isActive == true) return
        photoQrJob = viewModelScope.launch {
            toast("사진에서 QR 코드를 읽는 중…")
            val result = decodeQrFromImage(getApplication(), uri)
            when (result) {
                is PhotoQrResult.Found -> onQrParsed(result.payload)
                PhotoQrResult.NoQr -> toast("사진에서 QR 코드를 찾지 못했어요. QR이 선명하게 나온 사진을 선택해 주세요.")
                is PhotoQrResult.InvalidPayload -> toast("PC Remote 페어링 QR 코드가 아니에요.")
                is PhotoQrResult.LoadFailed -> toast("사진을 불러오지 못했어요. 다른 사진을 선택해 주세요.")
            }
        }
    }

    // ------------------------------------------------------------ helpers
    private fun toast(msg: String) {
        _ui.update { it.copy(message = msg) }
        viewModelScope.launch {
            delay(2600)
            _ui.update { if (it.message == msg) it.copy(message = null) else it }
        }
    }

    fun consumeMessage() {
        _ui.update { it.copy(message = null) }
    }

    private fun applyVolume(res: CmdResult) {
        val vol = res.volume() ?: return
        _ui.update { s ->
            val t = s.telemetry ?: return@update s
            s.copy(telemetry = t.copy(volume = vol))
        }
    }

    private fun launchCommand(
        cmd: String,
        args: JSONObject = JSONObject(),
        timeoutMs: Long = 8000L,
        onOk: (CmdResult) -> Unit = {},
    ) {
        viewModelScope.launch {
            val res = client.sendCommand(cmd, args, timeoutMs)
            if (res.ok) onOk(res) else toast(res.error ?: "명령이 실패했습니다.")
        }
    }

    fun setVolume(level: Int) {
        val v = level.coerceIn(0, 100)
        launchCommand("volume.set", JSONObject().put("value", v)) { applyVolume(it) }
    }

    fun stepVolume(delta: Int) {
        launchCommand("volume.step", JSONObject().put("delta", delta)) { applyVolume(it) }
    }

    fun toggleMute() {
        launchCommand("volume.mute_toggle") { applyVolume(it) }
    }

    fun media(key: String) {
        val label = when (key) {
            "play_pause" -> "재생/일시정지"
            "prev" -> "이전 트랙"
            "next" -> "다음 트랙"
            else -> key
        }
        launchCommand("media.$key") { toast("$label 전송") }
    }

    private fun powerLabel(action: String): String = when (action) {
        "lock" -> "잠금"
        "sleep" -> "절전"
        "restart" -> "재시작"
        "shutdown" -> "종료"
        else -> action
    }

    /** Manual power action. [delaySec] is always sent so the server never guesses. */
    fun power(action: String, confirmed: Boolean, delaySec: Long? = null) {
        val args = JSONObject()
        if (confirmed) args.put("confirm", true)
        if (action != "cancel" && action != "status" && delaySec != null) args.put("delay_sec", delaySec)
        launchCommand("power.$action", args) { res ->
            val data = res.data
            if (action == "cancel") {
                toast("예약된 전원 작업을 취소했습니다.")
            } else if (data != null && data.optBoolean("scheduled", false)) {
                val sec = data.optLong("delay_sec", delaySec ?: 0L)
                val at = data.optDouble("execute_at_unix", 0.0)
                val clock = if (at > 0.0) " (${AiPlanner.executionTimeText(0L, (at * 1000).toLong()).removeSuffix(" 예정")} 예정)" else ""
                toast("${powerLabel(action)} 예약: ${DelayParser.formatDuration(sec)} 뒤$clock")
            } else {
                val done = when (action) {
                    "lock" -> "화면을 잠갔습니다."
                    "sleep" -> "절전 모드로 전환했습니다."
                    else -> "완료"
                }
                toast(done)
            }
        }
    }

    fun sendClipboard(text: String): Boolean {
        if (text.isBlank()) {
            toast("보낼 텍스트를 입력하세요.")
            return false
        }
        launchCommand("clipboard.set", JSONObject().put("text", text)) { res ->
            toast("PC 클립보드에 복사했습니다 (${res.data?.optInt("length") ?: text.length}자)")
        }
        return true
    }

    // ------------------------------------------------------------ remote screen
    fun startScreen() {
        val s = _ui.value
        if (!s.authenticated) {
            toast("PC와 연결되어 있지 않습니다.")
            return
        }
        if (_screen.value.starting || _screen.value.viewing) return
        _screen.update { it.copy(starting = true, error = null) }
        viewModelScope.launch {
            val res = client.sendCommand("screen.start", _screen.value.config.toArgs(), 10_000L)
            if (res.ok) {
                val data = res.data
                val monitors = MonitorInfo.parseList(data?.optJSONArray("monitors"))
                val cfg = ScreenConfig.parse(data?.optJSONObject("config"))
                val desktop = VirtualDesktop.parse(data?.optJSONObject("virtual_desktop"))
                frameTimes.clear()
                _screen.update {
                    it.copy(
                        viewing = true,
                        starting = false,
                        monitors = monitors,
                        desktop = desktop,
                        config = cfg,
                        error = null,
                        fps = 0,
                        width = 0,
                        height = 0,
                        originX = 0,
                        originY = 0,
                        monitorWidth = 0,
                        monitorHeight = 0,
                        legacyFrame = false,
                    )
                }
            } else {
                _screen.update { it.copy(starting = false, viewing = false, error = res.error ?: "화면을 시작하지 못했습니다.") }
                toast(res.error ?: "화면을 시작하지 못했습니다.")
            }
        }
    }

    fun stopScreen() {
        if (!_screen.value.viewing && !_screen.value.starting) return
        val wasViewing = _screen.value.viewing
        resetScreenUi()
        if (wasViewing && client.isAuthenticated()) {
            viewModelScope.launch { client.sendCommand("screen.stop", JSONObject(), 4000L) }
        }
    }

    private fun resetScreenUi() {
        frameTimes.clear()
        _frame.value = null
        _screen.update {
            it.copy(
                viewing = false,
                starting = false,
                fps = 0,
                width = 0,
                height = 0,
                originX = 0,
                originY = 0,
                monitorWidth = 0,
                monitorHeight = 0,
                legacyFrame = false,
                desktop = null,
            )
        }
    }

    fun updateScreenConfig(cfg: ScreenConfig) {
        _screen.update { it.copy(config = cfg) }
        if (_screen.value.viewing) {
            viewModelScope.launch {
                val res = client.sendCommand("screen.config", cfg.toArgs())
                if (!res.ok) toast(res.error ?: "화면 설정을 바꾸지 못했습니다.")
            }
        }
    }

    fun setTouchMode(mode: TouchMode) {
        _screen.update { it.copy(mode = mode) }
    }

    /** Relative cursor move from touchpad drag; accumulated + throttled to ~60 Hz. */
    fun screenMoveRel(dx: Float, dy: Float) {
        relAccX += dx
        relAccY += dy
        val now = SystemClock.elapsedRealtime()
        if (now - lastRelSent < 16L) return
        val ix = relAccX.roundToInt()
        val iy = relAccY.roundToInt()
        if (ix == 0 && iy == 0) return
        relAccX -= ix
        relAccY -= iy
        lastRelSent = now
        fire("mouse.move", JSONObject().put("dx", ix.coerceIn(-4000, 4000)).put("dy", iy.coerceIn(-4000, 4000)))
    }

    fun screenClick(button: String = "left", double: Boolean = false) {
        val args = JSONObject().put("button", button)
        if (double) args.put("double", true)
        fire("mouse.click", args)
    }

    fun screenClickAt(nx: Float, ny: Float) {
        val s = _screen.value
        // Convert the frame-normalized tap into virtual-desktop normalized coordinates
        // using the captured monitor's origin/size (multi-monitor direct touch).
        val (vx, vy) = ScreenTouch.toVirtualDesktop(
            nx = nx,
            ny = ny,
            originX = s.originX,
            originY = s.originY,
            monitorWidth = s.monitorWidth,
            monitorHeight = s.monitorHeight,
            desktop = s.desktop,
            legacy = s.legacyFrame,
        )
        viewModelScope.launch {
            val move = client.sendCommand("mouse.move", JSONObject().put("x", vx).put("y", vy))
            if (!move.ok) {
                toast(move.error ?: "마우스 이동 실패")
                return@launch
            }
            val click = client.sendCommand("mouse.click", JSONObject().put("button", "left"))
            if (!click.ok) toast(click.error ?: "클릭 실패")
        }
    }

    fun screenMouseDown(button: String = "left") = fire("mouse.down", JSONObject().put("button", button))
    fun screenMouseUp(button: String = "left") = fire("mouse.up", JSONObject().put("button", button))
    fun screenScroll(dy: Int, dx: Int = 0) {
        if (dy == 0 && dx == 0) return
        fire("mouse.scroll", JSONObject().put("dy", dy.coerceIn(-30, 30)).put("dx", dx.coerceIn(-30, 30)))
    }
    fun screenKeyType(text: String) {
        if (text.isEmpty()) return
        fire("key.type", JSONObject().put("text", text))
    }
    fun screenKeyPress(combo: String) = fire("key.press", JSONObject().put("combo", combo))

    private fun fire(cmd: String, args: JSONObject) {
        viewModelScope.launch {
            val res = client.sendCommand(cmd, args)
            if (!res.ok) toast(res.error ?: "입력 전송 실패")
        }
    }

    // ------------------------------------------------------------ on-device AI status
    fun refreshAiStatus() {
        viewModelScope.launch {
            val status = ai.checkStatus()
            val modelName = if (status == AiStatus.Available) ai.baseModelName() else null
            _ui.update { it.copy(aiStatus = status, aiModelName = modelName ?: it.aiModelName) }
            if (status == AiStatus.Available) {
                ai.warmup()
            }
            // Once the model becomes available, upgrade chips from local fallback to AI-generated.
            if (status == AiStatus.Available && _ui.value.suggestions.isNotEmpty()) {
                lastSuggestionAt = 0L
                scheduleSuggestions("manual", force = true)
            }
        }
    }

    fun downloadAiModel() {
        if (_ui.value.aiStatus != AiStatus.Downloadable) return
        _ui.update { it.copy(aiDownloadProgress = 0f, aiStatus = AiStatus.Downloading, aiError = null) }
        viewModelScope.launch {
            var totalBytes = 0L
            ai.download().collect { status ->
                when (status) {
                    is DownloadStatus.DownloadStarted -> totalBytes = status.bytesToDownload
                    is DownloadStatus.DownloadProgress -> {
                        val downloaded = status.totalBytesDownloaded
                        val progress = if (totalBytes > 0) (downloaded.toFloat() / totalBytes).coerceIn(0f, 1f) else null
                        _ui.update { it.copy(aiDownloadProgress = progress) }
                    }
                    DownloadStatus.DownloadCompleted -> {
                        _ui.update { it.copy(aiDownloadProgress = null, aiStatus = AiStatus.Available) }
                        refreshAiStatus()
                    }
                    is DownloadStatus.DownloadFailed -> {
                        _ui.update {
                            it.copy(
                                aiDownloadProgress = null,
                                aiStatus = AiStatus.Downloadable,
                                aiError = "모델 다운로드 실패: ${status.e.message ?: "알 수 없는 오류"}",
                            )
                        }
                    }
                }
            }
        }
    }

    fun onAiInputChange(value: String) {
        _ui.update { it.copy(aiInput = value) }
    }

    fun setAutonomy(mode: AutonomyMode) {
        prefs.edit().putString("autonomy", mode.key).apply()
        _ui.update { it.copy(autonomy = mode) }
    }

    /** Called when the AI tab becomes visible (or hidden) — used for chip refresh gating. */
    fun onAiTabVisible(visible: Boolean) {
        aiTabVisible = visible
        if (visible) {
            refreshNotificationState()
            if (_ui.value.suggestions.isEmpty()) {
                scheduleSuggestions("tab_enter", force = true)
            } else {
                scheduleSuggestions("tab_enter", force = false)
            }
        }
    }

    // ------------------------------------------------------------ conversations
    fun newConversation() {
        if (_ui.value.aiBusy) stopAi()
        _ui.update { it.copy(activeConversationId = null, pendingAction = null, aiRunningSteps = emptyList(), aiError = null) }
        scheduleSuggestions("manual", force = true)
    }

    fun selectConversation(id: String) {
        if (_ui.value.aiBusy) stopAi()
        _ui.update { it.copy(activeConversationId = id, pendingAction = null, aiRunningSteps = emptyList(), aiError = null) }
        scheduleSuggestions("manual", force = false)
    }

    fun deleteConversation(id: String) {
        if (_ui.value.aiBusy && _ui.value.activeConversationId == id) stopAi()
        _ui.update { s ->
            s.copy(
                conversations = s.conversations.filterNot { it.id == id },
                activeConversationId = if (s.activeConversationId == id) null else s.activeConversationId,
            )
        }
        saveConversations()
    }

    private fun activeConversation(): Conversation? {
        val id = _ui.value.activeConversationId ?: return null
        return _ui.value.conversations.firstOrNull { it.id == id }
    }

    private fun nextTurnId(): Long = System.currentTimeMillis() * 10 + (turnSeq++ % 10)

    private fun appendTurn(convId: String, turn: ChatTurn) {
        _ui.update { s ->
            val updated = s.conversations.map { c ->
                if (c.id == convId) c.copy(turns = c.turns + turn, updatedAt = System.currentTimeMillis())
                else c
            }.sortedByDescending { it.updatedAt }
            s.copy(conversations = updated)
        }
    }

    private fun saveConversations() {
        val list = _ui.value.conversations
        viewModelScope.launch(Dispatchers.IO) { convStore.save(list) }
    }

    /** Recent conversation context for the prompt (last 6 turns, truncated). */
    private fun conversationContext(convId: String, excludeLastUserText: String? = null): String {
        val conv = _ui.value.conversations.firstOrNull { it.id == convId } ?: return ""
        val turns = conv.turns.toMutableList()
        // The current user request was already appended as the last turn — drop it.
        if (excludeLastUserText != null && turns.isNotEmpty() && turns.last().role == "user" && turns.last().text == excludeLastUserText) {
            turns.removeAt(turns.size - 1)
        }
        return turns.takeLast(6).joinToString("\n") { t ->
            val who = if (t.role == "user") "사용자" else "AI"
            "[$who] ${t.text.replace(Regex("\\s+"), " ").take(300)}"
        }
    }

    // ------------------------------------------------------------ AI agent loop
    fun askAi(text: String) {
        val q = text.trim()
        if (q.isEmpty()) return
        if (_ui.value.aiBusy) {
            toast("AI가 아직 작업 중입니다. '중지'를 누르거나 끝날 때까지 기다려 주세요.")
            return
        }
        val s = _ui.value
        _ui.update { it.copy(aiInput = "", aiError = null) }

        var convId = s.activeConversationId
        if (convId == null || s.conversations.none { it.id == convId }) {
            val now = System.currentTimeMillis()
            val conv = Conversation(
                id = ConversationStore.newId(),
                title = ConversationStore.titleFromQuestion(q),
                titleGenerated = false,
                createdAt = now,
                updatedAt = now,
                turns = emptyList(),
            )
            convId = conv.id
            _ui.update { it.copy(conversations = listOf(conv) + it.conversations, activeConversationId = conv.id) }
        }
        appendTurn(convId, ChatTurn(id = nextTurnId(), role = "user", text = q, ts = System.currentTimeMillis()))

        // 1) Unmistakable Korean PC commands / status / notification summaries are routed
        //    deterministically, so they work even when Gemini Nano fails or is offline.
        val local = LocalIntentRouter.route(
            request = q,
            telemetry = s.telemetry,
            scheduled = s.scheduled,
            nowMillis = System.currentTimeMillis(),
            knownApps = NotificationStore.knownApps(),
        )
        when {
            local != null -> startAgentRun(convId, q, local)
            s.aiStatus is AiStatus.Available -> startAgentRun(convId, q, null)
            s.aiStatus is AiStatus.Downloadable -> appendAssistantSimple(convId, "Gemini Nano 모델이 아직 다운로드되지 않았어요. 위의 '모델 다운로드'를 먼저 눌러 주세요.\n(볼륨·재생·전원·PC 상태 요약·알림 정리는 모델 없이도 돼요.)")
            s.aiStatus is AiStatus.Downloading -> appendAssistantSimple(convId, "Gemini Nano 모델을 다운로드하는 중이에요. 완료되면 다시 물어봐 주세요.")
            else -> handleOfflineReply(convId, q)
        }
    }

    private fun appendAssistantSimple(convId: String, text: String) {
        appendTurn(convId, ChatTurn(id = nextTurnId(), role = "assistant", text = text))
        saveConversations()
    }

    /** Reply without Gemini Nano when the local router has no answer. */
    private fun handleOfflineReply(convId: String, q: String) {
        val reply = "온디바이스 Gemini Nano(또는 다운로드된 모델)가 필요해요. 일반 대화는 모델이 준비되면 가능하고, 볼륨·재생·전원·PC 상태 요약·알림 정리는 지금도 돼요.\n${localStatusSummary(_ui.value.telemetry)}"
        appendTurn(convId, ChatTurn(id = nextTurnId(), role = "assistant", text = reply))
        saveConversations()
        val conv = _ui.value.conversations.firstOrNull { it.id == convId }
        if (conv != null && !conv.titleGenerated) markTitleGenerated(convId, ConversationStore.titleFromQuestion(q))
        scheduleSuggestions("run_complete", force = false)
    }

    private data class RunResult(val reply: String, val diagnostics: String? = null)

    private class LocalReplyException(message: String) : RuntimeException(message)

    private fun startAgentRun(convId: String, request: String, localIntent: LocalIntent?) {
        aiJob = viewModelScope.launch {
            _ui.update { it.copy(aiBusy = true, aiError = null, aiRunningSteps = emptyList(), pendingAction = null) }
            val liveSteps = ArrayList<StepLog>()
            var finalReply: String? = null
            var diagnostics: String? = null
            var cancelled = false
            try {
                val result = if (localIntent != null) {
                    runLocalIntent(localIntent, request, liveSteps)
                } else {
                    runModelAgent(convId, request, liveSteps)
                }
                finalReply = result.reply
                diagnostics = result.diagnostics
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } finally {
                withContext(NonCancellable) {
                    if (cancelled) {
                        for (i in liveSteps.indices) {
                            if (liveSteps[i].status == "running" || liveSteps[i].status == "awaiting") {
                                liveSteps[i] = liveSteps[i].copy(status = "cancelled", output = "중지됨")
                            }
                        }
                        if (finalReply == null) finalReply = "작업을 중지했어요."
                    }
                    val replyText = finalReply ?: "완료했습니다."
                    appendTurn(
                        convId,
                        ChatTurn(
                            id = nextTurnId(),
                            role = "assistant",
                            text = replyText,
                            steps = liveSteps.toList(),
                            diagnostics = diagnostics?.takeIf { it.isNotBlank() }?.take(ConversationStore.MAX_DIAGNOSTICS),
                        )
                    )
                    lastRunSummary = buildString {
                        append("요청: ${request.take(80)} → ")
                        append(
                            when {
                                liveSteps.isNotEmpty() -> liveSteps.joinToString(", ") { "${it.label}(${it.status})" }
                                localIntent != null -> "로컬 처리(${localIntent.matchedBy})"
                                else -> "도구 없음(일반 대화)"
                            }
                        )
                    }
                    _ui.update { it.copy(aiBusy = false, aiRunningSteps = emptyList(), pendingAction = null) }
                    saveConversations()
                    val conv = _ui.value.conversations.firstOrNull { it.id == convId }
                    if (conv != null && !conv.titleGenerated) {
                        launchTitleGeneration(convId, request, replyText)
                    }
                    scheduleSuggestions("run_complete", force = false)
                    aiJob = null
                }
            }
        }
    }

    // ------------------------------------------------------------ deterministic local routing

    private suspend fun runLocalIntent(local: LocalIntent, request: String, liveSteps: ArrayList<StepLog>): RunResult {
        if (local.matchedBy == "notification") {
            return runLocalNotification(local, liveSteps)
        }
        if (local.actions.isEmpty()) return RunResult(local.reply)
        var last: ToolOutcome? = null
        try {
            for (action in local.actions) {
                last = runActionWithUi(action, request, liveSteps) ?: return RunResult("요청을 취소했어요.")
            }
        } catch (e: LocalReplyException) {
            return RunResult(e.message ?: "실행할 동작을 확인하지 못했어요.")
        }
        val labels = liveSteps.joinToString(" · ") { it.label }
        val ok = last?.ok ?: true
        return if (ok) {
            RunResult("$labels 완료했어요.")
        } else {
            RunResult("$labels 실패: ${last?.display ?: "알 수 없는 오류"}", "로컬 명령 라우터(${local.matchedBy}) 실행 실패")
        }
    }

    private suspend fun runLocalNotification(local: LocalIntent, liveSteps: ArrayList<StepLog>): RunResult {
        val appQuery = local.notificationApp
        val packages = NotificationFilter.resolve(appQuery, NotificationStore.knownApps())
        if (packages != null && packages.isEmpty()) {
            return RunResult("${appQuery ?: "해당 앱"}의 알림을 찾지 못했어요. 알림 접근 권한이 켜져 있는지, 해당 앱 알림이 최근에 왔는지 확인해 주세요.")
        }
        val limit = 25
        val items = NotificationStore.recent(packages, limit)
        if (items.isEmpty()) {
            val label = if (appQuery.isNullOrBlank()) "" else "$appQuery "
            return RunResult("${label}최근 알림이 없어요.")
        }
        val list = NotificationFilter.formatList(items, limit)
        val head = if (appQuery.isNullOrBlank()) "최근 알림 ${items.size}건" else "$appQuery 알림 ${items.size}건"
        if (!local.notificationSummarize) {
            return RunResult("$head\n$list")
        }
        val idx = liveSteps.size + 1
        liveSteps.add(StepLog(idx, "${appQuery ?: "최근"} 알림 ${items.size}건 요약", "notifications.summarize", "running"))
        pushSteps(liveSteps)
        if (_ui.value.aiStatus !is AiStatus.Available) {
            liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "ok", output = "로컬 목록으로 표시 (모델 없음)")
            pushSteps(liveSteps)
            return RunResult("$head\n$list")
        }
        // Short dedicated prompt — the same tiny shape that works reliably for title summaries.
        val gen = ai.generateDetailed(AiPlanner.buildNotificationSummaryPrompt(list))
        val output = gen.getOrNull()
        val summary = output?.text?.trim()
        return if (!summary.isNullOrBlank()) {
            liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "ok", output = summary.take(200))
            pushSteps(liveSteps)
            RunResult(summary)
        } else {
            val err = gen.exceptionOrNull()?.message ?: "빈 응답"
            liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "error", output = "요약 실패 — 원본 목록 표시")
            pushSteps(liveSteps)
            val diag = buildString {
                append("알림 요약 모델 오류: ").append(err)
                output?.let { append("\n(").append(it.metaLine()).append(")") }
                append("\n원본 응답:\n").append(output?.text ?: "(없음)")
            }
            RunResult("$head\n$list", diag)
        }
    }

    /** Delay safety + step card + confirmation + execution for one action. Returns null when the user rejected it. */
    private suspend fun runActionWithUi(action: PlannedAction, request: String, liveSteps: ArrayList<StepLog>): ToolOutcome? {
        val decision = AiPlanner.applyDelaySafetyToAction(action, request)
        if (decision.clarification != null || decision.action == null) {
            throw LocalReplyException(decision.clarification ?: "실행할 동작을 확인하지 못했어요.")
        }
        val act = decision.action
        val idx = liveSteps.size + 1
        val delayNote = if (act.isPowerCommand() && (act.delaySec ?: 0L) > 0L) " · ${DelayParser.formatDuration(act.delaySec ?: 0L)} 뒤" else ""
        liveSteps.add(StepLog(idx, act.label + delayNote, act.argsSummary(), "running"))
        pushSteps(liveSteps)

        if (AiPlanner.requiresConfirmation(act, _ui.value.autonomy)) {
            liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "awaiting")
            pushSteps(liveSteps)
            _ui.update { it.copy(pendingAction = act) }
            val approved = awaitConfirmation()
            _ui.update { it.copy(pendingAction = null) }
            if (!approved) {
                liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "cancelled", output = "사용자가 취소함")
                pushSteps(liveSteps)
                return null
            }
            liveSteps[idx - 1] = liveSteps[idx - 1].copy(status = "running")
            pushSteps(liveSteps)
        }

        val outcome = executeAction(act)
        liveSteps[idx - 1] = liveSteps[idx - 1].copy(
            status = if (outcome.ok) "ok" else "error",
            output = outcome.display.take(300),
        )
        pushSteps(liveSteps)
        return outcome
    }

    // ------------------------------------------------------------ on-device model agent

    private suspend fun runModelAgent(convId: String, request: String, liveSteps: ArrayList<StepLog>): RunResult {
        val history = ArrayList<StepExchange>()
        var lastActionResult = ""
        var parseErrors = 0
        var lastRaw = ""
        val maxSteps = 6
        for (stepNo in 1..maxSteps) {
            if (!currentCoroutineContext().isActive) break
            val s = _ui.value
            val prompt = buildBudgetedStepPrompt(
                userRequest = request,
                history = history,
                telemetry = s.telemetry,
                scheduled = s.scheduled,
                nowMillis = System.currentTimeMillis(),
                autonomy = s.autonomy,
                conversationContext = conversationContext(convId, excludeLastUserText = request),
            )
            val gen = ai.generateDetailed(prompt)
            if (gen.isFailure) {
                val reason = gen.exceptionOrNull()?.message ?: "알 수 없는 오류"
                val diag = "모델 호출 실패: $reason"
                return if (history.isEmpty()) {
                    val fallback = localFallbackReply(request, s.telemetry)
                    if (fallback != null) RunResult(fallback, "$diag\n로컬 대체 응답 사용")
                    else RunResult("Gemini Nano 응답에 실패했어요: $reason", diag)
                } else {
                    RunResult("도구 실행까지만 완료했어요.\n$lastActionResult", diag)
                }
            }
            val output = gen.getOrThrow()
            val raw = output.text
            lastRaw = raw
            val step = AiPlanner.parseStepResponse(raw, request)
            if (step.error != null) {
                parseErrors++
                if (parseErrors >= 2) {
                    val fallback = localFallbackReply(request, s.telemetry)
                    val diag = "파싱 오류: ${step.error}\n(${output.metaLine()})\n원본 응답:\n$raw"
                    return RunResult(
                        fallback ?: "AI 응답을 해석하지 못했어요. 아래 '원본 응답 보기'를 확인해 주세요.",
                        diag,
                    )
                }
                history.add(StepExchange("(형식 오류)", "${step.error}. 올바른 JSON 도구 호출 또는 최종 답변 하나만 출력하라."))
                continue
            }
            if (step.final || step.action == null) {
                val text = step.reply.trim()
                if (text.isNotEmpty()) return RunResult(text)
                val fallback = localFallbackReply(request, s.telemetry)
                if (fallback != null) {
                    return RunResult(fallback, "모델 응답이 비어 있어 로컬 대체 응답을 사용했습니다.\n(${output.metaLine()})\n원본 응답:\n$raw")
                }
                return RunResult("응답이 비어 있어요. 다시 물어봐 줄래요?", "모델 빈 응답 (${output.metaLine()})\n원본 응답:\n$raw")
            }
            val outcome = try {
                runActionWithUi(step.action, request, liveSteps)
            } catch (e: LocalReplyException) {
                return RunResult(e.message ?: "실행할 동작을 확인하지 못했어요.")
            } ?: return RunResult("요청을 취소했어요.")
            history.add(StepExchange(toolLine(step.action), outcome.forModel.take(1600)))
            lastActionResult = outcome.display
        }
        return if (lastActionResult.isNotBlank()) {
            RunResult(
                "최대 ${6}단계까지 진행했어요. 마지막 결과:\n$lastActionResult",
                lastRaw.takeIf { it.isNotBlank() }?.let { "모델 원본 응답(마지막 단계):\n$it" },
            )
        } else {
            val fallback = localFallbackReply(request, _ui.value.telemetry)
            RunResult(
                fallback ?: "요청을 처리하지 못했어요. 다르게 말해 줄까요?",
                lastRaw.takeIf { it.isNotBlank() }?.let { "모델 원본 응답(마지막 단계):\n$it" },
            )
        }
    }

    /** Safety net when the model fails on a request the deterministic router can at least partially answer. */
    private fun localFallbackReply(request: String, telemetry: Telemetry?): String? {
        val local = LocalIntentRouter.route(
            request = request,
            telemetry = telemetry,
            scheduled = _ui.value.scheduled,
            nowMillis = System.currentTimeMillis(),
            knownApps = NotificationStore.knownApps(),
        ) ?: return null
        return when {
            local.reply.isNotBlank() -> local.reply
            local.matchedBy == "notification" -> localNotificationReply(local.notificationApp)
            else -> null
        }
    }

    private fun localNotificationReply(appQuery: String?): String {
        val packages = NotificationFilter.resolve(appQuery, NotificationStore.knownApps())
        if (packages != null && packages.isEmpty()) {
            return "${appQuery ?: "해당 앱"}의 알림을 찾지 못했어요. 알림 접근 권한이 켜져 있는지, 해당 앱 알림이 최근에 왔는지 확인해 주세요."
        }
        val items = NotificationStore.recent(packages, 20)
        if (items.isEmpty()) {
            val label = if (appQuery.isNullOrBlank()) "" else "$appQuery "
            return "${label}최근 알림이 없어요."
        }
        val head = if (appQuery.isNullOrBlank()) "최근 알림 ${items.size}건" else "$appQuery 알림 ${items.size}건"
        return "$head\n${NotificationFilter.formatList(items, 20)}"
    }

    /**
     * Fits the agent prompt inside AICore's token budget (`getTokenLimit()`, typically
     * ~4,000 tokens including output). Short prompts skip the token-count round trip.
     */
    private suspend fun buildBudgetedStepPrompt(
        userRequest: String,
        history: List<StepExchange>,
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        nowMillis: Long,
        autonomy: AutonomyMode,
        conversationContext: String,
    ): String {
        fun prompt(compact: Boolean) = AiPlanner.buildStepPrompt(
            userRequest = userRequest,
            history = history,
            telemetry = telemetry,
            scheduled = scheduled,
            nowMillis = nowMillis,
            autonomy = autonomy,
            conversationContext = conversationContext,
            compact = compact,
        )
        var text = prompt(false)
        if (text.length <= SAFE_PROMPT_CHARS) return text
        if (!tokenLimitLoaded) {
            tokenLimitLoaded = true
            tokenLimitValue = ai.tokenLimit()
        }
        val limit = tokenLimitValue ?: return text
        val reserve = 512
        val tokens = ai.countTokens(text)
        if (tokens != null && tokens + reserve <= limit) return text
        text = prompt(true)
        val compactTokens = ai.countTokens(text)
        if (compactTokens != null && compactTokens + reserve > limit) {
            // Hard squeeze: drop conversation/history/examples and trim the request.
            text = AiPlanner.buildStepPrompt(
                userRequest = userRequest.take(300),
                history = emptyList(),
                telemetry = telemetry,
                scheduled = emptyList(),
                nowMillis = nowMillis,
                autonomy = autonomy,
                conversationContext = "",
                compact = true,
            )
        }
        return text
    }

    private fun pushSteps(steps: List<StepLog>) {
        _ui.update { it.copy(aiRunningSteps = steps.toList()) }
    }

    private suspend fun awaitConfirmation(): Boolean {
        val d = CompletableDeferred<Boolean>()
        pendingDecision = d
        return try {
            d.await()
        } finally {
            if (pendingDecision === d) pendingDecision = null
        }
    }

    /** User pressed "실행" on the confirmation card. */
    fun confirmPendingAiAction() {
        pendingDecision?.complete(true)
    }

    /** User pressed "취소" on the confirmation card. */
    fun rejectPendingAiAction() {
        pendingDecision?.complete(false)
    }

    /** Stop button: abort the running agent loop (and reject any pending confirmation). */
    fun stopAi() {
        pendingDecision?.complete(false)
        pendingDecision = null
        aiJob?.cancel()
    }

    private fun toolLine(action: PlannedAction): String =
        action.cmd + "(" + action.argsSummary(200) + ")"

    private suspend fun executeAction(action: PlannedAction): ToolOutcome {
        if (AiPlanner.isLocalTool(action.cmd)) return executeLocalTool(action)
        val args = JSONObject(action.args.toString())
        if (action.isPowerCommand() && action.cmd != "power.lock" && action.cmd != "power.cancel" && action.cmd != "power.status") {
            args.put("confirm", true)
        }
        val timeout = when (action.cmd) {
            "shell.exec" -> 135_000L
            "update.apply", "update.check" -> 180_000L
            "screen.capture" -> 15_000L
            "proc.list", "proc.kill", "fs.write", "fs.edit", "fs.delete", "app.launch" -> 20_000L
            "mouse.move", "mouse.click", "mouse.down", "mouse.up", "mouse.scroll", "key.type", "key.press" -> 8000L
            else -> 10_000L
        }
        val res = client.sendCommand(action.cmd, args, timeout)
        return if (res.ok) {
            applyVolume(res)
            val data = res.data
            ToolOutcome(true, summarizeResult(action.cmd, data), modelView(action.cmd, data))
        } else {
            val msg = res.error ?: "명령 실패"
            ToolOutcome(false, msg, "실패 (${res.code ?: "error"}): $msg")
        }
    }

    private fun executeLocalTool(action: PlannedAction): ToolOutcome {
        val appQuery = action.args.optString("app", "").trim().ifEmpty { null }.orEmpty().ifBlank { null }
        val packages = NotificationFilter.resolve(appQuery, NotificationStore.knownApps())
        if (packages != null && packages.isEmpty()) {
            val msg = "${appQuery} 앱의 알림을 찾지 못했어요. 알림 접근 권한이 켜져 있는지 확인해 주세요."
            return ToolOutcome(false, msg, msg)
        }
        val limit = if (action.cmd == "notifications.summarize") 25 else action.args.optInt("limit", 20).coerceIn(1, 100)
        val items = NotificationStore.recent(packages, limit)
        if (items.isEmpty()) {
            val label = if (appQuery == null) "" else "$appQuery "
            val msg = "${label}최근 알림이 없어요."
            return ToolOutcome(true, "0건", "알림 없음: $msg")
        }
        val list = NotificationFilter.formatList(items, limit)
        return if (action.cmd == "notifications.summarize") {
            ToolOutcome(
                true,
                "${items.size}건 요약 준비",
                "아래 최근 알림(${items.size}건)을 핵심만 한국어로 깔끔하게 요약해 최종 답변을 작성하라. 중요한 것 위주로 3~6줄, 광고·잡음은 생략.\n$list",
            )
        } else {
            ToolOutcome(true, "${items.size}건", "최근 알림 ${items.size}건 (최신순):\n$list")
        }
    }

    private fun summarizeResult(cmd: String, data: JSONObject?): String {
        if (data == null) return "완료"
        return when (cmd) {
            "shell.exec" -> {
                val code = data.opt("exit_code")?.toString() ?: "?"
                val outLines = data.optString("stdout", "").lines().size
                val timedOut = data.optBoolean("timed_out", false)
                "exit $code · 출력 ${outLines}줄" + (if (timedOut) " · 시간 초과" else "")
            }
            "fs.read" -> "총 ${data.optInt("total_lines", 0)}줄 중 ${data.optInt("start_line", 0)}~${data.optInt("end_line", 0)}줄"
            "fs.list" -> "${data.optInt("count", 0)}개 항목"
            "proc.list" -> "${data.optInt("count", 0)}개 프로세스"
            "fs.write" -> fmtWriteSummary(data.optString("path"), data.optInt("bytes", 0), data.optString("message"))
            "fs.edit" -> "${data.optInt("replacements", 0)}곳 수정"
            "volume.set", "volume.step", "volume.mute", "volume.mute_toggle" -> {
                val level = data.optInt("level", -1)
                if (level >= 0) "볼륨 $level%" + (if (data.optBoolean("muted", false)) " (음소거)" else "") else "완료"
            }
            "media.play_pause", "media.prev", "media.next" -> "완료"
            "screen.capture" -> "${data.optInt("width", 0)}×${data.optInt("height", 0)} JPEG ${data.optInt("bytes", 0)} bytes"
            "update.check" -> if (data.optBoolean("available", false)) "새 버전 v${data.optString("latest")}" else "최신 버전"
            else -> data.toString().take(160)
        }
    }

    private fun modelView(cmd: String, data: JSONObject?): String {
        if (data == null) return "완료 (데이터 없음)"
        return when (cmd) {
            "shell.exec" -> buildString {
                append("exit_code=${data.opt("exit_code")}").append(", timed_out=${data.optBoolean("timed_out", false)}")
                append(", duration_ms=${data.optLong("duration_ms", 0)}\nstdout:\n")
                append(data.optString("stdout", "").take(3000))
                val err = data.optString("stderr", "")
                if (err.isNotBlank()) append("\nstderr:\n").append(err.take(1500))
                if (data.optBoolean("truncated", false)) append("\n(출력이 잘렸습니다)")
            }
            "fs.read" -> "${data.optString("path")} (${data.optInt("start_line")}-${data.optInt("end_line")} / 총 ${data.optInt("total_lines")}줄, truncated=${data.optBoolean("truncated", false)})\n${data.optString("content", "").take(4000)}"
            "fs.list" -> buildString {
                append("${data.optString("path")} — ${data.optInt("count", 0)}개 항목\n")
                val arr = data.optJSONArray("entries")
                if (arr != null) {
                    for (i in 0 until minOf(arr.length(), 60)) {
                        val e = arr.optJSONObject(i) ?: continue
                        append(if (e.optBoolean("is_dir", false)) "D " else "F ").append(e.optString("name"))
                        if (!e.optBoolean("is_dir", false)) append(" (").append(e.optLong("size", 0)).append(" bytes)")
                        append('\n')
                    }
                }
            }
            "proc.list" -> buildString {
                append("${data.optInt("count", 0)}개 (메모리 순)\n")
                val arr = data.optJSONArray("processes")
                if (arr != null) {
                    for (i in 0 until minOf(arr.length(), 30)) {
                        val p = arr.optJSONObject(i) ?: continue
                        append("pid=${p.optInt("pid")} ${p.optString("name")} cpu=${p.optDouble("cpu", 0.0)}% mem=${p.optDouble("mem_mb", 0.0)}MB\n")
                    }
                }
            }
            "fs.write" -> buildString {
                append("path=").append(data.optString("path"))
                append(" (").append(data.optInt("size", data.optInt("bytes", 0))).append(" bytes, verified=")
                append(data.optBoolean("verified", false)).append(")")
                val m = data.optString("message")
                if (m.isNotBlank()) append(" — ").append(m)
            }
            "screen.capture" -> "화면 캡처 ${data.optInt("width")}×${data.optInt("height")} JPEG ${data.optInt("bytes")} bytes — 이미지 자체는 텍스트 모델이 볼 수 없습니다."
            else -> data.toString().take(2000)
        }
    }

    // ------------------------------------------------------------ conversation titles
    private fun markTitleGenerated(convId: String, title: String) {
        _ui.update { s ->
            s.copy(conversations = s.conversations.map { c ->
                if (c.id == convId) c.copy(title = title, titleGenerated = true) else c
            })
        }
        saveConversations()
    }

    private fun launchTitleGeneration(convId: String, firstQuestion: String, firstReply: String) {
        if (_ui.value.aiStatus != AiStatus.Available) {
            markTitleGenerated(convId, ConversationStore.titleFromQuestion(firstQuestion))
            return
        }
        viewModelScope.launch {
            val prompt = """
                다음 대화의 제목을 한국어 16자 이내 한 줄로 만들어라.
                따옴표, 마침표, 설명, 이모지 없이 제목만 출력하라.

                [사용자] ${firstQuestion.take(300)}
                [AI] ${firstReply.take(300)}
            """.trimIndent()
            val raw = ai.generate(prompt).getOrNull().orEmpty()
            val title = ConversationStore.sanitizeTitle(raw, firstQuestion)
            markTitleGenerated(convId, title)
        }
    }

    // ------------------------------------------------------------ dynamic suggestion chips
    fun refreshSuggestions() {
        lastSuggestionAt = 0L
        scheduleSuggestions("manual", force = true)
    }

    private fun scheduleSuggestions(reason: String, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val cooldown = when (reason) {
            "manual" -> 2_000L
            "run_complete", "tab_enter" -> 15_000L
            "telemetry" -> 90_000L
            else -> 30_000L
        }
        if (!force && now - lastSuggestionAt < cooldown) return
        if (_ui.value.aiBusy) return
        lastSuggestionAt = now
        suggestionJob?.cancel()
        suggestionJob = viewModelScope.launch {
            _ui.update { it.copy(suggestionsLoading = true) }
            val s = _ui.value
            val nowMillis = System.currentTimeMillis()
            val local = AiPlanner.localSuggestions(s.telemetry, s.scheduled, nowMillis, s.notificationCount)
            val finalList = if (s.aiStatus == AiStatus.Available) {
                val prompt = AiPlanner.buildSuggestionsPrompt(
                    telemetry = s.telemetry,
                    scheduled = s.scheduled,
                    lastSummary = lastRunSummary,
                    nowMillis = nowMillis,
                    notificationCount = s.notificationCount,
                )
                val generated = ai.generate(prompt).getOrNull()?.let { AiPlanner.parseSuggestions(it) } ?: emptyList()
                if (generated.isEmpty()) local else (generated + local.filter { it !in generated }).take(4)
            } else {
                local
            }
            _ui.update { it.copy(suggestions = finalList, suggestionsLoading = false) }
        }
    }

    // ------------------------------------------------------------ notifications (local)
    fun refreshNotificationState() {
        val app = getApplication<Application>()
        _ui.update {
            it.copy(
                notificationsGranted = NotificationAccess.isEnabled(app),
                notificationsConnected = RemoteNotificationListener.isConnected(),
                notificationCount = NotificationStore.count(),
            )
        }
    }

    fun openNotificationSettings() {
        NotificationAccess.openSettings(getApplication())
    }

    fun clearNotifications() {
        NotificationStore.clear()
        refreshNotificationState()
        toast("알림 기록을 지웠습니다.")
    }

    // ------------------------------------------------------------ auto update
    fun onUpdateRepoChange(value: String) {
        _ui.update { it.copy(update = it.update.copy(repo = value)) }
    }

    fun saveUpdateRepo() {
        val repo = _ui.value.update.repo.trim()
        if (!UpdateManager.isValidRepo(repo)) {
            toast("저장소는 owner/repo 형식이어야 합니다.")
            return
        }
        prefs.edit().putString("update_repo", repo).apply()
        if (_ui.value.authenticated) {
            launchCommand("settings.set", JSONObject().put("key", "update_repo").put("value", repo)) {
                toast("업데이트 저장소를 저장했습니다.")
            }
        } else {
            toast("업데이트 저장소를 저장했습니다.")
        }
    }

    fun checkUpdate(manual: Boolean = true, startup: Boolean = false) {
        val repo = _ui.value.update.repo.trim()
        if (!UpdateManager.isValidRepo(repo)) {
            if (manual) {
                toast("저장소는 owner/repo 형식이어야 합니다.")
                _ui.update { it.copy(update = it.update.copy(error = "저장소 형식 오류 (owner/repo)")) }
            }
            return
        }
        if (_ui.value.update.checking) return
        _ui.update {
            it.copy(
                update = it.update.copy(
                    checking = true,
                    // Startup checks stay silent on failure/offline — never surface errors or toasts.
                    error = if (manual) null else it.update.error,
                    notice = if (manual) null else it.update.notice,
                )
            )
        }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.check(repo, BuildConfig.VERSION_NAME, UpdateManager.httpClient()) }
                    .getOrElse { Result.failure(it) }
            }
            res.fold(
                onSuccess = { info ->
                    _ui.update {
                        it.copy(
                            update = it.update.copy(
                                checking = false,
                                info = info,
                                error = null,
                                notice = if (info.available) "새 버전 v${info.latest} 이 있습니다." else "최신 버전입니다 (v${info.current}).",
                                autoPrompt = if (info.available) info else it.update.autoPrompt,
                            )
                        )
                    }
                    if (manual && info.available) toast("새 버전 v${info.latest} 이 있습니다.")
                },
                onFailure = { err ->
                    _ui.update {
                        it.copy(
                            update = it.update.copy(
                                checking = false,
                                error = if (manual) (err.message ?: "업데이트 확인 실패") else it.update.error,
                            )
                        )
                    }
                    if (manual) toast(err.message ?: "업데이트 확인 실패")
                },
            )
        }
    }

    /** Close the launch-time "새 버전" dialog ("나중에"). */
    fun dismissUpdatePrompt() {
        _ui.update { it.copy(update = it.update.copy(autoPrompt = null)) }
    }

    /** One-tap "지금 업데이트" from the launch-time dialog: download, verify SHA-256, open installer. */
    fun updateNowFromPrompt() {
        val prompt = _ui.value.update.autoPrompt
        if (prompt == null) return
        if (_ui.value.update.info == null) {
            _ui.update { it.copy(update = it.update.copy(info = prompt)) }
        }
        downloadAndInstallUpdate()
    }

    fun downloadAndInstallUpdate() {
        val app = getApplication<Application>()
        val upd = _ui.value.update
        val info = upd.info
        if (info == null || !info.available) {
            toast("먼저 '업데이트 확인'을 눌러 주세요.")
            return
        }
        val url = info.downloadUrl
        if (url.isNullOrBlank()) {
            toast("릴리스에 ${UpdateManager.APK_ASSET} 자산이 없습니다.")
            return
        }
        if (upd.downloading) return
        if (!UpdateManager.canInstallPackages(app)) {
            toast("'알 수 없는 앱 설치' 권한을 먼저 허용해 주세요.")
            UpdateManager.openInstallPermissionSettings(app)
            return
        }
        val dest = File(app.cacheDir, "updates/pc-iot-remote-${info.latest}.apk")
        _ui.update {
            it.copy(update = it.update.copy(downloading = true, progress = 0f, error = null, notice = null, installing = false))
        }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                UpdateManager.downloadAndVerify(
                    url = url,
                    dest = dest,
                    expectedSha = info.sha256,
                    client = UpdateManager.httpClient(),
                    onProgress = { p ->
                        _ui.update { it.copy(update = it.update.copy(progress = p)) }
                    },
                )
            }
            res.fold(
                onSuccess = { file ->
                    _ui.update {
                        it.copy(
                            update = it.update.copy(
                                downloading = false,
                                progress = 1f,
                                installing = true,
                                autoPrompt = null,
                                notice = if (info.sha256 != null) "SHA-256 검증 완료 — 설치 화면을 엽니다." else "다운로드 완료 — 설치 화면을 엽니다 (체크섬 없음).",
                            )
                        )
                    }
                    runCatching { UpdateManager.install(app, file) }.onFailure { e ->
                        _ui.update { it.copy(update = it.update.copy(installing = false, error = "설치 화면을 열지 못했습니다: ${e.message}")) }
                    }
                },
                onFailure = { err ->
                    _ui.update {
                        it.copy(update = it.update.copy(downloading = false, progress = null, error = err.message ?: "다운로드 실패"))
                    }
                    toast(err.message ?: "다운로드 실패")
                },
            )
        }
    }

    fun installPermissionGranted(): Boolean = UpdateManager.canInstallPackages(getApplication())

    fun openInstallPermissionSettings() {
        UpdateManager.openInstallPermissionSettings(getApplication())
    }

    override fun onCleared() {
        pendingDecision?.complete(false)
        aiJob?.cancel()
        client.disconnect()
        ai.close()
        super.onCleared()
    }
}

@Suppress("unused")
private fun fmtEpoch(unix: Double): String {
    val cal = java.util.Calendar.getInstance().apply { timeInMillis = (unix * 1000).toLong() }
    return String.format(Locale.US, "%02d:%02d:%02d", cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), cal.get(java.util.Calendar.SECOND))
}
