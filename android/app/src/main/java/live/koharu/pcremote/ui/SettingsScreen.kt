package live.koharu.pcremote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import live.koharu.pcremote.BuildConfig
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.UiState
import live.koharu.pcremote.update.UpdateManager
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(state: UiState, vm: PcRemoteViewModel, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        UpdateCard(state, vm)
        NotificationSettingsCard(state, vm)
        SectionCard(title = "정보") {
            val info = buildList {
                add("앱 버전: v${BuildConfig.VERSION_NAME} (빌드 ${BuildConfig.VERSION_CODE})")
                state.serverVersion?.let { add("PC 서버: v$it") }
                state.osLabel?.let { add("PC OS: $it") }
                state.serverUrl.takeIf { it.isNotBlank() }?.let { add("주소: $it") }
            }
            Text(
                text = info.joinToString("\n"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 20.sp,
            )
        }
    }
}

@Composable
private fun UpdateCard(state: UiState, vm: PcRemoteViewModel) {
    val upd = state.update
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = Color.Transparent,
        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    )
    val canInstall = vm.installPermissionGranted()

    SectionCard(
        title = "업데이트",
        trailing = {
            Text(
                text = "v${upd.currentVersion}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
        },
    ) {
        Text(
            text = "GitHub Releases의 최신 릴리스에서 ${UpdateManager.APK_ASSET} 를 내려받아 설치합니다. 앱을 열 때마다 자동으로 확인하며, 새 버전이 있으면 바로 안내합니다. SHA256SUMS.txt 가 있으면 SHA-256을 검증합니다.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = upd.repo,
            onValueChange = vm::onUpdateRepoChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("GitHub 저장소 (owner/repo)") },
            placeholder = { Text(UpdateManager.DEFAULT_REPO) },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = fieldColors,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(onClick = { vm.saveUpdateRepo() }) { Text("저장소 저장", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.weight(1f))
            Button(
                onClick = { vm.checkUpdate(manual = true) },
                enabled = !upd.checking && !upd.downloading,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (upd.checking) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (upd.checking) "확인 중…" else "업데이트 확인", fontWeight = FontWeight.SemiBold)
            }
        }
        upd.error?.let {
            Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        upd.notice?.let {
            Text(text = it, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        }

        val info = upd.info
        if (info != null && info.available) {
            SectionCard {
                Text(
                    text = "새 버전 ${info.tag}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                if (info.notes.isNotBlank()) {
                    Text(
                        text = info.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 10,
                        lineHeight = 18.sp,
                    )
                }
                val meta = buildList {
                    info.assetSize?.let { add("크기 ${String.format(java.util.Locale.US, "%.1f MB", it / 1_048_576.0)}") }
                    add(if (info.sha256 != null) "SHA-256 검증 가능 (${info.sha256.take(12)}…)" else "SHA256SUMS.txt 없음 (체크섬 미검증)")
                }
                Text(
                    text = meta.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (upd.downloading) {
                    ProgressBar(upd.progress ?: 0f)
                    Text(
                        text = upd.progress?.let { "다운로드 ${(it * 100).roundToInt()}%" } ?: "다운로드 중…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!canInstall) {
                    Text(
                        text = "'알 수 없는 앱 설치' 권한이 필요합니다. 권한을 허용한 뒤 다시 눌러 주세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { vm.openInstallPermissionSettings() }) {
                        Text("설치 권한 설정 열기", fontWeight = FontWeight.SemiBold)
                    }
                }
                Button(
                    onClick = { vm.downloadAndInstallUpdate() },
                    enabled = !upd.downloading && info.downloadUrl != null && canInstall,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(if (upd.installing) "설치 화면 여는 중…" else "다운로드 및 설치", fontWeight = FontWeight.SemiBold)
                }
            }
        } else if (info != null && !info.available) {
            Text(
                text = "현재 v${info.current} 가 최신 버전입니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NotificationSettingsCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(title = "기기 알림 접근") {
        Text(
            text = when {
                state.notificationsGranted && state.notificationsConnected ->
                    "알림 접근이 켜져 있습니다. 최근 알림 ${state.notificationCount}건을 기기 메모리에만 보관(최대 150건)하며 외부로 전송하지 않습니다."
                state.notificationsGranted ->
                    "권한은 켜져 있지만 서비스가 아직 연결되지 않았습니다. 앱을 다시 실행하거나 권한을 껐다 켜 주세요."
                else -> "꺼져 있음 — 카톡·디코 등 알림 요약을 쓰려면 '알림 접근' 권한을 켜 주세요."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = { vm.openNotificationSettings() },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(if (state.notificationsGranted) "알림 접근 설정" else "알림 접근 권한 켜기", fontWeight = FontWeight.SemiBold)
            }
            TextButton(onClick = { vm.clearNotifications() }, enabled = state.notificationCount > 0) {
                Text("알림 기록 지우기")
            }
        }
    }
}
