package live.koharu.pcremote.ai

import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.Telemetry
import org.json.JSONObject

/**
 * Deterministic result of reading an unmistakable Korean PC request locally,
 * without calling Gemini Nano. Used as the first-choice router for clear
 * commands and as the safety net when the model fails to emit tool JSON.
 */
data class LocalIntent(
    /** volume | media | power | status | notification | clarify */
    val matchedBy: String,
    val actions: List<PlannedAction> = emptyList(),
    val reply: String = "",
    val notificationApp: String? = null,
    val notificationSummarize: Boolean = false,
)

object LocalIntentRouter {

    private val RESTART = Regex("(재시작|다시\\s*시작|리부트|reboot|restart)", RegexOption.IGNORE_CASE)
    private val SHUTDOWN = Regex("(종료|전원\\s*끄|전원\\s*꺼|컴퓨터\\s*끄|컴퓨터\\s*꺼|pc\\s*끄|pc\\s*꺼|pc\\s*종료|shutdown)", RegexOption.IGNORE_CASE)
    private val SLEEP = Regex("(절전|슬립|sleep)", RegexOption.IGNORE_CASE)
    private val LOCK = Regex("(잠금|화면\\s*잠|잠가|lock)", RegexOption.IGNORE_CASE)
    private val CANCEL = Regex(
        "(예약|전원).{0,8}(취소|삭제|없애|하지\\s*마|풀어|꺼)" +
            "|(취소|삭제).{0,6}예약" +
            "|(재시작|종료|절전|잠금).{0,6}(취소|하지\\s*마|하지마|중단|멈춰)"
    )
    private val IMMEDIATE = Regex("(지금|즉시|바로|당장)")

    private val VOLUME_SET = Regex("(볼륨|음량|소리)\\D{0,8}(\\d{1,3})\\s*(%|퍼센트)?")
    private val VOLUME_UP = Regex("(볼륨|음량|소리).{0,8}(올려|올리|키워|키우|높여|높이|업)", RegexOption.IGNORE_CASE)
    private val VOLUME_DOWN = Regex("(볼륨|음량|소리).{0,8}(줄여|줄이|낮춰|낮추|내려|내리|다운)", RegexOption.IGNORE_CASE)
    private val UNMUTE = Regex(
        "(음소거|뮤트|무음).{0,4}(풀|푸|해제|꺼|끄|취소)" +
            "|(소리|볼륨).{0,4}(다시\\s*)?(켜|켜줘)"
    )
    private val MUTE = Regex("(음소거|뮤트|무음|소리\\s*꺼|소리\\s*끄|소리\\s*off)", RegexOption.IGNORE_CASE)

    private val MEDIA_NEXT = Regex("(다음\\s*곡|다음곡|다음\\s*트랙|넥스트|next\\s*track|next\\s*song)", RegexOption.IGNORE_CASE)
    private val MEDIA_PREV = Regex("(이전\\s*곡|이전곡|이전\\s*트랙|previous\\s*track|prev\\s*song)", RegexOption.IGNORE_CASE)
    private val MEDIA_TOGGLE = Regex(
        "^(음악|노래|미디어)?\\s*(재생|일시\\s*정지|재생\\s*/?\\s*일시\\s*정지|플레이|일시멈춤|play\\s*/?\\s*pause|pause|play)" +
            "(\\s*(해|해줘|시켜|켜|눌러|부탁|좀|토글))?[.!~]*$",
        RegexOption.IGNORE_CASE,
    )

    private val STATUS = Regex("(상태|요약|진단|cpu|gpu|메모리|램|ram|온도|업타임|사용률|디스크)", RegexOption.IGNORE_CASE)
    private val STATUS_EXCLUDE = Regex("(프로세스|목록|파일|알림|볼륨|소리|재시작|종료|잠금|절전|실행|열어|찾아|지워|삭제)")
    private val WANTS_SUMMARY = Regex("(요약|정리)")

    /**
     * Returns a [LocalIntent] only for unmistakable requests. General chat and
     * complex multi-step work return null so the on-device model handles them.
     */
    fun route(
        request: String,
        telemetry: Telemetry?,
        scheduled: List<ScheduledActionInfo>,
        nowMillis: Long = System.currentTimeMillis(),
        knownApps: Map<String, String> = emptyMap(),
    ): LocalIntent? {
        val q = request.trim()
        if (q.isEmpty()) return null
        val flat = q.replace(Regex("\\s+"), " ")

        // 1) Local notification ring buffer
        val notif = detectNotificationQuery(q, knownApps)
        if (notif != null) {
            return LocalIntent(
                matchedBy = "notification",
                notificationApp = notif.first,
                notificationSummarize = WANTS_SUMMARY.containsMatchIn(q),
            )
        }

        // 2) Volume / mute (checked before power so "소리 꺼줘" isn't a shutdown)
        volumeIntent(flat)?.let { return it }

        // 3) Media transport
        mediaIntent(flat)?.let { return it }

        // 4) Power (cancel wins over restart/shutdown)
        powerIntent(flat)?.let { return it }

        // 5) PC status summary
        if (isStatusQuery(flat)) {
            val sb = StringBuilder(localStatusSummary(telemetry))
            if (scheduled.isNotEmpty()) {
                sb.append("\n").append(AiPlanner.compactScheduled(scheduled, nowMillis))
            }
            return LocalIntent(matchedBy = "status", reply = sb.toString())
        }
        return null
    }

    private fun volumeIntent(flat: String): LocalIntent? {
        val actions = ArrayList<PlannedAction>()
        val setMatch = VOLUME_SET.find(flat)
        if (setMatch != null) {
            val n = setMatch.groupValues[2].toIntOrNull()
            if (n != null) {
                AiPlanner.toAction(JSONObject().put("cmd", "volume.set").put("value", n))?.let { actions.add(it) }
            }
        } else if (VOLUME_UP.containsMatchIn(flat)) {
            AiPlanner.toAction(JSONObject().put("cmd", "volume.step").put("delta", 10))?.let { actions.add(it) }
        } else if (VOLUME_DOWN.containsMatchIn(flat)) {
            AiPlanner.toAction(JSONObject().put("cmd", "volume.step").put("delta", -10))?.let { actions.add(it) }
        }
        when {
            UNMUTE.containsMatchIn(flat) ->
                AiPlanner.toAction(JSONObject().put("cmd", "volume.mute").put("value", false))?.let { actions.add(it) }
            MUTE.containsMatchIn(flat) ->
                AiPlanner.toAction(JSONObject().put("cmd", "volume.mute").put("value", true))?.let { actions.add(it) }
        }
        return if (actions.isEmpty()) null else LocalIntent("volume", actions)
    }

    private fun mediaIntent(flat: String): LocalIntent? {
        val cmd = when {
            MEDIA_NEXT.containsMatchIn(flat) -> "media.next"
            MEDIA_PREV.containsMatchIn(flat) -> "media.prev"
            MEDIA_TOGGLE.matches(flat.trim().trimEnd('.', '!', '~', '?', ' ')) -> "media.play_pause"
            else -> null
        } ?: return null
        val action = AiPlanner.toAction(JSONObject().put("cmd", cmd)) ?: return null
        return LocalIntent("media", listOf(action))
    }

    private fun powerIntent(flat: String): LocalIntent? {
        if (CANCEL.containsMatchIn(flat)) {
            val action = AiPlanner.toAction(JSONObject().put("cmd", "power.cancel")) ?: return null
            return LocalIntent("power", listOf(action))
        }
        val actionName = when {
            RESTART.containsMatchIn(flat) -> "restart"
            SHUTDOWN.containsMatchIn(flat) -> "shutdown"
            SLEEP.containsMatchIn(flat) -> "sleep"
            LOCK.containsMatchIn(flat) -> "lock"
            else -> return null
        }
        val delaySec: Long = when (val parsed = DelayParser.parse(flat)) {
            is DelayParse.Parsed -> parsed.seconds
            DelayParse.None -> when (actionName) {
                "lock", "sleep" -> 0L
                else -> if (IMMEDIATE.containsMatchIn(flat)) 0L else AiPlanner.SOLID_DEFAULT_POWER_DELAY
            }
            DelayParse.Ambiguous -> return LocalIntent(
                matchedBy = "clarify",
                reply = "몇 초/분/시간 뒤에 실행할지 정확히 알려줘. 예: \"3시간 뒤 재시작\", \"30분 후 종료\".",
            )
        }
        val action = AiPlanner.toAction(
            JSONObject().put("cmd", "power.$actionName").put("delay_sec", delaySec)
        ) ?: return null
        return LocalIntent("power", listOf(action))
    }

    private fun isStatusQuery(flat: String): Boolean =
        STATUS.containsMatchIn(flat) && !STATUS_EXCLUDE.containsMatchIn(flat)

    /**
     * Detect "카톡 알림 요약해줘" / "디코 알림 뭐 왔어?" style requests.
     * Returns (appQuery or null, always true) or null when not a notification query.
     */
    fun detectNotificationQuery(q: String, knownApps: Map<String, String> = emptyMap()): Pair<String?, Boolean>? {
        if (!q.contains("알림")) return null
        val wants = Regex("(요약|정리|뭐|왔|목록|보여|확인|있어|있나|알려)").containsMatchIn(q)
        if (!wants) return null
        val normalizedQ = q.replace(Regex("\\s+"), "").lowercase()
        var appQuery: String? = null
        for (label in knownApps.values) {
            val norm = label.replace(Regex("\\s+"), "").lowercase()
            if (norm.length >= 2 && normalizedQ.contains(norm)) {
                appQuery = norm
                break
            }
        }
        if (appQuery == null) {
            for (candidate in listOf(
                "카카오톡", "카톡", "디스코드", "디코", "인스타그램", "인스타", "지메일", "메일", "이메일",
                "문자", "메시지", "유튜브", "텔레그램", "텔레", "밴드", "네이버", "토스", "쿠팡", "스팀",
            )) {
                if (normalizedQ.contains(candidate)) {
                    appQuery = candidate
                    break
                }
            }
        }
        return appQuery to true
    }
}
