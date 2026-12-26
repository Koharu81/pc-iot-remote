package live.koharu.pcremote.notif

/** One notification captured from the device's NotificationListenerService. */
data class StoredNotification(
    val id: Long,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val timeMs: Long,
)

/**
 * Korean app-alias → package mapping and filtering used by the local AI tools
 * `notifications.list` / `notifications.summarize`. Pure Kotlin (unit-tested).
 */
object NotificationFilter {
    /** normalized query → package names */
    private val ALIASES: Map<String, List<String>> = buildMap {
        put("카톡", listOf("com.kakao.talk"))
        put("카카오톡", listOf("com.kakao.talk"))
        put("카카오", listOf("com.kakao.talk"))
        put("kakao", listOf("com.kakao.talk"))
        put("kakaotalk", listOf("com.kakao.talk"))
        put("katalk", listOf("com.kakao.talk"))
        put("디코", listOf("com.discord"))
        put("디스코드", listOf("com.discord"))
        put("discord", listOf("com.discord"))
        put("인스타", listOf("com.instagram.android"))
        put("인스타그램", listOf("com.instagram.android"))
        put("instagram", listOf("com.instagram.android"))
        put("ig", listOf("com.instagram.android"))
        put("문자", listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms"))
        put("메시지", listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms"))
        put("sms", listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms"))
        put("문자메시지", listOf("com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms"))
        put("메일", listOf("com.google.android.gm", "com.samsung.android.email.provider", "com.microsoft.office.outlook"))
        put("이메일", listOf("com.google.android.gm", "com.samsung.android.email.provider", "com.microsoft.office.outlook"))
        put("지메일", listOf("com.google.android.gm"))
        put("gmail", listOf("com.google.android.gm"))
        put("mail", listOf("com.google.android.gm", "com.samsung.android.email.provider", "com.microsoft.office.outlook"))
        put("유튜브", listOf("com.google.android.youtube"))
        put("youtube", listOf("com.google.android.youtube"))
        put("텔레", listOf("org.telegram.messenger"))
        put("텔레그램", listOf("org.telegram.messenger"))
        put("telegram", listOf("org.telegram.messenger"))
        put("밴드", listOf("com.nhn.android.band"))
        put("band", listOf("com.nhn.android.band"))
        put("네이버", listOf("com.nhn.android.search"))
        put("naver", listOf("com.nhn.android.search"))
        put("토스", listOf("viva.republica.toss"))
        put("toss", listOf("viva.republica.toss"))
        put("쿠팡", listOf("com.coupang.mobile"))
        put("coupang", listOf("com.coupang.mobile"))
        put("스팀", listOf("com.valvesoftware.android.steam.community"))
        put("steam", listOf("com.valvesoftware.android.steam.community"))
    }

    /**
     * Resolve a user/model app query to a set of package names.
     *  - blank → null (all apps)
     *  - alias hit → the mapped packages
     *  - otherwise: case-insensitive substring match against known app labels
     *    (e.g. "갤럭시 스토어") and package names
     *  - no match at all → empty set (caller shows "해당 앱 알림이 없습니다")
     */
    fun resolve(query: String?, knownApps: Map<String, String> = emptyMap()): Set<String>? {
        val q = normalize(query)
        if (q.isEmpty()) return null
        ALIASES[q]?.let { return it.toSet() }
        val stripped = q.removeSuffix("앱").trim()
        if (stripped.isNotEmpty() && stripped != q) ALIASES[stripped]?.let { return it.toSet() }
        val out = LinkedHashSet<String>()
        for ((pkg, label) in knownApps) {
            val normLabel = normalize(label)
            if (normLabel.contains(q) || pkg.lowercase().contains(q)) out.add(pkg)
        }
        return out
    }

    fun matches(record: StoredNotification, packages: Set<String>?): Boolean =
        packages == null || record.packageName in packages

    private fun normalize(s: String?): String =
        (s ?: "").trim().lowercase().filterNot { it.isWhitespace() || Character.isSpaceChar(it) }

    /** Format notifications for the model / fallback display (newest first). */
    fun formatList(items: List<StoredNotification>, max: Int = 30): String {
        if (items.isEmpty()) return "알림이 없습니다."
        val cal = java.util.Calendar.getInstance()
        return items.take(max.coerceAtLeast(1)).joinToString("\n") { n ->
            cal.timeInMillis = n.timeMs
            val hh = String.format(java.util.Locale.US, "%02d:%02d", cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
            val title = n.title.replace(Regex("\\s+"), " ").trim().take(60)
            val body = n.text.replace(Regex("\\s+"), " ").trim().take(140)
            val head = if (title.isNotEmpty() && body.isNotEmpty()) "$title — $body" else title.ifEmpty { body }
            "[$hh] ${n.appLabel.ifEmpty { n.packageName }} · $head"
        }
    }
}
