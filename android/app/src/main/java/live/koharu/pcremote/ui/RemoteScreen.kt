@file:OptIn(ExperimentalLayoutApi::class)

package live.koharu.pcremote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.UiState
import live.koharu.pcremote.fmtBytes
import live.koharu.pcremote.fmtGhz
import live.koharu.pcremote.fmtPct
import live.koharu.pcremote.fmtRate
import live.koharu.pcremote.fmtUptime
import live.koharu.pcremote.net.ConnState
import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.Telemetry
import kotlin.math.roundToInt

@Composable
fun RemoteScreen(state: UiState, vm: PcRemoteViewModel, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.connState == ConnState.RECONNECTING || state.stale) {
            item(key = "banner") {
                StatusBanner(
                    if (state.connState == ConnState.RECONNECTING) "연결이 끊겼습니다. 자동으로 다시 연결하는 중…"
                    else "PC 응답이 없습니다. 연결을 확인하는 중…"
                )
            }
        }
        item(key = "stats") { StatsGrid(state.telemetry) }
        item(key = "volume") { VolumeCard(state, vm) }
        item(key = "power") { PowerCard(state, vm) }
        if (state.scheduled.isNotEmpty()) {
            item(key = "scheduled") { ScheduledCard(state.scheduled, vm) }
        }
        item(key = "clipboard") { ClipboardCard(state, vm) }
        item(key = "session") { SessionCard(state, vm) }
    }
}

@Composable
private fun StatsGrid(t: Telemetry?) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val cpuSub = buildString {
                if (t != null && t.cpu.cores > 0) append("${t.cpu.cores}코어")
                fmtGhz(t?.cpu?.freqMhz)?.let {
                    if (isNotEmpty()) append(" · ")
                    append(it)
                }
                if (isEmpty()) append("–")
            }
            StatCard(
                label = "CPU",
                value = fmtPct(t?.cpu?.percent),
                sub = cpuSub,
                progress = ((t?.cpu?.percent ?: 0.0) / 100.0).toFloat(),
                modifier = Modifier.weight(1f),
            )
            StatCard(
                label = "RAM",
                value = fmtPct(t?.ram?.percent),
                sub = "${fmtBytes(t?.ram?.used)} / ${fmtBytes(t?.ram?.total)}",
                progress = ((t?.ram?.percent ?: 0.0) / 100.0).toFloat(),
                modifier = Modifier.weight(1f),
            )
        }

        GpuCard(t)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCard(
                label = "DISK",
                value = fmtPct(t?.disk?.percent),
                sub = "${fmtBytes(t?.disk?.used)} / ${fmtBytes(t?.disk?.total)}",
                progress = ((t?.disk?.percent ?: 0.0) / 100.0).toFloat(),
                modifier = Modifier.weight(1f),
            )
            StatCard(
                label = "NET",
                value = "↓ ${fmtRate(t?.net?.downKbps)}",
                sub = "↑ ${fmtRate(t?.net?.upKbps)}",
                compactValue = true,
                modifier = Modifier.weight(1f),
            )
        }

        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "UPTIME",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                )
                Text(
                    text = if (t == null) "–" else fmtUptime(t.uptime),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text("부팅 이후", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GpuCard(t: Telemetry?) {
    val gpu = t?.gpu
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = "GPU",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
            )
            Text(
                text = gpu?.util?.let { "${it.roundToInt()}%" } ?: "–",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            text = gpu?.name ?: "GPU",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
        )
        ProgressBar(((gpu?.util ?: 0.0) / 100.0).toFloat())
        val detail = if (gpu == null) {
            t?.gpuError ?: "확인 중…"
        } else {
            buildList {
                if (gpu.memUsedMb != null && gpu.memTotalMb != null) {
                    add(String.format(java.util.Locale.US, "VRAM %.1f / %.1f GB", gpu.memUsedMb / 1024.0, gpu.memTotalMb / 1024.0))
                }
                gpu.tempC?.let { add("${it.roundToInt()}°C") }
                gpu.powerW?.let { add("${it.roundToInt()} W") }
                gpu.fan?.let { add("팬 ${it.roundToInt()}%") }
            }.joinToString(" · ").ifEmpty { "–" }
        }
        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun VolumeCard(state: UiState, vm: PcRemoteViewModel) {
    val volume = state.telemetry?.volume
    val volumeError = state.telemetry?.volumeError
    val volumeEnabled = state.authenticated && volume != null
    val mediaEnabled = state.authenticated

    var sliderValue by remember { mutableStateOf((volume?.level ?: 0).toFloat()) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(volume?.level, dragging) {
        if (!dragging && volume != null) sliderValue = volume.level.toFloat()
    }

    SectionCard(
        title = "소리",
        trailing = {
            Text(
                text = when {
                    volume == null -> "–"
                    volume.muted -> "${volume.level}% · 음소거"
                    else -> "${volume.level}%"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { vm.toggleMute() }, enabled = volumeEnabled) {
                Text(
                    text = if (volume?.muted == true) "음소거 해제" else "음소거",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    maxLines = 1,
                )
            }
            Slider(
                value = sliderValue,
                onValueChange = {
                    sliderValue = it
                    dragging = true
                },
                onValueChangeFinished = {
                    dragging = false
                    if (volumeEnabled) vm.setVolume(sliderValue.roundToInt())
                },
                valueRange = 0f..100f,
                enabled = volumeEnabled,
                modifier = Modifier.weight(1f),
            )
        }
        if (volume == null && volumeError != null) {
            Text(
                text = volumeError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SoftButton(text = "−5", enabled = volumeEnabled, modifier = Modifier.weight(1f)) { vm.stepVolume(-5) }
            SoftButton(text = "+5", enabled = volumeEnabled, modifier = Modifier.weight(1f)) { vm.stepVolume(5) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SoftButton(text = "이전", enabled = mediaEnabled, modifier = Modifier.weight(1f)) { vm.media("prev") }
            SoftButton(text = "재생/일시정지", enabled = mediaEnabled, modifier = Modifier.weight(1f)) { vm.media("play_pause") }
            SoftButton(text = "다음", enabled = mediaEnabled, modifier = Modifier.weight(1f)) { vm.media("next") }
        }
    }
}

@Composable
private fun SoftButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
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
            contentColor = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
    ) {
        Text(text = text, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, textAlign = TextAlign.Center)
    }
}

private val DELAY_CHOICES = listOf(
    0L to "즉시", 30L to "30초", 300L to "5분", 1800L to "30분", 3600L to "1시간", 10800L to "3시간",
)

@Composable
private fun PowerCard(state: UiState, vm: PcRemoteViewModel) {
    var pendingConfirm by remember { mutableStateOf<String?>(null) }
    var delaySec by rememberSaveable { mutableLongStateOf(30L) }
    val enabled = state.authenticated

    SectionCard(title = "전원") {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SoftButton(text = "잠금", enabled = enabled, modifier = Modifier.weight(1f)) { vm.power("lock", false, 0L) }
            SoftButton(text = "절전", enabled = enabled, modifier = Modifier.weight(1f)) { pendingConfirm = "sleep" }
        }
        Text(
            text = "재시작·종료 지연",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DELAY_CHOICES.forEach { (sec, label) ->
                val selected = delaySec == sec
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { delaySec = sec }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SoftButton(text = "재시작", enabled = enabled, modifier = Modifier.weight(1f)) { pendingConfirm = "restart" }
            SoftButton(text = "종료", enabled = enabled, modifier = Modifier.weight(1f), danger = true) { pendingConfirm = "shutdown" }
        }
        Text(
            text = "다음 예약 시점: " + if (delaySec > 0) delayDescription(delaySec) else "즉시",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
            onClick = { vm.power("cancel", false, null) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "예약 종료·재시작 취소",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Medium,
            )
        }
    }

    pendingConfirm?.let { action ->
        val sec = if (action == "sleep") 0L else delaySec
        ConfirmPowerDialog(
            action = action,
            delaySec = sec,
            onConfirm = {
                pendingConfirm = null
                vm.power(action, true, sec)
            },
            onDismiss = { pendingConfirm = null },
        )
    }
}

private fun scheduledLabel(action: String): String = when (action) {
    "restart" -> "재시작"
    "shutdown" -> "종료"
    "sleep" -> "절전"
    "lock" -> "잠금"
    else -> action
}

private fun fmtCountdown(sec: Long): String {
    val s = sec.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val r = s % 60
    return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, r)
    else String.format(java.util.Locale.US, "%02d:%02d", m, r)
}

@Composable
private fun ScheduledCard(actions: List<ScheduledActionInfo>, vm: PcRemoteViewModel) {
    val nowSec = System.currentTimeMillis() / 1000.0
    SectionCard(title = "예약된 전원 작업") {
        actions.forEach { a ->
            val remain = (a.executeAtUnix - nowSec).coerceAtLeast(0.0).toLong()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${scheduledLabel(a.action)} 예약 · 남은 시간 ${fmtCountdown(remain)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val cal = java.util.Calendar.getInstance().apply { timeInMillis = (a.executeAtUnix * 1000).toLong() }
                    val clock = String.format(
                        java.util.Locale.US, "%02d:%02d:%02d",
                        cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), cal.get(java.util.Calendar.SECOND),
                    )
                    Text(
                        text = "$clock 예정" + (a.reason?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        TextButton(onClick = { vm.power("cancel", false, null) }, modifier = Modifier.fillMaxWidth()) {
            Text("예약 취소", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun ClipboardCard(state: UiState, vm: PcRemoteViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    val enabled = state.authenticated
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = Color.Transparent,
        disabledBorderColor = Color.Transparent,
        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    )
    SectionCard(title = "클립보드") {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 88.dp),
            enabled = enabled,
            placeholder = { Text("PC로 복사할 텍스트", color = MaterialTheme.colorScheme.onSurfaceVariant) },
            shape = RoundedCornerShape(12.dp),
            colors = fieldColors,
        )
        Button(
            onClick = { vm.sendClipboard(text) },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text("PC에 복사", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SessionCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(title = "연결 정보") {
        val info = buildList {
            state.serverUrl.takeIf { it.isNotBlank() }?.let { add("주소: $it") }
            state.osLabel?.let { add("OS: $it") }
            state.serverVersion?.let { add("서버: v$it") }
            state.latencyMs?.let { add("지연: $it ms") }
        }.joinToString("\n")
        if (info.isNotEmpty()) {
            Text(
                text = info,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(
            onClick = { vm.logout() },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("PIN 다시 입력 (로그아웃)", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
