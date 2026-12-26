package live.koharu.pcremote.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.UiState
import live.koharu.pcremote.net.ConnState
import kotlinx.coroutines.delay

@Composable
fun PcRemoteApp(vm: PcRemoteViewModel = viewModel()) {
    val state by vm.ui.collectAsStateWithLifecycle()
    val dark = isSystemInDarkTheme()

    // Refresh notification permission/service state whenever the app returns to the foreground.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.refreshNotificationState()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    PcRemoteTheme(darkTheme = dark) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(modifier = Modifier.fillMaxSize()) {
                var fullscreen by rememberSaveable { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.systemBars),
                ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Header(state)
                        if (state.authenticated) {
                            var tab by rememberSaveable { mutableIntStateOf(0) }
                            SegmentedTabs(
                                tabs = listOf("리모컨", "화면", "AI", "설정"),
                                selected = tab,
                                onSelect = { tab = it },
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                            when (tab) {
                                0 -> RemoteScreen(state, vm)
                                1 -> ScreenScreen(state, vm, onOpenFullscreen = { fullscreen = true })
                                2 -> AiScreen(state, vm)
                                else -> SettingsScreen(state, vm)
                            }
                        } else {
                            ConnectPanel(state, vm)
                        }
                    }

                    if (state.showQrScanner) {
                        QrScanScreen(
                            onParsed = { payload -> vm.onQrParsed(payload) },
                            onPhotoPicked = { uri -> vm.onPhotoQrSelected(uri) },
                            onClose = { vm.closeQrScanner() },
                        )
                    }
                }

                // Fullscreen PC screen overlay: covers the app header/tabs and hides system bars.
                if (fullscreen && state.authenticated) {
                    FullscreenScreenScreen(state, vm, onClose = { fullscreen = false })
                }

                // v6: launch-time auto-update dialog (shown when the startup check finds a newer release).
                state.update.autoPrompt?.let { prompt ->
                    UpdatePromptDialog(
                        info = prompt,
                        downloading = state.update.downloading,
                        progress = state.update.progress,
                        error = state.update.error,
                        onUpdateNow = { vm.updateNowFromPrompt() },
                        onDismiss = { vm.dismissUpdatePrompt() },
                    )
                }

                state.message?.let { msg ->
                    LaunchedEffect(msg) {
                        delay(2400)
                        vm.consumeMessage()
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.onSurface,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                text = msg,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                color = MaterialTheme.colorScheme.surface,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Header(state: UiState) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.hostname?.takeIf { it.isNotBlank() } ?: "PC",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            ConnBadge(state)
        }
        Text(
            text = state.latencyMs?.let { "$it ms" } ?: "– ms",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ConnectPanel(state: UiState, vm: PcRemoteViewModel) {
    val connecting = state.connState == ConnState.CONNECTING ||
        state.connState == ConnState.AUTHENTICATING ||
        state.connState == ConnState.RECONNECTING
    val keyboard = LocalSoftwareKeyboardController.current
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.onPhotoQrSelected(uri)
    }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = Color.Transparent,
        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        SectionCard {
            Text("PC 연결", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                text = "PC에서 pc-iot-remote.exe를 실행하면 터미널에 QR 코드와 6자리 PIN이 표시됩니다. 고정 도메인 https://remote.koharu.live 가 기본으로 입력되어 있고, 같은 Wi‑Fi에서는 192.168.0.10:8765, Quick Tunnel 은 https://xxx.trycloudflare.com 주소를 입력하세요. QR은 카메라로 촬영하거나 사진에서 읽을 수 있습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { vm.openQrScanner() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("QR 촬영", fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
                OutlinedButton(
                    onClick = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("사진에서 QR 읽기", fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
            OutlinedTextField(
                value = state.serverUrl,
                onValueChange = vm::onServerUrlChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("PC 주소") },
                placeholder = { Text("https://remote.koharu.live · 192.168.0.12:8765") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            )
            OutlinedTextField(
                value = state.pin,
                onValueChange = vm::onPinChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("PIN") },
                placeholder = { Text("6자리 PIN") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = fieldColors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    keyboard?.hide()
                    vm.connect()
                }),
            )
            state.authError?.let { err ->
                Text(text = err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    keyboard?.hide()
                    vm.connect()
                },
                enabled = !connecting,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                if (connecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (connecting) "연결 중…" else "연결", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
