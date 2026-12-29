package ca.smstravel

import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure functions, covered by JVM unit tests. */
object Logic {
    /** Elapsed time such as "4 d 3 h" or "12 min". */
    fun span(ms: Long): String {
        val min = ms / 60_000
        return when {
            min >= 1440 -> "${min / 1440} d ${min % 1440 / 60} h"
            min >= 60 -> "${min / 60} h ${min % 60} min"
            else -> "$min min"
        }
    }

    private val VANCOUVER: ZoneId = ZoneId.of("America/Vancouver")
    private val PERMANENT_SINCE = Instant.parse("2026-11-01T09:00:00Z")

    /** B.C. stays on UTC-7 all year from 2026. Android 12 zone data may predate that, so do not rely on it. */
    private fun local(ms: Long) = Instant.ofEpochMilli(ms).let {
        it.atZone(if (it < PERMANENT_SINCE) VANCOUVER else ZoneOffset.ofHours(-7))
    }

    const val GIVE_UP_MS = 7 * 24 * 3600_000L
    const val DEDUPE_MS = 10 * 60_000L
    private const val TELEGRAM_MAX = 4096
    private val BACKOFF_MIN = longArrayOf(1, 5, 15, 60, 180, 360)
    private val HUMAN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'PT'", Locale.US)
    private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM", Locale.US)

    /** Delay after the given number of failed attempts (1-based). */
    fun backoffMs(attempts: Int) = BACKOFF_MIN[(attempts - 1).coerceIn(0, BACKOFF_MIN.size - 1)] * 60_000L

    fun human(ms: Long): String = HUMAN.format(local(ms))
    fun iso(ms: Long): String =
        DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(local(ms / 1000 * 1000))
    fun month(ms: Long): String = MONTH.format(local(ms))
    fun logFileName(ms: Long) = "sms-log-${month(ms)}.jsonl"

    fun hash(sender: String, body: String, smsAt: Long): String =
        MessageDigest.getInstance("SHA-256").digest("$sender\u0000$body\u0000$smsAt".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun oneLine(s: String) = s.replace(Regex("[\\r\\n]+"), " ")

    fun text(m: Msg): String =
        if (m.isText) "${m.kind.uppercase(Locale.US)} from ${m.sender}\n${m.body}\n${human(m.receivedAt)}"
        else "${m.body}\n${human(m.receivedAt)}"

    /** Same as [text], with the body shortened so the whole message fits Telegram's limit. */
    fun telegramText(m: Msg): String {
        val full = text(m)
        if (full.length <= TELEGRAM_MAX) return full
        val note = "… [truncated]"
        var keep = m.body.length - (full.length - TELEGRAM_MAX) - note.length
        if (keep > 0 && Character.isHighSurrogate(m.body[keep - 1])) keep--
        return text(m.copy(body = m.body.take(keep.coerceAtLeast(0)) + note)).take(TELEGRAM_MAX)
    }

    fun logLine(m: Msg, channels: Map<String, String>): String {
        val o = JSONObject()
        if (!m.isText) {
            return o.put("type", m.kind).put("at", iso(m.receivedAt)).put("text", m.body).toString()
        }
        o.put("received_at", iso(m.receivedAt)).put("sms_at", iso(m.smsAt))
            .put("from", m.sender).put("body", m.body)
        if (m.kind == Msg.RCS) o.put("via", "rcs")
        if (m.slot >= 0) o.put("sim_slot", m.slot)
        return o.put("channels", JSONObject(channels)).toString()
    }

    /** Battery alert level to raise (30 or 15), or null. [last] is the lowest level already alerted, 100 if none. */
    fun batteryAlert(percent: Int, last: Int): Int? = when {
        percent <= 15 && last > 15 -> 15
        percent in 16..30 && last > 30 -> 30
        else -> null
    }

    /** Removes a secret from an error message before it is stored or shown. */
    fun scrub(s: String, vararg secrets: String) =
        secrets.filter { it.isNotEmpty() }.fold(s) { acc, x -> acc.replace(x, "***") }
}

data class Msg(
    val id: Long, val kind: String, val sender: String, val body: String,
    val smsAt: Long, val receivedAt: Long, val slot: Int = -1,
) {
    /** A message from a person or company, as opposed to one the app made itself. */
    val isText get() = kind == SMS || kind == RCS

    companion object {
        const val SMS = "sms"
        const val RCS = "rcs"
        const val HEARTBEAT = "heartbeat"
        const val ALERT = "alert"
        const val ERROR = "error"
        const val TEST = "test"
    }
}
