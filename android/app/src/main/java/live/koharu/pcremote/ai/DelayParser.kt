package live.koharu.pcremote.ai

/** Deterministic result of reading a Korean relative-time phrase from a prompt. */
sealed interface DelayParse {
    /** No delay mentioned (e.g. "재시작해줘", "지금 재시작"). */
    data object None : DelayParse
    /** A concrete delay in seconds (e.g. "3시간 뒤" → 10800). */
    data class Parsed(val seconds: Long) : DelayParse
    /** A delayed action was requested but the amount cannot be pinned down ("잠깐 뒤", "몇 분 후", "내일"). */
    data object Ambiguous : DelayParse
}

/**
 * Deterministic Korean relative-time parser. The on-device model's
 * `delay_sec` is ALWAYS cross-checked against this parser so a delayed power
 * command can never fire immediately by mistake.
 *
 * Supports Arabic and native Korean numerals, compound units and "반":
 *  - "3시간 뒤", "1시간 30분 후", "30초 뒤", "5분 후", "10초 있다가"
 *  - "한 시간 뒤", "두 시간 후", "세 시간", "열 분 후", "열두 시간 후"
 *  - "반 시간 뒤" (30분), "한 시간 반 뒤" (90분), "1시간반 뒤" (90분), "2시간30분" (150분)
 *  - "하루/이틀/사흘 뒤", "2주 뒤"
 *  - Explicit zero ("0초 뒤") is a concrete 0-second delay (immediate).
 *
 * Anything the parser cannot pin down to an exact second count — vague words
 * ("잠깐", "몇 분"), clock words ("내일", "아침", "8시"), Sino-Korean numerals
 * it does not expand ("삼십 분"), fractional hours ("1.5시간"), or amounts over
 * the 1-year limit — returns [DelayParse.Ambiguous] so the planner asks the
 * user for an exact time instead of firing immediately.
 */
object DelayParser {
    const val MAX_DELAY_SEC = 31_536_000L // 1 year, matches the server limit

    private val KOREAN_NUM = mapOf(
        "한" to 1L, "두" to 2L, "세" to 3L, "네" to 4L, "다섯" to 5L,
        "여섯" to 6L, "일곱" to 7L, "여덟" to 8L, "아홉" to 9L, "열" to 10L,
        "열한" to 11L, "열두" to 12L, "열세" to 13L, "열네" to 14L, "열다섯" to 15L,
        "열여섯" to 16L, "열일곱" to 17L, "열여덟" to 18L, "열아홉" to 19L,
        "스물" to 20L, "서른" to 30L, "마흔" to 40L, "쉰" to 50L,
    )

    // Longest alternatives first so "열한" wins over "열", "열두" over "두", etc.
    // "주" is only a week unit when not starting another word (주말/주문/주소/…).
    private val UNIT_REGEX = Regex(
        "(\\d+|열한|열두|열세|열네|열다섯|열여섯|열일곱|열여덟|열아홉|스물|서른|마흔|쉰|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|반)\\s*(시간|분|초|일|주(?!말|문|소|차|변|기|로))"
    )
    private val FRACTION_REGEX = Regex("\\d+\\.\\d+\\s*(시간|분|초|일|주)")
    private val SINO_NUM_REGEX = Regex("[일이삼사오육칠팔구십백천영]+\\s*(시간|분|초|일|주)")
    private val VAGUE_REGEX = Regex(
        "(잠깐|잠시|조금|금방|이따|이따가|나중|한참|얼마\\s*뒤|좀\\s*있다|" +
            "몇\\s*(시간|분|초|일|주|달)|" +
            "(\\d+|한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|몇)\\s*달)"
    )
    private val CLOCK_WORD_REGEX = Regex(
        "(내일|모레|어제|오늘|아침|점심|저녁|밤|새벽|주말|평일|다음\\s*주|다음\\s*달|이번\\s*주|이번\\s*달|" +
            "월요일|화요일|수요일|목요일|금요일|토요일|일요일|" +
            "\\d{1,2}\\s*시(?!간)|(?:한|두|세|네|다섯|여섯|일곱|여덟|아홉|열|열한|열두)\\s*시(?!간))"
    )

    /** "하루/이틀/사흘…" are day words without a unit suffix → normalise to "1일"…"10일". */
    private fun normalizeDayWords(text: String): String =
        text.replace("\u00A0", " ")
            .replace("하루", "1일")
            .replace("이틀", "2일")
            .replace("사흘", "3일")
            .replace("나흘", "4일")
            .replace("닷새", "5일")
            .replace("엿새", "6일")
            .replace("이레", "7일")
            .replace("여드레", "8일")
            .replace("아흐레", "9일")
            .replace("열흘", "10일")

    fun parse(prompt: String): DelayParse {
        val text = prompt.trim()
        if (text.isEmpty()) return DelayParse.None
        val compact = normalizeDayWords(text)
        // "1.5시간" is not an integer-second delay we can pin down here.
        if (FRACTION_REGEX.containsMatchIn(compact)) return DelayParse.Ambiguous

        var total = 0L
        var matched = false
        var lastUnitEnd = -1
        var lastUnitWasHour = false
        var invalidAmount = false

        for (m in UNIT_REGEX.findAll(compact)) {
            val numToken = m.groupValues[1]
            val unit = m.groupValues[2]
            if (numToken == "반") {
                // "반 시간" = 30 minutes; "반 분"/"반 일" are not valid units.
                if (unit != "시간") {
                    invalidAmount = true
                    continue
                }
                matched = true
                lastUnitEnd = m.range.last + 1
                lastUnitWasHour = false
                total += 30 * 60
                continue
            }
            val count: Long? =
                if (numToken.all { it.isDigit() }) numToken.toLongOrNull() else KOREAN_NUM[numToken]
            if (count == null) {
                // Digits that overflow Long (e.g. 99999999999999999999시간)
                invalidAmount = true
                continue
            }
            val secondsPerUnit = when (unit) {
                "시간" -> 3600L
                "분" -> 60L
                "초" -> 1L
                "일" -> 86_400L
                "주" -> 7 * 86_400L
                else -> continue
            }
            // Reject overflowing products/sums instead of wrapping around.
            val product = runCatching { Math.multiplyExact(count, secondsPerUnit) }.getOrNull()
                ?: return DelayParse.Ambiguous
            val next = runCatching { Math.addExact(total, product) }.getOrNull()
                ?: return DelayParse.Ambiguous
            total = next
            matched = true
            lastUnitEnd = m.range.last + 1
            lastUnitWasHour = unit == "시간"
        }

        if (invalidAmount) return DelayParse.Ambiguous

        // "한 시간 반" / "1시간반" → the trailing 반 adds 30 minutes.
        if (matched && lastUnitWasHour && lastUnitEnd in 0..compact.length) {
            val tail = compact.substring(lastUnitEnd)
            val rest = tail.trimStart()
            if (rest.startsWith("반") && (rest.length == 1 || !rest[1].isLetterOrDigit())) {
                total = runCatching { Math.addExact(total, 30 * 60) }.getOrNull()
                    ?: return DelayParse.Ambiguous
            }
        }

        if (matched) {
            if (total > MAX_DELAY_SEC) return DelayParse.Ambiguous
            // Explicit zero ("0초 뒤") is Parsed(0): immediate, not a missing delay.
            return DelayParse.Parsed(total)
        }

        // No concrete amount. "삼십 분"/"이십 초" (unexpanded Sino-Korean numerals)
        // and vague/clock phrases must be clarified instead of firing immediately.
        if (SINO_NUM_REGEX.containsMatchIn(compact)) return DelayParse.Ambiguous
        if (VAGUE_REGEX.containsMatchIn(compact)) return DelayParse.Ambiguous
        if (CLOCK_WORD_REGEX.containsMatchIn(compact)) return DelayParse.Ambiguous
        return DelayParse.None
    }

    /** Human-readable Korean duration, e.g. 10800 → "3시간", 5400 → "1시간 30분". */
    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return "즉시"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val parts = ArrayList<String>()
        if (h > 0) parts.add("${h}시간")
        if (m > 0) parts.add("${m}분")
        if (s > 0 || parts.isEmpty()) parts.add("${s}초")
        return parts.joinToString(" ")
    }
}
