package ca.smstravel

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * The master log is a set of monthly files in private storage. The shared copy is rewritten from it,
 * because cloud providers such as Drive do not reliably support appending. Whatever is wrong with
 * the shared copy, no line is lost: the next successful flush brings it fully up to date.
 */
object LogStore {
    private val appendLock = Any()
    private val flushLock = Any()

    private fun dir(ctx: Context) = File(ctx.filesDir, "log").apply { mkdirs() }
    private fun files(ctx: Context) =
        dir(ctx).listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty().sortedBy { it.name }

    fun append(ctx: Context, at: Long, line: String) = synchronized(appendLock) {
        val f = File(dir(ctx), Logic.logFileName(at))
        // A crash or power loss mid-write can leave half a line; do not glue the next one onto it.
        val torn = f.length() > 0 && RandomAccessFile(f, "r").use { it.seek(f.length() - 1); it.read() } != '\n'.code
        FileOutputStream(f, true).use {
            it.write(((if (torn) "\n" else "") + line + "\n").toByteArray())
            it.fd.sync()
        }
    }

    /** Writes messages not yet in the log. A crash in between repeats a line rather than losing it. */
    fun appendNew(ctx: Context) = synchronized(appendLock) {
        val db = Db.get(ctx)
        for ((m, states) in db.unlogged()) {
            append(ctx, m.receivedAt, Logic.logLine(m, states))
            db.markLogged(m.id)
        }
    }

    /** Bytes the shared copy is missing; 0 when it is up to date. */
    fun unsynced(ctx: Context): Long {
        val c = Config(ctx)
        val key = if (c.logDoc != "") null else ""
        return if (key == null) files(ctx).sumOf { it.length() } - c.p.getLong("synced_doc", 0)
        else files(ctx).sumOf { it.length() - c.p.getLong("synced_${it.name}", 0) }
    }

    /** Returns null on success, otherwise the reason the shared copy could not be updated. */
    fun flush(ctx: Context): String? = synchronized(flushLock) {
        val c = Config(ctx)
        if (!c.logReady) return "No log destination chosen"
        val error = try {
            if (c.logDoc != "") flushDoc(ctx, c) else flushTree(ctx, c)
            null
        } catch (e: Exception) { "${e.javaClass.simpleName}: ${e.message}" }
        if (error == null) { c.put("log_ok_at", System.currentTimeMillis()); c.put("log_error", "") }
        else c.put("log_error", error)
        error
    }

    private fun flushDoc(ctx: Context, c: Config) {
        val all = synchronized(appendLock) { files(ctx).map { it.readBytes() } }.fold(ByteArray(0)) { a, b -> a + b }
        if (all.size.toLong() == c.p.getLong("synced_doc", 0)) return
        write(ctx, Uri.parse(c.logDoc), all)
        c.put("synced_doc", all.size.toLong())
    }

    private fun flushTree(ctx: Context, c: Config) {
        val tree = Uri.parse(c.logTree)
        val remote by lazy { children(ctx, tree) }
        for (f in files(ctx)) {
            val bytes = synchronized(appendLock) { f.readBytes() }
            if (bytes.size.toLong() == c.p.getLong("synced_${f.name}", 0)) continue
            val uri = remote[f.name] ?: DocumentsContract.createDocument(
                ctx.contentResolver, root(tree), "application/octet-stream", f.name
            ) ?: throw IOException("Could not create ${f.name}")
            write(ctx, uri, bytes)
            c.put("synced_${f.name}", bytes.size.toLong())
        }
    }

    private fun write(ctx: Context, uri: Uri, bytes: ByteArray) {
        val out = ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Provider returned no stream")
        out.use { it.write(bytes) }
    }

    private fun root(tree: Uri) =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun children(ctx: Context, tree: Uri): Map<String, Uri> {
        val q = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val cur = ctx.contentResolver.query(
            q, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null
        ) ?: throw IOException("Folder unavailable")
        return cur.use {
            buildMap {
                while (it.moveToNext())
                    put(it.getString(1), DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)))
            }
        }
    }

    /** Switches destination. Existing lines at the new place are merged in first, so nothing is overwritten. */
    fun setDestination(ctx: Context, doc: Uri?, tree: Uri?) = synchronized(flushLock) {
        val c = Config(ctx)
        if (doc != null) read(ctx, doc).lines().filter { it.isNotBlank() }
            .groupBy { monthOf(it) }.forEach { (month, lines) -> mergeOlder(ctx, "sms-log-$month.jsonl", lines) }
        if (tree != null) children(ctx, tree).filterKeys { it.matches(Regex("sms-log-\\d{4}-\\d\\d\\.jsonl")) }
            .forEach { (name, uri) -> mergeOlder(ctx, name, read(ctx, uri).lines().filter { it.isNotBlank() }) }
        val e = c.p.edit()
        c.p.all.keys.filter { it.startsWith("synced_") }.forEach { e.remove(it) }
        e.putString("log_doc", doc?.toString() ?: "").putString("log_tree", tree?.toString() ?: "").commit()
    }

    private fun monthOf(line: String) =
        Regex("\"(?:received_at|at)\":\"(\\d{4}-\\d\\d)").find(line)?.groupValues?.get(1)
            ?: Logic.month(System.currentTimeMillis())

    private fun mergeOlder(ctx: Context, name: String, lines: List<String>) = synchronized(appendLock) {
        val f = File(dir(ctx), name)
        val mine = if (f.exists()) f.readLines() else emptyList()
        val missing = lines - mine.toSet()
        if (missing.isNotEmpty()) {
            val tmp = File(dir(ctx), "$name.tmp")
            tmp.writeText((missing + mine).joinToString("") { it + "\n" })
            if (!tmp.renameTo(f)) throw IOException("Could not merge $name")
        }
    }

    private fun read(ctx: Context, uri: Uri): String =
        (ctx.contentResolver.openInputStream(uri) ?: throw IOException("Provider returned no stream"))
            .use { it.readBytes().toString(Charsets.UTF_8) }

    /** Appends a test line, flushes, and reads the shared copy back. Null means verified. */
    fun test(ctx: Context): String? {
        val now = System.currentTimeMillis()
        val marker = "test-$now"
        append(ctx, now, Logic.logLine(Msg(0, Msg.TEST, "", marker, now, now), emptyMap()))
        flush(ctx)?.let { return it }
        return try {
            val c = Config(ctx)
            val uri = if (c.logDoc != "") Uri.parse(c.logDoc)
                else children(ctx, Uri.parse(c.logTree))[Logic.logFileName(now)] ?: return "File missing after write"
            if (read(ctx, uri).contains(marker)) null else "Wrote the line, but it was not there when read back"
        } catch (e: Exception) { "Wrote the line, but could not read it back: ${e.message}" }
    }
}
