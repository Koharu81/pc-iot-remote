package live.koharu.pcremote

import live.koharu.pcremote.ai.AiPlanner
import live.koharu.pcremote.ai.AutonomyMode
import live.koharu.pcremote.ai.StepExchange
import live.koharu.pcremote.net.CpuInfo
import live.koharu.pcremote.net.GpuInfo
import live.koharu.pcremote.net.MemInfo
import live.koharu.pcremote.net.NetInfo
import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.Telemetry
import live.koharu.pcremote.net.VolumeState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class AgentPlannerTest {

    private fun telemetry(
        cpu: Double = 23.4,
        ram: Double = 45.2,
        gpuTemp: Double = 41.0,
        gpuUtil: Double = 12.0,
        volume: VolumeState? = VolumeState(37, false),
    ) = Telemetry(
        ts = 1.0,
        hostname = "DESKTOP-ACA5T4H",
        osLabel = "Windows 11",
        cpu = CpuInfo(cpu, 6, 2900),
        ram = MemInfo(ram, 7_616_000_000L, 16_800_000_000L),
        disk = MemInfo(61.0, 250_000_000_000L, 470_000_000_000L),
        net = NetInfo(12.3, 2048.0),
        uptime = 93_784,
        gpu = GpuInfo("NVIDIA GeForce GTX 1050 Ti", gpuUtil, 512.0, 4096.0, gpuTemp, 22.1, 30.0),
        gpuError = null,
        volume = volume,
        volumeError = null,
    )

    // ------------------------------------------------------------ general chat vs PC tool branch

    @Test
    fun plainProseAnswerIsTreatedAsFinalGeneralChatReply() {
        val step = AiPlanner.parseStepResponse("코틀린의 suspend 함수는 코루틴을 일시 중단할 수 있는 함수입니다. 일반 함수와 달리 중단 지점을 가집니다.")
        assertTrue(step.final)
        assertNull(step.action)
        assertTrue(step.reply.contains("suspend"))
        assertNull(step.error)
    }

    @Test
    fun finalJsonAnswerIsGeneralChatReply() {
        val step = AiPlanner.parseStepResponse("""{"final":true,"reply":"번역하면 '오늘 날씨가 좋네요'입니다."}""")
        assertTrue(step.final)
        assertEquals("번역하면 '오늘 날씨가 좋네요'입니다.", step.reply)
        assertNull(step.action)
    }

    @Test
    fun toolCallJsonBecomesActionNotFinal() {
        val step = AiPlanner.parseStepResponse(
            """{"thought":"폴더를 먼저 본다","action":{"cmd":"fs.list","path":"C:\\Users\\koharu"}}"""
        )
        assertFalse(step.final)
        assertEquals("폴더를 먼저 본다", step.thought)
        assertNotNull(step.action)
        assertEquals("fs.list", step.action!!.cmd)
        assertEquals("C:\\Users\\koharu", step.action!!.args.getString("path"))
        assertNull(step.error)
    }

    @Test
    fun fencedToolCallAndLegacySingleShotAreAccepted() {
        val fenced = AiPlanner.parseStepResponse(
            "```json\n" + """{"action":{"cmd":"shell.exec","command":"cargo test","shell":"powershell","timeout_sec":120}}""" + "\n```"
        )
        assertFalse(fenced.final)
        assertEquals("shell.exec", fenced.action!!.cmd)
        assertEquals("cargo test", fenced.action!!.args.getString("command"))
        assertEquals(120, fenced.action!!.args.getInt("timeout_sec"))

        val legacy = AiPlanner.parseStepResponse("""{"reply":"볼륨을 낮춥니다","actions":[{"cmd":"volume.set","value":20}]}""")
        assertFalse(legacy.final)
        assertEquals("volume.set", legacy.action!!.cmd)
        assertEquals(20, legacy.action!!.args.getInt("value"))
    }

    @Test
    fun invalidToolCallReturnsErrorForRetry() {
        val step = AiPlanner.parseStepResponse("""{"action":{"cmd":"launch.missiles","target":"mars"}}""")
        assertFalse(step.final)
        assertNull(step.action)
        assertNotNull(step.error)
        assertTrue(step.error!!.contains("launch.missiles"))
    }

    @Test
    fun stepPromptContainsContextAutonomyAndGeneralChatRule() {
        val prompt = AiPlanner.buildStepPrompt(
            userRequest = "카톡 알림 요약해줘",
            history = listOf(StepExchange("notifications.summarize(app=카톡)", "최근 알림 3건 …")),
            telemetry = telemetry(),
            scheduled = listOf(ScheduledActionInfo("1-1", "restart", 10800, 1_800_000_000.0, 1000)),
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.DEVELOPER,
            conversationContext = "[사용자] 안녕\n[AI] 안녕하세요!",
        )
        assertTrue(prompt.contains("일반 대화"))
        assertTrue(prompt.contains("notifications.summarize"))
        assertTrue(prompt.contains("카톡 알림 요약해줘"))
        assertTrue(prompt.contains("개발자 자동"))
        assertTrue(prompt.contains("NVIDIA GeForce GTX 1050 Ti"))
        assertTrue(prompt.contains("재시작 예약"))
        assertTrue(prompt.contains("[도구 실행 기록]"))
        assertTrue(prompt.contains("[이전 대화 맥락]"))
        assertTrue(prompt.contains("delay_sec"))
    }

    // ------------------------------------------------------------ new tool schema

    @Test
    fun validatesExtendedToolCommands() {
        val shell = AiPlanner.toAction(JSONObject("""{"cmd":"shell.exec","command":"npm test","shell":"cmd","cwd":"C:\\proj","timeout_sec":999}"""))
        assertNotNull(shell)
        assertEquals(120, shell!!.args.getInt("timeout_sec"))
        assertEquals("cmd", shell.args.getString("shell"))
        assertEquals("C:\\proj", shell.args.getString("cwd"))

        val read = AiPlanner.toAction(JSONObject("""{"cmd":"fs.read","path":"C:\\a.txt","offset_line":10,"max_lines":50}"""))!!
        assertEquals("fs.read", read.cmd)
        assertEquals(10, read.args.getInt("offset_line"))

        val edit = AiPlanner.toAction(JSONObject("""{"cmd":"fs.edit","path":"a.py","old_text":"x = 1","new_text":"x = 2"}"""))!!
        assertEquals("x = 1", edit.args.getString("old_text"))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"fs.edit","path":"a.py","old_text":"","new_text":"y"}""")))

        val del = AiPlanner.toAction(JSONObject("""{"cmd":"fs.delete","path":"C:\\tmp\\x","recursive":true}"""))!!
        assertTrue(del.args.getBoolean("recursive"))
        assertTrue(del.needsConfirm)

        val kill = AiPlanner.toAction(JSONObject("""{"cmd":"proc.kill","name":"notepad.exe"}"""))!!
        assertEquals("notepad.exe", kill.args.getString("name"))
        assertTrue(kill.needsConfirm)

        val launch = AiPlanner.toAction(JSONObject("""{"cmd":"app.launch","target":"notepad.exe","args":["a.txt"]}"""))!!
        assertEquals("a.txt", launch.args.getJSONArray("args").getString(0))

        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"url.open","url":"file:///etc/passwd"}""")))
        assertEquals("url.open", AiPlanner.toAction(JSONObject("""{"cmd":"url.open","url":"https://example.com"}"""))!!.cmd)

        val key = AiPlanner.toAction(JSONObject("""{"cmd":"key.press","combo":"Ctrl+Shift+Esc"}"""))!!
        assertEquals("Ctrl+Shift+Esc", key.args.getString("combo"))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"key.press","combo":"Ctrl+"}""")))

        val mouse = AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":0.25,"y":0.75}"""))!!
        assertEquals(0.25, mouse.args.getDouble("x"), 0.0001)
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":1.5,"y":0.5}""")))

        // mouse.move can target a specific monitor (x/y then normalized inside that monitor)
        val monitorMouse = AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":0.5,"y":0.5,"monitor":1}"""))!!
        assertEquals(1, monitorMouse.args.getInt("monitor"))
        assertTrue(monitorMouse.label.contains("모니터 2"))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":0.5,"y":0.5,"monitor":16}""")))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":0.5,"y":0.5,"monitor":-1}""")))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"mouse.move","x":0.5,"y":0.5,"monitor":1.5}""")))

        val note = AiPlanner.toAction(JSONObject("""{"cmd":"notifications.summarize","app":"카톡"}"""))!!
        assertEquals("notifications.summarize", note.cmd)
        assertEquals("카톡", note.args.getString("app"))
        assertTrue(AiPlanner.isLocalTool(note.cmd))

        assertNotNull(AiPlanner.toAction(JSONObject("""{"cmd":"screen.capture"}""")))
        assertNotNull(AiPlanner.toAction(JSONObject("""{"cmd":"update.check"}""")))
        assertNotNull(AiPlanner.toAction(JSONObject("""{"cmd":"power.status"}""")))
        assertNotNull(AiPlanner.toAction(JSONObject("""{"cmd":"shell.exec","command":"dir"}""")))
        // bad delay_sec → action dropped
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"power.restart","delay_sec":-1}""")))
        assertNull(AiPlanner.toAction(JSONObject("""{"cmd":"power.restart","delay_sec":999999999}""")))
    }

    // ------------------------------------------------------------ autonomy

    @Test
    fun confirmationDependsOnAutonomyMode() {
        fun act(json: String) = AiPlanner.toAction(JSONObject(json))!!
        val read = act("""{"cmd":"fs.list","path":"C:\\"}""")
        val shell = act("""{"cmd":"shell.exec","command":"dir"}""")
        val write = act("""{"cmd":"fs.write","path":"a.txt","content":"x"}""")
        val edit = act("""{"cmd":"fs.edit","path":"a.txt","old_text":"x","new_text":"y"}""")
        val delete = act("""{"cmd":"fs.delete","path":"a.txt"}""")
        val kill = act("""{"cmd":"proc.kill","name":"x.exe"}""")
        val restart = act("""{"cmd":"power.restart","delay_sec":10800}""")
        val lock = act("""{"cmd":"power.lock"}""")
        val notif = act("""{"cmd":"notifications.list"}""")
        val click = act("""{"cmd":"mouse.click","button":"left"}""")
        val launch = act("""{"cmd":"app.launch","target":"notepad.exe"}""")

        // SAFE (기본)
        assertFalse(AiPlanner.requiresConfirmation(read, AutonomyMode.SAFE))
        assertFalse(AiPlanner.requiresConfirmation(lock, AutonomyMode.SAFE))
        assertFalse(AiPlanner.requiresConfirmation(notif, AutonomyMode.SAFE))
        assertFalse(AiPlanner.requiresConfirmation(click, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(shell, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(write, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(edit, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(delete, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(kill, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(restart, AutonomyMode.SAFE))
        assertTrue(AiPlanner.requiresConfirmation(launch, AutonomyMode.SAFE))

        // DEVELOPER (개발자 자동): write/edit/shell auto, power/delete/kill still ask
        assertFalse(AiPlanner.requiresConfirmation(shell, AutonomyMode.DEVELOPER))
        assertFalse(AiPlanner.requiresConfirmation(write, AutonomyMode.DEVELOPER))
        assertFalse(AiPlanner.requiresConfirmation(edit, AutonomyMode.DEVELOPER))
        assertFalse(AiPlanner.requiresConfirmation(launch, AutonomyMode.DEVELOPER))
        assertTrue(AiPlanner.requiresConfirmation(delete, AutonomyMode.DEVELOPER))
        assertTrue(AiPlanner.requiresConfirmation(kill, AutonomyMode.DEVELOPER))
        assertTrue(AiPlanner.requiresConfirmation(restart, AutonomyMode.DEVELOPER))
        assertFalse(AiPlanner.requiresConfirmation(read, AutonomyMode.DEVELOPER))
    }

    // ------------------------------------------------------------ dynamic suggestion chips

    @Test
    fun parseSuggestionsReadsJsonArrayAndSanitizes() {
        val raw = """["음소거 풀어줘", "프로세스 상위 목록 보여줘", "  \"방금 온 알림 정리해줘\"  ", "아주아주아주아주아주 긴 추천 질문 문장입니다", "중복", "중복", "다섯번째"]"""
        val list = AiPlanner.parseSuggestions(raw)
        assertEquals(4, list.size)
        assertEquals("음소거 풀어줘", list[0])
        assertEquals("프로세스 상위 목록 보여줘", list[1])
        assertEquals("방금 온 알림 정리해줘", list[2])
        assertTrue(list[3].length <= 20)
        assertTrue(list.distinct().size == list.size)

        // fenced JSON + leading numbering bullets are cleaned
        val fenced = "```json\n[\"- 1. 전원 예약 취소해줘.\", \"지금 PC 상태 요약해줘\"]\n```"
        val list2 = AiPlanner.parseSuggestions(fenced)
        assertEquals(listOf("전원 예약 취소해줘", "지금 PC 상태 요약해줘"), list2)

        // garbage / prose → empty list (caller falls back to local chips)
        assertTrue(AiPlanner.parseSuggestions("죄송하지만 추천 질문을 만들 수 없습니다.").isEmpty())
        assertTrue(AiPlanner.parseSuggestions("[\"broken").isEmpty())
        assertTrue(AiPlanner.parseSuggestions("").isEmpty())
        assertTrue(AiPlanner.parseSuggestions("[]").isEmpty())
    }

    @Test
    fun localFallbackChipsFollowPcSituation() {
        val now = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 26, 15, 0) }.timeInMillis

        // muted → "음소거 풀어줘"
        val muted = AiPlanner.localSuggestions(telemetry(volume = VolumeState(30, true)), emptyList(), now)
        assertTrue(muted.first() == "음소거 풀어줘")
        assertEquals(4, muted.size)
        assertEquals(muted.size, muted.distinct().size)

        // scheduled power → cancel chip first
        val scheduled = listOf(ScheduledActionInfo("1-1", "restart", 10800, now / 1000.0 + 10000, 10000))
        assertTrue(AiPlanner.localSuggestions(telemetry(), scheduled, now).first() == "전원 예약 취소해줘")

        // hot GPU / high CPU → process list chip
        val hot = AiPlanner.localSuggestions(telemetry(gpuTemp = 82.0, gpuUtil = 95.0), emptyList(), now)
        assertTrue(hot.any { it == "프로세스 상위 목록 보여줘" })
        val hotCpu = AiPlanner.localSuggestions(telemetry(cpu = 92.0), emptyList(), now)
        assertTrue(hotCpu.any { it == "프로세스 상위 목록 보여줘" })

        // notifications present → summary chip
        val withNotif = AiPlanner.localSuggestions(telemetry(), emptyList(), now, notificationCount = 5)
        assertTrue(withNotif.any { it == "방금 온 알림 정리해줘" })

        // every chip ≤ 20 chars
        assertTrue(withNotif.all { it.length <= 20 })
        assertTrue(AiPlanner.localSuggestions(null, emptyList(), now).size == 4)
    }

    @Test
    fun suggestionsPromptDescribesRulesAndContext() {
        val prompt = AiPlanner.buildSuggestionsPrompt(
            telemetry = telemetry(),
            scheduled = emptyList(),
            lastSummary = "요청: 음소거 풀어줘 → volume.mute(ok)",
            nowMillis = 1_799_990_000_000,
            notificationCount = 3,
        )
        assertTrue(prompt.contains("4개"))
        assertTrue(prompt.contains("20자"))
        assertTrue(prompt.contains("JSON"))
        assertTrue(prompt.contains("음소거 풀어줘"))
        assertTrue(prompt.contains("최근 알림 수] 3건"))
        assertTrue(prompt.contains("NVIDIA GeForce GTX 1050 Ti"))
        assertTrue(prompt.contains("volume.mute"))
    }

    @Test
    fun timeLabelAndExecutionTime() {
        fun at(h: Int, m: Int = 0): Long = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 26, h, m, 0)
        }.timeInMillis
        assertEquals("새벽", AiPlanner.timeLabel(at(3)))
        assertEquals("아침", AiPlanner.timeLabel(at(8)))
        assertEquals("낮", AiPlanner.timeLabel(at(14)))
        assertEquals("저녁", AiPlanner.timeLabel(at(19)))
        assertEquals("밤", AiPlanner.timeLabel(at(23)))
        assertEquals("15:30:00 예정", AiPlanner.executionTimeText(1800, at(15)))
        assertTrue(AiPlanner.executionTimeText(10800, at(23)).contains("12월 27일"))
    }

    @Test
    fun scheduledContextHandlesFarFutureWithoutIntOverflow() {
        val now = 1_799_990_000_000L
        // ≈30 days ahead — far beyond Int.MAX_VALUE seconds, must not clamp/overflow.
        val far = ScheduledActionInfo("1-1", "restart", 2_592_000, now / 1000.0 + 2_592_000, 2_592_000)
        val text = AiPlanner.scheduledContext(listOf(far), now)
        assertTrue(text.contains("720시간")) // 2592000 s = 720 h (not clamped to Int.MAX seconds)
        assertTrue(text.contains("재시작 예약"))
    }

    // ------------------------------------------------------------ v3.1.0 Nano prompt & tolerant parsing

    @Test
    fun compactStepPromptStaysSmallEvenWithHistory() {
        val sched = listOf(ScheduledActionInfo("1-1", "restart", 10800, 1_800_000_000.0, 1000))
        val prompt = AiPlanner.buildStepPrompt(
            userRequest = "카톡 알림 요약해줘",
            history = emptyList(),
            telemetry = telemetry(),
            scheduled = sched,
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.SAFE,
            conversationContext = "[사용자] 안녕\n[AI] 안녕하세요!",
        )
        // The old v3.0.0 prompt was ~5–6 KB (≈3k tokens) and blew Nano's ~4k window.
        assertTrue("compact prompt too long: ${prompt.length}", prompt.length < 2500)
        assertTrue(prompt.contains("delay_sec"))
        assertTrue(prompt.contains("notifications.summarize"))
        assertTrue(prompt.contains("3시간 뒤 재시작")) // few-shot example

        val compact = AiPlanner.buildStepPrompt(
            userRequest = "카톡 알림 요약해줘",
            history = listOf(StepExchange("fs.list", "x".repeat(2000))),
            telemetry = telemetry(),
            scheduled = sched,
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.SAFE,
            conversationContext = "[사용자] 안녕\n[AI] 안녕하세요!",
            compact = true,
        )
        assertTrue(compact.length < prompt.length)
        assertTrue("compact prompt too long: ${compact.length}", compact.length < 1800)

        // History is capped to the last 3 entries × 600 chars even without compact mode.
        val history = (1..5).map { StepExchange("fs.list", "x".repeat(2000)) }
        val withHistory = AiPlanner.buildStepPrompt(
            userRequest = "계속",
            history = history,
            telemetry = telemetry(),
            scheduled = emptyList(),
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.SAFE,
            conversationContext = "",
        )
        assertTrue("history prompt too long: ${withHistory.length}", withHistory.length < 4800)
    }

    @Test
    fun plainKoreanAnswerIsPreservedNeverReplacedByFallbackMessage() {
        val raw = "요청을 이해하지 못했습니다. 어떤 PC 작업을 원하시나요?"
        val step = AiPlanner.parseStepResponse(raw)
        assertTrue(step.final)
        assertNull(step.action)
        assertNull(step.error)
        assertEquals(raw, step.reply)
    }

    @Test
    fun nanoJsonAnswerKeyVariantsTrailingCommaAndWrappedProse() {
        val answerKey = AiPlanner.parseStepResponse("""{"answer":"번역하면 '오늘 날씨가 좋네요'입니다."}""")
        assertTrue(answerKey.final)
        assertEquals("번역하면 '오늘 날씨가 좋네요'입니다.", answerKey.reply)

        val trailingComma = AiPlanner.parseStepResponse("""{"final":true,"reply":"안녕하세요",}""")
        assertTrue(trailingComma.final)
        assertEquals("안녕하세요", trailingComma.reply)

        val wrapped = AiPlanner.parseStepResponse(
            "물론입니다!\n```json\n{\"final\":true,\"reply\":\"네, 알겠습니다.\"}\n```\n도움이 되었길 바랍니다."
        )
        assertTrue(wrapped.final)
        assertEquals("네, 알겠습니다.", wrapped.reply)

        val messageKey = AiPlanner.parseStepResponse("""{"message":"메시지 키 응답"}""")
        assertTrue(messageKey.final)
        assertEquals("메시지 키 응답", messageKey.reply)

        val textKey = AiPlanner.parseStepResponse("""{"text":"text 키 응답"}""")
        assertTrue(textKey.final)
        assertEquals("text 키 응답", textKey.reply)

        val stringBool = AiPlanner.parseStepResponse("""여기는 답: {"final":"true","reply":"문자열 불리언"} 끝""")
        assertTrue(stringBool.final)
        assertEquals("문자열 불리언", stringBool.reply)
    }

    @Test
    fun nanoJsonToolCallQuirksAreTolerated() {
        // single quotes + trailing commas
        val singleQuote = AiPlanner.parseStepResponse("""{'action':{'cmd':'volume.set','value':30,},}""")
        assertFalse(singleQuote.final)
        assertEquals("volume.set", singleQuote.action!!.cmd)
        assertEquals(30, singleQuote.action!!.args.getInt("value"))

        // prose before/after the object + level/"45%" alias
        val prose = AiPlanner.parseStepResponse("""볼륨을 바꿉니다: {"action":{"cmd":"volume.set","level":"45%"}} 이상입니다.""")
        assertEquals("volume.set", prose.action!!.cmd)
        assertEquals(45, prose.action!!.args.getInt("value"))

        // action as a string + flat args
        val stringAction = AiPlanner.parseStepResponse("""{"action":"volume.mute","value":true}""")
        assertEquals("volume.mute", stringAction.action!!.cmd)
        assertTrue(stringAction.action!!.args.getBoolean("value"))

        // function-call shape
        val toolCall = AiPlanner.parseStepResponse("""{"thought":"x","tool_call":{"name":"volume.set","arguments":{"value":22}}}""")
        assertEquals("volume.set", toolCall.action!!.cmd)
        assertEquals(22, toolCall.action!!.args.getInt("value"))

        // cmd aliases
        val unmute = AiPlanner.parseStepResponse("""{"action":{"cmd":"volume.unmute"}}""")
        assertEquals("volume.mute", unmute.action!!.cmd)
        assertFalse(unmute.action!!.args.getBoolean("value"))

        val up = AiPlanner.parseStepResponse("""{"action":{"cmd":"volume_up"}}""")
        assertEquals("volume.step", up.action!!.cmd)
        assertEquals(10, up.action!!.args.getInt("delta"))

        // Korean delay string
        val reboot = AiPlanner.parseStepResponse("""{"action":{"cmd":"power.reboot","delay":"3시간"}}""")
        assertEquals("power.restart", reboot.action!!.cmd)
        assertEquals(10800L, reboot.action!!.delaySec)

        // mute with string "true"
        val mute = AiPlanner.parseStepResponse("""{"cmd":"volume.mute","mute":"true"}""")
        assertEquals("volume.mute", mute.action!!.cmd)
        assertTrue(mute.action!!.args.getBoolean("value"))
    }

    @Test
    fun truncatedJsonIsRepairedAndEmptyJsonReturnsError() {
        val truncated = AiPlanner.parseStepResponse("""{"final":true,"reply":"안녕하세요, 오늘은""")
        assertTrue(truncated.final)
        assertEquals("안녕하세요, 오늘은", truncated.reply)

        val empty = AiPlanner.parseStepResponse("""{"final":false}""")
        assertNull(empty.action)
        assertNotNull(empty.error)
        assertTrue(empty.reply.isEmpty())
    }

    @Test
    fun notificationSummaryPromptIsTiny() {
        val prompt = AiPlanner.buildNotificationSummaryPrompt("- 카톡 김철수: 내일 봐요\n- 디코: 배포 완료")
        assertTrue(prompt.length < 400)
        assertTrue(prompt.contains("카톡 김철수"))
    }

    // ------------------------------------------------------------ v7.1.0 key whitespace + fs.mkdir

    @Test
    fun nanoKeyWhitespaceIsTrimmedAndFsMkdirParses() {
        // Exact Gemini Nano output from the live screenshot: `" args"` / `" path"`
        val raw = """
            {
              "action": {
                "cmd": "fs.mkdir",
                " args": {
                  " path": "바탕화면"
                }
              }
            }
        """.trimIndent()
        val step = AiPlanner.parseStepResponse(raw)
        assertNull(step.error)
        assertFalse(step.final)
        val action = step.action!!
        assertEquals("fs.mkdir", action.cmd)
        assertEquals("바탕화면", action.args.getString("path"))

        // Leading/trailing spaces on action / cmd / path keys
        val spaced = AiPlanner.parseStepResponse(
            """{ " action " : { " cmd " : " fs.write ", " path " : " 바탕화면/hello.txt ", " content " : " 안녕하세요 ", " create_dirs " : true } }"""
        )
        assertNull(spaced.error)
        assertEquals("fs.write", spaced.action!!.cmd)
        assertEquals("바탕화면/hello.txt", spaced.action!!.args.getString("path"))
        // String values keep their exact whitespace
        assertEquals(" 안녕하세요 ", spaced.action!!.args.getString("content"))
        assertTrue(spaced.action!!.args.getBoolean("create_dirs"))

        // Same for the legacy single-shot shape and direct toAction()
        val plan = AiPlanner.parseResponse("""{"reply":"","actions":[{" cmd ":"fs.mkdir"," path ":"다운로드"}]}""")
        assertEquals("fs.mkdir", plan.actions[0].cmd)
        assertEquals("다운로드", plan.actions[0].args.getString("path"))
        val direct = AiPlanner.toAction(JSONObject("""{"cmd":"fs.mkdir"," path":"문서"}"""))!!
        assertEquals("fs.mkdir", direct.cmd)
        assertEquals("문서", direct.args.getString("path"))
    }

    // ------------------------------------------------------------ v7.1.2 fs.mkdir on a file path guardrail

    @Test
    fun fsMkdirOnFilePathIsRewrittenToFsWrite() {
        val step = AiPlanner.parseStepResponse(
            """{"action":{"cmd":"fs.mkdir","path":"바탕화면/hello.txt"}}""",
            userRequest = "바탕화면에 hello.txt 만들고 거기에 안녕하세요 넣어서 저장해줘",
        )
        assertNull(step.error)
        assertFalse(step.final)
        val action = step.action!!
        assertEquals("fs.write", action.cmd)
        assertEquals("바탕화면/hello.txt", action.args.getString("path"))
        assertEquals("안녕하세요", action.args.getString("content"))
        assertTrue(action.args.getBoolean("create_dirs"))
        assertTrue(action.needsConfirm) // SAFE mode still asks before writing

        // Without the user's text the content is empty, but the file path is still never created as a folder.
        val empty = AiPlanner.parseStepResponse("""{"action":{"cmd":"fs.mkdir","path":"바탕화면/hello.txt"}}""")
        assertEquals("fs.write", empty.action!!.cmd)
        assertEquals("", empty.action!!.args.getString("content"))
        assertTrue(empty.action!!.args.getBoolean("create_dirs"))

        // Legacy single-shot shape gets the same guard.
        val plan = AiPlanner.parseResponse("""{"reply":"","actions":[{"cmd":"fs.mkdir","path":"문서/notes.md"}]}""")
        assertEquals("fs.write", plan.actions[0].cmd)
        assertEquals("문서/notes.md", plan.actions[0].args.getString("path"))

        // True for file names, false for folder names.
        assertTrue(AiPlanner.looksLikeFilePath("바탕화면/hello.txt"))
        assertTrue(AiPlanner.looksLikeFilePath("C:\\Users\\koharu\\Desktop\\a.json"))
        assertFalse(AiPlanner.looksLikeFilePath("바탕화면/새폴더"))
        assertFalse(AiPlanner.looksLikeFilePath("바탕화면"))
    }

    @Test
    fun fsMkdirOnFolderPathStillExecutesMkdir() {
        val step = AiPlanner.parseStepResponse(
            """{"action":{"cmd":"fs.mkdir","path":"바탕화면/새폴더"}}""",
            userRequest = "바탕화면에 새폴더 폴더 만들어줘",
        )
        assertNull(step.error)
        assertEquals("fs.mkdir", step.action!!.cmd)
        assertEquals("바탕화면/새폴더", step.action!!.args.getString("path"))

        // A path that looks like a file, but the user explicitly asked for a folder → keep fs.mkdir.
        val explicit = AiPlanner.parseStepResponse(
            """{"action":{"cmd":"fs.mkdir","path":"바탕화면/hello.txt"}}""",
            userRequest = "바탕화면에 hello.txt 폴더 만들어줘",
        )
        assertEquals("fs.mkdir", explicit.action!!.cmd)
    }

    @Test
    fun compactPromptStatesFileWriteVsFolderMkdirAndStaysUnderBudget() {
        val prompt = AiPlanner.buildStepPrompt(
            userRequest = "바탕화면에 hello.txt 만들어줘",
            history = emptyList(),
            telemetry = telemetry(),
            scheduled = emptyList(),
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.SAFE,
            conversationContext = "",
            compact = true,
        )
        assertTrue(prompt.contains("파일(.txt 등)=fs.write, 폴더=fs.mkdir."))
        assertTrue("compact prompt too long: ${prompt.length}", prompt.length < 1800)
    }

    @Test
    fun compactPromptHasAppLaunchRuleAndStaysUnderBudget() {
        val prompt = AiPlanner.buildStepPrompt(
            userRequest = "디스코드 열어줘",
            history = emptyList(),
            telemetry = telemetry(),
            scheduled = emptyList(),
            nowMillis = 1_799_990_000_000,
            autonomy = AutonomyMode.SAFE,
            conversationContext = "",
            compact = true,
        )
        assertTrue(prompt.length < 2500)
        assertTrue(prompt.contains("app.launch"))
        assertTrue(prompt.contains("fs.* 금지"))
        assertTrue(prompt.contains("url.open"))
        assertTrue(prompt.contains("바탕화면"))
    }
}
