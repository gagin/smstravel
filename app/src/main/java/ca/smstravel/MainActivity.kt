package ca.smstravel

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private companion object { const val DOC = 1; const val TREE = 2; const val DRIVE = "com.google.android.apps.docs" }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private lateinit var boot: BootConfig
    private lateinit var cfg: Config
    private lateinit var status: TextView
    private lateinit var perms: LinearLayout
    private lateinit var tgState: TextView
    private lateinit var logState: TextView
    private lateinit var driveFix: Button
    private lateinit var driveTip: TextView
    private lateinit var queue: TextView
    private lateinit var saveFields: () -> Unit
    private var permsShown = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        boot = BootConfig(this)
        cfg = Config(this)
        val pad = dp(16)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })

        box.addView(Switch(this).apply {
            text = "Forwarding enabled"; textSize = 18f; isChecked = boot.enabled
            setOnCheckedChangeListener { _, on ->
                boot.enabled = on
                if (on) { Sched.ensureTick(context); Sched.kickAll(context) }
                refresh()
            }
        })
        status = label()
        header("Permissions")
        perms = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also { box.addView(it) }

        header("Telegram")
        val token = field("Bot token", boot.token, secret = true)
        val chat = field("Chat ID", boot.chatId)
        button("Find my chat (first press Start in your bot)") {
            boot.token = token.text.toString().trim()
            toast("Looking for your chat…")
            thread {
                val r = runCatching { Telegram.findChat(boot.token) }
                ui.post {
                    val found = r.getOrNull()
                    if (found != null) { chat.setText(found.first); toast("Found chat with ${found.second}. Now send a test.") }
                    else toast(r.exceptionOrNull()?.message ?: "No message found. Send your bot any message, then try again.")
                }
            }
        }
        button("Save and send test to Telegram") { testChannel(Db.TELEGRAM) }
        tgState = label()

        saveFields = {
            fun EditText.v() = text.toString().trim()
            boot.token = token.v(); boot.chatId = chat.v()
        }

        header("Log file")
        button("Create log file (Google Drive)") {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE, "sms-log.txt"), DOC)
        }
        button("Or pick a folder (monthly files)") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), TREE) }
        button("Write test log line") { background("Log") { LogStore.test(this) } }
        logState = label()
        driveFix = Button(this).apply {
            isAllCaps = false
            text = "❌ Drive may upload late — open its settings, then Battery → Unrestricted"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$DRIVE")))
            }
        }.also { box.addView(it) }
        driveTip = label()

        header("Heartbeat")
        box.addView(Switch(this).apply {
            text = "Send heartbeat"; isChecked = cfg.heartbeatOn
            setOnCheckedChangeListener { _, on -> cfg.p.edit().putBoolean("hb_on", on).commit() }
        })
        box.addView(Switch(this).apply {
            text = "Every 12 hours (off = every 24)"; isChecked = cfg.heartbeatHours == 12
            setOnCheckedChangeListener { _, on -> cfg.p.edit().putInt("hb_hours", if (on) 12 else 24).commit() }
        })

        header("Outbox")
        button("Retry now") { Db.get(this).retryAll(); Sched.kickAll(this); refresh() }
        queue = label()
    }

    private val refresher = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 2000) }
    }
    override fun onResume() { super.onResume(); refresher.run() }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresher) }

    private fun testChannel(channel: String) {
        saveFields()
        background(channel) {
            val now = System.currentTimeMillis()
            val r = Engine.send(this, Msg(0, Msg.TEST, "", "Test message from smstravel", now, now))
            val error = when (r) {
                is Result.Ok -> null
                is Result.Retry -> r.error
                is Result.Rejected -> r.error
            }
            if (error == null) cfg.put("${channel}_ok_at", now)
            cfg.put("${channel}_error", error?.let { "${Logic.human(now)}: $it" } ?: "")
            error
        }
    }

    private fun background(name: String, work: () -> String?) {
        toast("$name test running…")
        thread {
            val error = try { work() } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }
            ui.post { toast(if (error == null) "$name test succeeded" else "$name test FAILED: $error"); refresh() }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        val uri = data?.data ?: return
        if (res != RESULT_OK) return
        background("Log") {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            LogStore.setDestination(this, uri.takeIf { req == DOC }, uri.takeIf { req == TREE })
            LogStore.test(this)
        }
    }

    private fun refresh() {
        val db = Db.get(this)
        fun at(k: String) = cfg.p.getLong(k, 0).let { if (it == 0L) "never" else Logic.human(it) }
        fun err(k: String) = cfg.p.getString(k, "")!!
        val (pct, plugged) = Engine.battery(this)
        status.text = "Last SMS: ${db.lastSmsAt()?.let { Logic.human(it) } ?: "never"}\n" +
            "Pending: ${Engine.CHANNELS.sumOf { db.countState(it, "pending") }}   " +
            "Failed: ${Engine.CHANNELS.sumOf { db.countState(it, "failed") }}\n" +
            "Battery: $pct%${if (plugged) " (charging)" else ""}\n" +
            "Running since last restart: ${Logic.span(SystemClock.elapsedRealtime())}"

        fun state(v: TextView, ready: Boolean, ok: String, error: String) {
            v.text = (if (ready) "" else "Not set up\n") + "Last success: $ok" + if (error != "") "\n⚠️ $error" else ""
            v.setTextColor(if (error != "" || !ready) Color.rgb(183, 28, 28) else Color.rgb(27, 94, 32))
        }
        state(tgState, boot.telegramReady, at("telegram_ok_at"), err("telegram_error"))
        state(logState, cfg.logReady, at("log_ok_at"), err("log_error"))
        val dest = cfg.logDoc.ifEmpty { cfg.logTree }
        if (dest != "") logState.append("\n${Uri.decode(dest)}")
        if (cfg.logReady && LogStore.unsynced(this) != 0L) logState.append("\nLines waiting to be written")

        val onDrive = cfg.logDoc.startsWith("content://$DRIVE")
        val driveFree = onDrive && getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(DRIVE)
        driveFix.visibility = if (onDrive && !driveFree) View.VISIBLE else View.GONE
        driveTip.visibility = if (onDrive) View.VISIBLE else View.GONE
        val tip = (if (driveFree) "✅ Drive battery use is unrestricted\n" else "") +
            "\"Last success\" means Drive accepted the file; Drive uploads it later. Allow Drive background data in " +
            "its mobile data settings. Check the file from another device, as Drive on this phone may show an old " +
            "copy. If a line is missing there, tap \"Write test log line\" to send the whole file again."
        if (driveTip.text.toString() != tip) driveTip.text = tip

        refreshPerms()

        val sms = db.recent(20, "kind IN ('sms','rcs')").joinToString("\n\n") { m ->
            "${Logic.human(m.receivedAt)}  ${m.sender}${if (m.kind == Msg.RCS) " (RCS)" else ""}\n${Logic.oneLine(m.body).take(60)}\n" +
                (db.states(m.id).entries.joinToString("  ") { "${it.key}: ${it.value}" }.ifEmpty { "log only" })
        }
        val errors = db.recent(5, "kind='error'").joinToString("\n") { "${Logic.human(it.receivedAt)}  ${it.body}" }
        queue.text = sms.ifEmpty { "No messages yet" } + if (errors != "") "\n\nRecent errors:\n$errors" else ""
    }

    @SuppressLint("BatteryLife")
    private fun refreshPerms() {
        fun has(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        val sms = has(Manifest.permission.RECEIVE_SMS)
        val notif = if (Build.VERSION.SDK_INT >= 33) has(Manifest.permission.POST_NOTIFICATIONS)
            else getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
        val batt = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val rcs = RcsListener.granted(this)
        if (!rcs) cfg.p.edit().remove("rcs_since").apply()
        val lock = getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure
        val protection = Engine.advancedProtection(this)
        val now = "$sms$notif$batt$rcs$lock$protection"
        if (now == permsShown) return
        permsShown = now
        perms.removeAllViews()
        val pkg = Uri.parse("package:$packageName")
        fun row(ok: Boolean, name: String, fix: () -> Unit) {
            if (ok) perms.addView(TextView(this).apply { text = "✅ $name" })
            else perms.addView(Button(this).apply { text = "❌ $name — fix"; isAllCaps = false; setOnClickListener { fix() } })
        }
        // After two refusals Android stops showing the prompt, so fall through to app settings.
        fun ask(p: String) {
            val asked = cfg.p.getInt("asked_$p", 0)
            cfg.p.edit().putInt("asked_$p", asked + 1).apply()
            if (asked < 2) requestPermissions(arrayOf(p), 0)
            else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg))
        }
        row(sms, "Receive SMS") { ask(Manifest.permission.RECEIVE_SMS) }
        row(notif, "Notifications") {
            if (Build.VERSION.SDK_INT >= 33) ask(Manifest.permission.POST_NOTIFICATIONS)
            else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        if (rcs) perms.addView(TextView(this).apply { text = "✅ RCS chats (notification access)" })
        else perms.addView(Button(this).apply {
            text = "Optional: also forward RCS chats"; isAllCaps = false
            setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        })
        row(batt, "Battery optimization exemption") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
        }
        if (!lock) return
        fun note(s: String) = perms.addView(TextView(this).apply { text = s })
        note("⚠️ This phone has a screen lock. After a restart, nothing is forwarded until someone unlocks it.")
        if (protection) {
            perms.addView(Button(this).apply {
                text = "❌ Advanced Protection is on — turn it off"; isAllCaps = false
                setOnClickListener { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            })
            note("It restarts the phone after 72 hours locked. Look for Advanced Protection on the security settings " +
                "page, under Other settings.")
        } else {
            note((if (Build.VERSION.SDK_INT >= 36) "✅ Advanced Protection is off\n" else "") +
                "Some phones also have a separate setting that restarts them after about 3 days locked. Apps cannot read " +
                "it, so check it yourself: " + when (Build.MANUFACTURER.lowercase()) {
                    "samsung" -> "Security and privacy → More security settings → Inactivity restart."
                    else -> "in the security settings, or by searching Settings for \"restart\" and \"reboot\"."
                } + " If you find nothing, leave the phone locked for 4 days, then see above how long it has been running.")
            perms.addView(Button(this).apply {
                text = "Open security settings"; isAllCaps = false
                setOnClickListener { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
            })
        }
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun header(s: String) = box.addView(TextView(this).apply {
        text = s; textSize = 18f; setTypeface(null, Typeface.BOLD); setPadding(0, dp(20), 0, dp(4))
    })
    private fun label() = TextView(this).apply { setTextIsSelectable(true) }.also { box.addView(it) }
    private fun button(s: String, f: () -> Unit) = box.addView(Button(this).apply {
        text = s; isAllCaps = false; setOnClickListener { f() }
    }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    private fun field(hint: String, value: String, secret: Boolean = false): EditText {
        box.addView(TextView(this).apply { text = hint; textSize = 12f })
        return EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            contentDescription = hint
            setText(value)
        }.also { box.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)) }
    }
}
