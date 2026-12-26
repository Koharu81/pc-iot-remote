package live.koharu.pcremote.notif

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Captures posted notifications into [NotificationStore] (in-memory ring buffer,
 * max 150, never leaves the device). Users enable it from the Settings/AI tab
 * via [NotificationAccess.openSettings].
 */
class RemoteNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        runCatching {
            if (sbn.packageName == packageName) return
            val n = sbn.notification ?: return
            val flags = n.flags
            if (flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (flags and Notification.FLAG_ONGOING_EVENT != 0) return
            if (flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
            val extras = n.extras ?: return
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
                .ifBlank { extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty() }
                .ifBlank { extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString().orEmpty() }
            val body = listOf(sub, text).filter { it.isNotBlank() }.joinToString(" · ")
            if (title.isBlank() && body.isBlank()) return
            val app = appLabel(sbn.packageName)
            val time = if (sbn.postTime > 0L) sbn.postTime else System.currentTimeMillis()
            NotificationStore.add(sbn.packageName, app, title, body, time)
        }
    }

    private fun appLabel(pkg: String): String = try {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        pkg
    }

    companion object {
        @Volatile
        var instance: RemoteNotificationListener? = null

        fun isConnected(): Boolean = instance != null
    }
}

/** Helpers for the notification-listener permission. */
object NotificationAccess {
    fun isEnabled(context: Context): Boolean {
        val expected = ComponentName(context, RemoteNotificationListener::class.java)
        val flat = expected.flattenToString()
        val short = expected.flattenToShortString()
        val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(':').any { it == flat || it == short || it.startsWith(context.packageName + "/") }
    }

    fun openSettings(context: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}
