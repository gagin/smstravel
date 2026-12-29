package ca.smstravel

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

sealed class Result {
    object Ok : Result()
    data class Retry(val error: String, val afterMs: Long? = null) : Result()
    /** Configuration error: retrying the same request cannot help. */
    data class Rejected(val error: String) : Result()
}

object Telegram {
    /** Finds the private chat that most recently wrote to the bot, as (chat id, display name). */
    fun findChat(token: String): Pair<String, String>? {
        val conn = URL("${BuildConfig.TELEGRAM_BASE}/bot$token/getUpdates").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            val code = conn.responseCode
            val reply = (if (code < 400) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val json = JSONObject(reply)
            if (!json.optBoolean("ok")) throw IOException("HTTP $code ${json.optString("description")}")
            val updates = json.getJSONArray("result")
            for (i in updates.length() - 1 downTo 0) {
                val chat = updates.getJSONObject(i).optJSONObject("message")?.optJSONObject("chat") ?: continue
                if (chat.optString("type") != "private") continue
                val name = "${chat.optString("first_name")} ${chat.optString("last_name")}".trim()
                return chat.getLong("id").toString() to name
            }
            return null
        } catch (e: Exception) {
            throw IOException(Logic.scrub("${e.message}", token)) // the URL contains the token
        } finally { conn.disconnect() }
    }

    fun send(token: String, chatId: String, text: String): Result {
        val conn = try {
            URL("${BuildConfig.TELEGRAM_BASE}/bot$token/sendMessage").openConnection() as HttpURLConnection
        } catch (e: Exception) { return Result.Rejected("Bad bot token format") }
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            val form = "chat_id=${URLEncoder.encode(chatId, "UTF-8")}&text=${URLEncoder.encode(text, "UTF-8")}"
            conn.outputStream.use { it.write(form.toByteArray()) }
            val code = conn.responseCode
            val reply = (if (code < 400) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val json = runCatching { JSONObject(reply) }.getOrNull()
            if (code == 200 && json?.optBoolean("ok") == true) return Result.Ok
            val error = Logic.scrub("HTTP $code ${json?.optString("description") ?: ""}".trim(), token)
            return when (code) {
                429 -> {
                    val secs = json?.optJSONObject("parameters")?.optLong("retry_after", 60) ?: 60
                    Result.Retry(error, secs.coerceAtLeast(1) * 1000)
                }
                408 -> Result.Retry(error)
                in 400..499 -> Result.Rejected(error)
                else -> Result.Retry(error)
            }
        } catch (e: Exception) {
            // Exception text can contain the URL, and the URL contains the token.
            return Result.Retry(Logic.scrub("${e.javaClass.simpleName}: ${e.message}", token))
        } finally { conn.disconnect() }
    }
}

