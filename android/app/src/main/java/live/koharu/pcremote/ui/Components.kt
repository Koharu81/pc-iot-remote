package live.koharu.pcremote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import live.koharu.pcremote.UiState
import live.koharu.pcremote.ai.AiPlanner
import live.koharu.pcremote.ai.DelayParser
import live.koharu.pcremote.ai.PlannedAction
import live.koharu.pcremote.net.ConnState

@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = {
                if (title != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        trailing?.invoke()
                    }
                }
                content()
            },
        )
    }
}

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    val f = fraction.coerceIn(0f, 1f)
    val color = if (f >= 0.85f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(f)
                .fillMaxHeight()
                .background(color),
        )
    }
}

@Composable
fun StatCard(
    label: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
    progress: Float? = null,
    compactValue: Boolean = false,
) {
    SectionCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
            )
            Text(
                text = value,
                style = if (compactValue) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        if (progress != null) ProgressBar(progress)
        Text(
            text = sub,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun SegmentedTabs(
    tabs: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        tabs.forEachIndexed { index, title ->
            val isSelected = index == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .clickable { onSelect(index) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun ConnBadge(state: UiState, modifier: Modifier = Modifier) {
    val green = Color(0xFF34C759)
    val orange = Color(0xFFFF9500)
    val (label, color) = when {
        state.connState == ConnState.CONNECTED && state.stale -> "응답 없음" to orange
        state.connState == ConnState.CONNECTED -> "연결됨" to green
        state.connState == ConnState.RECONNECTING -> "재연결 중…" to orange
        state.connState == ConnState.CONNECTING || state.connState == ConnState.AUTHENTICATING -> "연결 중…" to orange
        else -> "연결 안 됨" to MaterialTheme.colorScheme.error
    }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
fun StatusBanner(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Start,
        )
    }
}

private data class PowerDialogCopy(val title: String, val confirm: String)

private val POWER_DIALOGS = mapOf(
    "sleep" to PowerDialogCopy("PC를 절전할까요?", "절전"),
    "restart" to PowerDialogCopy("PC를 재시작할까요?", "재시작"),
    "shutdown" to PowerDialogCopy("PC를 종료할까요?", "종료"),
)

internal fun powerActionLabel(action: String): String = when (action) {
    "sleep" -> "절전"
    "restart" -> "재시작"
    "shutdown" -> "종료"
    "lock" -> "화면 잠금"
    else -> action
}

/** "3시간 (10,800초) 뒤 · 17:42:10 예정" */
internal fun delayDescription(delaySec: Long, nowMillis: Long = System.currentTimeMillis()): String {
    if (delaySec <= 0L) return "즉시 실행 (지연 없음)"
    val secText = String.format(java.util.Locale.US, "%,d", delaySec)
    return "${DelayParser.formatDuration(delaySec)} (${secText}초) 뒤 · ${AiPlanner.executionTimeText(delaySec, nowMillis)}"
}

/**
 * 2-step confirmation for destructive power actions with an exact delay and
 * computed local execution timestamp.
 */
@Composable
fun ConfirmPowerDialog(
    action: String,
    delaySec: Long,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val copy = POWER_DIALOGS[action] ?: return
    val label = powerActionLabel(action)
    val desc = if (delaySec > 0) {
        "${delayDescription(delaySec)}\n${label}됩니다. 그동안 '예약 취소'로 중단할 수 있습니다."
    } else {
        "지연 없이 즉시 ${label}됩니다."
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        title = { Text(copy.title, fontWeight = FontWeight.Bold) },
        text = { Text(desc, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 20.sp) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = copy.confirm,
                    color = if (action == "shutdown") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("취소", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}

/** Confirmation dialog for a tool call proposed by the AI agent. */
@Composable
fun ConfirmActionDialog(
    action: PlannedAction,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val desc = buildString {
        append(action.label)
        val args = action.argsSummary(220)
        if (args.isNotEmpty()) append("\n인자: ").append(args)
        if (action.powerAction != null) {
            append('\n').append(delayDescription(action.delaySec ?: 0L))
        }
        append("\n\n이 작업을 실행할까요?")
    }
    val danger = action.cmd == "fs.delete" || action.cmd == "proc.kill" ||
        action.cmd == "power.shutdown" || action.cmd == "power.restart"
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        title = { Text("실행 확인", fontWeight = FontWeight.Bold) },
        text = { Text(desc, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 20.sp) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = "실행",
                    color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("취소", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}
