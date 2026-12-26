package live.koharu.pcremote

import live.koharu.pcremote.ai.AiPlanner
import live.koharu.pcremote.ai.DelayParse
import live.koharu.pcremote.ai.DelayParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelayParserTest {

    private fun sec(text: String): Long {
        val r = DelayParser.parse(text)
        assertTrue("expected Parsed for '$text' but was $r", r is DelayParse.Parsed)
        return (r as DelayParse.Parsed).seconds
    }

    @Test
    fun parsesArabicUnitDelays() {
        assertEquals(10800L, sec("3시간 뒤 재시작"))
        assertEquals(10800L, sec("3시간 후 재시작해줘"))
        assertEquals(5400L, sec("1시간 30분 후 종료"))
        assertEquals(30L, sec("30초 뒤 잠금"))
        assertEquals(300L, sec("5분 후 절전"))
        assertEquals(10L, sec("10초 있다가 재시작"))
        assertEquals(30L, sec("30초 후에 종료해줘"))
        assertEquals(86_400L, sec("1일 뒤 재시작"))
        assertEquals(10800L, sec("3시간 재시작")) // unit alone is enough for a power action
    }

    @Test
    fun parsesNativeKoreanNumeralsAndHalf() {
        assertEquals(3600L, sec("한 시간 뒤 재시작"))
        assertEquals(7200L, sec("두 시간 후 종료"))
        assertEquals(10800L, sec("세 시간 뒤 재시작"))
        assertEquals(600L, sec("열 분 후 종료"))
        assertEquals(1800L, sec("반 시간 뒤 재시작"))
        assertEquals(5400L, sec("한 시간 반 뒤 절전"))
        assertEquals(9000L, sec("두 시간 반 후 종료"))
        assertEquals(86_400L, sec("하루 뒤 재시작"))
        assertEquals(172_800L, sec("이틀 후 종료"))
    }

    @Test
    fun cancelAndImmediateRequestsHaveNoDelay() {
        assertEquals(DelayParse.None, DelayParser.parse("재시작 예약 취소"))
        assertEquals(DelayParse.None, DelayParser.parse("예약 취소해줘"))
        assertEquals(DelayParse.None, DelayParser.parse("재시작해줘"))
        assertEquals(DelayParse.None, DelayParser.parse("지금 재시작해줘"))
        assertEquals(DelayParse.None, DelayParser.parse(""))
        assertEquals(DelayParse.None, DelayParser.parse("볼륨 30으로 줄여줘"))
    }

    @Test
    fun ambiguousVagueTimeAsksForClarification() {
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("잠깐 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("잠시 후 종료해줘"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("몇 분 후에 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("이따가 절전해줘"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("나중에 재시작"))
        // beyond the 1-year server limit
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("500일 뒤 재시작"))
    }

    @Test
    fun parsesCompoundAmountsWithoutSpacesAndBoundaries() {
        // "1시간반" (no space) and "2시간30분" (no space) — common Korean forms
        assertEquals(5400L, sec("1시간반 뒤 재시작"))
        assertEquals(9000L, sec("2시간30분 뒤 종료"))
        assertEquals(5400L, sec("한시간반 뒤 절전"))
        assertEquals(43200L, sec("열두 시간 뒤 재시작"))
        assertEquals(1_209_600L, sec("2주 뒤 종료"))
        assertEquals(259_200L, sec("사흘 뒤 재시작"))
        // explicit zero is a concrete 0-second delay, not a missing delay
        assertEquals(0L, sec("0초 뒤 재시작"))
        assertEquals(0L, sec("0시간 뒤 종료"))
    }

    @Test
    fun clockAndCalendarWordsAreAmbiguousNotImmediate() {
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("내일 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("내일 아침에 종료해줘"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("모레 절전"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("오늘 밤 12시에 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("다음 주 금요일 종료"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("아침 8시 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("한 달 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("두 달 후 종료"))
        // concrete elapsed units still win over an unrelated clock word
        assertEquals(10800L, sec("내일까지 3시간 뒤 재시작"))
    }

    @Test
    fun malformedOrOverflowingAmountsAreAmbiguousNotImmediate() {
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("1.5시간 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("2.5분 후 종료"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("삼십 분 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("십오 분 후 종료"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("99999999999999999999시간 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("9223372036854775807시간 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("반 분 뒤 재시작"))
        assertEquals(DelayParse.Ambiguous, DelayParser.parse("몇 주 후 재시작"))
        // "한 주" followed by another word (주문) is not a week unit
        assertEquals(DelayParse.None, DelayParser.parse("한 주문만 재시작"))
    }

    @Test
    fun formatsDurations() {
        assertEquals("즉시", DelayParser.formatDuration(0))
        assertEquals("30초", DelayParser.formatDuration(30))
        assertEquals("5분", DelayParser.formatDuration(300))
        assertEquals("1시간 30분", DelayParser.formatDuration(5400))
        assertEquals("3시간", DelayParser.formatDuration(10800))
        assertEquals("1분 5초", DelayParser.formatDuration(65))
    }

    @Test
    fun safetyOverridesModelDelayAndRejectsAmbiguous() {
        // Model returned 0 / omitted delay_sec while the user said "3시간 뒤"
        val plan = AiPlanner.parseResponse("""{"reply":"재시작합니다","actions":[{"cmd":"power.restart","delay_sec":0}]}""")
        val fixed = AiPlanner.applyDelaySafety(plan, "3시간 뒤에 재시작해줘")
        assertEquals(1, fixed.actions.size)
        assertEquals(10800L, fixed.actions[0].args.getLong("delay_sec"))
        assertEquals(10800L, fixed.actions[0].delaySec)
        assertNull(fixed.clarification)

        val omitted = AiPlanner.parseResponse("""{"reply":"종료","actions":[{"cmd":"power.shutdown"}]}""")
        val fixed2 = AiPlanner.applyDelaySafety(omitted, "1시간 30분 후 종료")
        assertEquals(5400L, fixed2.actions[0].args.getLong("delay_sec"))

        val lock = AiPlanner.parseResponse("""{"reply":"잠금","actions":[{"cmd":"power.lock"}]}""")
        val fixed3 = AiPlanner.applyDelaySafety(lock, "30초 뒤 잠금")
        assertEquals(30L, fixed3.actions[0].args.getLong("delay_sec"))
        assertEquals("lock", fixed3.actions[0].powerAction)

        val sleep = AiPlanner.parseResponse("""{"reply":"절전","actions":[{"cmd":"power.sleep"}]}""")
        val fixed4 = AiPlanner.applyDelaySafety(sleep, "5분 후 절전")
        assertEquals(300L, fixed4.actions[0].args.getLong("delay_sec"))

        // Ambiguous phrase → no action, clarification message instead of immediate execution
        val ambiguous = AiPlanner.parseResponse("""{"reply":"재시작","actions":[{"cmd":"power.restart","delay_sec":0}]}""")
        val clarified = AiPlanner.applyDelaySafety(ambiguous, "잠깐 뒤 재시작해줘")
        assertTrue(clarified.actions.isEmpty())
        assertNotNull(clarified.clarification)
        assertTrue(clarified.reply.contains("알려줘"))

        // No time phrase at all: restart/shutdown keep the 30 s safety window,
        // "지금" makes it immediate.
        val plain = AiPlanner.parseResponse("""{"reply":"재시작","actions":[{"cmd":"power.restart"}]}""")
        val d1 = AiPlanner.applyDelaySafetyToAction(plain.actions[0], "재시작해줘")
        assertEquals(30L, d1.action!!.args.getLong("delay_sec"))
        val d2 = AiPlanner.applyDelaySafetyToAction(plain.actions[0], "지금 재시작해줘")
        assertEquals(0L, d2.action!!.args.getLong("delay_sec"))
    }
}
