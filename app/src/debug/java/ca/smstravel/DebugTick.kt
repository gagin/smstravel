package ca.smstravel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlin.concurrent.thread

/** Debug build only. Runs the 30-minute check, or with --es dup TEXT records the same SMS repeatedly. */
class DebugTick : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val dup = intent.getStringExtra("dup")
        val p = goAsync()
        thread {
            if (dup == null) Engine.tick(app)
            else for (laterMs in longArrayOf(0, 60_000, 11 * 60_000)) { // the last one is outside the window
                val m = Msg(0, Msg.SMS, "+16045550199", dup, 1_798_000_000_000, System.currentTimeMillis() + laterMs)
                Engine.record(app, m)
            }
            p.finish()
        }
    }
}
