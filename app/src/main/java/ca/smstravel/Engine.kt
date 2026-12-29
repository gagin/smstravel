package ca.smstravel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object Engine {
    private const val TAG = "SmsFwd"
    val CHANNELS = listOf(Db.TELEGRAM)
    private val locks = CHANNELS.associateWith { ReentrantLock() }

    private fun ready(ctx: Context) = BootConfig(ctx).telegramReady

    /** Stores a message, writes it to the log, then schedules delivery. Nothing here waits for the network. */
    fun record(ctx: Context, m: Msg, channels: List<String> = CHANNELS) {
        if (Db.get(ctx).insert(m, if (ready(ctx)) channels else emptyList()) == null) return
        try { LogStore.appendNew(ctx) } catch (e: Exception) {
            Config(ctx).put("log_error", "Local log write failed: ${e.message}") // retried on the next tick
        }
        Sched.kickAll(ctx)
    }

    private fun event(ctx: Context, kind: String, text: String, channels: List<String>) {
        val now = System.currentTimeMillis()
        record(ctx, Msg(0, kind, "", text, now, now), channels)
    }

    fun alert(ctx: Context, text: String) = event(ctx, Msg.ALERT, text, CHANNELS)

    /** Log-only record of a problem. */
    private fun logError(ctx: Context, text: String) = event(ctx, Msg.ERROR, text, emptyList())

    fun send(ctx: Context, m: Msg): Result =
        BootConfig(ctx).let { Telegram.send(it.token, it.chatId, Logic.telegramText(m)) }

    /** Sends everything due on one channel. */
    fun deliver(ctx: Context, channel: String): Unit = locks.getValue(channel).withLock {
        if (!BootConfig(ctx).enabled || !ready(ctx)) return
        val db = Db.get(ctx)
        val cfg = Config(ctx)
        var failuresInARow = 0
        for (d in db.due(channel, System.currentTimeMillis())) {
            val r = try { send(ctx, d.msg) } catch (e: Exception) {
                Result.Retry("${e.javaClass.simpleName}: ${e.message}")
            }
            val now = System.currentTimeMillis()
            when (r) {
                is Result.Ok -> {
                    failuresInARow = 0
                    db.update(d.id, "sent", d.attempts + 1, 0, null)
                    cfg.put("${channel}_ok_at", now)
                    cfg.put("${channel}_error", "")
                }
                is Result.Rejected -> fail(ctx, channel, d, r.error)
                is Result.Retry -> {
                    cfg.put("${channel}_error", "${Logic.human(now)}: ${r.error}")
                    Log.w(TAG, "$channel attempt ${d.attempts + 1} failed: ${r.error}")
                    if (r.afterMs != null) { // rate limited: hold the whole channel, not a failed attempt
                        db.deferDue(channel, now, now + r.afterMs)
                        break
                    }
                    if (now - d.msg.receivedAt > Logic.GIVE_UP_MS) fail(ctx, channel, d, "Gave up after 7 days: ${r.error}")
                    else {
                        val tries = d.attempts + 1
                        db.update(d.id, "pending", tries, now + Logic.backoffMs(tries), r.error)
                        if (tries == 1) logError(ctx, "$channel delivery failed, will retry: ${r.error}")
                    }
                    if (++failuresInARow >= 3) { db.deferDue(channel, now, now + 60_000); break }
                }
            }
        }
        val next = db.nextAt(channel)
        if (next != null) Sched.later(ctx, channel, next - System.currentTimeMillis())
    }

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
    }

    private fun fail(ctx: Context, channel: String, d: Delivery, error: String) {
        Db.get(ctx).update(d.id, "failed", d.attempts + 1, 0, error)
        Config(ctx).put("${channel}_error", "${Logic.human(System.currentTimeMillis())}: $error")
        logError(ctx, "$channel delivery failed permanently: $error")
        notify(ctx, channel.hashCode(), "$channel delivery failed", error)
    }

    /** Runs every 30 minutes: safety net for the queue, battery check, heartbeat. */
    fun tick(ctx: Context) {
        if (!BootConfig(ctx).enabled) return
        val cfg = Config(ctx)
        val now = System.currentTimeMillis()
        runCatching { LogStore.appendNew(ctx) }

        val (percent, charging) = battery(ctx)
        val last = cfg.p.getLong("batt_alert", 100).toInt()
        if (percent > 35) cfg.put("batt_alert", 100L)
        else Logic.batteryAlert(percent, last)?.let {
            cfg.put("batt_alert", it.toLong())
            if (!charging) alert(ctx, "⚠️ Battery at $percent% and not charging. Check the charger and timer; forwarding stops when the phone dies.")
        }

        // 10 minutes of slack, so tick jitter does not push the heartbeat later every day.
        val interval = cfg.heartbeatHours * 3600_000L - 600_000L
        val since = now - cfg.p.getLong("hb_at", 0)
        if (cfg.heartbeatOn && ready(ctx) && (since >= interval || since < 0)) {
            cfg.put("hb_at", now)
            event(ctx, Msg.HEARTBEAT, heartbeatText(ctx, percent, charging), listOf(Db.TELEGRAM))
        }
        Db.get(ctx).prune(now - 30L * 24 * 3600_000)
        Sched.kickAll(ctx)
    }

    private fun heartbeatText(ctx: Context, percent: Int, charging: Boolean): String {
        val db = Db.get(ctx)
        val cfg = Config(ctx)
        val pending = CHANNELS.sumOf { db.countState(it, "pending") }
        val problems = CHANNELS.mapNotNull { ch ->
            val n = db.countState(ch, "failed")
            val err = cfg.p.getString("${ch}_error", "")!!
            if (n > 0 || err != "") "$ch: $n failed${if (err != "") ", last error $err" else ""}" else null
        } + listOfNotNull(cfg.p.getString("log_error", "")!!.takeIf { it != "" }?.let { "log: $it" })
        return "smstravel alive — battery $percent%${if (charging) " (charging)" else ""}, ${network(ctx)}, " +
            "last SMS ${db.lastSmsAt()?.let { Logic.human(it) } ?: "never"}, pending queue $pending, " +
            "running for ${Logic.span(android.os.SystemClock.elapsedRealtime())}" +
            problems.joinToString("") { "\n⚠️ $it" }
    }

    /** Advanced Protection restarts the phone after 72 hours locked. Always false before Android 16, which added it. */
    fun advancedProtection(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 36 && runCatching {
        ctx.getSystemService(android.security.advancedprotection.AdvancedProtectionManager::class.java).isAdvancedProtectionEnabled
    }.getOrDefault(false)

    fun battery(ctx: Context): Pair<Int, Boolean> {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 100 to true
        val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return pct to (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }

    private fun network(ctx: Context): String {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "offline"
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "online, not on Wi-Fi"
        val dbm = if (Build.VERSION.SDK_INT >= 29) caps.signalStrength else 0
        return if (dbm in -120..-1) "Wi-Fi $dbm dBm" else "Wi-Fi"
    }

    fun notification(ctx: Context, title: String, text: String): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("alerts", "Alerts", NotificationManager.IMPORTANCE_HIGH))
        return Notification.Builder(ctx, "alerts").setSmallIcon(R.drawable.ic_app)
            .setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
    }

    private fun notify(ctx: Context, id: Int, title: String, text: String) =
        ctx.getSystemService(NotificationManager::class.java).notify(id, notification(ctx, title, text))
}
