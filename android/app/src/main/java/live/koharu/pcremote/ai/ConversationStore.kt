package live.koharu.pcremote.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One tool step shown as a card in the conversation. status: running|ok|error|awaiting|cancelled|skipped */
data class StepLog(
    val index: Int,
    val label: String,
    val detail: String = "",
    val status: String = "running",
    val output: String = "",
)

/** One chat message. role = "user" | "assistant". diagnostics = raw model output / error for the collapsible "원본 응답 보기" toggle. */
data class ChatTurn(
    val id: Long,
    val role: String,
    val text: String,
    val steps: List<StepLog> = emptyList(),
    val ts: Long = System.currentTimeMillis(),
    val diagnostics: String? = null,
)

/** One AI conversation thread. */
data class Conversation(
    val id: String,
    val title: String,
    val titleGenerated: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val turns: List<ChatTurn> = emptyList(),
)

/**
 * Local-only conversation persistence (a single small JSON file in the app's
 * private storage — never uploaded anywhere). Lightweight so R8 keeps the APK small.
 */
class ConversationStore(private val file: File) {

    fun load(): List<Conversation> {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        if (text.isBlank()) return emptyList()
        return runCatching { fromJson(text) }.getOrElse { emptyList() }
    }

    fun save(conversations: List<Conversation>) {
        runCatching {
            file.parentFile?.mkdirs()
            val trimmed = conversations.sortedByDescending { it.updatedAt }.take(MAX_CONVERSATIONS)
            val body = toJson(trimmed)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(file)) {
                file.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_TITLE_LEN = 16
        const val MAX_CONVERSATIONS = 30
        const val MAX_STORED_TURNS = 200
        private const val MAX_STEP_OUTPUT = 600
        const val MAX_DIAGNOSTICS = 2000

        fun newId(): String = UUID.randomUUID().toString().take(12)

        /**
         * Clean an AI-produced title: first line only, strip markdown/quotes/labels,
         * remove trailing punctuation, collapse whitespace, max 16 chars; blank → fallback.
         */
        fun sanitizeTitle(raw: String, fallback: String): String {
            var s = raw.trim()
            if (s.startsWith("```")) {
                s = s.substringAfter("\n", "").substringBefore("```").trim()
            }
            // {"title":"..."} shape
            if (s.startsWith("{")) {
                runCatching { JSONObject(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1)) }.getOrNull()?.let {
                    val t = it.optString("title", "")
                    if (t.isNotBlank()) s = t
                }
            }
            s = s.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: ""
            s = s.replace(Regex("^(제목|타이틀|title)\\s*[:：]\\s*", RegexOption.IGNORE_CASE), "")
            var prev: String
            do {
                prev = s
                s = s.trim().trim('"', '\'', '“', '”', '‘', '’', '`', '「', '」', '『', '』', '[', ']', '(', ')', '#', '*', ' ')
                    .replace(Regex("^#+\\s*"), "")
            } while (s != prev)
            s = s.replace(Regex("[\\x00-\\x1F\\x7F]"), " ")
            s = s.replace(Regex("\\s+"), " ").trim()
            s = s.replace(Regex("[.!?,;:~…。！？、]+$"), "").trim()
            if (s.isEmpty()) s = titleFromQuestion(fallback)
            if (s.length > MAX_TITLE_LEN) s = safeTake(s, MAX_TITLE_LEN).trim()
            return s.ifEmpty { "새 대화" }
        }

        /** Fallback title: first 16 characters of the first user question. */
        fun titleFromQuestion(question: String): String {
            val flat = question.replace(Regex("\\s+"), " ").trim().trim('"', '\'')
            return safeTake(flat, MAX_TITLE_LEN).trim().ifEmpty { "새 대화" }
        }

        /**
         * Take at most [max] UTF-16 units without splitting a surrogate pair
         * (an emoji at the cut position is dropped instead of becoming a lone surrogate).
         */
        fun safeTake(s: String, max: Int): String {
            if (max <= 0) return ""
            if (s.length <= max) return s
            var end = max
            if (end > 0 && Character.isHighSurrogate(s[end - 1]) && Character.isLowSurrogate(s[end])) end -= 1
            return s.substring(0, end)
        }

        private fun toJson(conversations: List<Conversation>): String {
            val root = JSONObject().put("version", 1)
            val arr = JSONArray()
            for (c in conversations) {
                val cj = JSONObject()
                    .put("id", c.id)
                    .put("title", c.title)
                    .put("titleGenerated", c.titleGenerated)
                    .put("createdAt", c.createdAt)
                    .put("updatedAt", c.updatedAt)
                val turns = JSONArray()
                for (t in c.turns.takeLast(MAX_STORED_TURNS)) {
                    val tj = JSONObject()
                        .put("id", t.id)
                        .put("role", t.role)
                        .put("text", safeTake(t.text, 8000))
                        .put("ts", t.ts)
                    t.diagnostics?.takeIf { it.isNotBlank() }?.let { tj.put("diagnostics", safeTake(it, MAX_DIAGNOSTICS)) }
                    val steps = JSONArray()
                    for (s in t.steps) {
                        steps.put(
                            JSONObject()
                                .put("index", s.index)
                                .put("label", safeTake(s.label, 300))
                                .put("detail", safeTake(s.detail, 300))
                                .put("status", s.status)
                                .put("output", safeTake(s.output, MAX_STEP_OUTPUT))
                        )
                    }
                    tj.put("steps", steps)
                    turns.put(tj)
                }
                cj.put("turns", turns)
                arr.put(cj)
            }
            root.put("conversations", arr)
            return root.toString()
        }

        private fun fromJson(text: String): List<Conversation> {
            val root = JSONObject(text)
            val arr = root.optJSONArray("conversations") ?: return emptyList()
            val out = ArrayList<Conversation>(arr.length())
            for (i in 0 until arr.length()) {
                val cj = arr.optJSONObject(i) ?: continue
                val turns = ArrayList<ChatTurn>()
                val tarr = cj.optJSONArray("turns")
                if (tarr != null) {
                    for (j in 0 until tarr.length()) {
                        val tj = tarr.optJSONObject(j) ?: continue
                        val steps = ArrayList<StepLog>()
                        val sarr = tj.optJSONArray("steps")
                        if (sarr != null) {
                            for (k in 0 until sarr.length()) {
                                val sj = sarr.optJSONObject(k) ?: continue
                                steps.add(
                                    StepLog(
                                        index = sj.optInt("index", k + 1),
                                        label = sj.optString("label", ""),
                                        detail = sj.optString("detail", ""),
                                        status = sj.optString("status", "ok"),
                                        output = sj.optString("output", ""),
                                    )
                                )
                            }
                        }
                        turns.add(
                            ChatTurn(
                                id = tj.optLong("id", System.currentTimeMillis()),
                                role = tj.optString("role", "user"),
                                text = tj.optString("text", ""),
                                steps = steps,
                                ts = tj.optLong("ts", System.currentTimeMillis()),
                                diagnostics = tj.optString("diagnostics", "").takeIf { it.isNotBlank() },
                            )
                        )
                    }
                }
                out.add(
                    Conversation(
                        id = cj.optString("id", newId()),
                        title = cj.optString("title", "새 대화"),
                        titleGenerated = cj.optBoolean("titleGenerated", false),
                        createdAt = cj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = cj.optLong("updatedAt", System.currentTimeMillis()),
                        turns = turns.takeLast(MAX_STORED_TURNS),
                    )
                )
            }
            // A hand-edited / older file may exceed the caps: keep the newest conversations.
            return out.sortedByDescending { it.updatedAt }.take(MAX_CONVERSATIONS)
        }
    }
}
