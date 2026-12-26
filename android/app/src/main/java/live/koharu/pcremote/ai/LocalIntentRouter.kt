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

        // 5.5) File creation (v7.1.2) — "바탕화면에 hello.txt 만들어줘" is fs.write, never fs.mkdir
        fileWriteIntent(flat)?.let { return it }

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

    // ------------------------------------------------------------ file creation (v7.1.2)

    /**
     * v7.1.2: extensions that unambiguously mean "a file, not a folder".
     * Also reused by [AiPlanner.looksLikeFilePath] so the model's fs.mkdir on a file
     * name ("바탕화면/hello.txt") is rewritten to fs.write.
     */
    internal val FILE_CREATE_EXTENSIONS: Set<String> = linkedSetOf(
        "yaml", "json", "jsonc", "toml", "html", "htm", "xhtml", "css", "scss", "sass", "less",
        "markdown", "md", "txt", "text", "csv", "tsv", "log", "ini", "cfg", "conf", "env",
        "properties", "xml", "sql", "gradle", "kt", "kts", "java", "scala", "groovy", "swift",
        "dart", "lua", "rb", "php", "js", "mjs", "cjs", "jsx", "ts", "tsx", "vue", "svelte",
        "py", "pyw", "rs", "cpp", "cc", "cxx", "hpp", "hh", "cs", "go", "bat", "ps1", "psm1",
        "sh", "zsh", "bash", "yml", "c", "h", "r", "pl", "vb", "svg", "pdf",
    )

    private val FILE_EXT_ALTERNATION: String =
        FILE_CREATE_EXTENSIONS.sortedByDescending { it.length }.joinToString("|")

    /** First <base>.<ext> token in the request (quotes around it are not part of the name). */
    private val FILE_NAME_TOKEN = Regex(
        "(?<![A-Za-z0-9_.])(?<base>[^\\s/\\\\:*?\"<>|'“”‘’]+)\\.(?<ext>$FILE_EXT_ALTERNATION)(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE,
    )

    /** "hello.txt 만들어줘", "notes.md 생성해줘", "hello.txt 파일을 만들어줘" — create verb right after the filename. */
    private val FILE_CREATE_AFTER = Regex(
        "^[\\s'\"”’]*" +
            "(?:이라는|라는|라고|라도|쯤)?\\s*" +
            "(?:파일을|파일은|파일에|파일|문서)?\\s*" +
            "(?:을|를|은|는|이|가|에다가|에다|에|으로|로|하고|의|도|만|좀)?\\s*" +
            "(?:새로|새|하나만|한\\s*개|하나)?\\s*" +
            "(?:내용을|내용|텍스트|글을|글)?\\s*" +
            "(?:만들|생성|저장|작성|써|적어|기록)",
        RegexOption.IGNORE_CASE,
    )

    /** "hello.txt에 안녕이라고 써줘" — content follows the filename and ends in a create/save verb. */
    private val FILE_CREATE_WITH_CONTENT = Regex(
        "^\\s*(?:에다가|에다|안에|에)\\s+(?<body>.+?)\\s*(?:이라고|라고)?\\s*" +
            "(?:써\\s*줘|써\\s*주세요|써|적어\\s*줘|적어|저장해\\s*줘|저장해|저장|작성해\\s*줘|작성해|작성|만들어\\s*줘|만들어)\\s*[.!?~]*$",
        RegexOption.IGNORE_CASE,
    )

    /** Spoken special folders, longest first, kept as written ("바탕 화면" keeps its space). */
    private val FILE_FOLDER_ALIASES = listOf(
        "바탕 화면", "바탕화면", "데스크톱", "데스크탑", "desktop",
        "다운로드", "downloads", "download",
        "내 문서", "문서", "documents", "docs",
        "사진", "그림", "pictures", "photos", "photo",
        "음악", "music", "동영상", "비디오", "videos", "video",
        "홈", "home", "~",
    )

    /** Words that mean the prefix is prose (not a folder name). */
    private val NOT_A_FOLDER = Regex(
        "(만들|생성|저장|작성|써|적어|해줘|해주세요|주세요|물어|대신|이거|그거|저거|뭐야|어디|있는|없는|파일)",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Deterministic file creation (v7.1.2). The model used to emit `fs.mkdir` for
     * "바탕화면에 hello.txt 만들어줘" and created a *folder* named hello.txt. Requests
     * with an explicit file name + extension and a create/save verb go straight to
     * `fs.write(create_dirs=true)` before Gemini Nano is called.
     * Folder-only requests ("새폴더 폴더 만들어줘", "폴더 만들어줘") have no file token → null.
     */
    fun fileWriteIntent(flat: String): LocalIntent? {
        val m = FILE_NAME_TOKEN.find(flat) ?: return null
        val name = m.value.trim('"', '\'', '“', '”', '‘', '’')
        val base = m.groups["base"]?.value.orEmpty()
        if (base.isEmpty() || base.all { it.isDigit() }) return null
        val suffix = flat.substring(m.range.last + 1)
        if (!FILE_CREATE_AFTER.containsMatchIn(suffix) && !FILE_CREATE_WITH_CONTENT.matches(suffix)) return null
        val content = extractFileContent(suffix)
        val folder = folderPrefix(flat.substring(0, m.range.first))
        val path = when {
            folder.isNullOrEmpty() -> name
            folder.endsWith("/") || folder.endsWith("\\") -> folder + name
            else -> "$folder/$name"
        }
        val action = AiPlanner.toAction(
            JSONObject()
                .put("cmd", "fs.write")
                .put("path", path)
                .put("content", content)
                .put("create_dirs", true)
        ) ?: return null
        return LocalIntent(matchedBy = "file", actions = listOf(action), reply = "")
    }

    /** Content the user asked to save for a file request ("" when none was given). */
    internal fun extractRequestedFileContent(request: String): String {
        val flat = request.replace(Regex("\\s+"), " ").trim()
        val m = FILE_NAME_TOKEN.find(flat) ?: return ""
        return extractFileContent(flat.substring(m.range.last + 1))
    }

    /** Extract the text to store from the part of the sentence after the filename. */
    private fun extractFileContent(suffix: String): String {
        val s = suffix.trim()
        if (s.isEmpty()) return ""
        // 1) explicit "내용: 반가워" / "내용=..."
        Regex("내용\\s*[:：=]\\s*(.+)").find(s)?.let { return cleanFileContent(it.groupValues[1]) }
        // 2) quoted text: 만들고 '안녕 세상' 저장해
        Regex("['\"“”‘’]([^'\"“”‘’]+)['\"“”‘’]").find(s)?.let { return cleanFileContent(it.groupValues[1]) }
        // 3) "거기에 안녕하세요 넣어서 저장해줘"
        Regex("(?:거기에|거기|그\\s*안에|그곳에|여기에|여기|안에)\\s*(.+?)\\s*(?:이라고|라고)?\\s*(?:넣어서|넣어|넣고|넣|저장|적어|써|작성|입력|만들)")
            .find(s)?.let { return cleanFileContent(it.groupValues[1]) }
        // 4) "안녕이라고 써줘"
        Regex("^\\s*(?:에다가|에다|안에|에)?\\s*(.+?)\\s*(?:이라고|라고)\\s*(?:써|적어|저장|작성|입력|넣|만들)").find(s)?.let {
            val c = cleanFileContent(it.groupValues[1])
            if (c.isNotEmpty()) return c
        }
        // 5) "에 안녕 써줘"
        FILE_CREATE_WITH_CONTENT.matchEntire(s)?.let { return cleanFileContent(it.groups["body"]?.value.orEmpty()) }
        return ""
    }

    private fun cleanFileContent(raw: String): String {
        var s = raw.trim().trim('"', '\'', '“', '”', '‘', '’').trim()
        s = s.replace(Regex("^(?:내용은|내용을|내용|텍스트|글)\\s*[:：=]?\\s*"), "")
        // Only strip a trailing command when it is a separate word, so content like "좋아해" stays intact.
        val tail = Regex(
            "\\s+(?:이라고|라고)?\\s*(?:넣어서\\s*)?" +
                "(?:저장해\\s*줘|저장해\\s*주세요|저장해|저장|작성해\\s*줘|작성해\\s*주세요|작성해|작성|써\\s*줘|써\\s*주세요|써|적어\\s*줘|적어\\s*주세요|적어|만들어\\s*줘|만들어|만들고|만들|넣어\\s*줘|넣어|넣고|해\\s*줘|해\\s*주세요|해|줘|주세요)\\s*[.!?~]*$"
        )
        var prev: String
        do {
            prev = s
            s = s.replace(tail, "").trim()
        } while (s != prev)
        return s.trim().trim('"', '\'', '“', '”', '‘', '’').trim()
    }

    /** Folder written before the filename ("바탕화면에 hello.txt" → "바탕화면"), or null when none. */
    private fun folderPrefix(prefixRaw: String): String? {
        var p = prefixRaw.trim()
        if (p.isEmpty()) return null
        // Explicit path: "C:\\Users\\me\\Desktop\\hello.txt", "C:" alone
        if (p.endsWith("/") || p.endsWith("\\")) return p
        if (Regex("^[A-Za-z]:$").matches(p)) return "$p\\"
        // Strip spoken particles / filler: "바탕 화면에" → "바탕 화면", "다운로드 폴더에" → "다운로드"
        var prev: String
        do {
            prev = p
            p = p.replace(Regex("(?:에다가|에다|으로|로|에\\s*파일|에|은|는|의|안에|안|쪽에|파일)$"), "").trim()
            p = p.replace(Regex("\\s*폴더$"), "").trim()
        } while (p != prev && p.isNotEmpty())
        if (p.isEmpty()) return null
        // Spoken special folder anywhere in the prefix, kept as written ("바탕 화면").
        val lower = p.lowercase()
        for (alias in FILE_FOLDER_ALIASES) {
            val a = alias.lowercase()
            val idx = lower.indexOf(a)
            if (idx < 0) continue
            val before = p.getOrNull(idx - 1)
            val after = p.getOrNull(idx + alias.length)
            if (before != null && before.isAsciiLetterOrDigit()) continue
            if (after != null && after.isAsciiLetterOrDigit()) continue
            return p.substring(idx, idx + alias.length)
        }
        // Plain short folder name ("projects 폴더에 main.py" → "projects")
        if (p.length in 1..24 && !NOT_A_FOLDER.containsMatchIn(p) && p.none { it in "?!,." }) return p
        return null
    }

    private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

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
