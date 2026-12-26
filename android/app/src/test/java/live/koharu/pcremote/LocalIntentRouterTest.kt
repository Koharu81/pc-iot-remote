package live.koharu.pcremote

import live.koharu.pcremote.ai.LocalIntentRouter
import live.koharu.pcremote.net.CpuInfo
import live.koharu.pcremote.net.GpuInfo
import live.koharu.pcremote.net.MemInfo
import live.koharu.pcremote.net.NetInfo
import live.koharu.pcremote.net.ScheduledActionInfo
import live.koharu.pcremote.net.Telemetry
import live.koharu.pcremote.net.VolumeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIntentRouterTest {

    private fun telemetry() = Telemetry(
        ts = 1.0,
        hostname = "DESKTOP-ACA5T4H",
        osLabel = "Windows 11",
        cpu = CpuInfo(23.4, 6, 2900),
        ram = MemInfo(45.2, 7_616_000_000L, 16_800_000_000L),
        disk = MemInfo(61.0, 250_000_000_000L, 470_000_000_000L),
        net = NetInfo(12.3, 2048.0),
        uptime = 93_784,
        gpu = GpuInfo("NVIDIA GeForce GTX 1050 Ti", 12.0, 512.0, 4096.0, 41.0, 22.1, 30.0),
        gpuError = null,
        volume = VolumeState(37, false),
        volumeError = null,
    )

    private fun route(q: String, scheduled: List<ScheduledActionInfo> = emptyList()) =
        LocalIntentRouter.route(q, telemetry(), scheduled, 1_799_990_000_000L, emptyMap())

    // ------------------------------------------------------------ volume / mute

    @Test
    fun volumeSetStepAndMute() {
        val set = route("볼륨 30")!!
        assertEquals("volume", set.matchedBy)
        assertEquals(1, set.actions.size)
        assertEquals("volume.set", set.actions[0].cmd)
        assertEquals(30, set.actions[0].args.getInt("value"))

        val setPct = route("볼륨 30%로 설정해줘")!!
        assertEquals(30, setPct.actions[0].args.getInt("value"))

        val up = route("소리 키워")!!
        assertEquals("volume.step", up.actions[0].cmd)
        assertEquals(10, up.actions[0].args.getInt("delta"))

        val down = route("소리 좀 줄여줘")!!
        assertEquals("volume.step", down.actions[0].cmd)
        assertEquals(-10, down.actions[0].args.getInt("delta"))

        val mute = route("음소거")!!
        assertEquals("volume.mute", mute.actions[0].cmd)
        assertTrue(mute.actions[0].args.getBoolean("value"))

        val unmute = route("음소거 풀어줘")!!
        assertEquals("volume.mute", unmute.actions[0].cmd)
        assertFalse(unmute.actions[0].args.getBoolean("value"))

        val unmute2 = route("음소거 해제해줘")!!
        assertFalse(unmute2.actions[0].args.getBoolean("value"))

        // combined set + unmute
        val both = route("볼륨 30으로 하고 음소거 풀어줘")!!
        assertEquals(2, both.actions.size)
        assertEquals("volume.set", both.actions[0].cmd)
        assertEquals(30, both.actions[0].args.getInt("value"))
        assertEquals("volume.mute", both.actions[1].cmd)
        assertFalse(both.actions[1].args.getBoolean("value"))
    }

    // ------------------------------------------------------------ media

    @Test
    fun mediaControls() {
        assertEquals("media.play_pause", route("재생")!!.actions[0].cmd)
        assertEquals("media.play_pause", route("일시정지")!!.actions[0].cmd)
        assertEquals("media.play_pause", route("음악 재생해줘")!!.actions[0].cmd)
        assertEquals("media.next", route("다음곡")!!.actions[0].cmd)
        assertEquals("media.next", route("다음 곡으로 넘겨줘")!!.actions[0].cmd)
        assertEquals("media.prev", route("이전 곡 틀어줘")!!.actions[0].cmd)
    }

    // ------------------------------------------------------------ power

    @Test
    fun powerCommandsUseDelayParser() {
        val restart = route("3시간 뒤 재시작")!!
        assertEquals("power", restart.matchedBy)
        assertEquals("power.restart", restart.actions[0].cmd)
        assertEquals(10800L, restart.actions[0].delaySec)

        val shutdown = route("30분 후 종료")!!
        assertEquals("power.shutdown", shutdown.actions[0].cmd)
        assertEquals(1800L, shutdown.actions[0].delaySec)

        val lock = route("잠금")!!
        assertEquals("power.lock", lock.actions[0].cmd)
        assertEquals(0L, lock.actions[0].delaySec)

        val sleep = route("절전")!!
        assertEquals("power.sleep", sleep.actions[0].cmd)

        val immediate = route("지금 재시작해줘")!!
        assertEquals("power.restart", immediate.actions[0].cmd)
        assertEquals(0L, immediate.actions[0].delaySec)

        // No delay mentioned → 30s default (same as the model delay safety net)
        val plain = route("재시작해줘")!!
        assertEquals(30L, plain.actions[0].delaySec)
    }

    @Test
    fun powerCancelWinsOverRestartAndAmbiguousTimeAsksClarification() {
        val cancel = route("재시작 예약 취소해줘")!!
        assertEquals(1, cancel.actions.size)
        assertEquals("power.cancel", cancel.actions[0].cmd)
        assertEquals("power.cancel", route("예약 취소")!!.actions[0].cmd)

        val ambiguous = route("잠깐 뒤 재시작")!!
        assertEquals("clarify", ambiguous.matchedBy)
        assertTrue(ambiguous.actions.isEmpty())
        assertTrue(ambiguous.reply.contains("정확히 알려줘"))
    }

    // ------------------------------------------------------------ status

    @Test
    fun statusSummaryUsesTelemetryAndSchedule() {
        val scheduled = listOf(ScheduledActionInfo("1-1", "restart", 10800, 1_799_995_000.0, 1000))
        val status = route("PC 상태 요약해줘", scheduled)!!
        assertEquals("status", status.matchedBy)
        assertTrue(status.actions.isEmpty())
        assertTrue(status.reply.contains("DESKTOP-ACA5T4H"))
        assertTrue(status.reply.contains("CPU 23%"))
        assertTrue(status.reply.contains("재시작 예약"))

        assertEquals("status", route("CPU")!!.matchedBy)
        assertEquals("status", route("GPU 온도 어때")!!.matchedBy)
        assertEquals("status", route("메모리 사용률 알려줘")!!.matchedBy)
        // Process listing is not a status query
        assertNull(route("CPU 많이 쓰는 프로세스 보여줘"))
    }

    // ------------------------------------------------------------ notifications

    @Test
    fun notificationQueriesAreDetected() {
        val kakao = route("카톡 알림 요약해줘")!!
        assertEquals("notification", kakao.matchedBy)
        assertEquals("카톡", kakao.notificationApp)
        assertTrue(kakao.notificationSummarize)

        val disco = route("디코 알림 뭐 왔어?")!!
        assertEquals("notification", disco.matchedBy)
        assertEquals("디코", disco.notificationApp)
        assertFalse(disco.notificationSummarize)

        val all = route("알림 요약해줘")!!
        assertEquals("notification", all.matchedBy)
        assertNull(all.notificationApp)
        assertTrue(all.notificationSummarize)
    }

    // ------------------------------------------------------------ app launch / URL open (v7.1.0)

    @Test
    fun appLaunchAliasesRouteDeterministically() {
        val discord = route("디스코드 열어줘")!!
        assertEquals("app", discord.matchedBy)
        assertEquals(1, discord.actions.size)
        assertEquals("app.launch", discord.actions[0].cmd)
        assertEquals("discord", discord.actions[0].args.getString("target"))

        assertEquals("discord", route("디코 켜줘")!!.actions[0].args.getString("target"))
        assertEquals("discord", route("Discord 실행해줘")!!.actions[0].args.getString("target"))
        assertEquals("discord", route("디스코드를 열어줘")!!.actions[0].args.getString("target"))
        assertEquals("chrome", route("크롬 실행해줘")!!.actions[0].args.getString("target"))
        assertEquals("chrome", route("크롬 켜줘")!!.actions[0].args.getString("target"))
        assertEquals("msedge", route("엣지 열어줘")!!.actions[0].args.getString("target"))
        assertEquals("kakaotalk", route("카카오톡 열어")!!.actions[0].args.getString("target"))
        assertEquals("notepad", route("메모장 켜줘")!!.actions[0].args.getString("target"))
        assertEquals("calc", route("계산기 띄워줘")!!.actions[0].args.getString("target"))
        assertEquals("ms-settings:", route("설정 열어줘")!!.actions[0].args.getString("target"))
        // "파일 탐색기" / "브이에스코드" contain file/code words but are explicit app aliases
        assertEquals("explorer", route("파일 탐색기 열어줘")!!.actions[0].args.getString("target"))
        assertEquals("code", route("브이에스코드 열어줘")!!.actions[0].args.getString("target"))

        // Unknown app names still become app.launch (never left for Nano to pick fs.list)
        val unknown = route("포토샵 열어줘")!!
        assertEquals("app", unknown.matchedBy)
        assertEquals("app.launch", unknown.actions[0].cmd)
        assertEquals("포토샵", unknown.actions[0].args.getString("target"))
        assertEquals("티스토리", route("티스토리 실행해줘")!!.actions[0].args.getString("target"))
    }

    @Test
    fun websiteAliasesOpenUrls() {
        val yt = route("유튜브 틀어줘")!!
        assertEquals("url", yt.matchedBy)
        assertEquals("url.open", yt.actions[0].cmd)
        assertEquals("https://www.youtube.com", yt.actions[0].args.getString("url"))
        assertEquals("https://github.com", route("깃허브 열어줘")!!.actions[0].args.getString("url"))
        assertEquals("https://www.naver.com", route("네이버 열어줘")!!.actions[0].args.getString("url"))
        assertEquals("https://chzzk.naver.com", route("치지직 켜줘")!!.actions[0].args.getString("url"))
        assertEquals("https://www.sooplive.co.kr", route("숲 열어줘")!!.actions[0].args.getString("url"))
    }

    @Test
    fun fileAndFolderRequestsAreNotHijackedAsAppLaunch() {
        for (q in listOf(
            "test.txt 파일 열어줘",
            "바탕화면 폴더 열어줘",
            "다운로드 폴더 열어줘",
            "문서 폴더 열어",
            "notes.pdf 열어줘",
            "C:\\Users\\koharu\\Desktop 열어줘",
            "https://example.com/a.html 열어줘",
            "바탕화면 열어줘",
        )) {
            assertNull("hijacked as app.launch: $q", LocalIntentRouter.appLaunchIntent(q))
            val r = route(q)
            assertTrue(
                "hijacked route: $q -> ${r?.actions?.firstOrNull()?.cmd}",
                r == null || r.actions.none { it.cmd == "app.launch" || it.cmd == "url.open" },
            )
        }
    }

    // ------------------------------------------------------------ file creation → fs.write (v7.1.2)

    @Test
    fun fileCreationRequestsRouteToFsWriteNotMkdir() {
        val hello = route("바탕화면에 hello.txt 만들고 거기에 안녕하세요 넣어서 저장해줘")!!
        assertEquals("file", hello.matchedBy)
        assertEquals(1, hello.actions.size)
        assertEquals("fs.write", hello.actions[0].cmd)
        assertEquals("바탕화면/hello.txt", hello.actions[0].args.getString("path"))
        assertEquals("안녕하세요", hello.actions[0].args.getString("content"))
        assertTrue(hello.actions[0].args.getBoolean("create_dirs"))

        val memo = route("바탕 화면에 memo.txt 만들어줘")!!
        assertEquals("fs.write", memo.actions[0].cmd)
        assertEquals("바탕 화면/memo.txt", memo.actions[0].args.getString("path"))
        assertEquals("", memo.actions[0].args.getString("content"))

        val notes = route("문서에 notes.md 만들고 '오늘 할 일' 적어서 저장해줘")!!
        assertEquals("fs.write", notes.actions[0].cmd)
        assertEquals("문서/notes.md", notes.actions[0].args.getString("path"))
        assertEquals("오늘 할 일", notes.actions[0].args.getString("content"))

        val test = route("바탕 화면에 test.txt 만들어줘 내용: 반가워")!!
        assertEquals("fs.write", test.actions[0].cmd)
        assertEquals("바탕 화면/test.txt", test.actions[0].args.getString("path"))
        assertEquals("반가워", test.actions[0].args.getString("content"))

        val downloads = route("다운로드 폴더에 notes.md 생성해줘")!!
        assertEquals("fs.write", downloads.actions[0].cmd)
        assertEquals("다운로드/notes.md", downloads.actions[0].args.getString("path"))
        assertEquals("", downloads.actions[0].args.getString("content"))

        val doc = route("문서에 a.txt 만들고 '안녕 세상' 저장해")!!
        assertEquals("fs.write", doc.actions[0].cmd)
        assertEquals("문서/a.txt", doc.actions[0].args.getString("path"))
        assertEquals("안녕 세상", doc.actions[0].args.getString("content"))

        val bare = route("hello.txt 만들어줘")!!
        assertEquals("file", bare.matchedBy)
        assertEquals("fs.write", bare.actions[0].cmd)
        assertEquals("hello.txt", bare.actions[0].args.getString("path"))
        assertEquals("", bare.actions[0].args.getString("content"))
        assertTrue(bare.actions[0].args.getBoolean("create_dirs"))

        // "hello.txt에 안녕이라고 써줘" style content
        val write = route("바탕화면에 note.txt에 반가워라고 써줘")!!
        assertEquals("fs.write", write.actions[0].cmd)
        assertEquals("바탕화면/note.txt", write.actions[0].args.getString("path"))
        assertEquals("반가워", write.actions[0].args.getString("content"))
    }

    @Test
    fun folderCreationAndAppLaunchAreNotHijackedByFileCreation() {
        // Folder creation has no file extension → not fs.write (left to the model's fs.mkdir)
        for (q in listOf("바탕화면에 새폴더 폴더 만들어줘", "바탕화면에 새폴더 만들어줘", "폴더 만들어줘", "다운로드에 프로젝트 폴더 생성해줘")) {
            val r = route(q)
            assertTrue(
                "folder request hijacked as file write: $q -> ${r?.actions?.firstOrNull()?.cmd}",
                r == null || r.actions.none { it.cmd == "fs.write" || it.cmd == "fs.mkdir" },
            )
        }
        // App launch still wins
        val discord = route("디스코드 열어줘")!!
        assertEquals("app", discord.matchedBy)
        assertEquals("app.launch", discord.actions[0].cmd)
        assertEquals("discord", discord.actions[0].args.getString("target"))
        // Opening / reading an existing file or naming a library is not file creation
        assertNull(route("바탕화면에 hello.txt 열어줘"))
        val next = route("next.js로 웹사이트 만들어줘")
        assertTrue("next.js hijacked: ${next?.actions?.firstOrNull()?.cmd}", next == null || next.actions.none { it.cmd == "fs.write" })
    }

    // ------------------------------------------------------------ non-commands fall through to the model

    @Test
    fun generalChatAndAmbiguousQuestionsFallThrough() {
        assertNull(route("오늘 날씨 어때?"))
        assertNull(route("안녕?"))
        assertNull(route("파이썬으로 정렬 함수 짜줘"))
        assertNull(route("볼륨이 뭐야"))
        assertNull(route("재생이라는 말 뜻이 뭐야?"))
    }
}
