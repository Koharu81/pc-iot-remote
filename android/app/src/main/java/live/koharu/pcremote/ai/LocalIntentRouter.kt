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
    /** volume | media | power | status | notification | app | url | clarify */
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

    // ------------------------------------------------------------ app launch / URL open

    /** "<이름> (열어|켜|실행|띄워|틀어|시작)(줘|봐|줘봐|라|해|해줘|주세요|시켜줘)?" — v7.1.0. */
    private const val LAUNCH_VERB_PATTERN = "(?:열어|켜|실행|띄워|틀어|시작)"
    private const val LAUNCH_SUFFIX_PATTERN =
        "(?:\\s*(?:해\\s*줘|해줘|해\\s*주세요|해주세요|주세요|시켜\\s*줘|시켜줘|시켜|줄래요|줄래|줘봐|줘요|줘|봐|라|해|요))"
    private val LAUNCH = Regex(
        "^(?:좀\\s+|지금\\s+|당장\\s+|빨리\\s+|내\\s+|나\\s+)*(?<name>.+?)\\s*" +
            "(?<verb>$LAUNCH_VERB_PATTERN)(?<suffix>$LAUNCH_SUFFIX_PATTERN)?[.!?~\\s]*$",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PARTICLE = Regex("(?:으로|에서|로|를|을|이|가|은|는|도|만|좀|요)+$")
    private val TRAILING_FILLER = Regex("\\s*(?:좀|제발)$")
    private val FILE_EXT = Regex("\\.[a-z0-9]{1,6}(?=\\s|$)", RegexOption.IGNORE_CASE)
    private val KOREAN_PARTICLES_ONLY = Regex("^(?:으로|에서|로|를|을|이|가|은|는|도|만|좀|요)$")

    /** Explicit file/folder requests must NEVER be hijacked into app.launch. */
    private val FILE_REQUEST_WORDS = listOf(
        "파일", "폴더", "문서", "다운로드", "바탕화면", "바탕 화면", "데스크톱", "데스크탑",
        "디렉토리", "디렉터리", "경로", "찾아", "검색", "읽어", "목록", "열람", "코드",
    )
    /** Words that describe media/PCs rather than an app name — let the model handle them. */
    private val NON_APP_WORDS = setOf("음악", "노래", "영상", "동영상", "비디오", "컴퓨터", "pc", "화면", "재생", "일시정지")
    private val UNKNOWN_APP_PLAIN_VERBS = setOf("열어", "켜", "실행", "띄워", "틀어")

    private val APP_ALIASES: Map<String, String> = mapOf(
        "디스코드" to "discord", "디코" to "discord", "discord" to "discord",
        "크롬" to "chrome", "크롬브라우저" to "chrome", "구글크롬" to "chrome", "googlechrome" to "chrome", "chrome" to "chrome",
        "엣지" to "msedge", "msedge" to "msedge", "마이크로소프트엣지" to "msedge", "microsoftedge" to "msedge", "edge" to "msedge",
        "카카오톡" to "kakaotalk", "카톡" to "kakaotalk", "kakaotalk" to "kakaotalk", "kakao" to "kakaotalk",
        "메모장" to "notepad", "notepad" to "notepad",
        "계산기" to "calc", "calc" to "calc", "calculator" to "calc",
        "그림판" to "mspaint", "mspaint" to "mspaint", "paint" to "mspaint",
        "탐색기" to "explorer", "파일탐색기" to "explorer", "윈도우탐색기" to "explorer", "explorer" to "explorer",
        "작업관리자" to "taskmgr", "taskmgr" to "taskmgr", "taskmanager" to "taskmgr",
        "설정" to "ms-settings:", "windowssettings" to "ms-settings:", "윈도우설정" to "ms-settings:",
        "터미널" to "wt", "terminal" to "wt", "wt" to "wt", "windowsterminal" to "wt",
        "파워쉘" to "powershell", "파워셸" to "powershell", "powershell" to "powershell",
        "cmd" to "cmd", "명령프롬프트" to "cmd", "commandprompt" to "cmd",
        "vscode" to "code", "브이에스코드" to "code", "비주얼스튜디오코드" to "code", "visualstudiocode" to "code",
        "스팀" to "steam", "steam" to "steam",
        "스포티파이" to "spotify", "spotify" to "spotify",
        "노션" to "notion", "notion" to "notion",
        "슬랙" to "slack", "slack" to "slack",
        "옵시디언" to "obsidian", "obsidian" to "obsidian",
        "텔레그램" to "telegram", "telegram" to "telegram",
    )

    private val SITE_ALIASES: Map<String, String> = mapOf(
        "유튜브" to "https://www.youtube.com", "youtube" to "https://www.youtube.com",
        "네이버" to "https://www.naver.com", "naver" to "https://www.naver.com",
        "구글" to "https://www.google.com", "google" to "https://www.google.com",
        "깃허브" to "https://github.com", "깃헙" to "https://github.com", "github" to "https://github.com",
        "넷플릭스" to "https://www.netflix.com", "netflix" to "https://www.netflix.com",
        "치지직" to "https://chzzk.naver.com",
        "숲" to "https://www.sooplive.co.kr", "아프리카" to "https://www.sooplive.co.kr",
        "아프리카tv" to "https://www.sooplive.co.kr", "soop" to "https://www.sooplive.co.kr",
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

        // 5) App launch / website open — deterministic so Gemini Nano never picks fs.* for app names
        appLaunchIntent(flat)?.let { return it }

        // 6) PC status summary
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

    // ------------------------------------------------------------ app launch / URL open

    private fun cleanAppName(raw: String): String {
        var s = raw.trim().trim('"', '\'', '“', '”', '‘', '’')
        s = s.replace(Regex("\\s+"), " ")
        s = s.replace(TRAILING_FILLER, "")
        return s.trimEnd('.', '!', '?', '~').trim()
    }

    /** Candidate alias keys for a spoken name: direct key first, then particle/`.exe`-stripped variants. */
    private fun aliasKeys(name: String): List<String> {
        val base = cleanAppName(name).lowercase()
        val keys = ArrayList<String>()
        val direct = base.replace(Regex("\\s+"), "")
        keys.add(direct)
        if (direct.endsWith(".exe")) keys.add(direct.removeSuffix(".exe"))
        val stripped = base.replace(TRAILING_PARTICLE, "").replace(Regex("\\s+"), "")
        if (stripped.isNotEmpty() && stripped != direct) {
            keys.add(stripped)
            if (stripped.endsWith(".exe")) keys.add(stripped.removeSuffix(".exe"))
        }
        return keys.distinct()
    }

    private fun looksLikeFileRequest(rawName: String): Boolean {
        val n = cleanAppName(rawName)
        if (n.isEmpty()) return true
        if (n.contains('/') || n.contains('\\') || n.contains(':')) return true
        if (FILE_EXT.containsMatchIn(n.lowercase())) return true
        if (FILE_REQUEST_WORDS.any { n.contains(it) }) return true
        // A standalone particle-only name ("을", "로") is never an app
        return KOREAN_PARTICLES_ONLY.matches(n)
    }

    /**
     * Deterministic app launch / website open routing (v7.1.0):
     * "디스코드 열어줘", "디코 켜줘", "유튜브 틀어줘" … never reach Gemini Nano, which
     * used to hallucinate fs.list/fs.read for app names.
     */
    fun appLaunchIntent(flat: String): LocalIntent? {
        val m = LAUNCH.matchEntire(flat.trim()) ?: return null
        val rawName = m.groups["name"]?.value?.trim().orEmpty()
        val verb = m.groups["verb"]?.value?.lowercase().orEmpty()
        val hasSuffix = !m.groups["suffix"]?.value.isNullOrBlank()
        val name = cleanAppName(rawName)
        if (name.isEmpty() || name.length > 40) return null
        if (name.any { it.isISOControl() || it == '\"' }) return null

        val keys = aliasKeys(name)

        // 1) Explicit alias table always wins (even "파일 탐색기", "브이에스코드")
        for (key in keys) {
            val target = APP_ALIASES[key] ?: continue
            val action = AiPlanner.toAction(JSONObject().put("cmd", "app.launch").put("target", target)) ?: return null
            return LocalIntent(matchedBy = "app", actions = listOf(action), reply = "")
        }
        for (key in keys) {
            val url = SITE_ALIASES[key] ?: continue
            val action = AiPlanner.toAction(JSONObject().put("cmd", "url.open").put("url", url)) ?: return null
            return LocalIntent(matchedBy = "url", actions = listOf(action), reply = "")
        }

        // 2) File/folder/document requests fall through to the model (never hijacked)
        if (looksLikeFileRequest(name)) return null
        if (NON_APP_WORDS.contains(keys.first())) return null

        // 3) Unknown app name: prefer app.launch over letting Nano pick fs.list
        //    (require a polite suffix, or a bare 열어/켜/실행/띄워/틀어 with a 2+ char name)
        val allowUnknown = hasSuffix || (verb in UNKNOWN_APP_PLAIN_VERBS && name.length >= 2)
        if (!allowUnknown) return null

        val strippedName = name.replace(TRAILING_PARTICLE, "").trim().ifEmpty { name }
        val action = AiPlanner.toAction(JSONObject().put("cmd", "app.launch").put("target", strippedName)) ?: return null
        return LocalIntent(matchedBy = "app", actions = listOf(action), reply = "")
    }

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
