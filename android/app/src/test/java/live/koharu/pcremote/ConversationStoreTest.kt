package live.koharu.pcremote

import live.koharu.pcremote.ai.ChatTurn
import live.koharu.pcremote.ai.Conversation
import live.koharu.pcremote.ai.ConversationStore
import live.koharu.pcremote.ai.StepLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConversationStoreTest {

    @Test
    fun sanitizeTitleStripsQuotesPunctuationAndLabels() {
        assertEquals("카톡 알림 요약", ConversationStore.sanitizeTitle("\"카톡 알림 요약\"", "질문"))
        assertEquals("3시간 뒤 재시작", ConversationStore.sanitizeTitle("제목: 3시간 뒤 재시작.", "질문"))
        assertEquals("파일 수정", ConversationStore.sanitizeTitle("{\"title\":\"파일 수정\"}", "질문"))
        assertEquals("오늘 날씨", ConversationStore.sanitizeTitle("『오늘 날씨』", "질문"))
        assertEquals("코드 오류 수정", ConversationStore.sanitizeTitle("### 코드 오류 수정!!", "질문"))
        assertEquals("한 줄 제목", ConversationStore.sanitizeTitle("한 줄 제목\n두 번째 줄 설명", "질문"))
        // blank / punctuation-only → fallback (first question, 16 chars)
        assertEquals("첫 질문입니다 정말로 길게 이", ConversationStore.sanitizeTitle("   ", "첫 질문입니다 정말로 길게 이어지는 질문"))
        assertEquals("...", ConversationStore.sanitizeTitle("...", "...")) // fallback itself sanitized only when blank
    }

    @Test
    fun sanitizeTitleTruncatesTo16Chars() {
        val raw = "아주아주 긴 대화 제목을 만들어 달라고 요청한 경우입니다"
        val title = ConversationStore.sanitizeTitle(raw, "질문")
        assertEquals(16, title.length)
        assertFalse(title.contains("\""))
    }

    @Test
    fun titleFromQuestionTakesFirst16Chars() {
        assertEquals("카톡 알림 요약해줘", ConversationStore.titleFromQuestion("카톡 알림 요약해줘"))
        val long = ConversationStore.titleFromQuestion("이 질문은 스무 글자가 훨씬 넘는 아주 긴 질문입니다")
        assertEquals("이 질문은 스무 글자가 훨씬", long)
        assertTrue(long.length <= 16)
        assertEquals("새 대화", ConversationStore.titleFromQuestion("   "))
        assertEquals("줄 바꿈 정리", ConversationStore.titleFromQuestion("줄\n바꿈   정리"))
    }

    @Test
    fun savesAndLoadsConversationsAsJsonFile() {
        val dir = File(System.getProperty("java.io.tmpdir"), "pc-remote-conv-test-${System.nanoTime()}")
        val file = File(dir, "conversations.json")
        val store = ConversationStore(file)
        val conv = Conversation(
            id = "c1",
            title = "카톡 알림 요약",
            titleGenerated = true,
            createdAt = 1000L,
            updatedAt = 2000L,
            turns = listOf(
                ChatTurn(id = 1L, role = "user", text = "카톡 알림 요약해줘", ts = 1000L),
                ChatTurn(
                    id = 2L, role = "assistant", text = "요약입니다", ts = 2000L,
                    steps = listOf(StepLog(1, "카톡 알림 요약", "app=카톡", "ok", "3건 요약 준비")),
                ),
            ),
        )
        store.save(listOf(conv))
        assertTrue(file.isFile)

        val loaded = store.load()
        assertEquals(1, loaded.size)
        assertEquals("c1", loaded[0].id)
        assertEquals("카톡 알림 요약", loaded[0].title)
        assertTrue(loaded[0].titleGenerated)
        assertEquals(2, loaded[0].turns.size)
        assertEquals("요약입니다", loaded[0].turns[1].text)
        assertEquals(1, loaded[0].turns[1].steps.size)
        assertEquals("ok", loaded[0].turns[1].steps[0].status)

        // corrupt / missing file → empty list, never throws
        file.writeText("{broken json")
        assertTrue(store.load().isEmpty())
        file.delete()
        assertTrue(store.load().isEmpty())

        // whitespace-only and empty-object JSON are treated as empty
        file.writeText("   \n\t  ")
        assertTrue(store.load().isEmpty())
        file.writeText("{}")
        assertTrue(store.load().isEmpty())
        file.writeText("{\"conversations\":[]}")
        assertTrue(store.load().isEmpty())
        dir.deleteRecursively()
    }

    @Test
    fun capsConversationsAndTurnsWhenLoadingOversizedFiles() {
        val dir = File(System.getProperty("java.io.tmpdir"), "pc-remote-conv-caps-${System.nanoTime()}")
        val file = File(dir, "conversations.json")
        val store = ConversationStore(file)
        val convs = (1..(ConversationStore.MAX_CONVERSATIONS + 5)).map { i ->
            Conversation(id = "c$i", title = "대화 $i", updatedAt = i.toLong() * 1000L, turns = emptyList())
        }
        store.save(convs)
        val loaded = store.load()
        assertEquals(ConversationStore.MAX_CONVERSATIONS, loaded.size)
        // newest first
        assertEquals((ConversationStore.MAX_CONVERSATIONS + 5).toLong(), loaded.first().updatedAt / 1000L)

        // hand-edited file with too many conversations is capped on load
        val root = org.json.JSONObject()
        val arr = org.json.JSONArray()
        for (i in 1..(ConversationStore.MAX_CONVERSATIONS + 3)) {
            arr.put(
                org.json.JSONObject()
                    .put("id", "h$i")
                    .put("title", "수동 $i")
                    .put("updatedAt", i.toLong() * 100L)
                    .put("turns", org.json.JSONArray())
            )
        }
        file.writeText(root.put("conversations", arr).toString())
        assertEquals(ConversationStore.MAX_CONVERSATIONS, store.load().size)
        assertTrue(store.load().first().id == "h${ConversationStore.MAX_CONVERSATIONS + 3}")
        dir.deleteRecursively()
    }

    @Test
    fun safeTakeDoesNotSplitSurrogatePairs() {
        // "가" + 😀 (surrogate pair) + "나"
        val s = "가\uD83D\uDE00나"
        assertEquals("가", ConversationStore.safeTake(s, 2))
        assertEquals("가\uD83D\uDE00", ConversationStore.safeTake(s, 3))
        assertEquals(s, ConversationStore.safeTake(s, 4))
        assertEquals("가\uD83D\uDE00나", ConversationStore.safeTake(s, 99))
        assertEquals("", ConversationStore.safeTake(s, 0))
        // title truncation drops an emoji at the cut instead of leaving a lone surrogate
        val title = ConversationStore.sanitizeTitle("123456789012345\uD83D\uDE00", "질문")
        assertEquals(15, title.length)
        assertFalse(title.any { it.isSurrogate() })
    }

    @Test
    fun diagnosticsRoundTripIsPersistedAndCapped() {
        val dir = File(System.getProperty("java.io.tmpdir"), "pc-remote-diag-test-${System.nanoTime()}")
        val file = File(dir, "conversations.json")
        val store = ConversationStore(file)
        val raw = "원본 응답:\n{\"final\":false}"
        val conv = Conversation(
            id = "c2", title = "디버그",
            turns = listOf(
                ChatTurn(id = 1L, role = "assistant", text = "로컬 대체 응답", diagnostics = raw),
                ChatTurn(id = 2L, role = "assistant", text = "긴 진단", diagnostics = "x".repeat(5000)),
            ),
        )
        store.save(listOf(conv))
        val loaded = store.load()
        assertEquals(raw, loaded[0].turns[0].diagnostics)
        assertEquals(ConversationStore.MAX_DIAGNOSTICS, loaded[0].turns[1].diagnostics!!.length)
        // a normal turn without diagnostics stays null
        assertEquals(null, ChatTurn(id = 3L, role = "assistant", text = "ok").diagnostics)
        dir.deleteRecursively()
    }
}
