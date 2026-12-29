package ca.smstravel

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts secrets with a key that never leaves the Android Keystore. */
private object Vault {
    private const val ALIAS = "secrets"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
            )
            generateKey()
        }
    }

    @Synchronized fun seal(plain: String): String {
        if (plain.isEmpty()) return ""
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    @Synchronized fun open(sealed: String): String {
        if (sealed.isEmpty()) return ""
        val b = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        return String(c.doFinal(b, 12, b.size - 12))
    }
}

/** Readable before the first unlock after a reboot; holds only what the "phone is locked" alert needs. */
class BootConfig(ctx: Context) {
    private val p: SharedPreferences =
        ctx.createDeviceProtectedStorageContext().getSharedPreferences("boot", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = p.getBoolean("enabled", true)
        set(v) { p.edit().putBoolean("enabled", v).commit() }
    var token: String
        get() = Vault.open(p.getString("token", "")!!)
        set(v) { p.edit().putString("token", Vault.seal(v)).commit() }
    var chatId: String
        get() = p.getString("chat", "")!!
        set(v) { p.edit().putString("chat", v).commit() }
    val telegramReady get() = p.getString("token", "") != "" && chatId != ""
}

/** Everything else, in normal storage that is unreadable until the first unlock; no secrets. */
class Config(ctx: Context) {
    val p: SharedPreferences = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)

    private fun str(k: String, d: String = "") = p.getString(k, d)!!
    fun put(k: String, v: String) { p.edit().putString(k, v).commit() }
    fun put(k: String, v: Long) { p.edit().putLong(k, v).commit() }

    /** Exactly one of these is set once the user has chosen a log destination. */
    val logDoc get() = str("log_doc")
    val logTree get() = str("log_tree")
    val logReady get() = logDoc != "" || logTree != ""

    val heartbeatOn get() = p.getBoolean("hb_on", true)
    val heartbeatHours get() = p.getInt("hb_hours", 24)
}
