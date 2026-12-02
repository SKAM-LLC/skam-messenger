package com.skammessenger

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.goterl.lazysodium.interfaces.SecretBox
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * ПИН-код и графический ключ SKAM (требования владельца DURESS-LOCK-AND-VAULTS-SPEC §3–§4, до сейфов).
 *
 * Код открывает ключ аккаунта ТОЛЬКО на этом телефоне:
 *   key = HKDF-SHA256(ikm = Argon2id(код, соль) [PasswordKdf v2], salt = перец, info = "SKAM-lock-code-v1"),
 *   перец = HMAC-SHA256 неизвлекаемым ключом Android Keystore от соли.
 * Украденный файл без этого телефона перебирать бесполезно; на самом телефоне каждая попытка
 * засчитывается ДО вычисления ключа, и с 5-й неверной включается растущая пауза (её не сбросить
 * ни перезапуском приложения, ни перезагрузкой, ни переводом часов назад).
 *
 * Переносимые копии (строка-копия, копия через Google) по-прежнему запечатаны паролем SKAM:
 * короткий код в них не попадает никогда. Стирание после N попыток здесь не делается (по ТЗ
 * выключено по умолчанию и придёт вместе с сейфами).
 */
internal class LockCodeStore(
    context: Context,
    private val clock: Clock = SystemLockClock(context),
    private val alias: String = ALIAS,
    fileName: String = FILE,
) {
    interface Clock { fun wall(): Long; fun elapsed(): Long; fun boot(): Int }
    private class SystemLockClock(private val context: Context) : Clock {
        override fun wall() = System.currentTimeMillis()
        override fun elapsed() = SystemClock.elapsedRealtime()
        override fun boot() = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }

    class Status(val kind: String, val failures: Int, val waitMs: Long)
    sealed class Opened {
        class Ok(val plain: ByteArray) : Opened()
        class Wrong(val failures: Int, val waitMs: Long) : Opened()
        class Wait(val waitMs: Long) : Opened()
        object None : Opened()
    }
    /** The phone's key for the code is gone (Keystore reset): the code cannot open anything; sign in with the password. */
    class Unavailable : RuntimeException("ПИН-код на этом телефоне больше не работает — войдите паролем SKAM и задайте его заново")

    companion object {
        const val ALIAS = "skam_lock_code_pepper_v1"
        const val FILE = "skam-lock-code.json"
        private const val INFO = "SKAM-lock-code-v1"

        /** Pause after the n-th consecutive wrong attempt: none for the first four, then 30 s, 1, 5, 15 and 60 minutes. */
        fun waitFor(failures: Int): Long = when {
            failures < 5 -> 0L
            failures == 5 -> 30_000L
            failures == 6 -> 60_000L
            failures == 7 -> 5 * 60_000L
            failures == 8 -> 15 * 60_000L
            else -> 60 * 60_000L
        }

        /** What the KDF sees: the kind is part of the input, so a ПИН and a pattern never collide. Throws on a malformed code. */
        // Point 50: checked and assembled in CharArrays only - a String of the code (and of "kind:code")
        // could never be wiped. The rules are those of PIN = [0-9]{4,16} and PATTERN = [1-9](-[1-9]){3,8} with distinct dots.
        fun material(kind: String, code: CharArray): CharArray {
            when (kind) {
                "pin" -> require(code.size in 4..16 && code.all { it in '0'..'9' }) { "ПИН-код — от 4 до 16 цифр" }
                "pattern" -> {
                    val shape = code.size % 2 == 1 && code.size in 7..17 &&
                        code.indices.all { i -> if (i % 2 == 0) code[i] in '1'..'9' else code[i] == '-' }
                    require(shape) { "Соедините не меньше 4 точек" }
                    val seen = BooleanArray(10)
                    for (i in code.indices step 2) {
                        val dot = code[i] - '0'
                        require(!seen[dot]) { "Каждую точку можно пройти только один раз" }
                        seen[dot] = true
                    }
                }
                else -> throw IllegalArgumentException("неизвестный вид кода")
            }
            val out = CharArray(kind.length + 1 + code.size)
            for (i in kind.indices) out[i] = kind[i]
            out[kind.length] = ':'
            code.copyInto(out, kind.length + 1)
            return out
        }
    }

    private val sodium by lazy { SodiumRuntime.instance }
    private val file = AtomicFile(File(context.noBackupFilesDir, fileName))
    private val lock = Any()

    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    private fun unb64(s: String) = android.util.Base64.decode(s, android.util.Base64.NO_WRAP)

    private fun read(): JSONObject? = try {
        if (!file.baseFile.exists()) null else JSONObject(String(file.readFully(), Charsets.UTF_8)).takeIf { it.optInt("v") == 1 }
    } catch (_: Exception) { null }

    private fun write(o: JSONObject) {
        val out = file.startWrite()
        try { out.write(o.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
    }

    /** Time since the last counted attempt that cannot be shortened by moving the wall clock or rebooting. */
    private fun sinceLastFailure(o: JSONObject): Long {
        if (!o.has("failWall")) return Long.MAX_VALUE
        return if (o.optInt("failBoot", -2) == clock.boot() && clock.boot() != -1) (clock.elapsed() - o.getLong("failElapsed")).coerceAtLeast(0)
        // After a reboot: never more than the time since boot, so a clock moved forward does not skip the pause.
        else minOf((clock.wall() - o.getLong("failWall")).coerceAtLeast(0), clock.elapsed())
    }
    private fun remaining(o: JSONObject): Long {
        val f = o.optInt("failures", 0)
        val since = sinceLastFailure(o)
        return if (since == Long.MAX_VALUE) 0 else (waitFor(f) - since).coerceAtLeast(0)
    }

    fun status(): Status? = synchronized(lock) { read()?.let { Status(it.getString("kind"), it.optInt("failures", 0), remaining(it)) } }

    /** Seals [plain] (the identity) under a new code with a NEW Keystore key; the old key and file are gone afterwards. */
    fun set(kind: String, code: CharArray, plain: ByteArray) = synchronized(lock) {
        val material = material(kind, code)
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(SecretBox.NONCEBYTES).also { SecureRandom().nextBytes(it) }
        newKeystoreKey()
        val key = derive(material, salt)
        try {
            val box = ByteArray(plain.size + SecretBox.MACBYTES)
            check(sodium.cryptoSecretBoxEasy(box, plain, plain.size.toLong(), nonce, key)) { "не удалось зашифровать" }
            write(JSONObject().put("v", 1).put("kind", kind).put("salt", b64(salt)).put("nonce", b64(nonce)).put("box", b64(box)).put("failures", 0))
        } finally { key.fill(0); material.fill('\u0000') }
    }

    /**
     * One attempt. The attempt is COUNTED and written before the key is derived; success resets the count.
     * Returns [Opened.Wait] without deriving anything while a pause is running.
     */
    fun open(code: CharArray): Opened = synchronized(lock) {
        val o = read() ?: return Opened.None
        val wait = remaining(o)
        if (wait > 0) return Opened.Wait(wait)
        val material = try { material(o.getString("kind"), code) } catch (_: IllegalArgumentException) { null }
        if (!keystoreKeyPresent()) throw Unavailable()
        val failures = o.optInt("failures", 0) + 1
        write(JSONObject(o.toString()).put("failures", failures).put("failWall", clock.wall()).put("failElapsed", clock.elapsed()).put("failBoot", clock.boot()))
        if (material == null) return Opened.Wrong(failures, waitFor(failures))
        val key = try { derive(material, unb64(o.getString("salt"))) } finally { material.fill('\u0000') }
        try {
            val box = unb64(o.getString("box"))
            if (box.size < SecretBox.MACBYTES) return Opened.Wrong(failures, waitFor(failures))
            val plain = ByteArray(box.size - SecretBox.MACBYTES)
            if (!sodium.cryptoSecretBoxOpenEasy(plain, box, box.size.toLong(), unb64(o.getString("nonce")), key)) return Opened.Wrong(failures, waitFor(failures))
            write(JSONObject(o.toString()).put("failures", 0).apply { remove("failWall"); remove("failElapsed"); remove("failBoot") })
            Opened.Ok(plain)
        } finally { key.fill(0) }
    }

    fun clear() = synchronized(lock) {
        file.delete()
        try { keystore().deleteEntry(alias) } catch (_: Exception) {}
    }

    // ---- key derivation ----
    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun keystoreKeyPresent() = try { keystore().getKey(alias, null) is SecretKey } catch (_: Exception) { false }
    private fun newKeystoreKey() {
        val ks = keystore()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
            .apply { init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build()) }.generateKey()
    }
    // Point 50 (2026-10-12): the shared wipe-able HMAC, no SecretKeySpec copy of the key.
    private fun hmac(key: ByteArray, data: ByteArray): ByteArray = com.skammessenger.history.VaultFormat.hmac(key, data)
    private fun derive(material: CharArray, salt: ByteArray): ByteArray {
        val key = keystore().getKey(alias, null) as? SecretKey ?: throw Unavailable()
        val pepper = Mac.getInstance("HmacSHA256").run { init(key); doFinal(salt) }
        // Point 50 (audit 2026-10-13): the pepper goes even when the KDF fails.
        val stretched = try { PasswordKdf.derive(material, salt, 2) } catch (e: Throwable) { pepper.fill(0); throw e }
        try {
            val prk = hmac(pepper, stretched)
            try { return hmac(prk, INFO.toByteArray(Charsets.UTF_8) + byteArrayOf(1)) } finally { prk.fill(0) }
        } finally { stretched.fill(0); pepper.fill(0) }
    }
}
