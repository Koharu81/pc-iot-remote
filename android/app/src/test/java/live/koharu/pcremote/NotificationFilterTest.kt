package live.koharu.pcremote

import live.koharu.pcremote.notif.NotificationFilter
import live.koharu.pcremote.notif.StoredNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {

    private fun note(pkg: String, label: String, title: String, text: String, time: Long = 1_700_000_000_000L) =
        StoredNotification(1L, pkg, label, title, text, time)

    @Test
    fun resolvesKoreanAppAliases() {
        assertEquals(setOf("com.kakao.talk"), NotificationFilter.resolve("카톡"))
        assertEquals(setOf("com.kakao.talk"), NotificationFilter.resolve("카카오톡"))
        assertEquals(setOf("com.kakao.talk"), NotificationFilter.resolve(" KakaoTalk "))
        assertEquals(setOf("com.discord"), NotificationFilter.resolve("디코"))
        assertEquals(setOf("com.discord"), NotificationFilter.resolve("디스코드"))
        assertEquals(setOf("com.instagram.android"), NotificationFilter.resolve("인스타"))
        assertEquals(setOf("com.google.android.gm"), NotificationFilter.resolve("지메일"))
        assertEquals(setOf("com.google.android.youtube"), NotificationFilter.resolve("유튜브"))
        val sms = NotificationFilter.resolve("문자")!!
        assertTrue("com.google.android.apps.messaging" in sms)
        assertTrue("com.samsung.android.messaging" in sms)
        val mail = NotificationFilter.resolve("메일")!!
        assertTrue("com.google.android.gm" in mail)
        assertTrue("com.microsoft.office.outlook" in mail)
        assertTrue("com.discord" in NotificationFilter.resolve("디코 앱")!!)
    }

    @Test
    fun fallsBackToLabelOrPackageSubstring() {
        val known = mapOf(
            "com.samsung.android.galaxy.store" to "갤럭시 스토어",
            "com.baemin.order" to "배달의민족",
        )
        assertEquals(setOf("com.samsung.android.galaxy.store"), NotificationFilter.resolve("갤럭시", known))
        assertEquals(setOf("com.baemin.order"), NotificationFilter.resolve("baemin", known))
        // unknown query → empty set (no match), blank → null (all)
        assertEquals(emptySet<String>(), NotificationFilter.resolve("없는앱이름xyz", known))
        assertNull(NotificationFilter.resolve(null))
        assertNull(NotificationFilter.resolve("   "))
    }

    @Test
    fun filtersRecordsAndFormatsList() {
        val k = note("com.kakao.talk", "카카오톡", "엄마", "밥 먹었니?")
        val d = note("com.discord", "Discord", "자수냥", "ㅋㅋㅋ")
        val kakao = NotificationFilter.resolve("카톡")
        assertTrue(NotificationFilter.matches(k, kakao))
        assertFalse(NotificationFilter.matches(d, kakao))
        assertTrue(NotificationFilter.matches(d, null))

        val formatted = NotificationFilter.formatList(listOf(k, d))
        assertTrue(formatted.contains("카카오톡 · 엄마 — 밥 먹었니?"))
        assertTrue(formatted.contains("Discord · 자수냥 — ㅋㅋㅋ"))
        assertTrue(formatted.lines().size == 2)
        assertEquals("알림이 없습니다.", NotificationFilter.formatList(emptyList()))
        // whitespace everywhere / non-positive max never crash and still list one item
        assertEquals(setOf("com.discord"), NotificationFilter.resolve("  디코\t앱 "))
        assertEquals(setOf("com.discord"), NotificationFilter.resolve("디\u00A0스코드"))
        assertNull(NotificationFilter.resolve(" \u00A0\t "))
        assertEquals(1, NotificationFilter.formatList(listOf(k, d), 0).lines().size)
        assertEquals(1, NotificationFilter.formatList(listOf(k, d), -5).lines().size)
    }
}
