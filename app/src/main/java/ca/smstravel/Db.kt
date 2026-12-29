package ca.smstravel

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Delivery(val id: Long, val attempts: Int, val msg: Msg)

/** The outbox. A message is committed here before anything touches the network. */
class Db private constructor(ctx: Context) : SQLiteOpenHelper(ctx, "outbox.db", null, 1) {
    companion object {
        const val TELEGRAM = "telegram"
        @Volatile private var inst: Db? = null
        fun get(ctx: Context) = inst ?: synchronized(this) { inst ?: Db(ctx.applicationContext).also { inst = it } }
    }

    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, sender TEXT NOT NULL,
               body TEXT NOT NULL, sms_at INTEGER NOT NULL, received_at INTEGER NOT NULL, slot INTEGER NOT NULL,
               hash TEXT NOT NULL, logged INTEGER NOT NULL DEFAULT 0)"""
        )
        db.execSQL("CREATE INDEX msg_hash ON messages(hash)")
        db.execSQL(
            """CREATE TABLE deliveries(id INTEGER PRIMARY KEY AUTOINCREMENT,
               msg_id INTEGER NOT NULL REFERENCES messages(id) ON DELETE CASCADE, channel TEXT NOT NULL,
               state TEXT NOT NULL DEFAULT 'pending', attempts INTEGER NOT NULL DEFAULT 0,
               next_at INTEGER NOT NULL DEFAULT 0, last_error TEXT)"""
        )
        db.execSQL("CREATE INDEX del_state ON deliveries(channel, state, next_at)")
        db.execSQL("CREATE INDEX del_msg ON deliveries(msg_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, from: Int, to: Int) {}

    /** Returns the new id, or null if this SMS is a carrier redelivery of one we already have. */
    fun insert(m: Msg, channels: List<String>): Long? {
        val db = writableDatabase
        val hash = Logic.hash(m.sender, m.body, m.smsAt)
        db.beginTransaction()
        try {
            if (m.kind == Msg.SMS && count(
                    "SELECT count(*) FROM messages WHERE kind='sms' AND hash=? AND abs(received_at-?)<${Logic.DEDUPE_MS}",
                    hash, m.receivedAt.toString()
                ) > 0
            ) return null
            // Google Messages repeats earlier messages each time it updates a conversation's notification.
            if (m.kind == Msg.RCS && count("SELECT count(*) FROM messages WHERE kind='rcs' AND hash=?", hash) > 0) return null
            // Only the newest heartbeat is worth delivering after an outage.
            if (m.kind == Msg.HEARTBEAT) db.execSQL(
                "DELETE FROM deliveries WHERE state='pending' AND msg_id IN (SELECT id FROM messages WHERE kind='heartbeat')"
            )
            val id = db.insertOrThrow("messages", null, ContentValues().apply {
                put("kind", m.kind); put("sender", m.sender); put("body", m.body); put("sms_at", m.smsAt)
                put("received_at", m.receivedAt); put("slot", m.slot); put("hash", hash)
            })
            for (c in channels) db.insertOrThrow("deliveries", null, ContentValues().apply {
                put("msg_id", id); put("channel", c)
            })
            db.setTransactionSuccessful()
            return id
        } finally { db.endTransaction() }
    }

    /** The notification shows a contact name and the SMS a number, so match on text and time only. */
    fun arrivedAsSms(m: Msg) = count(
        """SELECT count(*) FROM messages WHERE kind='sms' AND trim(body)=trim(?)
           AND (abs(received_at-?)<120000 OR abs(sms_at-?)<120000)""",
        m.body, m.smsAt.toString(), m.smsAt.toString()
    ) > 0

    fun unlogged(): List<Pair<Msg, Map<String, String>>> =
        rows("SELECT * FROM messages WHERE logged=0 ORDER BY id") { msg(it) }.map { it to states(it.id) }

    fun markLogged(id: Long) = writableDatabase.execSQL("UPDATE messages SET logged=1 WHERE id=$id")

    fun states(id: Long): Map<String, String> =
        rows("SELECT channel, state FROM deliveries WHERE msg_id=$id") { it.getString(0) to it.getString(1) }.toMap()

    /** Least-tried first, so one message the server keeps refusing cannot hold up newer ones. */
    fun due(channel: String, now: Long): List<Delivery> = rows(
        """SELECT m.*, d.id AS did, d.attempts AS tries FROM deliveries d JOIN messages m ON m.id=d.msg_id
           WHERE d.channel=? AND d.state='pending' AND d.next_at<=? ORDER BY d.attempts, d.id""",
        channel, now.toString()
    ) { Delivery(it.getLong(it.getColumnIndexOrThrow("did")), it.getInt(it.getColumnIndexOrThrow("tries")), msg(it)) }

    fun nextAt(channel: String): Long? =
        rows("SELECT min(next_at) FROM deliveries WHERE channel=? AND state='pending'", channel) {
            if (it.isNull(0)) null else it.getLong(0)
        }.first()

    fun update(did: Long, state: String, attempts: Int, nextAt: Long, error: String?) =
        writableDatabase.execSQL(
            "UPDATE deliveries SET state=?, attempts=?, next_at=?, last_error=? WHERE id=?",
            arrayOf<Any?>(state, attempts, nextAt, error, did)
        )

    fun deferDue(channel: String, now: Long, until: Long) = writableDatabase.execSQL(
        "UPDATE deliveries SET next_at=? WHERE channel=? AND state='pending' AND next_at<=?",
        arrayOf<Any>(until, channel, now)
    )

    fun retryAll() =
        writableDatabase.execSQL("UPDATE deliveries SET state='pending', attempts=0, next_at=0 WHERE state<>'sent'")

    fun countState(channel: String, state: String) = count(
        """SELECT count(*) FROM deliveries d JOIN messages m ON m.id=d.msg_id
           WHERE d.channel=? AND d.state=? AND m.kind<>'heartbeat'""", channel, state
    )

    fun lastSmsAt(): Long? = rows("SELECT max(received_at) FROM messages WHERE kind IN ('sms','rcs')") {
        if (it.isNull(0)) null else it.getLong(0)
    }.first()

    fun recent(n: Int, where: String): List<Msg> =
        rows("SELECT * FROM messages WHERE $where ORDER BY id DESC LIMIT $n") { msg(it) }

    /** The log keeps everything; the outbox only needs recent history. */
    fun prune(before: Long) = writableDatabase.execSQL(
        """DELETE FROM messages WHERE received_at<$before AND logged=1
           AND id NOT IN (SELECT msg_id FROM deliveries WHERE state='pending')"""
    )

    private fun msg(c: Cursor) = Msg(
        c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getLong(4), c.getLong(5), c.getInt(6)
    )

    private fun count(sql: String, vararg a: String) = rows(sql, *a) { it.getInt(0) }.first()

    private fun <T> rows(sql: String, vararg a: String, f: (Cursor) -> T): List<T> =
        writableDatabase.rawQuery(sql, a).use { c -> buildList { while (c.moveToNext()) add(f(c)) } }
}
