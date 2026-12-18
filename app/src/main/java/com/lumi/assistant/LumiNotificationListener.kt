package com.lumi.assistant

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Lets Lumi read your notifications aloud ("Lumi, read my messages"). Kept only in memory, never sent anywhere. */
class LumiNotificationListener : NotificationListenerService() {

    data class Note(val app: String, val title: String, val text: String, val time: Long)

    companion object {
        var connected = false
            private set
        private val recent = ArrayDeque<Note>()

        fun latest(filterApp: String? = null, max: Int = 5): List<Note> = synchronized(recent) {
            recent.filter { filterApp == null || it.app.lowercase().contains(filterApp.lowercase()) }.take(max)
        }
        fun clear() = synchronized(recent) { recent.clear() }
    }

    override fun onListenerConnected() { connected = true }
    override fun onListenerDisconnected() { connected = false }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName || sbn.isOngoing) return
        val ex = sbn.notification.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        if (ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) && text.isBlank()) return
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (_: Exception) { sbn.packageName }
        synchronized(recent) {
            recent.removeAll { it.app == app && it.title == title && it.text == text }
            recent.addFirst(Note(app, title, text.take(300), sbn.postTime))
            while (recent.size > 40) recent.removeLast()
        }
    }
}
