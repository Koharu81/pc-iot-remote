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
     * Multi-step agent prompt: one JSON step per call. General chat and tool calls
     * live in the same conversation; only PC/device work becomes a tool call.
     */
    fun buildStepPrompt(
        userRequest: String,
        history: List<StepExchange>,
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        nowMillis: Long,
        autonomy: AutonomyMode,
        conversationContext: String,
    ): String {
        val autonomyRule = when (autonomy) {
            AutonomyMode.SAFE -> "읽기·조회·볼륨·미디어·클립보드·마우스/키보드·알림은 자동 실행된다. 파일 쓰기/수정·셸·앱 실행·삭제·프로세스 종료·전원은 사용자 확인을 거친다."
            AutonomyMode.DEVELOPER -> "파일 쓰기/수정·셸·앱 실행은 자동 실행된다. 전원·삭제·프로세스 종료만 사용자 확인을 거친다."
        }
        val historyText = if (history.isEmpty()) "(없음)" else history.mapIndexed { i, ex ->
            "${i + 1}. ${ex.tool} → ${ex.result.take(1200)}"
        }.joinToString("\n")
        val convo = conversationContext.trim().ifEmpty { "(없음)" }
        return """
            너는 사용자의 Windows PC를 돕는 온디바이스 AI 비서다. 모든 답은 한국어로 한다.

            [가장 중요한 원칙]
            1. PC 조작·정보 조회가 필요 없는 일반 대화(질문, 상식, 코딩 Q&A, 번역, 글쓰기, 요약, 잡담, 조언)는 도구 없이 네 지식으로 자연스럽고 정확하게 답한다.
            2. PC의 실제 상태·파일·프로그램·알림·화면 제어가 필요할 때만 허용된 도구를 한 단계에 하나씩 호출한다.
            3. 출력은 반드시 JSON 객체 하나만. 설명 문장·코드펜스 금지.
               - 도구 호출: {"thought":"짧은 이유","action":{"cmd":"fs.list","path":"C:\\"}}
               - 최종 답변: {"final":true,"reply":"사용자에게 보여줄 한국어 답변"}
            4. 도구 결과는 다음 단계에서 [도구 실행 기록]으로 다시 주어진다. 결과를 지어내지 말고 실행 기록에 있는 내용만 근거로 답한다.
            5. 도구는 한 번에 하나만. 필요한 만큼 여러 단계에 걸쳐 이어가되 최대 6단계다.
            6. 전원 명령(power.restart/power.shutdown/power.sleep/power.lock)에 사용자가 시간을 말했으면 delay_sec(초)에 그대로 넣는다.
               예: "3시간 뒤 재시작" → {"cmd":"power.restart","delay_sec":10800}
                   "30분 후 종료" → {"cmd":"power.shutdown","delay_sec":1800}
                   "10초 뒤 잠금" → {"cmd":"power.lock","delay_sec":10}
               시간을 말하지 않았으면 delay_sec를 생략한다.
            7. 현재 자율성 모드: ${autonomy.label}. $autonomyRule
            8. 카카오톡·디스코드 같은 앱 알림 요청은 notifications.summarize 또는 notifications.list 를 사용한다. app 필드에는 별칭("카톡","디코","인스타","문자","지메일","유튜브" 등)을 써도 된다.
            9. 파일을 고치라는 요청은 fs.read 로 먼저 읽고 → fs.edit 로 고치고 → 필요하면 shell.exec 로 테스트를 돌려 결과를 확인한 뒤 답한다.
            10. 이전 대화 맥락을 이어서 받아도 된다. 맥락이 있으면 참고하되 없는 사실을 지어내지 않는다.

            허용 도구:
            ${commandList()}

            [현재 시각] ${clockTime(nowMillis)} · ${timeLabel(nowMillis)}
            [자율성 모드] ${autonomy.label}

            [현재 PC 상태]
            ${telemetryContext(telemetry)}

            [예약된 전원 작업]
            ${scheduledContext(scheduled, nowMillis)}

            [이전 대화 맥락]
            $convo

            [사용자 요청]
            $userRequest

            [도구 실행 기록]
            $historyText

            이제 다음 단계를 JSON 객체 하나로만 출력하라.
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

    fun parseResponse(raw: String): AiPlan {
        val text = raw.trim()
        val jsonText = extractJson(text)
        if (jsonText == null) {
            return AiPlan(reply = stripCodeFence(text).take(4000), actions = emptyList(), parsedFromJson = false)
        }
        val obj = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: return AiPlan(reply = stripCodeFence(text).take(4000), actions = emptyList(), parsedFromJson = false)

        val reply = obj.optString("reply", "").trim().take(4000)
        val actions = ArrayList<PlannedAction>()
        val arr = obj.optJSONArray("actions")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (actions.size >= MAX_ACTIONS) break
                val item = arr.optJSONObject(i) ?: continue
                toAction(item)?.let { actions.add(it) }
            }
        }
        return AiPlan(reply = reply, actions = actions, parsedFromJson = true)
    }

    /** Parse one agent step response. Plain prose is treated as a final general-chat answer. */
    fun parseStepResponse(raw: String): AiStep {
        val text = stripCodeFence(raw.trim())
        val json = extractJsonObject(text)
        val obj = json?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (obj == null) {
            // Not JSON → general conversation answer.
            return AiStep(thought = "", action = null, final = true, reply = text.take(4000))
        }
        val thought = obj.optString("thought", "").trim().take(300)
        val isFinal = obj.optBoolean("final", false) || obj.optBoolean("done", false)
        val reply = obj.optString("reply", "").trim()

        var actionObj = obj.optJSONObject("action") ?: obj.optJSONObject("tool") ?: obj.optJSONObject("call")
        if (actionObj == null && obj.has("cmd")) actionObj = obj

        if (isFinal || actionObj == null) {
            // legacy single-shot shape {"reply":..., "actions":[...]} → continue as a tool step
            if (!isFinal && ((obj.optJSONArray("actions")?.length() ?: 0) > 0)) {
                val plan = parseResponse(raw)
                plan.actions.firstOrNull()?.let { return AiStep(thought, it, final = false, reply = "") }
            }
            if (reply.isNotBlank()) {
                return AiStep(thought, null, final = true, reply = reply.take(4000))
            }
            if (isFinal) {
                return AiStep(thought, null, final = true, reply = "완료했습니다.")
            }
            val plan = parseResponse(raw)
            return AiStep(thought, null, final = true, reply = plan.reply.ifBlank { "요청을 이해하지 못했어." })
        }

        // {"action":{"cmd":"fs.list",...}} or {"action":"fs.list", ...} (unusual)
        val cmd = actionObj.optString("cmd", "").trim()
        if (cmd.isEmpty()) {
            return AiStep(thought, null, final = false, reply = "", error = "도구 호출에 cmd 가 없습니다.")
        }
        val action = toAction(actionObj)
            ?: return AiStep(thought, null, final = false, reply = "", error = "사용할 수 없거나 인자가 잘못된 도구입니다: $cmd")
        return AiStep(thought, action, final = false, reply = "")
    }

    /** Validate one model-proposed action against the server's command schema. */
    fun toAction(item: JSONObject): PlannedAction? {
        val action = buildAction(item) ?: return null
        return action.copy(needsConfirm = requiresConfirmation(action, AutonomyMode.SAFE))
    }

    private fun buildAction(item: JSONObject): PlannedAction? {
        val cmd = item.optString("cmd", "").trim()
        return when (cmd) {
            "volume.set" -> {
                val v = clampInt(optNumber(item, "value") ?: return null, 0, 100) ?: return null
                PlannedAction(cmd, JSONObject().put("value", v), "볼륨 ${v}%로 설정")
            }
            "volume.step" -> {
                val d = clampInt(optNumber(item, "delta") ?: return null, -100, 100) ?: return null
                if (d == 0) return null
                val sign = if (d > 0) "+" else ""
                PlannedAction(cmd, JSONObject().put("delta", d), "볼륨 $sign${d}%")
            }
            "volume.mute" -> {
                if (!item.has("value") || item.isNull("value")) return null
                val muted = item.optBoolean("value")
                PlannedAction(cmd, JSONObject().put("value", muted), if (muted) "음소거 켜기" else "음소거 해제")
            }
            "media.play_pause" -> PlannedAction(cmd, JSONObject(), "재생/일시정지")
            "media.prev" -> PlannedAction(cmd, JSONObject(), "이전 트랙")
            "media.next" -> PlannedAction(cmd, JSONObject(), "다음 트랙")
            "clipboard.set" -> {
                val text = item.optString("text", "")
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
        if (!item.has("delay_sec") || item.isNull("delay_sec")) return default
        val raw = optNumber(item, "delay_sec") ?: return null
        if (raw.isNaN() || raw.isInfinite() || raw < 0.0 || raw > MAX_DELAY_SEC.toDouble()) return null
        // only whole seconds
        val rounded = raw.roundToInt().toLong()
        if (kotlin.math.abs(raw - rounded) > 0.001) return null
        return rounded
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

    private fun extractJson(text: String): String? {
        val cleaned = stripCodeFence(text)
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return cleaned.substring(start, end + 1)
    }

    private fun extractJsonObject(text: String): String? = extractJson(text)

    private fun stripCodeFence(text: String): String {
        var t = text.trim()
        if (t.startsWith("```")) {
            t = t.substringAfter("\n", "").trimEnd()
            if (t.endsWith("```")) t = t.dropLast(3).trimEnd()
        }
        return t
    }

    private fun optNumber(item: JSONObject, key: String): Double? {
        if (!item.has(key) || item.isNull(key)) return null
        return when (val raw = item.opt(key)) {
            is Number -> raw.toDouble()
            is String -> raw.trim().removePrefix("+").toDoubleOrNull()
            else -> null
        }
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
