package ca.smstravel

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Telephony
import android.util.Log
import androidx.work.Configuration
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class App : Application(), Configuration.Provider {
    override val workManagerConfiguration = Configuration.Builder().build()
    override fun onCreate() {
        super.onCreate()
        if (unlocked(this)) Sched.ensureTick(this)
    }
}

fun unlocked(ctx: Context) = ctx.getSystemService(UserManager::class.java).isUserUnlocked

object Sched {
    private const val LOG = "log"

    fun ensureTick(ctx: Context) {
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            "tick", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequest.Builder(TickWorker::class.java, 30, TimeUnit.MINUTES).build()
        )
    }

    /** Each channel has its own work chain, so none can block or delay another. */
    fun kickAll(ctx: Context) = (Engine.CHANNELS + LOG).forEach { kick(ctx, it) }

    fun kick(ctx: Context, channel: String) {
        val b = OneTimeWorkRequest.Builder(ChannelWorker::class.java)
            .setInputData(workDataOf("channel" to channel))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        if (channel != LOG) b.setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        )
        // Append, not replace: replacing could cancel a send halfway and duplicate the message.
        WorkManager.getInstance(ctx)
            .enqueueUniqueWork("now-$channel", ExistingWorkPolicy.APPEND_OR_REPLACE, b.build())
    }

    /** Wakes the channel again at its next retry time. */
    fun later(ctx: Context, channel: String, delayMs: Long) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "later-$channel", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(KickWorker::class.java)
                .setInputData(workDataOf("channel" to channel))
                .setInitialDelay(delayMs.coerceAtLeast(1000), TimeUnit.MILLISECONDS).build()
        )
    }

    fun runChannel(ctx: Context, channel: String) {
        if (channel != LOG) return Engine.deliver(ctx, channel)
        if (Config(ctx).logReady && LogStore.flush(ctx) != null) later(ctx, LOG, 5 * 60_000)
    }
}

class ChannelWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        // Retries are tracked per message in the outbox, so the work itself always succeeds.
        Sched.runChannel(applicationContext, inputData.getString("channel")!!)
        return Result.success()
    }
    /** Only used below Android 12, where expedited work runs as a short foreground service. */
    override fun getForegroundInfo() =
        ForegroundInfo(1, Engine.notification(applicationContext, "Forwarding SMS", ""))
}

class KickWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        Sched.kick(applicationContext, inputData.getString("channel")!!)
        return Result.success()
    }
}

class TickWorker(ctx: Context, p: WorkerParameters) : Worker(ctx, p) {
    override fun doWork(): Result {
        Engine.tick(applicationContext)
        return Result.success()
    }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION || !BootConfig(ctx).enabled) return
        val now = System.currentTimeMillis()
        val slot = intent.getIntExtra("android.telephony.extra.SLOT_INDEX", intent.getIntExtra("slot", -1))
        Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty().filterNotNull()
            .groupBy { it.displayOriginatingAddress ?: "unknown" }
            .forEach { (sender, parts) ->
                val body = parts.joinToString("") { it.displayMessageBody ?: "" }
                Engine.record(ctx, Msg(0, Msg.SMS, sender, body, parts[0].timestampMillis, now, slot))
            }
        // Everything is stored and scheduled by now. JobScheduler can take several seconds to start,
        // so also try right away; the per-channel lock keeps the two from sending the same message.
        if (!Engine.online(ctx)) return
        val app = ctx.applicationContext
        finishInBackground { Engine.CHANNELS.forEach { Engine.deliver(app, it) } }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!BootConfig(ctx).enabled) return
        Sched.ensureTick(ctx)
        if (intent.action == Intent.ACTION_BOOT_COMPLETED)
            Engine.alert(ctx, "Phone restarted and is unlocked. Forwarding is running.")
        else Sched.kickAll(ctx)
    }
}

/**
 * After a reboot Android holds SMS back from all apps until the first unlock. All we can do is say so.
 * Uses alarms because JobScheduler, and so WorkManager, runs nothing before that unlock.
 */
class LockedBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val c = BootConfig(ctx)
        if (!c.enabled || !c.telegramReady || unlocked(ctx)) return
        val alarms = ctx.getSystemService(AlarmManager::class.java)
        val again = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, LockedBootReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        // Set the next try first, so that being killed halfway cannot end the attempts.
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 60_000, again)
        finishInBackground {
            val text = "⚠️ Phone restarted and is locked. Android is holding incoming SMS until someone " +
                "unlocks it; they will be forwarded then.\n${Logic.human(System.currentTimeMillis())}"
            val r = Telegram.send(c.token, c.chatId, text)
            if (r is Result.Retry) Log.w("SmsFwd", "Locked alert failed, will retry: ${r.error}") else alarms.cancel(again)
        }
    }
}

/** Runs [work] on a thread, releasing the broadcast within 8 seconds to stay clear of its time limit. */
private fun BroadcastReceiver.finishInBackground(work: () -> Unit) {
    val pending = goAsync()
    val finished = AtomicBoolean()
    fun finish() { if (finished.compareAndSet(false, true)) pending.finish() }
    Handler(Looper.getMainLooper()).postDelayed({ finish() }, 8_000)
    thread {
        try { work() } catch (e: Exception) { Log.w("SmsFwd", "Background work failed", e) } finally { finish() }
    }
}
