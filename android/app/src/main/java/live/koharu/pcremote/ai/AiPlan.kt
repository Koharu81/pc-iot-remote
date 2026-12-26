package live.koharu.pcremote.ai

import live.koharu.pcremote.fmtBytes
import live.koharu.pcremote.fmtGhz
import live.koharu.pcremote.fmtPct
import live.koharu.pcremote.fmtRate
import live.koharu.pcremote.fmtUptime
import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.Telemetry
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Autonomy level for AI tool calls. */
enum class AutonomyMode(val key: String, val label: String, val desc: String) {
    SAFE(
        "safe",
        "안전(기본)",
        "읽기·조회·볼륨·미디어·클립보드·화면 입력·알림은 자동 실행, 전원·파일 쓰기/수정·셸·실행·삭제·종료는 확인 후 실행",
    ),
    DEVELOPER(
        "developer",
        "개발자 자동",
        "읽기·쓰기·수정·셸·실행은 자동 실행, 전원·삭제·프로세스 종료만 확인 후 실행",
    );

    companion object {
        fun fromKey(key: String?): AutonomyMode = entries.firstOrNull { it.key == key } ?: SAFE
    }
}

/** One validated remote-control or local-device action derived from model output. */
data class PlannedAction(
    val cmd: String,
    val args: JSONObject,
    val label: String,
    /** Confirmation requirement under the default SAFE mode (re-evaluated per mode at run time). */
    val needsConfirm: Boolean = false,
    /** "sleep" | "restart" | "shutdown" | "lock" when this is a power command. */
    val powerAction: String? = null,
    /** Explicit delay in seconds for power commands (already validated / defaulted). */
    val delaySec: Long? = null,
) {
    fun argsSummary(max: Int = 120): String {
        val keys = args.keys()
        val sb = StringBuilder()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "confirm") continue
            if (sb.isNotEmpty()) sb.append(", ")
            sb.append(k).append('=')
            val v = args.opt(k)?.toString() ?: "null"
            sb.append(if (v.length > 40) v.take(40) + "…" else v)
        }
        val s = sb.toString()
        return if (s.length > max) s.take(max) + "…" else s
    }

    fun isPowerCommand(): Boolean = powerAction != null
}

data class AiPlan(
    val reply: String,
    val actions: List<PlannedAction>,
    val parsedFromJson: Boolean,
    /** Non-null when the deterministic delay parser asked for a clarification. */
    val clarification: String? = null,
)

/** One step of the agent loop: either a tool call or the final answer. */
data class AiStep(
    val thought: String,
    val action: PlannedAction?,
    val final: Boolean,
    val reply: String,
    val error: String? = null,
)

/** A tool call + the result shown back to the model on the next step. */
data class StepExchange(val tool: String, val result: String)

data class DelayDecision(val action: PlannedAction?, val clarification: String?)

/**
 * Prompt building and response parsing for the on-device Gemini Nano agent.
 * Pure Kotlin (no Android deps) so it is unit-testable on the JVM and stays
 * deterministic regardless of model quality.
 */
object AiPlanner {
    const val MAX_ACTIONS = 6
    const val MAX_DELAY_SEC = 31_536_000L
    const val SOLID_DEFAULT_POWER_DELAY = 30L

    private val CONFIRM_ALWAYS = setOf("power.restart", "power.shutdown", "power.sleep", "fs.delete", "proc.kill")
    private val SAFE_CONFIRM_EXTRA = setOf(
        "fs.write", "fs.edit", "fs.mkdir", "fs.move", "shell.exec", "app.launch", "url.open", "update.apply",
    )
    private val POWER_CMDS = setOf("power.restart", "power.shutdown", "power.sleep", "power.lock")

    // ------------------------------------------------------------------ context

    fun telemetryContext(t: Telemetry?): String {
        if (t == null) return "PC에 연결되어 있지 않아 상태 정보가 없다."
        val sb = StringBuilder()
        sb.append("- 호스트: ${t.hostname}\n")
        val freq = fmtGhz(t.cpu.freqMhz)?.let { ", $it" } ?: ""
        sb.append("- CPU: ${fmtPct(t.cpu.percent)} (${t.cpu.cores}코어$freq)\n")
        sb.append("- RAM: ${fmtPct(t.ram.percent)} (${fmtBytes(t.ram.used)} / ${fmtBytes(t.ram.total)})\n")
        sb.append("- 디스크: ${fmtPct(t.disk.percent)} (${fmtBytes(t.disk.used)} / ${fmtBytes(t.disk.total)})\n")
        sb.append("- 네트워크: 다운로드 ${fmtRate(t.net.downKbps)}, 업로드 ${fmtRate(t.net.upKbps)}\n")
        sb.append("- 업타임: ${fmtUptime(t.uptime)}\n")
        val gpu = t.gpu
        if (gpu != null) {
            val util = gpu.util?.let { "${it.roundToInt()}%" } ?: "정보 없음"
            val temp = gpu.tempC?.let { "${it.roundToInt()}°C" } ?: "정보 없음"
            val vram = if (gpu.memUsedMb != null && gpu.memTotalMb != null) {
                String.format(Locale.US, "%.1f / %.1f GB", gpu.memUsedMb / 1024.0, gpu.memTotalMb / 1024.0)
            } else "정보 없음"
            sb.append("- GPU: ${gpu.name}, 사용률 $util, VRAM $vram, 온도 $temp\n")
        } else {
            sb.append("- GPU: 정보 없음 (${t.gpuError ?: "사유 없음"})\n")
        }
        t.volume?.let {
            sb.append("- 볼륨: ${it.level}%${if (it.muted) " (음소거)" else ""}\n")
        }
        return sb.toString().trimEnd()
    }

    fun scheduledContext(actions: List<ScheduledActionInfo>, nowMillis: Long = System.currentTimeMillis()): String {
        if (actions.isEmpty()) return "없음"
        val nowSec = nowMillis / 1000.0
        return actions.joinToString("\n") { a ->
            val remain = maxOf(0L, (a.executeAtUnix - nowSec).roundToLong())
            val label = when (a.action) {
                "restart" -> "재시작"
                "shutdown" -> "종료"
                "sleep" -> "절전"
                "lock" -> "잠금"
                else -> a.action
            }
            "- $label 예약: 남은 시간 ${DelayParser.formatDuration(remain)} (${clockTime((a.executeAtUnix * 1000).toLong()).substring(11)} 예정, id=${a.id})"
        }
    }

    /** "아침" | "낮" | "저녁" | "밤" | "새벽" from local hour. */
    fun timeLabel(nowMillis: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        return when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 0..5 -> "새벽"
            in 6..10 -> "아침"
            in 11..16 -> "낮"
            in 17..21 -> "저녁"
            else -> "밤"
        }
    }

    private fun clockTime(epochMillis: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = epochMillis }
        return String.format(
            Locale.US,
            "%04d-%02d-%02d %02d:%02d:%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND),
        )
    }

    /** "HH:mm:ss 예정" or "M월 d일 HH:mm:ss 예정" when the execution lands on another day. */
    fun executionTimeText(delaySec: Long, nowMillis: Long): String {
        val exec = Calendar.getInstance().apply { timeInMillis = nowMillis + delaySec * 1000 }
        val now = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val hms = String.format(
            Locale.US,
            "%02d:%02d:%02d",
            exec.get(Calendar.HOUR_OF_DAY),
            exec.get(Calendar.MINUTE),
            exec.get(Calendar.SECOND),
        )
        val sameDay = exec.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
            exec.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) "$hms 예정" else "${exec.get(Calendar.MONTH) + 1}월 ${exec.get(Calendar.DAY_OF_MONTH)}일 $hms 예정"
    }

    // ------------------------------------------------------------------ prompts

    private fun commandList(): String = """
        - volume.set    {"cmd":"volume.set","value":0~100 정수}
        - volume.step   {"cmd":"volume.step","delta":-100~100 정수}
        - volume.mute   {"cmd":"volume.mute","value":true 또는 false}
        - media.play_pause / media.prev / media.next  (인자 없음)
        - clipboard.set {"cmd":"clipboard.set","text":"복사할 텍스트"}
        - power.lock {"cmd":"power.lock","delay_sec":초} / power.cancel / power.status
        - power.sleep / power.restart / power.shutdown {"cmd":"power.sleep","delay_sec":초}  (delay_sec: 0~31536000 정수 초, 생략 가능)
        - shell.exec    {"cmd":"shell.exec","command":"명령","shell":"powershell"|"cmd"|"sh","cwd":"경로","timeout_sec":1~120}
        - fs.list       {"cmd":"fs.list","path":"경로","depth":1~4}
        - fs.read       {"cmd":"fs.read","path":"경로","offset_line":1부터,"max_lines":1~2000}
        - fs.write      {"cmd":"fs.write","path":"경로","content":"내용","create_dirs":true|false}
        - fs.edit       {"cmd":"fs.edit","path":"경로","old_text":"찾을 문자열","new_text":"바꿀 문자열","replace_all":true|false}
        - fs.mkdir {"cmd":"fs.mkdir","path":"경로"} / fs.move {"cmd":"fs.move","src":"원본","dst":"대상"} / fs.delete {"cmd":"fs.delete","path":"경로","recursive":true|false}
        - proc.list     {"cmd":"proc.list","filter":"이름 일부","limit":1~500}
        - proc.kill     {"cmd":"proc.kill","pid":정수} 또는 {"cmd":"proc.kill","name":"프로세스명"}
        - app.launch    {"cmd":"app.launch","target":"exe 경로·이름·URL·폴더","args":["인자"]}
        - url.open      {"cmd":"url.open","url":"https://..."}
        - screen.capture {"cmd":"screen.capture"}  (현재 화면 1장 캡처 — 이미지는 텍스트 모델이 볼 수 없고 크기·용량만 돌려준다)
        - mouse.move    {"cmd":"mouse.move","x":0~1,"y":0~1} (절대) 또는 {"cmd":"mouse.move","dx":정수,"dy":정수} (상대)
          ("monitor":0~15 인덱스를 함께 넣으면 x·y는 그 모니터 내부 기준 0~1)
        - mouse.click   {"cmd":"mouse.click","button":"left"|"right"|"middle","double":false}
        - mouse.down / mouse.up {"cmd":"mouse.down","button":"left"} / mouse.scroll {"cmd":"mouse.scroll","dy":정수,"dx":정수}
        - key.type      {"cmd":"key.type","text":"입력할 텍스트 (한글 가능)"}
        - key.press     {"cmd":"key.press","combo":"Ctrl+C","Ctrl+V","Alt+Tab","Win+D","Enter","Backspace","Tab","Esc","ArrowUp","F1" 등}
        - update.check / update.apply
        - notifications.list {"cmd":"notifications.list","app":"카톡","limit":10} / notifications.summarize {"cmd":"notifications.summarize","app":"디코"}
          (이 기기의 최근 알림 최대 150건 링버퍼. app은 "카톡","디코","인스타","문자","지메일","유튜브" 같은 별칭 또는 앱 이름)
    """.trimIndent()

    // ------------------------------------------------------------------ compact Nano prompt

    /**
     * Tiny tool list that fits comfortably in Gemini Nano's token budget
     * (~4,000 tokens total on AICore devices). The v3.0.0 step prompt sent the
     * full prose command list + 10 verbose rules + long history, which pushed
     * the input past/against Nano's context window and made the model answer
     * "요청을 이해하지 못했습니다" or emit broken JSON.
     */
    private val COMPACT_TOOLS = """
        volume.set{value:0-100} volume.step{delta} volume.mute{value:true|false} media.play_pause media.prev media.next
        power.restart{delay_sec?} power.shutdown{delay_sec?} power.sleep{delay_sec?} power.lock{delay_sec?} power.cancel power.status
        notifications.list{app?} notifications.summarize{app?}
        fs.list{path?,depth?} fs.read{path,offset_line?,max_lines?} fs.write{path,content,create_dirs?} fs.edit{path,old_text,new_text,replace_all?} fs.mkdir{path} fs.move{src,dst} fs.delete{path,recursive?}
        shell.exec{command,shell?,cwd?,timeout_sec?} proc.list{filter?,limit?} proc.kill{pid|name}
        app.launch{target,args?} url.open{url} screen.capture{} mouse.move{x,y|dx,dy,monitor?} mouse.click{button,double?}
        mouse.down|mouse.up{button} mouse.scroll{dy,dx?} key.type{text} key.press{combo} clipboard.set{text} update.check update.apply
    """.trimIndent()

    private val COMPACT_CORE_TOOLS = """
        volume.set{value} volume.step{delta} volume.mute{value} media.play_pause media.prev media.next
        power.restart{delay_sec?} power.shutdown{delay_sec?} power.sleep{delay_sec?} power.lock{delay_sec?} power.cancel power.status
        notifications.list{app?} notifications.summarize{app?} fs.list{path?} fs.read{path} fs.edit{path,old_text,new_text} fs.write{path,content}
        shell.exec{command} proc.list{filter?} proc.kill{pid|name} app.launch{target} url.open{url} screen.capture{}
        mouse.move{x,y|dx,dy} mouse.click{button} mouse.scroll{dy} key.type{text} key.press{combo} clipboard.set{text}
    """.trimIndent()

    private val COMPACT_EXAMPLES = """
        예시:
        사용자: 안녕? → {"final":true,"reply":"안녕하세요! 무엇을 도와드릴까요?"}
        사용자: 볼륨 30으로 해줘 → {"action":{"cmd":"volume.set","value":30}}
        사용자: 3시간 뒤 재시작 → {"action":{"cmd":"power.restart","delay_sec":10800}}
        사용자: 카톡 알림 요약해줘 → {"action":{"cmd":"notifications.summarize","app":"카톡"}}
    """.trimIndent()

    /** One-line PC state so the prompt stays tiny. */
    fun compactTelemetry(t: Telemetry?): String {
        if (t == null) return "PC에 연결되어 있지 않아 상태 정보가 없다."
        val sb = StringBuilder()
        sb.append(t.hostname.ifBlank { "PC" })
        sb.append(" · CPU ").append(fmtPct(t.cpu.percent))
        sb.append(" · RAM ").append(fmtPct(t.ram.percent)).append(" (").append(fmtBytes(t.ram.used)).append(" / ").append(fmtBytes(t.ram.total)).append(")")
        sb.append(" · 디스크 ").append(fmtPct(t.disk.percent))
        sb.append(" · 네트워크 ↓").append(fmtRate(t.net.downKbps)).append(" ↑").append(fmtRate(t.net.upKbps))
        sb.append(" · 업타임 ").append(fmtUptime(t.uptime))
        sb.append(" · GPU ")
        val gpu = t.gpu
        if (gpu != null) {
            sb.append(gpu.name)
            gpu.util?.let { sb.append(" ").append(it.roundToInt()).append("%") }
            gpu.tempC?.let { sb.append(" ").append(it.roundToInt()).append("°C") }
            if (gpu.memUsedMb != null && gpu.memTotalMb != null) {
                sb.append(String.format(Locale.US, " VRAM %.1f/%.1fGB", gpu.memUsedMb / 1024.0, gpu.memTotalMb / 1024.0))
            }
        } else {
            sb.append("정보 없음(").append(t.gpuError ?: "사유 없음").append(")")
        }
        t.volume?.let { sb.append(" · 볼륨 ").append(it.level).append("%").append(if (it.muted) "(음소거)" else "") }
        return sb.toString()
    }

    /** Short scheduled-power line(s), e.g. "재시작 예약 · 남은 3시간 (18:00:00 예정, id=1-1)". */
    fun compactScheduled(actions: List<ScheduledActionInfo>, nowMillis: Long = System.currentTimeMillis(), ultra: Boolean = false): String {
        if (actions.isEmpty()) return "없음"
        val nowSec = nowMillis / 1000.0
        return actions.joinToString(" / ") { a ->
            val remain = maxOf(0L, (a.executeAtUnix - nowSec).roundToLong())
            val label = when (a.action) {
                "restart" -> "재시작"
                "shutdown" -> "종료"
                "sleep" -> "절전"
                "lock" -> "잠금"
                else -> a.action
            }
            if (ultra) "$label 예약 ${DelayParser.formatDuration(remain)} 뒤"
            else "$label 예약 · 남은 ${DelayParser.formatDuration(remain)} (${clockTime((a.executeAtUnix * 1000).toLong()).substring(11)} 예정, id=${a.id})"
        }
    }

    /** Tiny dedicated prompt for notification summaries (same shape as the working title prompt). */
    fun buildNotificationSummaryPrompt(notifications: String): String = """
        다음은 폰에 온 알림 목록이다. 중요한 것 위주로 한국어 3~6줄로 핵심만 요약해라.
        광고·잡음은 생략하고 번호·머리말·설명 없이 요약 내용만 출력하라.

        ${notifications.take(1600)}
    """.trimIndent()

    /** Single-shot prompt (legacy + general chat). */
    fun buildPrompt(userText: String, telemetry: Telemetry?): String =
        """
        너는 Windows PC를 제어하고 일반 대화도 돕는 로컬 AI 비서다. 아래 허용된 명령으로 사용자의 한국어 요청을 JSON 객체 하나로 변환하라.

        출력은 JSON 객체 하나만. 설명, 인사, 코드펜스 금지.
        형식: {"reply":"한국어 답변","actions":[{"cmd":"...", ...인자}]}
        - PC 조작이 필요 없는 일반 질문·코딩·번역·글쓰기·잡담은 actions를 []로 두고 reply에 자연스러운 한국어로 답하라.

        허용 명령:
        ${commandList()}

        규칙:
        - 명령이 여러 개면 actions 배열에 요청한 순서대로 최대 ${MAX_ACTIONS}개까지 넣어라.
        - "3시간 뒤 재시작" → {"cmd":"power.restart","delay_sec":10800}, "30분 후 종료" → {"cmd":"power.shutdown","delay_sec":1800}, "10초 뒤 잠금" → {"cmd":"power.lock","delay_sec":10}. 시간을 말하면 delay_sec를 반드시 넣어라.
        - 종료·재시작 예약을 취소해 달라는 요청은 power.cancel, 미디어 정지는 media.play_pause.
        - 상태 요약·진단·질문에는 actions를 []로 두고 reply에만 한국어로 답하라.
        - 허용 목록에 없는 요청이면 actions를 []로 두고 reply에 할 수 없다고 적어라.
        - "볼륨 0"은 volume.set value 0, "음소거"는 volume.mute value true.

        [현재 PC 상태]
        ${telemetryContext(telemetry)}

        [사용자 요청]
        $userText
        """.trimIndent()

    /**
     * Multi-step agent prompt: one tiny JSON step per call. General chat and tool
     * calls live in the same conversation; only PC/device work becomes a tool call.
     *
     * Kept deliberately short (Gemini Nano has a ~4,000-token window shared with
     * the output, and it follows a small prompt far better than a giant schema).
     * [compact] drops examples and conversation context for a hard token squeeze.
     */
    fun buildStepPrompt(
        userRequest: String,
        history: List<StepExchange>,
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        nowMillis: Long,
        autonomy: AutonomyMode,
        conversationContext: String,
        compact: Boolean = false,
    ): String {
        val autonomyRule = if (compact) {
            if (autonomy == AutonomyMode.DEVELOPER) "모드: 개발자 자동 (전원·삭제·종료만 확인)"
            else "모드: 안전 (전원·쓰기·셸·실행·삭제는 확인)"
        } else {
            when (autonomy) {
                AutonomyMode.SAFE -> "자율성 모드: ${autonomy.label}. 일반 대화·질문·상태 설명은 도구 없이 최종 답변. 읽기·조회·볼륨·미디어·알림은 자동, 파일 쓰기·셸·실행·삭제·전원은 확인 후 실행."
                AutonomyMode.DEVELOPER -> "자율성 모드: ${autonomy.label}. 일반 대화·질문·상태 설명은 도구 없이 최종 답변. 파일 쓰기·셸·실행은 자동, 전원·삭제·프로세스 종료만 확인 후 실행."
            }
        }
        val maxHistory = if (compact) 1 else 3
        val maxResult = if (compact) 320 else 600
        val historyText = if (history.isEmpty()) "(없음)" else history.takeLast(maxHistory).mapIndexed { i, ex ->
            "${i + 1}. ${ex.tool} → ${ex.result.take(maxResult)}"
        }.joinToString("\n")
        val convoRaw = conversationContext.trim()
        val convo = when {
            compact -> "(생략)"
            convoRaw.isEmpty() -> "(없음)"
            else -> convoRaw.lines().takeLast(4).joinToString("\n") { it.take(120) }
        }
        val tools = if (compact) COMPACT_CORE_TOOLS else COMPACT_TOOLS
        val examples = if (compact) "" else "\n$COMPACT_EXAMPLES\n"
        val scheduledText = compactScheduled(scheduled, nowMillis, ultra = compact)
        val request = if (compact) userRequest.take(600) else userRequest
        // v7.1.0: app launch must use app.launch (never fs.*), websites url.open.
        // Compact keeps a terser line so the whole prompt stays under 1.8 KB.
        val chatRule = if (compact) {
            "일반 대화·질문·설명·코딩은 도구 없이 최종 답변. 도구는 한 단계에 하나."
        } else {
            "일반 대화·질문·요약·설명·코딩은 도구 없이 최종 답변으로 답한다. 도구는 한 단계에 하나, 결과는 [도구 실행 기록]으로 다시 온다."
        }
        val appRule = if (compact) {
            "앱은 app.launch, 웹은 url.open(fs.* 금지). 바탕화면/다운로드/문서/사진/홈 자동. 파일(.txt 등)=fs.write, 폴더=fs.mkdir."
        } else {
            "앱 실행('열어줘/켜줘/실행')은 fs.* 금지, 반드시 app.launch 사용. 웹사이트는 url.open 사용.\n경로의 바탕화면/다운로드/문서/사진/홈은 실제 사용자 폴더로 자동 변환된다.\n파일(.txt 등 확장자)=fs.write(content 포함), 폴더=fs.mkdir."
        }
        return """
            너는 Windows PC 리모컨 AI다. 한국어로 답한다. 출력은 JSON 객체 하나만.
            - 도구 호출: {"thought":"짧은 이유","action":{"cmd":"이름",...인자}}
            - 최종 답변: {"final":true,"reply":"사용자에게 보여줄 한국어 답변"}
            $chatRule
            $autonomyRule
            $appRule
            도구(이름{인자}):
            $tools
            $examples
            [현재 시각] ${clockTime(nowMillis)} · ${timeLabel(nowMillis)}
            [현재 PC 상태] ${compactTelemetry(telemetry)}
            [예약된 전원 작업] $scheduledText
            [이전 대화 맥락]
            $convo
            [사용자 요청]
            $request
            [도구 실행 기록]
            $historyText
            다음 단계를 JSON 객체 하나로만 출력하라.
        """.trimIndent()
    }

    /** Prompt for the dynamic suggestion chips shown under the AI input. */
    fun buildSuggestionsPrompt(
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        lastSummary: String,
        nowMillis: Long,
        notificationCount: Int,
    ): String = """
        너는 PC 리모컨 앱의 추천 질문 생성기다. 아래 현재 상황에 맞춰 사용자가 다음에 누르면 좋을 짧은 한국어 요청 4개를 JSON 문자열 배열 하나로만 출력하라.
        형식: ["...","...","...","..."]
        규칙:
        - 정확히 4개, 각 20자 이내, 따옴표·이모지·번호·설명 금지.
        - 지금 PC 상태·예약 작업·시간대·최근 명령과 직접 관련 있어야 한다.
        - 예: 음소거 중이면 "음소거 풀어줘", CPU/GPU가 높으면 "프로세스 상위 목록 보여줘", 예약 작업이 있으면 "전원 예약 취소해줘", 알림이 있으면 "방금 온 알림 정리해줘".
        - PC 제어뿐 아니라 일반 질문(오늘 할 일 정리해줘 등)도 1개까지 섞어도 좋다.

        [현재 시각] ${clockTime(nowMillis)} · ${timeLabel(nowMillis)}
        [최근 알림 수] ${notificationCount}건
        [최근 AI 명령/결과] ${lastSummary.ifBlank { "없음" }.take(300)}
        [현재 PC 상태]
        ${telemetryContext(telemetry)}
        [예약된 전원 작업]
        ${scheduledContext(scheduled, nowMillis)}
    """.trimIndent()

    // ------------------------------------------------------------------ parsing

    fun parseResponse(raw: String, userRequest: String = ""): AiPlan {
        val text = raw.trim()
        val obj = parseJsonObjectLenient(text)
        if (obj == null) {
            return AiPlan(reply = cleanPlainText(text).take(4000), actions = emptyList(), parsedFromJson = false)
        }
        val reply = optText(obj, "reply", "answer", "message", "text", "response", "content").take(4000)
        val actions = ArrayList<PlannedAction>()
        val arr = obj.optJSONArray("actions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (actions.size >= MAX_ACTIONS) break
                val item = toActionObject(arr.opt(i))?.let { normalizeActionObject(it, obj) } ?: continue
                toAction(item)?.let { actions.add(guardFileAction(it, userRequest)) }
            }
        } else if (actions.isEmpty()) {
            extractActionObject(obj)?.let { toAction(it)?.let { a -> actions.add(guardFileAction(a, userRequest)) } }
        }
        return AiPlan(reply = reply, actions = actions, parsedFromJson = true)
    }

    /** Parse one agent step response. Plain prose is treated as a final general-chat answer. */
    fun parseStepResponse(raw: String, userRequest: String = ""): AiStep {
        val text = stripCodeFence(raw.trim())
        val obj = parseJsonObjectLenient(text)
        if (obj == null) {
            // Not JSON → keep the model's natural Korean answer as a final reply.
            val plain = cleanPlainText(text)
            if (plain.isBlank()) {
                return AiStep(thought = "", action = null, final = false, reply = "", error = "빈 응답")
            }
            return AiStep(thought = "", action = null, final = true, reply = plain.take(4000))
        }
        val thought = optText(obj, "thought", "reasoning", "reason").take(300)
        val isFinal = optBool(obj, "final") || optBool(obj, "done")
        val reply = optText(obj, "reply", "answer", "message", "text", "response", "content")

        val actionObj = extractActionObject(obj)

        if (isFinal || actionObj == null) {
            // legacy single-shot shape {"reply":..., "actions":[...]} → continue as a tool step
            val legacy = obj.optJSONArray("actions")
            if (!isFinal && legacy != null && legacy.length() > 0) {
                val item = toActionObject(legacy.opt(0))?.let { normalizeActionObject(it, obj) }
                if (item != null) {
                    val a = toAction(item)
                    if (a != null) return AiStep(thought, guardFileAction(a, userRequest), final = false, reply = "")
                    val cmd = optText(item, "cmd", "name", "tool", "command")
                    return AiStep(thought, null, final = false, reply = "", error = "사용할 수 없거나 인자가 잘못된 도구입니다: $cmd")
                }
            }
            if (reply.isNotBlank()) {
                return AiStep(thought, null, final = true, reply = reply.take(4000))
            }
            if (isFinal) {
                return AiStep(thought, null, final = true, reply = "완료했습니다.")
            }
            // Parsed JSON without usable reply/action → report a parse error so the
            // caller can retry or fall back (its raw text is kept for diagnostics).
            return AiStep(thought, null, final = false, reply = "", error = "응답에 reply 또는 action 이 없습니다.")
        }

        val cmd = normalizeCmd(optText(actionObj, "cmd", "name", "tool", "command"))
        if (cmd.isEmpty()) {
            return AiStep(thought, null, final = false, reply = "", error = "도구 호출에 cmd 가 없습니다.")
        }
        val action = toAction(actionObj)
            ?: return AiStep(thought, null, final = false, reply = "", error = "사용할 수 없거나 인자가 잘못된 도구입니다: $cmd")
        return AiStep(thought, guardFileAction(action, userRequest), final = false, reply = "")
    }

    // ------------------------------------------------------------------ v7.1.2 file vs folder guardrail

    private val EXPLICIT_FOLDER_WORDS = Regex("(폴더|디렉터리|디렉토리|folder|directory)", RegexOption.IGNORE_CASE)

    /** True when the last path segment looks like a file name ("바탕화면/hello.txt", "notes.md"). */
    internal fun looksLikeFilePath(path: String): Boolean {
        val seg = path.trim().trimEnd('/', '\\', ' ').substringAfterLast('/').substringAfterLast('\\')
        val dot = seg.lastIndexOf('.')
        if (dot <= 0 || dot >= seg.length - 1) return false
        return seg.substring(dot + 1).lowercase() in LocalIntentRouter.FILE_CREATE_EXTENSIONS
    }

    /**
     * v7.1.2: Gemini Nano kept answering `fs.mkdir(path="바탕화면/hello.txt")` for
     * "hello.txt 만들어줘" and created a folder with the file's name. A fs.mkdir whose
     * path is clearly a file (known extension, no explicit 폴더/디렉터리 request) is
     * rewritten to `fs.write(path, content, create_dirs=true)` before it can run.
     */
    internal fun guardFileAction(action: PlannedAction, userRequest: String = ""): PlannedAction {
        if (action.cmd != "fs.mkdir") return action
        val path = action.args.optString("path")
        if (!looksLikeFilePath(path)) return action
        if (EXPLICIT_FOLDER_WORDS.containsMatchIn(userRequest)) return action
        val content = LocalIntentRouter.extractRequestedFileContent(userRequest)
        val args = JSONObject()
            .put("path", path)
            .put("content", content)
            .put("create_dirs", true)
        val write = PlannedAction("fs.write", args, "파일 쓰기: ${oneLine(path, 44)} (${content.length}자)")
        return write.copy(needsConfirm = requiresConfirmation(write, AutonomyMode.SAFE))
    }

    /** Pull the action object out of common Nano JSON shapes. */
    private fun extractActionObject(obj: JSONObject): JSONObject? {
        for (key in listOf("action", "tool", "call", "function", "tool_call", "toolCall", "function_call")) {
            if (!obj.has(key) || obj.isNull(key)) continue
            when (val v = obj.opt(key)) {
                is JSONObject -> return normalizeActionObject(v, obj)
                is String -> {
                    if (v.isBlank()) continue
                    val out = JSONObject().put("cmd", v.trim())
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k !in ACTION_WRAPPER_KEYS) out.put(k, obj.opt(k))
                    }
                    return out
                }
                is JSONArray -> if (v.length() > 0) return toActionObject(v.opt(0))?.let { normalizeActionObject(it, obj) }
            }
        }
        if (obj.has("cmd") || obj.has("name")) return obj
        val arr = obj.optJSONArray("actions")
        if (arr != null && arr.length() > 0) return toActionObject(arr.opt(0))?.let { normalizeActionObject(it, obj) }
        return null
    }

    private fun toActionObject(v: Any?): JSONObject? = when (v) {
        is JSONObject -> v
        is String -> if (v.isBlank()) null else JSONObject().put("cmd", v.trim())
        else -> null
    }

    /** {"name":"volume.set","arguments":{"value":30}} → {"cmd":"volume.set","value":30}. */
    private fun normalizeActionObject(action: JSONObject, parent: JSONObject): JSONObject {
        val name = optText(action, "cmd", "name", "tool", "function", "method")
        if (name.isEmpty()) return action
        val argsVal = action.opt("arguments") ?: action.opt("args") ?: action.opt("parameters") ?: action.opt("params")
        val argsObj: JSONObject? = when (argsVal) {
            is JSONObject -> trimJsonKeys(argsVal) as JSONObject
            is String -> (runCatching { JSONObject(argsVal) }.getOrNull() ?: runCatching { JSONObject(repairJson(argsVal, false)) }.getOrNull())
                ?.let { trimJsonKeys(it) as JSONObject }
            else -> null
        }
        if (argsObj == null) {
            if (!action.has("cmd")) action.put("cmd", name)
            return action
        }
        val out = JSONObject().put("cmd", name)
        val keys = argsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out.put(k, argsObj.opt(k))
        }
        // keep flat siblings that are not wrapper/args keys
        val akeys = action.keys()
        while (akeys.hasNext()) {
            val k = akeys.next()
            if (k !in ACTION_WRAPPER_KEYS && k !in setOf("arguments", "args", "parameters", "params", "name", "method") && !out.has(k)) {
                out.put(k, action.opt(k))
            }
        }
        return out
    }

    /** Validate one model-proposed action against the server's command schema. */
    fun toAction(item: JSONObject): PlannedAction? {
        val clean = trimJsonKeys(item) as JSONObject
        val cmd = normalizeCmd(optText(clean, "cmd", "name", "tool", "command"))
        if (cmd.isEmpty()) return null
        val action = buildAction(cmd, clean) ?: return null
        return action.copy(needsConfirm = requiresConfirmation(action, AutonomyMode.SAFE))
    }

    /**
     * v7.1.0: recursively trim leading/trailing whitespace from JSON object keys.
     * Gemini Nano often emits `" args": {" path": "바탕화면"}` (space after the quote),
     * which used to drop the args object and fail with "사용할 수 없거나 인자가 잘못된 도구입니다".
     * String values are left untouched (content/text keep their exact whitespace).
     */
    internal fun trimJsonKeys(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val out = JSONObject()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out.put(k.trim(), trimJsonKeys(value.opt(k)))
            }
            out
        }
        is JSONArray -> {
            val arr = JSONArray()
            for (i in 0 until value.length()) arr.put(trimJsonKeys(value.opt(i)))
            arr
        }
        else -> value
    }

    private val ACTION_WRAPPER_KEYS = setOf(
        "action", "tool", "call", "function", "tool_call", "toolCall", "function_call",
        "thought", "reasoning", "reason", "final", "done",
        "reply", "answer", "message", "text", "response", "content", "actions",
    )

    /** Normalize common Nano cmd spelling variants to the server's dotted command names. */
    internal fun normalizeCmd(raw: String): String {
        val c = raw.trim().lowercase()
        return CMD_ALIASES[c] ?: c
    }

    private val CMD_ALIASES = mapOf(
        "volume_set" to "volume.set", "setvolume" to "volume.set", "volume.setlevel" to "volume.set",
        "volume_step" to "volume.step", "volumestep" to "volume.step", "volume_up" to "volume.up", "volume.increase" to "volume.up", "raise_volume" to "volume.up",
        "volume_down" to "volume.down", "volume.decrease" to "volume.down", "lower_volume" to "volume.down",
        "volume_mute" to "volume.mute", "volumemute" to "volume.mute", "mute" to "volume.mute",
        "unmute" to "volume.unmute", "volume_unmute" to "volume.unmute", "volume_unmute_toggle" to "volume.unmute",
        "media.play" to "media.play_pause", "media.pause" to "media.play_pause", "media.toggle" to "media.play_pause", "play_pause" to "media.play_pause", "media.next_track" to "media.next", "next_track" to "media.next", "media.previous" to "media.prev", "previous_track" to "media.prev",
        "power.reboot" to "power.restart", "reboot" to "power.restart", "restart" to "power.restart",
        "shutdown" to "power.shutdown", "power.poweroff" to "power.shutdown", "sleep" to "power.sleep", "lock" to "power.lock",
        "power.cancel_scheduled" to "power.cancel", "power.unschedule" to "power.cancel",
        "notification.list" to "notifications.list", "notifications.list_all" to "notifications.list",
        "notification.summarize" to "notifications.summarize", "notifications.summary" to "notifications.summarize",
        "process.list" to "proc.list", "process.kill" to "proc.kill",
        "file.list" to "fs.list", "file.read" to "fs.read", "file.write" to "fs.write", "file.edit" to "fs.edit", "file.delete" to "fs.delete", "file.mkdir" to "fs.mkdir", "file.move" to "fs.move",
        "keyboard.type" to "key.type", "type" to "key.type", "keyboard.press" to "key.press", "press" to "key.press",
        "launch.app" to "app.launch", "open.url" to "url.open", "screenshot" to "screen.capture", "screen.screenshot" to "screen.capture",
        "clipboard.copy" to "clipboard.set", "set.clipboard" to "clipboard.set",
        "shell" to "shell.exec", "exec" to "shell.exec", "command" to "shell.exec",
    )

    private fun buildAction(cmd: String, item: JSONObject): PlannedAction? {
        return when (cmd) {
            "volume.set" -> {
                val raw = optNumberAny(item, "value", "level", "volume", "percent", "target") ?: return null
                val v = clampInt(raw, 0, 100) ?: return null
                PlannedAction(cmd, JSONObject().put("value", v), "볼륨 ${v}%로 설정")
            }
            "volume.step", "volume.up", "volume.down" -> {
                val d = when (cmd) {
                    "volume.up" -> 10
                    "volume.down" -> -10
                    else -> {
                        val rawDelta = optNumberAny(item, "delta", "amount", "step", "value")
                        if (rawDelta != null) {
                            clampInt(rawDelta, -100, 100) ?: return null
                        } else {
                            when (optText(item, "direction", "dir").lowercase()) {
                                "up", "increase", "올림", "키움" -> 10
                                "down", "decrease", "내림", "줄임" -> -10
                                else -> return null
                            }
                        }
                    }
                }
                if (d == 0) return null
                val sign = if (d > 0) "+" else ""
                PlannedAction("volume.step", JSONObject().put("delta", d), "볼륨 $sign${d}%")
            }
            "volume.mute", "volume.unmute" -> {
                val muted = if (cmd == "volume.unmute") false else (optBoolLike(item, "value", "mute", "muted", "enabled", "on") ?: return null)
                PlannedAction("volume.mute", JSONObject().put("value", muted), if (muted) "음소거 켜기" else "음소거 해제")
            }
            "media.play_pause" -> PlannedAction(cmd, JSONObject(), "재생/일시정지")
            "media.prev" -> PlannedAction(cmd, JSONObject(), "이전 트랙")
            "media.next" -> PlannedAction(cmd, JSONObject(), "다음 트랙")
            "clipboard.set" -> {
                val text = optRawText(item, "text", "content", "value")
                if (text.isBlank() || text.length > 100_000) return null
                PlannedAction(cmd, JSONObject().put("text", text), "클립보드로 텍스트 전송 (${text.length}자)")
            }
            "power.status" -> PlannedAction(cmd, JSONObject(), "예약된 전원 작업 확인")
            "power.cancel" -> PlannedAction(cmd, JSONObject(), "예약 종료·재시작 취소")
            "power.lock" -> {
                val delay = parseDelayArg(item, default = 0L) ?: return null
                val args = JSONObject().put("delay_sec", delay)
                PlannedAction(cmd, args, powerLabel("lock", delay), needsConfirm = false, powerAction = "lock", delaySec = delay)
            }
            "power.sleep", "power.restart", "power.shutdown" -> {
                val action = cmd.removePrefix("power.")
                val default = if (action == "sleep") 0L else SOLID_DEFAULT_POWER_DELAY
                val delay = parseDelayArg(item, default = default) ?: return null
                val args = JSONObject().put("delay_sec", delay)
                val a = PlannedAction(
                    cmd, args, powerLabel(action, delay),
                    needsConfirm = true, powerAction = action, delaySec = delay,
                )
                a.copy(needsConfirm = requiresConfirmation(a, AutonomyMode.SAFE))
            }
            // -------------------------------------------------------------- shell
            "shell.exec" -> {
                val command = item.optString("command", "").trim()
                if (command.isBlank() || command.length > 32_000) return null
                val args = JSONObject().put("command", command)
                val shell = item.optString("shell", "").trim().lowercase()
                if (shell == "powershell" || shell == "cmd" || shell == "sh") args.put("shell", shell)
                val cwd = item.optString("cwd", "").trim()
                if (cwd.isNotEmpty()) args.put("cwd", cwd)
                val timeout = optNumber(item, "timeout_sec")?.let { clampInt(it, 1, 120) }
                if (timeout != null) args.put("timeout_sec", timeout)
                PlannedAction(cmd, args, "터미널 실행: ${oneLine(command, 44)}")
            }
            // -------------------------------------------------------------- filesystem
            "fs.list" -> {
                val args = JSONObject()
                val path = item.optString("path", "").trim()
                if (path.isNotEmpty()) args.put("path", path)
                optNumber(item, "depth")?.let { clampInt(it, 1, 4)?.let { d -> args.put("depth", d) } }
                PlannedAction(cmd, args, "폴더 목록: ${oneLine(path.ifEmpty { "." }, 44)}")
            }
            "fs.read" -> {
                val path = item.optString("path", "").trim()
                if (path.isEmpty()) return null
                val args = JSONObject().put("path", path)
                optNumber(item, "offset_line")?.let { clampInt(it, 1, 10_000_000)?.let { n -> args.put("offset_line", n) } }
                optNumber(item, "max_lines")?.let { clampInt(it, 1, 2000)?.let { n -> args.put("max_lines", n) } }
                PlannedAction(cmd, args, "파일 읽기: ${oneLine(path, 44)}")
            }
            "fs.write" -> {
                val path = item.optString("path", "").trim()
                if (path.isEmpty() || !item.has("content") || item.isNull("content")) return null
                val content = item.optString("content", "")
                if (content.length > 8_000_000) return null
                val args = JSONObject().put("path", path).put("content", content)
                if (item.optBoolean("create_dirs", false)) args.put("create_dirs", true)
                PlannedAction(cmd, args, "파일 쓰기: ${oneLine(path, 44)} (${content.length}자)")
            }
            "fs.edit" -> {
                val path = item.optString("path", "").trim()
                val oldText = item.optString("old_text", "")
                if (path.isEmpty() || oldText.isEmpty() || !item.has("new_text") || item.isNull("new_text")) return null
                val newText = item.optString("new_text", "")
                val args = JSONObject().put("path", path).put("old_text", oldText).put("new_text", newText)
                if (item.optBoolean("replace_all", false)) args.put("replace_all", true)
                PlannedAction(cmd, args, "파일 수정: ${oneLine(path, 44)}")
            }
            "fs.mkdir" -> {
                val path = item.optString("path", "").trim()
                if (path.isEmpty()) return null
                PlannedAction(cmd, JSONObject().put("path", path), "폴더 생성: ${oneLine(path, 44)}")
            }
            "fs.move" -> {
                val src = item.optString("src", "").trim()
                val dst = item.optString("dst", "").trim()
                if (src.isEmpty() || dst.isEmpty()) return null
                PlannedAction(cmd, JSONObject().put("src", src).put("dst", dst), "이동: ${oneLine(src, 24)} → ${oneLine(dst, 24)}")
            }
            "fs.delete" -> {
                val path = item.optString("path", "").trim()
                if (path.isEmpty()) return null
                val args = JSONObject().put("path", path)
                if (item.optBoolean("recursive", false)) args.put("recursive", true)
                PlannedAction(cmd, args, "삭제: ${oneLine(path, 44)}")
            }
            // -------------------------------------------------------------- processes
            "proc.list" -> {
                val args = JSONObject()
                val filter = item.optString("filter", "").trim()
                if (filter.isNotEmpty()) args.put("filter", filter)
                optNumber(item, "limit")?.let { clampInt(it, 1, 500)?.let { n -> args.put("limit", n) } }
                PlannedAction(cmd, args, if (filter.isEmpty()) "프로세스 목록" else "프로세스 목록 (${oneLine(filter, 20)})")
            }
            "proc.kill" -> {
                val args = JSONObject()
                val pid = item.optString("pid", "").trim().toIntOrNull() ?: optNumber(item, "pid")?.toInt()
                val name = item.optString("name", "").trim()
                if (pid != null && pid > 0) args.put("pid", pid) else if (name.isNotEmpty()) args.put("name", name) else return null
                PlannedAction(cmd, args, "프로세스 종료: ${oneLine(name.ifEmpty { "pid $pid" }, 30)}")
            }
            // -------------------------------------------------------------- launch / url
            "app.launch" -> {
                val target = item.optString("target", "").trim()
                if (target.isEmpty()) return null
                val args = JSONObject().put("target", target)
                when (val a = item.opt("args")) {
                    is JSONArray -> {
                        val arr = JSONArray()
                        for (i in 0 until a.length()) arr.put(a.optString(i, ""))
                        if (arr.length() > 0) args.put("args", arr)
                    }
                    is String -> if (a.isNotBlank()) args.put("args", a)
                }
                PlannedAction(cmd, args, "앱 실행: ${oneLine(target, 40)}")
            }
            "url.open" -> {
                val url = item.optString("url", "").trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) return null
                PlannedAction(cmd, JSONObject().put("url", url), "브라우저 열기: ${oneLine(url, 40)}")
            }
            // -------------------------------------------------------------- screen / input
            "screen.capture" -> {
                val args = JSONObject()
                optNumber(item, "quality")?.let { clampInt(it, 10, 95)?.let { n -> args.put("quality", n) } }
                optNumber(item, "scale")?.let { clampFloat(it, 0.25, 1.0)?.let { f -> args.put("scale", f.toDouble()) } }
                optNumber(item, "monitor")?.let { clampInt(it, 0, 15)?.let { n -> args.put("monitor", n) } }
                PlannedAction(cmd, args, "화면 캡처")
            }
            "mouse.move" -> {
                val x = optNumber(item, "x")
                val y = optNumber(item, "y")
                if (x != null && y != null) {
                    if (x !in 0.0..1.0 || y !in 0.0..1.0) return null
                    val args = JSONObject().put("x", x).put("y", y)
                    val monitor = optNumber(item, "monitor")?.let {
                        if (it.isNaN() || it.isInfinite() || it < 0.0 || it > 15.0 || it != Math.rint(it)) return null
                        it.toInt()
                    }
                    if (monitor != null) args.put("monitor", monitor)
                    val label = if (monitor != null) {
                        "마우스 이동 (모니터 ${monitor + 1}, ${(x * 100).toInt()}%, ${(y * 100).toInt()}%)"
                    } else {
                        "마우스 이동 (${(x * 100).toInt()}%, ${(y * 100).toInt()}%)"
                    }
                    PlannedAction(cmd, args, label)
                } else {
                    val dx = clampInt(optNumber(item, "dx") ?: 0.0, -4000, 4000) ?: return null
                    val dy = clampInt(optNumber(item, "dy") ?: 0.0, -4000, 4000) ?: return null
                    if (dx == 0 && dy == 0) return null
                    PlannedAction(cmd, JSONObject().put("dx", dx).put("dy", dy), "마우스 이동 (dx $dx, dy $dy)")
                }
            }
            "mouse.click" -> {
                val button = (item.optString("button", "left").trim().lowercase()).let {
                    if (it == "left" || it == "right" || it == "middle") it else "left"
                }
                val double = item.optBoolean("double", false)
                val args = JSONObject().put("button", button)
                if (double) args.put("double", true)
                PlannedAction(cmd, args, when {
                    double -> "더블 클릭 ($button)"
                    button == "right" -> "오른쪽 클릭"
                    button == "middle" -> "가운데 클릭"
                    else -> "왼쪽 클릭"
                })
            }
            "mouse.down", "mouse.up" -> {
                val button = item.optString("button", "left").trim().lowercase().let {
                    if (it == "left" || it == "right" || it == "middle") it else "left"
                }
                PlannedAction(cmd, JSONObject().put("button", button), if (cmd == "mouse.down") "마우스 누르기 ($button)" else "마우스 떼기 ($button)")
            }
            "mouse.scroll" -> {
                val dy = clampInt(optNumber(item, "dy") ?: 0.0, -30, 30) ?: return null
                val dx = clampInt(optNumber(item, "dx") ?: 0.0, -30, 30) ?: return null
                if (dy == 0 && dx == 0) return null
                PlannedAction(cmd, JSONObject().put("dy", dy).put("dx", dx), "스크롤 (dy $dy, dx $dx)")
            }
            "key.type" -> {
                val text = item.optString("text", "")
                if (text.isEmpty() || text.length > 4000) return null
                PlannedAction(cmd, JSONObject().put("text", text), "키보드 입력: ${oneLine(text, 30)}")
            }
            "key.press" -> {
                val combo = item.optString("combo", "").trim()
                if (combo.isEmpty() || combo.length > 40 || combo.split('+').any { it.isBlank() }) return null
                PlannedAction(cmd, JSONObject().put("combo", combo), "키 입력: $combo")
            }
            "update.check" -> PlannedAction(cmd, JSONObject(), "업데이트 확인")
            "update.apply" -> PlannedAction(cmd, JSONObject(), "업데이트 다운로드 및 설치")
            // -------------------------------------------------------------- local notifications
            "notifications.list" -> {
                val args = JSONObject()
                val app = item.optString("app", "").trim()
                if (app.isNotEmpty()) args.put("app", app)
                optNumber(item, "limit")?.let { clampInt(it, 1, 100)?.let { n -> args.put("limit", n) } }
                PlannedAction(cmd, args, if (app.isEmpty()) "알림 목록" else "알림 목록 (${oneLine(app, 16)})")
            }
            "notifications.summarize" -> {
                val args = JSONObject()
                val app = item.optString("app", "").trim()
                if (app.isNotEmpty()) args.put("app", app)
                PlannedAction(cmd, args, if (app.isEmpty()) "알림 요약" else "${oneLine(app, 16)} 알림 요약")
            }
            else -> null
        }
    }

    private fun parseDelayArg(item: JSONObject, default: Long): Long? {
        val keys = listOf("delay_sec", "delay_seconds", "delay", "seconds", "delaySec")
        val key = keys.firstOrNull { item.has(it) && !item.isNull(it) } ?: return default
        val value = item.opt(key)
        val raw = parseNumberLoose(value)
        if (raw != null) {
            if (raw.isNaN() || raw.isInfinite() || raw < 0.0 || raw > MAX_DELAY_SEC.toDouble()) return null
            val rounded = raw.roundToLong()
            if (kotlin.math.abs(raw - rounded) > 0.001) return null
            return rounded
        }
        // Nano sometimes writes "3시간" / "30분" instead of seconds — parse it deterministically.
        if (value is String) {
            return when (val p = DelayParser.parse(value)) {
                is DelayParse.Parsed -> p.seconds
                else -> null
            }
        }
        return null
    }

    private fun powerLabel(action: String, delaySec: Long): String {
        val name = when (action) {
            "lock" -> "화면 잠금"
            "sleep" -> "절전 모드"
            "restart" -> "재시작"
            "shutdown" -> "종료"
            else -> action
        }
        return if (delaySec > 0) "$name (${DelayParser.formatDuration(delaySec)} 뒤)" else name
    }

    // ------------------------------------------------------------------ delay safety

    /**
     * Deterministic Korean relative-time safety check applied to a power action
     * before it is shown or executed. Overrides the model's `delay_sec` with the
     * parsed value; refuses to run when the delay phrase is ambiguous.
     */
    fun applyDelaySafetyToAction(action: PlannedAction, userText: String): DelayDecision {
        if (action.cmd !in POWER_CMDS) return DelayDecision(action, null)
        return when (val parsed = DelayParser.parse(userText)) {
            is DelayParse.Parsed -> {
                val delay = parsed.seconds
                val updated = action.copy(
                    delaySec = delay,
                    args = JSONObject(action.args.toString()).put("delay_sec", delay),
                    label = powerLabel(action.powerAction ?: action.cmd.removePrefix("power."), delay),
                )
                DelayDecision(updated, null)
            }
            is DelayParse.None -> {
                if (action.cmd == "power.restart" || action.cmd == "power.shutdown") {
                    val immediate = Regex("(지금|즉시|바로|당장)").containsMatchIn(userText)
                    val modelDelay = action.delaySec ?: SOLID_DEFAULT_POWER_DELAY
                    val delay = if (immediate) 0L else if (modelDelay <= 0L) SOLID_DEFAULT_POWER_DELAY else modelDelay
                    val updated = action.copy(
                        delaySec = delay,
                        args = JSONObject(action.args.toString()).put("delay_sec", delay),
                        label = powerLabel(action.powerAction ?: action.cmd.removePrefix("power."), delay),
                    )
                    DelayDecision(updated, null)
                } else {
                    val delay = action.delaySec ?: 0L
                    val updated = action.copy(delaySec = delay, args = JSONObject(action.args.toString()).put("delay_sec", delay))
                    DelayDecision(updated, null)
                }
            }
            DelayParse.Ambiguous -> DelayDecision(
                action = null,
                clarification = "몇 초/분/시간 뒤에 실행할지 정확히 알려줘. 예: \"3시간 뒤 재시작\", \"30분 후 종료\".",
            )
        }
    }

    /** Apply [applyDelaySafetyToAction] to every power action of a single-shot plan. */
    fun applyDelaySafety(plan: AiPlan, userText: String): AiPlan {
        var clarification: String? = null
        val out = ArrayList<PlannedAction>()
        for (a in plan.actions) {
            val decision = applyDelaySafetyToAction(a, userText)
            if (decision.clarification != null) {
                clarification = decision.clarification
                continue
            }
            decision.action?.let { out.add(it) }
        }
        if (clarification != null) {
            return AiPlan(
                reply = clarification!!,
                actions = out,
                parsedFromJson = plan.parsedFromJson,
                clarification = clarification,
            )
        }
        return plan.copy(actions = out)
    }

    // ------------------------------------------------------------------ autonomy

    fun requiresConfirmation(action: PlannedAction, mode: AutonomyMode): Boolean {
        if (action.cmd in CONFIRM_ALWAYS) return true
        if (mode == AutonomyMode.DEVELOPER) return false
        return action.cmd in SAFE_CONFIRM_EXTRA
    }

    fun isLocalTool(cmd: String): Boolean = cmd.startsWith("notifications.")

    // ------------------------------------------------------------------ suggestions

    /** Parse the model's JSON array of suggestion chips. Returns [] on any failure. */
    fun parseSuggestions(raw: String): List<String> {
        val text = stripCodeFence(raw.trim())
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val arr = runCatching { JSONArray(text.substring(start, end + 1)) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(4)
        for (i in 0 until arr.length()) {
            val s = cleanSuggestion(arr.optString(i, ""))
            if (s.isNotEmpty() && s !in out) out.add(s)
            if (out.size >= 4) break
        }
        return out
    }

    private fun cleanSuggestion(raw: String): String {
        var s = raw.trim().trim('"', '\'', '“', '”', '‘', '’', '`', '「', '」')
        s = s.replace(Regex("^[-*•\\d\\.\\)\\s]+"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        s = s.trimEnd('.', '!', '?', '~', '…', ',', '。', '！', '？').trim()
        if (s.length > 20) s = s.take(20).trim()
        return s
    }

    /** Situation-aware local fallback chips used when Gemini Nano is unavailable or fails. */
    fun localSuggestions(
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        nowMillis: Long,
        notificationCount: Int = 0,
    ): List<String> {
        val out = ArrayList<String>(4)
        fun add(s: String) {
            if (out.size < 4 && s !in out) out.add(s)
        }
        if (scheduled.isNotEmpty()) add("전원 예약 취소해줘")
        telemetry?.volume?.let { v ->
            if (v.muted) add("음소거 풀어줘")
            else if (v.level >= 70) add("볼륨 30으로 낮춰줘")
            else if (v.level <= 10) add("볼륨 50으로 올려줘")
        }
        val gpu = telemetry?.gpu
        val gpuHot = gpu != null && ((gpu.tempC ?: 0.0) >= 75.0 || (gpu.util ?: 0.0) >= 85.0)
        val cpuHigh = (telemetry?.cpu?.percent ?: 0.0) >= 85.0
        if (gpuHot || cpuHigh) add("프로세스 상위 목록 보여줘")
        if ((telemetry?.ram?.percent ?: 0.0) >= 85.0) add("RAM 많이 쓰는 프로세스")
        if ((telemetry?.disk?.percent ?: 0.0) >= 90.0) add("디스크 큰 폴더 찾아줘")
        if (notificationCount > 0) add("방금 온 알림 정리해줘")
        when (timeLabel(nowMillis)) {
            "아침" -> { add("지금 PC 상태 요약해줘"); add("오늘 할 일 정리해줘") }
            "낮" -> { add("지금 PC 상태 요약해줘"); add("지금 뭐 하면 좋을까") }
            "저녁" -> { add("오늘 하루 정리해줘"); add("지금 PC 상태 요약해줘") }
            else -> { add("30분 뒤 절전 예약해줘"); add("지금 PC 상태 요약해줘") }
        }
        add("다음 곡으로 넘겨줘")
        add("지금 PC 상태 요약해줘")
        add("30분 뒤 재시작 예약해줘")
        return out.take(4)
    }

    // ------------------------------------------------------------------ utils

    /** First balanced {...} object in [text] (string-aware); returns the tail if truncated. */
    private fun extractBalancedObject(text: String, from: Int = 0): String? {
        val start = text.indexOf('{', from)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inStr) {
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> inStr = false
                }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
        }
        return text.substring(start)
    }

    /**
     * Tolerant JSON-object parser for Gemini Nano output: markdown fences, prose
     * before/after the object, smart quotes, single quotes, trailing commas,
     * comments, raw newlines inside strings and truncated objects.
     */
    internal fun parseJsonObjectLenient(input: String): JSONObject? {
        val base = input.trim()
        if (base.isEmpty()) return null
        val cleaned = stripCodeFence(base)
        val candidates = LinkedHashSet<String>()
        if (base.startsWith("{") && base.endsWith("}")) candidates.add(base)
        if (cleaned.startsWith("{") && cleaned.endsWith("}")) candidates.add(cleaned)
        // Try balanced objects starting at several '{' positions (prose may contain braces).
        var from = 0
        repeat(4) {
            val part = extractBalancedObject(cleaned, from) ?: return@repeat
            // Plain text like "{reply: broken" without quotes is not JSON — leave it alone.
            if (part.endsWith("}") || part.contains('"')) candidates.add(part)
            val idx = cleaned.indexOf('{', from)
            if (idx < 0) return@repeat
            from = idx + 1
        }
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) candidates.add(cleaned.substring(start, end + 1))
        for (c in candidates.toList()) {
            candidates.add(repairJson(c, singleQuotes = false))
        }
        for (c in candidates) {
            if (c.isBlank()) continue
            runCatching { JSONObject(c) }.getOrNull()?.let { return trimJsonKeys(it) as JSONObject }
        }
        for (c in candidates) {
            val repaired = repairJson(c, singleQuotes = true)
            runCatching { JSONObject(repaired) }.getOrNull()?.let { return trimJsonKeys(it) as JSONObject }
        }
        return null
    }

    private fun repairJson(input: String, singleQuotes: Boolean): String {
        var s = input.trim()
        s = s.replace('“', '"').replace('”', '"').replace('„', '"').replace('‟', '"')
        if (singleQuotes) {
            s = s.replace('‘', '\'').replace('’', '\'')
        }
        s = s.replace(Regex("(?s)/\\*.*?\\*/"), "")
        s = s.replace(Regex("(?m)//[^\n\"]*$"), "")
        s = escapeControlCharsInStrings(s)
        if (singleQuotes) {
            s = s.replace(Regex("'((?:[^'\\\\]|\\\\.)*)'")) { m ->
                "\"" + m.groupValues[1].replace("\\'", "'").replace("\"", "\\\"") + "\""
            }
        }
        var prev: String
        do {
            prev = s
            s = s.replace(Regex(",\\s*([}\\]])"), "$1")
        } while (s != prev)
        s = closeTruncatedJson(s)
        return s.trim()
    }

    /** Escape raw control characters that appear inside JSON string literals. */
    private fun escapeControlCharsInStrings(s: String): String {
        val sb = StringBuilder(s.length + 16)
        var inStr = false
        var esc = false
        for (ch in s) {
            if (inStr) {
                when {
                    esc -> { sb.append(ch); esc = false }
                    ch == '\\' -> { sb.append(ch); esc = true }
                    ch == '"' -> { sb.append(ch); inStr = false }
                    ch == '\n' -> sb.append("\\n")
                    ch == '\r' -> sb.append("\\r")
                    ch == '\t' -> sb.append("\\t")
                    ch.code < 0x20 -> sb.append(String.format("\\u%04x", ch.code))
                    else -> sb.append(ch)
                }
            } else {
                sb.append(ch)
                if (ch == '"') inStr = true
            }
        }
        return sb.toString()
    }

    /** Close an unterminated string and missing braces/brackets of a truncated response. */
    private fun closeTruncatedJson(s: String): String {
        var inStr = false
        var esc = false
        var braces = 0
        var brackets = 0
        for (ch in s) {
            if (inStr) {
                when {
                    esc -> esc = false
                    ch == '\\' -> esc = true
                    ch == '"' -> inStr = false
                }
                continue
            }
            when (ch) {
                '"' -> inStr = true
                '{' -> braces++
                '}' -> braces--
                '[' -> brackets++
                ']' -> brackets--
            }
        }
        if (braces < 0 || brackets < 0) return s
        val sb = StringBuilder(s)
        if (inStr) {
            if (esc) {
                // truncated right after a backslash → drop it so the closing quote is valid
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\\') sb.deleteCharAt(sb.length - 1)
            }
            sb.append('"')
        }
        while (brackets-- > 0) sb.append(']')
        while (braces-- > 0) sb.append('}')
        return sb.toString()
    }

    private fun stripCodeFence(text: String): String {
        var t = text.trim()
        if (t.startsWith("```")) {
            t = t.substringAfter("\n", "").trimEnd()
            if (t.endsWith("```")) t = t.dropLast(3).trimEnd()
        }
        return t
    }

    /** Removes a wrapping code fence and stray surrounding whitespace from a plain answer. */
    private fun cleanPlainText(text: String): String = stripCodeFence(text).trim()

    /** First non-empty text value among [keys] (numbers/objects are stringified). */
    private fun optText(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k) ?: continue
            val s = when (v) {
                is String -> v
                else -> v.toString()
            }.trim()
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    /** Raw text value (keeps whitespace) for clipboard/key payloads. */
    private fun optRawText(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val v = obj.opt(k) ?: continue
            if (v is String) return v
            return v.toString()
        }
        return ""
    }

    private fun optBool(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        return when (val v = obj.opt(key)) {
            is Boolean -> v
            is String -> v.trim().lowercase() in setOf("true", "1", "yes", "on")
            is Number -> v.toDouble() != 0.0
            else -> false
        }
    }

    private fun optBoolLike(item: JSONObject, vararg keys: String): Boolean? {
        for (k in keys) {
            if (!item.has(k) || item.isNull(k)) continue
            return when (val v = item.opt(k)) {
                is Boolean -> v
                is Number -> v.toDouble() != 0.0
                is String -> when (v.trim().lowercase()) {
                    "true", "on", "yes", "1", "켜", "켜기", "음소거", "mute", "muted" -> true
                    "false", "off", "no", "0", "꺼", "끄기", "해제", "풀기", "unmute", "unmuted" -> false
                    else -> null
                }
                else -> null
            }
        }
        return null
    }

    private fun optNumberAny(item: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            optNumber(item, k)?.let { return it }
        }
        return null
    }

    private fun optNumber(item: JSONObject, key: String): Double? {
        if (!item.has(key) || item.isNull(key)) return null
        return parseNumberLoose(item.opt(key))
    }

    private fun parseNumberLoose(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble()
        is String -> raw.trim()
            .removePrefix("+")
            .replace("%", "")
            .replace(",", "")
            .removeSuffix("퍼센트")
            .trim()
            .toDoubleOrNull()
        else -> null
    }

    private fun clampInt(v: Double, lo: Int, hi: Int): Int? {
        if (v.isNaN() || v.isInfinite()) return null
        return v.roundToInt().coerceIn(lo, hi)
    }

    private fun clampFloat(v: Double, lo: Double, hi: Double): Float? {
        if (v.isNaN() || v.isInfinite()) return null
        return v.coerceIn(lo, hi).toFloat()
    }

    private fun oneLine(text: String, max: Int): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        return if (flat.length > max) flat.take(max) + "…" else flat
    }
}

/** Offline summary used when Gemini Nano is unavailable. */
fun localStatusSummary(t: Telemetry?): String {
    if (t == null) return "PC에 연결되어 있지 않아 상태를 알 수 없어요."
    val sb = StringBuilder()
    sb.append("${t.hostname} · CPU ${fmtPct(t.cpu.percent)} · RAM ${fmtPct(t.ram.percent)} (${fmtBytes(t.ram.used)} / ${fmtBytes(t.ram.total)})")
    val gpu = t.gpu
    if (gpu != null) {
        sb.append("\nGPU ${gpu.name}: 사용률 ${gpu.util?.let { "${it.roundToInt()}%" } ?: "-"}")
        gpu.tempC?.let { sb.append(", ${it.roundToInt()}°C") }
    } else {
        sb.append("\nGPU: ${t.gpuError ?: "정보 없음"}")
    }
    sb.append("\n업타임 ${fmtUptime(t.uptime)}")
    return sb.toString()
}
