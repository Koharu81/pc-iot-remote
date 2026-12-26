@file:OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)

package live.koharu.pcremote.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.TouchMode
import live.koharu.pcremote.UiState
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Immersive PC-screen mode: opened by tapping the PC screen preview in the
 * 화면 tab. Hides the app header/tabs (by covering the whole root) and the
 * Android status/navigation bars; Android Back exits back to the preview.
 * All touch gestures (touchpad/direct-touch, pinch zoom, pan) work here.
 */
@Composable
fun FullscreenScreenScreen(state: UiState, vm: PcRemoteViewModel, onClose: () -> Unit) {
    val screen by vm.screen.collectAsStateWithLifecycle()
    val frame by vm.frame.collectAsStateWithLifecycle()
    val view = LocalView.current
    val activity = remember(view) { view.context.findActivity() }
    val keyboard = LocalSoftwareKeyboardController.current

    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var landscape by remember {
        mutableStateOf(view.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
    }
    var orientationTouched by remember { mutableStateOf(false) }
    var showKeyboard by remember { mutableStateOf(false) }
    var keyText by remember { mutableStateOf("") }

    // Android Back exits fullscreen cleanly instead of leaving the app.
    BackHandler(enabled = true) { onClose() }

    // Immersive mode: hide status + navigation bars; restore them on exit.
    DisposableEffect(view) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevBehavior = controller?.systemBarsBehavior
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (prevBehavior != null) controller.systemBarsBehavior = prevBehavior
        }
    }

    // 가로/세로 toggle — applied only after the user taps it; restored on exit.
    DisposableEffect(activity) {
        val prev = activity?.requestedOrientation
        onDispose {
            if (activity != null && prev != null) activity.requestedOrientation = prev
        }
    }
    LaunchedEffect(landscape, orientationTouched) {
        if (!orientationTouched) return@LaunchedEffect
        activity?.requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    val gesture = remember { ScreenGestures() }
    gesture.mode = screen.mode
    gesture.width = screen.width
    gesture.height = screen.height
    gesture.canvasSize = canvasSize
    gesture.zoom = { zoom }
    gesture.setZoom = { zoom = it }
    gesture.pan = { pan }
    gesture.setPan = { pan = it }
    gesture.onRelMove = { dx, dy -> vm.screenMoveRel(dx, dy) }
    gesture.onClick = { button -> vm.screenClick(button) }
    gesture.onDown = { vm.screenMouseDown("left") }
    gesture.onUp = { vm.screenMouseUp("left") }
    gesture.onScroll = { dy -> vm.screenScroll(dy) }
    gesture.onTapAt = { nx, ny -> vm.screenClickAt(nx, ny) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .pointerInteropFilter { event -> gesture.onEvent(event) },
        ) {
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
                    else -> "화면 스트림이 끊어졌어요."
                },
                color = Color(0xFFB0B0B5),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp),
            )
        }

        // --- top bar: stream info + close button
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(color = Color(0xAA1C1C1E), shape = RoundedCornerShape(999.dp)) {
                Text(
                    text = buildString {
                        append(if (screen.width > 0) "${screen.width}×${screen.height} · ${screen.fps} fps" else "${screen.fps} fps")
                        append(" · ")
                        append(if (screen.mode == TouchMode.TOUCHPAD) "터치패드" else "직접 터치")
                        if (zoom > 1.01f) append(" · ${String.format(java.util.Locale.US, "%.1f", zoom)}×")
                    },
                    color = Color(0xFFE5E5EA),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
            Box(modifier = Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xCC1C1C1E))
                    .clickable { onClose() }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            ) {
                Text(
                    text = "✕ 닫기",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // --- bottom floating controls
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showKeyboard) {
                Surface(color = Color(0xDD1C1C1E), shape = RoundedCornerShape(14.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = keyText,
                                onValueChange = { keyText = it },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text("보낼 텍스트 (한글 가능)", color = Color(0xFFB0B0B5)) },
                                singleLine = true,
                                shape = RoundedCornerShape(10.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Color(0xFF0A84FF),
                                    unfocusedBorderColor = Color(0x33FFFFFF),
                                    focusedContainerColor = Color(0x22FFFFFF),
                                    unfocusedContainerColor = Color(0x22FFFFFF),
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                ),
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
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0A84FF)),
                            ) {
                                Text("입력", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            KEY_BUTTONS.forEach { (combo, label) ->
                                FloatChip(text = label, enabled = screen.viewing) { vm.screenKeyPress(combo) }
                            }
                        }
                    }
                }
            }
            Surface(color = Color(0xCC1C1C1E), shape = RoundedCornerShape(16.dp)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FloatChip(text = "터치패드", selected = screen.mode == TouchMode.TOUCHPAD) { vm.setTouchMode(TouchMode.TOUCHPAD) }
                        FloatChip(text = "직접 터치", selected = screen.mode == TouchMode.DIRECT) { vm.setTouchMode(TouchMode.DIRECT) }
                        FloatChip(text = "왼쪽 클릭", enabled = screen.viewing) { vm.screenClick("left") }
                        FloatChip(text = "오른쪽 클릭", enabled = screen.viewing) { vm.screenClick("right") }
                        FloatChip(text = if (showKeyboard) "키보드 닫기" else "키보드", selected = showKeyboard) {
                            showKeyboard = !showKeyboard
                            if (!showKeyboard) keyboard?.hide()
                        }
                        FloatChip(text = if (landscape) "세로 화면" else "가로 화면") {
                            landscape = !landscape
                            orientationTouched = true
                        }
                        FloatChip(text = "−", enabled = zoom > 1f) {
                            zoom = (zoom / 1.25f).coerceAtLeast(1f)
                            if (zoom <= 1.01f) pan = Offset.Zero
                        }
                        FloatChip(text = "+", enabled = zoom < 6f) { zoom = (zoom * 1.25f).coerceAtMost(6f) }
                        FloatChip(text = "1:1", enabled = zoom != 1f || pan != Offset.Zero) {
                            zoom = 1f
                            pan = Offset.Zero
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FloatChip(
    text: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val bg = when {
        selected -> Color(0xFF0A84FF)
        else -> Color(0x33FFFFFF)
    }
    val fg = if (!enabled) Color(0x66FFFFFF) else Color.White
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

internal fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}
