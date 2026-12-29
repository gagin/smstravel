package ca.smstravel

import android.app.Notification
import android.app.NotificationManager
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlin.concurrent.thread

/**
 * Catches RCS chats. Android never broadcasts them, so the only source is the notification that
 * Google Messages posts. Off until the user grants notification access; ignores every other app.
 */
class RcsListener : NotificationListenerService() {
    companion object {
        /** Ordinary SMS raise the same notification; this gives the SMS broadcast time to arrive first. */
        private const val WAIT_MS = 10_000L

        fun granted(ctx: Context): Boolean {
            val me = ComponentName(ctx, RcsListener::class.java)
            if (Build.VERSION.SDK_INT >= 27)
                return ctx.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(me)
            return Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    /** Also runs after a restart, picking up anything still showing that was missed. */
    override fun onListenerConnected() {
        val cfg = Config(this)
        if (cfg.p.getLong("rcs_since", 0) == 0L) cfg.put("rcs_since", System.currentTimeMillis())
        val showing = try { activeNotifications.orEmpty() } catch (e: SecurityException) {
            // Android dropped the connection meanwhile, e.g. during an app update. It calls this again on reconnecting.
            Log.w("SmsFwd", "Notification access not ready", e)
            return
        }
        showing.forEach { onNotificationPosted(it) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in BuildConfig.RCS_PACKAGES.split(',')) return
        val found = messages(sbn.notification)
        if (found.isEmpty()) return
        val app = applicationContext
        main.postDelayed({
            thread {
                try {
                    // Old unread messages stay in the notification after the outbox has forgotten them.
                    val since = Config(app).p.getLong("rcs_since", Long.MAX_VALUE)
                        .coerceAtLeast(System.currentTimeMillis() - Logic.GIVE_UP_MS)
                    if (!BootConfig(app).enabled) return@thread
                    val fresh = found.filter { it.smsAt >= since && !Db.get(app).arrivedAsSms(it) }
                    fresh.forEach { Engine.record(app, it) }
                    if (fresh.isNotEmpty() && Engine.online(app)) Engine.CHANNELS.forEach { Engine.deliver(app, it) }
                } catch (e: Exception) { Log.w("SmsFwd", "RCS handling failed", e) }
            }
        }, WAIT_MS)
    }

    @Suppress("DEPRECATION")
    private fun messages(n: Notification): List<Msg> {
        val now = System.currentTimeMillis()
        val group = n.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
        val list: Array<Parcelable> = n.extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return emptyList()
        return list.filterIsInstance<Bundle>().mapNotNull { b ->
            val person = if (Build.VERSION.SDK_INT >= 28) b.getParcelable<Person>("sender_person")?.name else null
            // No sender means it is the owner's own reply.
            val sender = (person ?: b.getCharSequence("sender"))?.toString() ?: return@mapNotNull null
            val text = b.getCharSequence("text")?.toString().orEmpty()
            if (text.isBlank()) return@mapNotNull null
            Msg(0, Msg.RCS, if (group.isNullOrBlank()) sender else "$sender ($group)", text, b.getLong("time"), now)
        }
    }
}
