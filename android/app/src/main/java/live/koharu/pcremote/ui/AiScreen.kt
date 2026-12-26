@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package live.koharu.pcremote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import live.koharu.pcremote.PcRemoteViewModel
import live.koharu.pcremote.UiState
import live.koharu.pcremote.ai.AiStatus
import live.koharu.pcremote.ai.AutonomyMode
import live.koharu.pcremote.ai.ChatTurn
import live.koharu.pcremote.ai.Conversation
import live.koharu.pcremote.ai.PlannedAction
import live.koharu.pcremote.ai.StepLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun AiScreen(state: UiState, vm: PcRemoteViewModel, modifier: Modifier = Modifier) {
    var showThreads by remember { mutableStateOf(false) }
    var confirmAction by remember { mutableStateOf<PlannedAction?>(null) }
    val activeConv = state.conversations.firstOrNull { it.id == state.activeConversationId }
    val turns = activeConv?.turns ?: emptyList()
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) { vm.onAiTabVisible(true) }
    DisposableEffect(Unit) {
        onDispose { vm.onAiTabVisible(false) }
    }
    LaunchedEffect(state.activeConversationId, turns.size, state.aiRunningSteps.size, state.pendingAction != null) {
        if (turns.isNotEmpty() || state.aiRunningSteps.isNotEmpty()) {
            val last = listState.layoutInfo.totalItemsCount - 1
            if (last >= 0) runCatching { listState.animateScrollToItem(last) }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // --- header: conversation title + list/new buttons
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = activeConv?.title ?: "새 대화",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { showThreads = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("대화 목록 (${state.conversations.size})", fontSize = 13.sp)
            }
            TextButton(onClick = { vm.newConversation() }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("새 대화", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "model") { ModelStatusCard(state, vm) }
            item(key = "autonomy") { AutonomyCard(state, vm) }
            if (!state.notificationsGranted || !state.notificationsConnected) {
                item(key = "notif") { NotificationCard(state, vm) }
            }
            if (turns.isEmpty() && !state.aiBusy) {
                item(key = "welcome") { WelcomeCard(state, vm) }
            }

            items(turns, key = { it.id }) { turn ->
                if (turn.role == "user") UserBubble(turn.text) else AssistantBlock(turn)
            }

            if (state.aiBusy) {
                item(key = "running") {
                    RunningStepsCard(state.aiRunningSteps, onStop = { vm.stopAi() })
                }
            }

            state.pendingAction?.let { action ->
                item(key = "pending") {
                    PendingActionCard(
                        action = action,
                        onConfirm = { confirmAction = action },
                        onReject = { vm.rejectPendingAiAction() },
                    )
                }
            }

            state.aiError?.let { err ->
                item(key = "error") {
                    SectionCard {
                        Text(text = err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            item(key = "hint") {
                Text(
                    text = "Gemini Nano(AICore)가 이 기기에서 돌아가므로 대화·PC 상태·알림은 서버로 전송되지 않습니다. 전원·삭제·셸 등은 자율성 모드에 따라 실행 전 확인합니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        // --- composer: dynamic suggestion chips + input
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.suggestions.forEach { suggestion ->
                            SuggestionChip(
                                text = suggestion,
                                enabled = !state.aiBusy,
                                onClick = { vm.askAi(suggestion) },
                            )
                        }
                    }
                    TextButton(
                        onClick = { vm.refreshSuggestions() },
                        enabled = !state.suggestionsLoading && !state.aiBusy,
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(
                            text = if (state.suggestionsLoading) "생성 중…" else "추천 새로고침",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val fieldColors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                )
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.aiInput,
                        onValueChange = vm::onAiInputChange,
                        modifier = Modifier.weight(1f),
                        placeholder = {
                            Text("무엇이든 물어보세요 (PC 제어 · 일반 대화 · 알림 요약)", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = fieldColors,
                        minLines = 1,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            val text = state.aiInput
                            if (text.isNotBlank() && !state.aiBusy) {
                                vm.askAi(text)
                                keyboard?.hide()
                            }
                        }),
                    )
                    Button(
                        onClick = {
                            vm.askAi(state.aiInput)
                            keyboard?.hide()
                        },
                        enabled = !state.aiBusy && state.aiInput.isNotBlank(),
                        shape = RoundedCornerShape(14.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        Text("전송", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (showThreads) {
        ThreadsSheet(
            conversations = state.conversations,
            activeId = state.activeConversationId,
            onSelect = {
                vm.selectConversation(it)
                showThreads = false
            },
            onDelete = { vm.deleteConversation(it) },
            onNew = {
                vm.newConversation()
                showThreads = false
            },
            onDismiss = { showThreads = false },
        )
    }

    confirmAction?.let { action ->
        ConfirmActionDialog(
            action = action,
            onConfirm = {
                confirmAction = null
                vm.confirmPendingAiAction()
            },
            onDismiss = {
                confirmAction = null
                vm.rejectPendingAiAction()
            },
        )
    }
}

// --------------------------------------------------------------------------- thread list

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThreadsSheet(
    conversations: List<Conversation>,
    activeId: String?,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onNew: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val fmt = remember { SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("대화 목록", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = onNew) { Text("새 대화", fontWeight = FontWeight.SemiBold) }
            }
            if (conversations.isEmpty()) {
                Text(
                    text = "아직 대화가 없습니다. '새 대화'로 시작해 보세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            }
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                items(conversations, key = { it.id }) { conv ->
                    val active = conv.id == activeId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable { onSelect(conv.id) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = conv.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "메시지 ${conv.turns.size}개 · ${fmt.format(Date(conv.updatedAt))}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = { onDelete(conv.id) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text("삭제", color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

// --------------------------------------------------------------------------- chat blocks

@Composable
private fun UserBubble(text: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            color = MaterialTheme.colorScheme.primary,
            shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
            modifier = Modifier.fillMaxWidth(0.86f),
        ) {
            Text(
                text = text,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                color = MaterialTheme.colorScheme.onPrimary,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun AssistantBlock(turn: ChatTurn) {
    var showRaw by remember(turn.id) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (turn.steps.isNotEmpty()) {
            SectionCard(title = "실행 단계") {
                turn.steps.forEach { step -> StepRow(step) }
            }
        }
        SectionCard {
            Text(turn.text, style = MaterialTheme.typography.bodyMedium)
        }
        if (!turn.diagnostics.isNullOrBlank()) {
            Column(modifier = Modifier.padding(horizontal = 4.dp)) {
                TextButton(
                    onClick = { showRaw = !showRaw },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = if (showRaw) "원본 응답 숨기기" else "원본 응답 보기",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showRaw) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = turn.diagnostics ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepRow(step: StepLog) {
    val (statusText, statusColor) = when (step.status) {
        "ok" -> "완료" to MaterialTheme.colorScheme.primary
        "error" -> "실패" to MaterialTheme.colorScheme.error
        "awaiting" -> "확인 대기" to Color(0xFFFF9500)
        "cancelled" -> "취소됨" to MaterialTheme.colorScheme.onSurfaceVariant
        "skipped" -> "건너뜀" to MaterialTheme.colorScheme.onSurfaceVariant
        else -> "실행 중…" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "${step.index}. ${step.label}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = statusText, style = MaterialTheme.typography.labelSmall, color = statusColor, fontWeight = FontWeight.Bold)
        }
        if (step.detail.isNotBlank()) {
            Text(
                text = "인자: ${step.detail}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (step.output.isNotBlank()) {
            Text(
                text = step.output,
                style = MaterialTheme.typography.bodySmall,
                color = if (step.status == "error") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RunningStepsCard(steps: List<StepLog>, onStop: () -> Unit) {
    SectionCard(
        title = "작업 중",
        trailing = {
            TextButton(onClick = onStop, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("중지", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        },
    ) {
        steps.forEach { StepRow(it) }
        if (steps.isEmpty()) {
            Text("Gemini Nano가 요청을 해석하는 중…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PendingActionCard(action: PlannedAction, onConfirm: () -> Unit, onReject: () -> Unit) {
    SectionCard(title = "실행 확인 필요") {
        Text(action.label, fontWeight = FontWeight.SemiBold)
        val args = action.argsSummary(200)
        if (args.isNotEmpty()) {
            Text("인자: $args", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (action.powerAction != null) {
            Text(
                text = delayDescription(action.delaySec ?: 0L),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onReject) {
                Text("취소", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = onConfirm) {
                Text(
                    text = "실행",
                    color = if (action.powerAction == "shutdown" || action.cmd == "fs.delete" || action.cmd == "proc.kill") MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

// --------------------------------------------------------------------------- cards

@Composable
private fun WelcomeCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(title = "무엇이든 물어보세요") {
        Text(
            text = "· PC 제어 — 볼륨, 파일 읽기/수정, 셸 명령, 프로세스, 화면 캡처, 마우스·키보드\n" +
                "· 일반 대화 — 질문, 코딩 Q&A, 번역, 글쓰기, 잡담\n" +
                "· 알림 요약 — \"카톡 알림 요약해줘\", \"디코 알림 뭐 왔어?\" (알림 접근 권한 필요)",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            lineHeight = 20.sp,
        )
        if (state.telemetry != null) {
            Text(
                text = "현재 PC: ${state.telemetry.hostname} · CPU ${state.telemetry.cpu.percent.roundToInt()}% · RAM ${state.telemetry.ram.percent.roundToInt()}%",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ModelStatusCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(
        title = "온디바이스 Gemini Nano",
        trailing = {
            TextButton(onClick = { vm.refreshAiStatus() }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("다시 확인", fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
            }
        },
    ) {
        val (label, color) = when (state.aiStatus) {
            AiStatus.Available -> "사용 가능" to MaterialTheme.colorScheme.primary
            AiStatus.Downloadable -> "다운로드 필요" to MaterialTheme.colorScheme.onSurface
            AiStatus.Downloading -> "다운로드 중" to MaterialTheme.colorScheme.onSurface
            is AiStatus.Unavailable -> "이 기기에서 사용할 수 없음" to MaterialTheme.colorScheme.error
            is AiStatus.Error -> "오류" to MaterialTheme.colorScheme.error
            AiStatus.Unknown -> "확인 중…" to MaterialTheme.colorScheme.onSurfaceVariant
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(color))
            Text(label, fontWeight = FontWeight.SemiBold)
            state.aiModelName?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when (val status = state.aiStatus) {
            AiStatus.Downloadable -> {
                Text(
                    text = "이 기기는 Gemini Nano를 내려받아 쓸 수 있습니다. Wi‑Fi 환경에서 다운로드하세요.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { vm.downloadAiModel() }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text("모델 다운로드", fontWeight = FontWeight.SemiBold)
                }
            }
            AiStatus.Downloading -> {
                ProgressBar(state.aiDownloadProgress ?: 0f)
                Text(
                    text = state.aiDownloadProgress?.let { "다운로드 ${(it * 100).roundToInt()}%" } ?: "모델 다운로드 중…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is AiStatus.Unavailable -> Text(
                text = "이 기기에서 Gemini Nano를 지원하지 않거나 AICore 초기화가 끝나지 않았습니다. 일반 리모컨과 알림 정리·상태 요약은 정상 동작합니다. 기기를 재부팅하거나 AICore를 최신 버전으로 업데이트한 뒤 '다시 확인'을 누르세요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            is AiStatus.Error -> Text(
                text = status.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            else -> Unit
        }
    }
}

@Composable
private fun AutonomyCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(title = "AI 자율성 모드") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AutonomyMode.entries.forEach { mode ->
                val selected = state.autonomy == mode
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { vm.setAutonomy(mode) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = mode.label,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
        Text(
            text = state.autonomy.desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NotificationCard(state: UiState, vm: PcRemoteViewModel) {
    SectionCard(title = "기기 알림 접근") {
        val granted = state.notificationsGranted
        Text(
            text = when {
                granted && state.notificationsConnected -> "알림 접근이 켜져 있습니다. 최근 알림 ${state.notificationCount}건을 메모리에만 보관합니다 (최대 150건, 외부 전송 없음)."
                granted -> "권한은 켜져 있지만 알림 서비스가 아직 연결되지 않았습니다. 앱을 한 번 껐다 켜거나 알림 접근 설정을 다시 확인해 주세요."
                else -> "카톡·디코 등 앱 알림을 요약하려면 '알림 접근' 권한이 필요합니다. 알림은 이 기기 메모리에만 최대 150건 보관하며 PC나 서버로 전송하지 않습니다."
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
                Text(if (granted) "알림 접근 설정" else "알림 접근 권한 켜기", fontWeight = FontWeight.SemiBold)
            }
            TextButton(onClick = { vm.clearNotifications() }, enabled = state.notificationCount > 0) {
                Text("알림 기록 지우기")
            }
        }
    }
}

@Composable
private fun SuggestionChip(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
