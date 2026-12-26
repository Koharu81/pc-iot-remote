@file:OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package live.koharu.pcremote.ui

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.ScreenUi
import live.koharu.pcremote.TouchMode
import live.koharu.pcremote.UiState
import live.koharu.pcremote.net.ScreenConfig
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

internal val KEY_BUTTONS = listOf(
    "Enter" to "Enter", "Backspace" to "⌫", "Tab" to "Tab", "Esc" to "Esc", "Win" to "Win",
    "Ctrl+C" to "Ctrl+C", "Ctrl+V" to "Ctrl+V", "Alt+Tab" to "Alt+Tab",
    "ArrowUp" to "↑", "ArrowDown" to "↓", "ArrowLeft" to "←", "ArrowRight" to "→",
)

@Composable
fun ScreenScreen(state: UiState, vm: PcRemoteViewModel, modifier: Modifier = Modifier, onOpenFullscreen: (() -> Unit)? = null) {
    val screen by vm.screen.collectAsStateWithLifecycle()
    val frame by vm.frame.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current

    // Screen capture only runs while this tab is visible (idle CPU ≈ 0 otherwise).
    LaunchedEffect(Unit) {
        if (state.authenticated && !screen.viewing && !screen.starting) vm.startScreen()
    }
    DisposableEffect(Unit) {
        onDispose { vm.stopScreen() }
    }

    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var keyText by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard(
            title = "원격 화면",
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (screen.viewing) {
                            "${screen.fps} fps" + if (screen.width > 0) " · ${screen.width}×${screen.height}" else ""
                        } else "– fps",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (screen.viewing && onOpenFullscreen != null) {
                        TextButton(
                            onClick = { onOpenFullscreen() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text("전체 화면", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            },
        ) {
            if (state.features.contains("screen").not() && state.authenticated) {
                Text(
                    text = "이 PC 서버는 화면 캡처를 지원하지 않습니다 (v2 Windows 서버가 필요합니다).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            ScreenToolbarRow(screen, vm)
            screen.error?.let { err ->
                Text(text = err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }

        val aspect = if (screen.width > 0 && screen.height > 0) {
            (screen.width.toFloat() / screen.height).coerceIn(0.5f, 3.6f)
        } else 16f / 9f

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(aspect)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.Black)
                .onSizeChanged { canvasSize = it }
                .clickable {
                    // Tapping the PC screen preview opens immersive fullscreen
                    // (gestures like click/drag/pinch work inside fullscreen).
                    if (screen.viewing) onOpenFullscreen?.invoke() else if (!screen.starting) vm.startScreen()
                },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val img = frame
                if (img != null) {
                    val fit = min(size.width / img.width, size.height / img.height)
                    val dw = img.width * fit * zoom
                    val dh = img.height * fit * zoom
                    val ox = (size.width - dw) / 2f + pan.x
                    val oy = (size.height - dh) / 2f + pan.y
                    drawImage(
                        image = img,
                        dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()),
                        dstSize = IntSize(dw.roundToInt().coerceAtLeast(1), dh.roundToInt().coerceAtLeast(1)),
                        filterQuality = FilterQuality.Low,
                    )
                }
            }
            if (!screen.viewing) {
                Text(
                    text = when {
                        screen.starting -> "화면 연결 중…"
                        screen.error != null -> screen.error ?: ""
                        else -> "탭하여 화면 보기 시작"
                    },
                    color = Color(0xFFB0B0B5),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                )
            } else if (onOpenFullscreen != null) {
                Surface(
                    color = Color(0x99000000),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp),
                ) {
                    Text(
                        text = "⛶ 탭하여 전체 화면",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            ModeChip(
                text = "터치패드",
                selected = screen.mode == TouchMode.TOUCHPAD,
                modifier = Modifier.weight(1f),
            ) { vm.setTouchMode(TouchMode.TOUCHPAD) }
            ModeChip(
                text = "직접 터치",
                selected = screen.mode == TouchMode.DIRECT,
                modifier = Modifier.weight(1f),
            ) { vm.setTouchMode(TouchMode.DIRECT) }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SoftButton(text = "왼쪽 클릭", enabled = screen.viewing, modifier = Modifier.weight(1f)) {
                vm.screenClick("left")
            }
            SoftButton(text = "오른쪽 클릭", enabled = screen.viewing, modifier = Modifier.weight(1f)) {
                vm.screenClick("right")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SoftButton(text = "−", enabled = zoom > 1f, modifier = Modifier.weight(1f)) {
                zoom = (zoom / 1.25f).coerceAtLeast(1f)
                if (zoom <= 1.01f) pan = Offset.Zero
            }
            SoftButton(text = "+", enabled = zoom < 6f, modifier = Modifier.weight(1f)) {
                zoom = (zoom * 1.25f).coerceAtMost(6f)
            }
            SoftButton(text = "1:1", enabled = zoom != 1f || pan != Offset.Zero, modifier = Modifier.weight(1f)) {
                zoom = 1f
                pan = Offset.Zero
            }
        }

        Text(
            text = (if (screen.mode == TouchMode.TOUCHPAD)
                "터치패드: 드래그=커서 이동 · 탭=왼쪽 클릭 · 두 손가락 탭=오른쪽 클릭 · 두 손가락 드래그=스크롤 · 길게 눌러 드래그=끌기"
            else
                "직접 터치: 화면의 원하는 위치를 탭하면 그 좌표로 이동해 클릭합니다 (선택한 모니터의 실제 위치 기준). 두 손가락으로 확대/이동, 한 손가락 드래그=화면 이동") +
                "\n위 화면을 탭하면 전체 화면으로 열립니다 (안드로이드 뒤로 가기로 닫기).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        SectionCard(title = "키보드") {
            val fieldColors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = Color.Transparent,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { keyText = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("보낼 텍스트 (한글 가능)", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (keyText.isNotEmpty()) {
                            vm.screenKeyType(keyText)
                            keyText = ""
                        }
                        keyboard?.hide()
                    }),
                )
                Button(
                    onClick = {
                        if (keyText.isNotEmpty()) {
                            vm.screenKeyType(keyText)
                            keyText = ""
                        }
                    },
                    enabled = screen.viewing && keyText.isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text("입력", fontWeight = FontWeight.SemiBold)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                KEY_BUTTONS.forEach { (combo, label) ->
                    KeyChip(text = label, enabled = screen.viewing) { vm.screenKeyPress(combo) }
                }
            }
        }

        SectionCard(title = "화질 · 속도 · 모니터") {
            Text("화질", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(30, 50, 70, 85).forEach { q ->
                    ModeChip(text = "Q$q", selected = screen.config.quality == q) {
                        vm.updateScreenConfig(screen.config.copy(quality = q))
                    }
                }
            }
            Text("크기", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0.5f to "50%", 0.75f to "75%", 1.0f to "100%").forEach { (s, label) ->
                    ModeChip(text = label, selected = kotlin.math.abs(screen.config.scale - s) < 0.01f) {
                        vm.updateScreenConfig(screen.config.copy(scale = s))
                    }
                }
            }
            Text("프레임", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(2, 5, 8, 12, 15).forEach { f ->
                    ModeChip(text = "$f fps", selected = screen.config.fps == f) {
                        vm.updateScreenConfig(screen.config.copy(fps = f))
                    }
                }
            }
            if (screen.monitors.size > 1) {
                Text("모니터", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    screen.monitors.forEach { m ->
                        ModeChip(text = m.label(), selected = screen.config.monitor == m.index) {
                            vm.updateScreenConfig(screen.config.copy(monitor = m.index))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenToolbarRow(screen: ScreenUi, vm: PcRemoteViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (screen.viewing) {
            SoftButton(text = "중지", enabled = true, modifier = Modifier.weight(1f)) { vm.stopScreen() }
        } else {
            SoftButton(text = if (screen.starting) "연결 중…" else "화면 보기 시작", enabled = !screen.starting, modifier = Modifier.weight(1f)) {
                vm.startScreen()
            }
        }
    }
}

@Composable
private fun ModeChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun KeyChip(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SoftButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Text(text = text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, textAlign = TextAlign.Center)
    }
}

/**
 * Raw MotionEvent gesture state for the remote screen canvas (mirrors the PWA gestures):
 *  - Touchpad: drag = relative cursor move, tap = left click, two-finger tap = right click,
 *    two-finger drag = scroll, long-press drag = left mouse down/move/up.
 *  - Direct touch: tap = exact normalized coordinate click, one-finger drag = pan,
 *    two-finger pinch = zoom + pan of the view.
 */
internal class ScreenGestures {
    var mode: TouchMode = TouchMode.TOUCHPAD
    var width: Int = 0
    var height: Int = 0
    var canvasSize: IntSize = IntSize.Zero
    var zoom: () -> Float = { 1f }
    var setZoom: (Float) -> Unit = {}
    var pan: () -> Offset = { Offset.Zero }
    var setPan: (Offset) -> Unit = {}
    var onRelMove: (Float, Float) -> Unit = { _, _ -> }
    var onClick: (String) -> Unit = {}
    var onDown: () -> Unit = {}
    var onUp: () -> Unit = {}
    var onScroll: (Int) -> Unit = {}
    var onTapAt: (Float, Float) -> Unit = { _, _ -> }

    private val pointers = LinkedHashMap<Int, Offset>()
    private var downTime = 0L
    private var downPos = Offset.Zero
    private var moved = 0f
    private var dragging = false
    private var twoActive = false
    private var twoStart = 0L
    private var twoMoved = 0f
    private var scrollAccum = 0f
    private var lastCentroid: Offset? = null
    private var lastDistance = 0f
    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        if (mode == TouchMode.TOUCHPAD && pointers.size == 1 && moved < 24f && !dragging) {
            dragging = true
            onDown()
        }
    }

    fun onEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointers.clear()
                pointers[e.getPointerId(0)] = Offset(e.x, e.y)
                downTime = e.eventTime
                downPos = Offset(e.x, e.y)
                moved = 0f
                dragging = false
                twoActive = false
                twoMoved = 0f
                scrollAccum = 0f
                lastCentroid = null
                lastDistance = 0f
                if (mode == TouchMode.TOUCHPAD) {
                    handler.removeCallbacks(longPressRunnable)
                    handler.postDelayed(longPressRunnable, 450)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = e.actionIndex
                pointers[e.getPointerId(idx)] = Offset(e.getX(idx), e.getY(idx))
                handler.removeCallbacks(longPressRunnable)
                if (pointers.size == 2) {
                    twoActive = true
                    twoStart = e.eventTime
                    twoMoved = 0f
                    scrollAccum = 0f
                    lastCentroid = centroid()
                    lastDistance = distance()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pointers.size == 1 && e.pointerCount >= 1) {
                    val id = e.getPointerId(0)
                    val pos = Offset(e.getX(0), e.getY(0))
                    val prev = pointers[id] ?: pos
                    val dx = pos.x - prev.x
                    val dy = pos.y - prev.y
                    pointers[id] = pos
                    moved += abs(dx) + abs(dy)
                    if (mode == TouchMode.TOUCHPAD) {
                        if (dragging || moved >= 12f) {
                            handler.removeCallbacks(longPressRunnable)
                            val scale = 1.3f * zoom()
                            onRelMove(dx * scale, dy * scale)
                        }
                    } else {
                        if (moved >= 12f) setPan(pan() + Offset(dx, dy))
                    }
                } else if (pointers.size >= 2) {
                    for (i in 0 until e.pointerCount) {
                        pointers[e.getPointerId(i)] = Offset(e.getX(i), e.getY(i))
                    }
                    val c = centroid()
                    val d = distance()
                    val prevC = lastCentroid
                    val prevD = lastDistance
                    if (prevC != null && prevD > 0f) {
                        if (mode == TouchMode.DIRECT) {
                            setZoom((zoom() * (d / prevD)).coerceIn(1f, 6f))
                            setPan(pan() + (c - prevC))
                        } else {
                            val dy = c.y - prevC.y
                            twoMoved += abs(dy) + abs(c.x - prevC.x)
                            scrollAccum -= dy
                            while (scrollAccum >= 28f) {
                                scrollAccum -= 28f
                                onScroll(-1)
                            }
                            while (scrollAccum <= -28f) {
                                scrollAccum += 28f
                                onScroll(1)
                            }
                        }
                    }
                    lastCentroid = c
                    lastDistance = d
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = e.actionIndex
                pointers.remove(e.getPointerId(idx))
                for (i in 0 until e.pointerCount) {
                    if (i != idx) pointers[e.getPointerId(i)] = Offset(e.getX(i), e.getY(i))
                }
                lastCentroid = centroid()
                lastDistance = distance()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                val upPos = Offset(e.x, e.y)
                val dur = e.eventTime - downTime
                val totalDist = abs(upPos.x - downPos.x) + abs(upPos.y - downPos.y)
                val wasTwo = twoActive
                pointers.clear()
                twoActive = false
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) {
                    if (dragging) {
                        dragging = false
                        onUp()
                    }
                    return true
                }
                if (mode == TouchMode.DIRECT) {
                    if (!wasTwo && dur < 400 && totalDist < 24f) {
                        val n = normFromPos(upPos)
                        onTapAt(n.x, n.y)
                    }
                } else if (dragging) {
                    dragging = false
                    onUp()
                } else if (wasTwo) {
                    if (twoMoved < 24f && e.eventTime - twoStart < 400) onClick("right")
                } else if (dur < 260 && moved < 16f) {
                    onClick("left")
                }
            }
        }
        return true
    }

    private fun normFromPos(pos: Offset): Offset {
        val cs = canvasSize
        if (cs.width <= 0 || cs.height <= 0 || width <= 0 || height <= 0) return Offset(0.5f, 0.5f)
        val fit = min(cs.width.toFloat() / width, cs.height.toFloat() / height)
        val dw = width * fit * zoom()
        val dh = height * fit * zoom()
        val ox = (cs.width - dw) / 2f + pan().x
        val oy = (cs.height - dh) / 2f + pan().y
        val nx = ((pos.x - ox) / dw).coerceIn(0f, 1f)
        val ny = ((pos.y - oy) / dh).coerceIn(0f, 1f)
        return Offset(nx, ny)
    }

    private fun centroid(): Offset {
        if (pointers.isEmpty()) return Offset.Zero
        var x = 0f
        var y = 0f
        for (p in pointers.values) {
            x += p.x
            y += p.y
        }
        return Offset(x / pointers.size, y / pointers.size)
    }

    private fun distance(): Float {
        if (pointers.size < 2) return 0f
        val it = pointers.values.iterator()
        val a = it.next()
        val b = it.next()
        return hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
    }
}
