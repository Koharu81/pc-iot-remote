package live.koharu.pcremote.notif

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory ring buffer (max 150) of recent notifications from this device.
 * Nothing is ever sent to the PC or any server — the AI reads it only on-device.
 */
object NotificationStore {
    const val MAX = 150
    private const val DEDUPE_WINDOW_MS = 30_000L

    private val lock = Any()
    private val items = ArrayDeque<StoredNotification>()
    private val seq = AtomicLong(1)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun add(packageName: String, appLabel: String, title: String, text: String, timeMs: Long): StoredNotification? {
        val t = title.trim()
        val b = text.trim()
        if (t.isEmpty() && b.isEmpty()) return null
        val time = if (timeMs > 0L) timeMs else System.currentTimeMillis()
        val entry: StoredNotification
        synchronized(lock) {
            // Merge a quick duplicate (same app + same text within 30 s) into the latest timestamp.
            val dupIndex = items.indexOfLast {
                it.packageName == packageName && it.title == t && it.text == b && time - it.timeMs <= DEDUPE_WINDOW_MS
            }
            if (dupIndex >= 0) {
                val old = items.removeAt(dupIndex)
                entry = old.copy(timeMs = time)
            } else {
                entry = StoredNotification(seq.getAndIncrement(), packageName, appLabel, t.take(200), b.take(500), time)
            }
            items.addLast(entry)
            while (items.size > MAX) items.removeFirst()
        }
        notifyChanged()
        return entry
    }

    fun recent(packages: Set<String>? = null, limit: Int = 30): List<StoredNotification> {
        synchronized(lock) {
            return items.asSequence()
                .filter { NotificationFilter.matches(it, packages) }
                .toList()
                .asReversed()
                .take(limit.coerceAtLeast(1))
        }
    }

    fun all(): List<StoredNotification> = synchronized(lock) { items.toList() }

    fun clear() {
        synchronized(lock) { items.clear() }
        notifyChanged()
    }

    fun count(): Int = synchronized(lock) { items.size }

    /** pkg → label of every app seen in the buffer. */
    fun knownApps(): Map<String, String> = synchronized(lock) {
        val map = LinkedHashMap<String, String>()
        for (n in items) map[n.packageName] = n.appLabel
        map
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (l in listeners) runCatching { l() }
    }
}
