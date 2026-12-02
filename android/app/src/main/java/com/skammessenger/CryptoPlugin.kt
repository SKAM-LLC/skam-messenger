package com.skammessenger

import com.skammessenger.host.*

import com.skammessenger.host.JSArray
import com.skammessenger.host.JSObject
import com.skammessenger.host.SkamModule
import com.skammessenger.host.ModuleCall
import com.skammessenger.history.NativeAccountEntryCryptoCall
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import com.skammessenger.history.demand
import com.goterl.lazysodium.interfaces.AEAD
import com.goterl.lazysodium.interfaces.Box
import com.goterl.lazysodium.interfaces.PwHash
import com.goterl.lazysodium.interfaces.SecretBox
import com.goterl.lazysodium.interfaces.Sign
import com.sun.jna.NativeLong

/**
 * Криптография вне WebView.
 *
 * ЗАЧЕМ. До этого вся криптография жила в public/js/crypto.js — то есть
 * приватный ключ и расшифрованные сообщения лежали в памяти веб-страницы.
 * Любая одна ошибка в разметке (внедрение чужого кода в страницу) означала
 * бы кражу ключа, а с ним и всей переписки, навсегда. Здесь ключ лежит в
 * нативной памяти, а страница получает только то, что ей нужно показать.
 *
 * ЖЁСТКОЕ ТРЕБОВАНИЕ — ПОБАЙТОВАЯ СОВМЕСТИМОСТЬ. Это та же самая библиотека
 * (libsodium), что и в браузерной версии, и те же самые параметры. Разойдись
 * хоть один байт — перестанут открываться существующие аккаунты, вся история
 * и все резервные копии. Поэтому:
 *   - кодировка всех строк наружу: base64url БЕЗ добивки (как вариант
 *     URLSAFE_NO_PADDING в libsodium.js);
 *   - Versioned Argon2id profiles preserve old backups; new copies use
 *     3 passes and 256 MiB, matching crypto.js;
 *   - склейка для подписи групповых сообщений повторена символ в символ.
 * Проверяется это не на глаз, а стендом сверки — см. benchPrimitives ниже.
 *
 * ПАЧКАМИ. Каждый вызов отсюда — переход через мост между страницей и
 * нативным кодом. При открытии чата на 500 сообщений расшифровка по одному
 * дала бы 500 переходов, поэтому dmDecrypt и groupDecrypt принимают СПИСОК.
 */
class CryptoPlugin : SkamModule() {

    private val ls = SodiumRuntime.instance
    private val identityLock = Any()
    private val nativeIdentitySessions=NativeIdentitySessions()
    internal fun nativeIdentitySession():NativeIdentitySession?=synchronized(identityLock) {
        nativeIdentitySessions.snapshot()?.takeIf { edPk!=null && edSk!=null && it.account==b64(edPk!!) }
    }

    // Ключи после разблокировки. Наружу не отдаются никогда, кроме
    // публичной половины.
    private var edPk: ByteArray? = null
    private var edSk: ByteArray? = null
    private var curvePk: ByteArray? = null
    private var curveSk: ByteArray? = null

    // Кэш преобразованных чужих ключей: base64 Ed25519 -> X25519.
    // Преобразование не бесплатное, а в списке сообщений один и тот же
    // собеседник встречается сотни раз.
    private val curveCache = HashMap<String, ByteArray>()

    // ---------- кодирование ----------
    // Своя реализация, а не android.util.Base64 с флагами: так видно, что
    // вариант ровно один и совпадает с браузерным (url-safe, без добивки).
    private val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private fun b64(data: ByteArray): String {
        val out = StringBuilder((data.size * 4 + 2) / 3)
        var i = 0
        while (i + 2 < data.size) {
            val n = ((data[i].toInt() and 0xFF) shl 16) or
                ((data[i + 1].toInt() and 0xFF) shl 8) or
                (data[i + 2].toInt() and 0xFF)
            out.append(alphabet[(n ushr 18) and 63]).append(alphabet[(n ushr 12) and 63])
                .append(alphabet[(n ushr 6) and 63]).append(alphabet[n and 63])
            i += 3
        }
        when (data.size - i) {
            1 -> {
                val n = (data[i].toInt() and 0xFF) shl 16
                out.append(alphabet[(n ushr 18) and 63]).append(alphabet[(n ushr 12) and 63])
            }
            2 -> {
                val n = ((data[i].toInt() and 0xFF) shl 16) or ((data[i + 1].toInt() and 0xFF) shl 8)
                out.append(alphabet[(n ushr 18) and 63]).append(alphabet[(n ushr 12) and 63])
                    .append(alphabet[(n ushr 6) and 63])
            }
        }
        return out.toString()
    }

    private fun unb64(text: String): ByteArray = NativeCryptoInputs.decodeBase64Url(text)

    private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun str(b: ByteArray) = String(b, Charsets.UTF_8)

    private fun rand(n: Int): ByteArray = ls.randomBytesBuf(n)
    /** {randomSeal:true} - the sealed copy's password
     * is 32 random bytes made here, as hex, never returned or kept, so the page never holds both it and the box it seals. */
    private fun randomSeal(): String {
        val b = rand(32)
        try { return b.joinToString("") { "%02x".format(it.toInt() and 0xff) } } finally { b.fill(0) }
    }

    // ---------- примитивы ----------

    private fun kdf(password: String, salt: ByteArray, version:Int = PasswordKdf.CURRENT): ByteArray {
        val chars=password.toCharArray()
        return try {PasswordKdf.derive(chars,salt,version)} finally {chars.fill('\u0000')}
    }
    private fun version(call:ModuleCall):Int = (call.getInt("kdfVersion") ?: 1).also {
        require(it in 1..2) {"Неподдерживаемая защита копии"}
    }
    private fun sealIdentity(plain:ByteArray, nonce:ByteArray, password:String, salt:ByteArray):ByteArray {
        // Point 50 (audit 2026-10-13): the plaintext identity goes even if the KDF itself fails (out of memory).
        try {
            val key=kdf(password,salt)
            return try {secretBox(plain,nonce,key)} finally {key.fill(0)}
        } finally {plain.fill(0)}
    }
    private fun openIdentity(call:ModuleCall, password:String):ByteArray? {
        val key=kdf(password,unb64(call.getString("salt") ?: ""),version(call))
        return try {secretBoxOpen(unb64(call.getString("box") ?: ""),unb64(call.getString("nonce") ?: ""),key)}
        finally {key.fill(0)}
    }

    private fun genericHash(data: ByteArray, outLen: Int): ByteArray {
        val out = ByteArray(outLen)
        require(ls.cryptoGenericHash(out, outLen, data, data.size.toLong())) { "хеш не посчитался" }
        return out
    }

    private fun secretBox(plain: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        NativeCryptoInputs.secretBox(nonce, key)
        val out = ByteArray(NativeCryptoInputs.encryptedSize(plain.size, SecretBox.MACBYTES))
        require(ls.cryptoSecretBoxEasy(out, plain, plain.size.toLong(), nonce, key)) {
            "не удалось зашифровать"
        }
        return out
    }

    private fun secretBoxOpen(box: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray? {
        NativeCryptoInputs.secretBox(nonce, key)
        val out = ByteArray(NativeCryptoInputs.openedSize(box, SecretBox.MACBYTES))
        val ok = ls.cryptoSecretBoxOpenEasy(out, box, box.size.toLong(), nonce, key)
        return if (ok) out else null
    }

    private fun edToCurvePk(ed: ByteArray): ByteArray {
        NativeCryptoInputs.edPublicKey(ed)
        val out = ByteArray(Box.CURVE25519XSALSA20POLY1305_PUBLICKEYBYTES)
        require(ls.convertPublicKeyEd25519ToCurve25519(out, ed)) { "ключ собеседника не преобразуется" }
        return out
    }

    private fun edToCurveSk(ed: ByteArray): ByteArray {
        NativeCryptoInputs.edSecretKey(ed)
        val out = ByteArray(Box.CURVE25519XSALSA20POLY1305_SECRETKEYBYTES)
        require(ls.convertSecretKeyEd25519ToCurve25519(out, ed)) { "свой ключ не преобразуется" }
        return out
    }

    private fun theirCurve(pubkeyB64: String): ByteArray =
        curveCache.getOrPut(pubkeyB64) { edToCurvePk(unb64(pubkeyB64)) }

    private fun requireSk(): ByteArray =
        edSk ?: throw IllegalStateException("ключи не разблокированы")

    private fun requireCurveSk(): ByteArray =
        curveSk ?: throw IllegalStateException("ключи не разблокированы")

    private fun signDetached(message: ByteArray, sk: ByteArray): ByteArray {
        NativeCryptoInputs.edSecretKey(sk)
        val sig = ByteArray(Sign.BYTES)
        require(ls.cryptoSignDetached(sig, message, message.size.toLong(), sk)) {
            "не удалось подписать"
        }
        return sig
    }

    // ---------- разделение областей подписи ----------
    //
    // Один ключ подписывает и строку входа, и сообщение группы. Пока байты
    // ничем не помечены, подпись, полученную для одной цели, можно предъявить
    // как подпись для другой. Это было воспроизведено: сервер присылает под
    // видом строки входа готовый текст сообщения группы, клиент его
    // подписывает — и сервер выдаёт любой текст за написанный этим человеком.
    //
    // Метки не являются префиксом друг друга (расходятся на пятом символе),
    // поэтому подписываемые строки из разных областей совпасть не могут.
    // Значения обязаны совпадать байт в байт с public/js/crypto.js и с
    // server/index.js — расхождение означает, что никто не войдёт. Именно
    // поэтому разделитель печатный: нулевой байт в исходнике переживает не
    // всякую правку, а тихо потерянный разделитель ломает вход всем.
    private val DOMAIN_AUTH = "SKAM-auth-v1:"
    // "SKAM-group-v1:" was the v1 groups' label (they went 2026-11-30): it stays reserved, never reused.

    // Сервер всегда шлёт ровно 32 случайных байта; злонамеренный прислал бы
    // что угодно. Второй, независимый заслон на случай, если метку потеряют
    // при будущей правке.
    private val CHALLENGE_BYTES = 32

    private fun withDomain(tag: String, body: ByteArray): ByteArray {
        val t = utf8(tag)
        val out = ByteArray(t.size + body.size)
        System.arraycopy(t, 0, out, 0, t.size)
        System.arraycopy(body, 0, out, t.size, body.size)
        return out
    }

    private fun signAuth(challenge: ByteArray): ByteArray {
        require(challenge.size == CHALLENGE_BYTES) {
            "строка входа неверной длины — подписывать отказываюсь"
        }
        return signDetached(withDomain(DOMAIN_AUTH, challenge), requireSk())
    }

    // ---------- работа с ключами ----------

    fun createIdentity(call: ModuleCall) = guard(call) {
        val pk = ByteArray(Sign.PUBLICKEYBYTES)
        val sk = ByteArray(Sign.SECRETKEYBYTES)
        require(ls.cryptoSignKeypair(pk, sk)) { "не удалось создать пару ключей" }
        JSObject().put("pubkey", b64(pk)).put("privkey", b64(sk))
    }

    /**
     * Создать аккаунт целиком внутри нативной части: пара ключей, запечатка
     * паролем и загрузка в память — за один вызов.
     *
     * Смысл именно в одном вызове. Если делать это тремя (создать -> отдать
     * ключ странице -> вернуть его назад на запечатку и загрузку), приватный
     * ключ пройдёт через веб-страницу, и весь переезд обесценится. Наружу
     * уходит только публичная половина и уже зашифрованный паролем блок.
     */
    fun createAndSeal(call: ModuleCall) = guardIdentityLoader(call) { publish ->
        // {held:true} - the password typed on the native registration screen (NativeSetupPassword).
        val password = call.getString("password")
            ?: (if (call.data.optBoolean("randomSeal")) randomSeal() else null)
            ?: (if (call.data.optBoolean("held")) com.skammessenger.history.NativeSetupPassword.take()?.let { c -> try { String(c) } finally { c.fill(' ') } } else null)
            ?: throw IllegalArgumentException("нет пароля")
        val pk = ByteArray(Sign.PUBLICKEYBYTES)
        val sk = ByteArray(Sign.SECRETKEYBYTES)
        require(ls.cryptoSignKeypair(pk, sk)) { "не удалось создать пару ключей" }

        // Формат блока совпадает с браузерным символ в символ — иначе
        // резервные копии, сделанные разными версиями, стали бы несовместимы.
        // Secrets review 2026-10-20 (point 50): the JSON is built in a byte array wiped after sealing, never a String.
        val identityJson = NativeIdentityJson.bytes(pk, sk)
        var transferred=false
        try {
            val salt = rand(PwHash.SALTBYTES)
            val nonce = rand(SecretBox.NONCEBYTES)
            val box = try { sealIdentity(identityJson, nonce, password, salt) } finally { identityJson.fill(0) }
            rememberSealed(pk, PasswordKdf.CURRENT, salt, nonce, box) // Before publish: pk is the session's from then on.
            publish(pk,sk);transferred=true
            JSObject()
                .put("pubkey", b64(pk))
                .put("kdfVersion", PasswordKdf.CURRENT).put("salt", b64(salt))
                .put("nonce", b64(nonce))
                .put("box", b64(box))
        } finally { if(!transferred) {pk.fill(0);sk.fill(0)} }
    }

    /**
     * Войти по паролю: расшифровать блок и сразу загрузить ключи, не отдавая
     * их наружу. Возвращает публичный ключ либо null — null означает ровно
     * одно, неверный пароль.
     */
    fun unlockSealed(call: ModuleCall) = guardIdentityLoader(call) { publish ->
        val password = call.getString("password") ?: throw IllegalArgumentException("нет пароля")
        val salt = unb64(call.getString("salt") ?: "")
        val nonce = unb64(call.getString("nonce") ?: "")
        val box = unb64(call.getString("box") ?: "")
        val plain = openIdentity(call, password)
        if (plain == null) {
            JSObject().put("pubkey", org.json.JSONObject.NULL)
        } else {
            // Read in place (secrets review 2026-10-20): the secret half never becomes a String; a box of another shape (an
            // old copy written differently) is read the old way.
            val (pk, sk) = try { NativeIdentityJson.keys(plain) ?: org.json.JSONObject(str(plain)).let { parsed ->
                unb64(parsed.getString("pubkey")) to unb64(parsed.getString("privkey")) } } finally { plain.fill(0) }
            rememberSealed(pk, version(call), salt, nonce, box)
            publish(pk,sk)
            JSObject().put("pubkey", b64(pk))
        }
    }

    private fun loadKeys(pk: ByteArray, sk: ByteArray) = synchronized(identityLock) {
        // Validate/convert everything before replacing an unlocked identity.
        // A malformed import must not leave half of the previous keys loaded.
        NativeCryptoInputs.edPublicKey(pk)
        NativeCryptoInputs.edSecretKey(sk)
        val convertedPk = edToCurvePk(pk)
        val convertedSk = edToCurveSk(sk)
        try { nativeIdentitySessions.replace(b64(pk)) } // Atomic callbacks only: no store-monitor lock here.
        catch(e:Throwable) { convertedSk.fill(0);sk.fill(0);clearIdentityKeys();throw e }
        edSk?.fill(0)
        curveSk?.fill(0)
        edPk = pk
        edSk = sk
        curvePk = convertedPk
        curveSk = convertedSk
        curveCache.clear()
    }

    fun unlock(call: ModuleCall) = guardIdentityLoader(call) { publish ->
        // Secrets review 2026-10-20 (point 51): {phrase, password} - the restoration's seed waits natively under the handle
        // (NativeTextPlugin.collectRestorePhrase); the key is derived and sealed here, nothing of it crosses the page.
        val phrase = call.data.opt("phrase") as? String
        if (phrase != null) return@guardIdentityLoader unlockByPhrase(phrase, call, publish)
        val pub = call.getString("pubkey") ?: throw IllegalArgumentException("нет публичного ключа")
        val priv = call.getString("privkey") ?: throw IllegalArgumentException("нет секретного ключа")
        val pk = unb64(pub)
        val sk = unb64(priv)
        publish(pk,sk)
        JSObject().put("pubkey", b64(pk))
    }

    /** The restoration's key from its native seed, sealed with the new SKAM password as createAndSeal seals a new one. */
    private fun unlockByPhrase(handle: String, call: ModuleCall, publish: (ByteArray, ByteArray) -> Unit): JSObject {
        val password = call.getString("password")
            ?: (if (call.data.optBoolean("randomSeal")) randomSeal() else null)
            ?: throw IllegalArgumentException("нет пароля")
        val seed = com.skammessenger.history.NativeRestorePhrase.take(handle)
        val pk = ByteArray(Sign.PUBLICKEYBYTES)
        val sk = ByteArray(Sign.SECRETKEYBYTES)
        try { require(ls.cryptoSignSeedKeypair(pk, sk, seed)) { "не удалось восстановить ключ" } }
        catch (e: Throwable) { pk.fill(0); sk.fill(0); throw e } finally { seed.fill(0) }
        val identityJson = NativeIdentityJson.bytes(pk, sk)
        var transferred = false
        try {
            val salt = rand(PwHash.SALTBYTES)
            val nonce = rand(SecretBox.NONCEBYTES)
            val box = try { sealIdentity(identityJson, nonce, password, salt) } finally { identityJson.fill(0) }
            rememberSealed(pk, PasswordKdf.CURRENT, salt, nonce, box)
            publish(pk, sk); transferred = true
            return JSObject().put("pubkey", b64(pk)).put("kdfVersion", PasswordKdf.CURRENT).put("salt", b64(salt))
                .put("nonce", b64(nonce)).put("box", b64(box))
        } finally { if (!transferred) { pk.fill(0); sk.fill(0) } }
    }

    fun lock(call: ModuleCall) = guard(call) { synchronized(identityLock) {
        try { nativeIdentitySessions.invalidate() } finally { clearIdentityKeys() }
        JSObject().put("ok", true)
    } }

    // ---------- ПИН-код и графический ключ (LockCodeStore) ----------
    // Код открывает ключ аккаунта только на этом телефоне; копии остаются под паролем SKAM.

    private val lockCodes by lazy { LockCodeStore(context) }
    private fun codeOf(call: ModuleCall): CharArray = (call.getString("code") ?: throw IllegalArgumentException("нет кода")).toCharArray()
    private fun refused(r: LockCodeStore.Opened): JSObject = when (r) {
        is LockCodeStore.Opened.Wrong -> JSObject().put("failures", r.failures).put("waitMs", r.waitMs)
        is LockCodeStore.Opened.Wait -> JSObject().put("waitMs", r.waitMs)
        else -> JSObject().put("none", true)
    }

    fun lockCodeStatus(call: ModuleCall) = guard(call) {
        val s = lockCodes.status()
        if (s == null) JSObject().put("kind", org.json.JSONObject.NULL)
        else JSObject().put("kind", s.kind).put("failures", s.failures).put("waitMs", s.waitMs)
    }

    /** Seals the UNLOCKED identity under a new ПИН-код or pattern; the caller has confirmed the user beforehand. */
    fun setLockCode(call: ModuleCall) = guard(call) {
        val kind = call.getString("kind") ?: throw IllegalArgumentException("нет вида кода")
        val code = codeOf(call)
        val plain = synchronized(identityLock) {
            val pk = edPk ?: throw IllegalStateException("ключи не разблокированы")
            utf8(org.json.JSONObject().put("pubkey", b64(pk)).put("privkey", b64(requireSk())).toString())
        }
        try { lockCodes.set(kind, code, plain) } finally { plain.fill(0); code.fill('\u0000') }
        JSObject().put("kind", kind)
    }

    /** Opens the identity with the code and loads it; refusals carry the counted failures and the pause. */
    fun unlockWithLockCode(call: ModuleCall) = guardIdentityLoader(call) { publish ->
        val code = codeOf(call)
        val r = try { lockCodes.open(code) } finally { code.fill('\u0000') }
        if (r !is LockCodeStore.Opened.Ok) refused(r).put("pubkey", org.json.JSONObject.NULL)
        else {
            val parsed = try { org.json.JSONObject(str(r.plain)) } finally { r.plain.fill(0) }
            val pk = unb64(parsed.getString("pubkey"))
            publish(pk,unb64(parsed.getString("privkey")))
            JSObject().put("pubkey", b64(pk))
        }
    }

    /** Checks the code against the identity that is already loaded (lock overlay, settings); same counter. */
    fun verifyLockCode(call: ModuleCall) = guard(call) {
        val code = codeOf(call)
        val r = try { lockCodes.open(code) } finally { code.fill('\u0000') }
        if (r !is LockCodeStore.Opened.Ok) refused(r).put("valid", false)
        else {
            val pub = try { org.json.JSONObject(str(r.plain)).getString("pubkey") } finally { r.plain.fill(0) }
            JSObject().put("valid", pub == myPubkeyOrNull())
        }
    }

    fun clearLockCode(call: ModuleCall) = guard(call) {
        lockCodes.clear()
        JSObject().put("ok", true)
    }

    fun encryptIdentity(call: ModuleCall) = guard(call) {
        val identityJson = call.getString("identity") ?: throw IllegalArgumentException("нет ключа")
        val password = call.getString("password") ?: throw IllegalArgumentException("нет пароля")
        val salt = rand(PwHash.SALTBYTES)
        val nonce = rand(SecretBox.NONCEBYTES)
        // Review P3-1 of 6ecdacb6: only a real key pair (its secret half matches its public key) is remembered.
        val sealedFor = runCatching { org.json.JSONObject(identityJson).let { o ->
            val pk = unb64(o.getString("pubkey")); val sk = unb64(o.getString("privkey"))
            try { if (keyPairMatches(pk, sk)) pk else null } finally { sk.fill(0) }
        } }.getOrNull()
        val box = sealIdentity(utf8(identityJson), nonce, password, salt)
        if (sealedFor != null) rememberSealed(sealedFor, PasswordKdf.CURRENT, salt, nonce, box)
        JSObject().put("kdfVersion", PasswordKdf.CURRENT).put("salt", b64(salt)).put("nonce", b64(nonce)).put("box", b64(box))
    }

    fun checkPassword(call: ModuleCall) = guard(call) {
        val password = call.getString("password") ?: throw IllegalArgumentException("нет пароля")
        val salt = unb64(call.getString("salt") ?: "")
        val nonce = unb64(call.getString("nonce") ?: "")
        val box = unb64(call.getString("box") ?: "")
        val key = kdf(password, salt, version(call))
        try {
            val plain = secretBoxOpen(box, nonce, key)
            val valid = plain != null
            plain?.fill(0)
            JSObject().put("valid", valid)
        } finally {
            key.fill(0)
        }
    }

    fun decryptIdentity(call: ModuleCall) = guard(call) {
        val password = call.getString("password") ?: throw IllegalArgumentException("нет пароля")
        val salt = unb64(call.getString("salt") ?: "")
        val nonce = unb64(call.getString("nonce") ?: "")
        val box = unb64(call.getString("box") ?: "")
        val plain = openIdentity(call, password)
        // null здесь означает ровно одно — неверный пароль. Отличать это от
        // "строка вообще не наша" должен вызывающий, как и в браузерной версии.
        JSObject().put("identity", plain?.let { try {str(it)} finally {it.fill(0)} })
    }

    /**
     * Перезапечатать ключ ДРУГИМ паролем, не отдавая его наружу.
     *
     * Нужно для копии в облаке: она защищается отдельным паролем, а не тем,
     * которым человек открывает приложение каждый день. Ежедневный пароль
     * короткий по своей природе — его набирают по десять раз в день; пароль
     * копии нужен раз в жизни и потому может быть длинным. Именно из-за
     * этого разделения копия в облаке перестаёт быть слабым местом.
     *
     * Разбить на два вызова (расшифровать -> отдать ключ странице ->
     * вернуть на запечатку) нельзя по той же причине, что и в createAndSeal:
     * ключ прошёл бы через веб-страницу. Возвращается только новый
     * запечатанный блок; при неверном старом пароле — пустой ответ.
     */
    fun reseal(call: ModuleCall) = guard(call) {
        val password = call.getString("password") ?: throw IllegalArgumentException("нет пароля")
        val newPassword = call.getString("newPassword")
            ?: throw IllegalArgumentException("нет нового пароля")
        val plain = openIdentity(call, password)
        if (plain == null) {
            JSObject().put("box", org.json.JSONObject.NULL)
        } else {
            val salt = rand(PwHash.SALTBYTES)
            val nonce = rand(SecretBox.NONCEBYTES)
            val box = sealIdentity(plain, nonce, newPassword, salt)
            JSObject().put("kdfVersion", PasswordKdf.CURRENT).put("salt", b64(salt)).put("nonce", b64(nonce)).put("box", b64(box))
        }
    }

    // ---------- доступ для соседних плагинов ----------
    // Нужно сетевому плагину (NetPlugin): вход на сервер — это подпись
    // присланной сервером строки, и делать её должен тот, у кого лежит ключ.
    // Через мост в веб-страницу за этим ходить нельзя — тогда страница снова
    // оказалась бы участником входа, ровно чего и избегаем.

    /** Подписать строку от сервера. Бросает, если ключи не разблокированы. */
    fun signChallengeForPlugins(challengeB64: String): String = synchronized(identityLock) {
        b64(signAuth(unb64(challengeB64)))
    }
    internal fun signChallengeForNative(challengeB64:String,identity:NativeIdentitySession):String=synchronized(identityLock) {
        identity.requireCurrent();check(nativeIdentitySessions.snapshot()===identity)
        b64(signAuth(unb64(challengeB64)))
    }

    /** Публичный ключ владельца или null, если вход ещё не сделан. */
    fun myPubkeyOrNull(): String? = synchronized(identityLock) { edPk?.let { b64(it) } }

    // The
    // password-sealed copy (SKAM-BACKUP-1 fields) last made for an identity - by createAndSeal, a restored backup string or
    // the phrase restore's encryptIdentity. The native first start of exactly that key takes it once into the account's
    // vault row (NativeHistoryStore.storeAccountBackup); a newer sealing replaces it. The copy is the same thing the page
    // already had: encrypted by the password, never the key.
    private class SealedCopy(val pk:ByteArray,val kdfVersion:Int,val salt:ByteArray,val nonce:ByteArray,val box:ByteArray)
    private val pendingSealed=java.util.concurrent.atomic.AtomicReference<SealedCopy?>(null)
    private fun rememberSealed(pk:ByteArray,kdfVersion:Int,salt:ByteArray,nonce:ByteArray,box:ByteArray) {
        pendingSealed.set(SealedCopy(pk.copyOf(),kdfVersion,salt.copyOf(),nonce.copyOf(),box.copyOf()))
    }
    /** The copy made for [pk] as the vault row's JSON bytes, once (the caller wipes them); null when none was. */
    internal fun takeSealedForNativeSlot(pk:ByteArray):ByteArray? {
        val held=pendingSealed.get() ?: return null
        if(!held.pk.contentEquals(pk) || !pendingSealed.compareAndSet(held,null))return null
        return utf8(org.json.JSONObject().put("kdfVersion",held.kdfVersion).put("salt",b64(held.salt))
            .put("nonce",b64(held.nonce)).put("box",b64(held.box)).toString())
    }
    /** Whether [sk] is the Ed25519 secret key of [pk]: its seed half derives [pk] and its public half is [pk]. */
    private fun keyPairMatches(pk:ByteArray,sk:ByteArray):Boolean {
        if(pk.size!=Sign.PUBLICKEYBYTES || sk.size!=Sign.SECRETKEYBYTES)return false
        val seed=sk.copyOfRange(0,32);val derivedPk=ByteArray(Sign.PUBLICKEYBYTES);val derivedSk=ByteArray(Sign.SECRETKEYBYTES)
        return try { ls.cryptoSignSeedKeypair(derivedPk,derivedSk,seed) && derivedPk.contentEquals(pk) && derivedSk.contentEquals(sk) }
        finally { seed.fill(0);derivedSk.fill(0) }
    }
    /** Whether [password] opens [sealed] (a vault row's JSON) to exactly the key pair of [pk] (review P3-1: the secret key
     * too, so a copy without the real key never passes). The KDF runs here: never on Main. */
    internal fun sealedOpens(sealed:ByteArray,password:CharArray,pk:ByteArray):Boolean {
        check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper()) { "The password KDF must run off the UI thread" }
        val o=org.json.JSONObject(str(sealed))
        val version=o.getInt("kdfVersion").also { require(it in 1..2) }
        val chars=password.copyOf()
        val key=try { PasswordKdf.derive(chars,unb64(o.getString("salt")),version) } finally { chars.fill('\u0000') }
        val plain=try { secretBoxOpen(unb64(o.getString("box")),unb64(o.getString("nonce")),key) } finally { key.fill(0) }
            ?: return false
        return try {
            val o2=org.json.JSONObject(str(plain))
            val sk=unb64(o2.getString("privkey"))
            try { unb64(o2.getString("pubkey")).contentEquals(pk) && keyPairMatches(pk,sk) } finally { sk.fill(0) }
        } finally { plain.fill(0) }
    }
    /** Review P1-1 of 6ecdacb6: the backup string of [sealed] formatted natively, exactly as the page's exportBackup does
     * ("SKAM-BACKUP-1:" + base64url of {"v":1,"identity":{kdfVersion,salt,nonce,box}}); the page never gets the fields. */
    internal fun backupString(sealed:ByteArray):String {
        val o=org.json.JSONObject(str(sealed))
        val identity=org.json.JSONObject().put("kdfVersion",o.getInt("kdfVersion")).put("salt",o.getString("salt"))
            .put("nonce",o.getString("nonce")).put("box",o.getString("box"))
        return "SKAM-BACKUP-1:"+b64(utf8(org.json.JSONObject().put("v",1).put("identity",identity).toString()))
    }

    /** Narrow native custody path. Copies are owned by the slot adapter, never serialized through the bridge. */
    internal fun captureAccountForNativeSlot(identity:NativeIdentitySession):com.skammessenger.history.NativeAccountIdentity =
        synchronized(identityLock) {
            identity.requireCurrent();check(nativeIdentitySessions.snapshot()===identity)
            com.skammessenger.history.NativeAccountIdentity.copy(edPk!!,requireSk())
        }
    /** The slot's identity is still the open session. */
    internal fun requireIdentityForNativeSlot(identity:NativeIdentitySession)=synchronized(identityLock) {
        check(nativeIdentitySessions.snapshot()===identity) { "Account session revoked" };identity.requireCurrent()
    }
    internal fun lockAccountForNativeSlot()=synchronized(identityLock) {
        try { nativeIdentitySessions.invalidate() } finally { clearIdentityKeys() }
    }
    /** Failure cleanup must not clear a newer admission installed by another native operation. */
    internal fun revokeAccountForNativeSlot(identity:NativeIdentitySession)=synchronized(identityLock) {
        if(nativeIdentitySessions.snapshot()===identity) {
            try { nativeIdentitySessions.invalidate() } finally { clearIdentityKeys() }
        }
    }
    internal fun restoreAccountFromNativeSlot(material:com.skammessenger.history.NativeAccountIdentity):NativeIdentitySession =
        synchronized(identityLock) {
            check(nativeIdentitySessions.snapshot()==null && edSk==null) { "Account must be locked before slot opening" }
            material.useKeys { pk,sk ->
                val public=pk.copyOf();val secret=sk.copyOf()
                try { loadKeys(public,secret);nativeIdentitySessions.snapshot()!! }
                catch(e:Throwable) { public.fill(0);secret.fill(0);throw e }
            }
        }

    /** Native wait policy only; never access/key/admission authority. */
    internal fun nativeSlotWaitAllowed()=!Thread.holdsLock(identityLock) && !Thread.holdsLock(nativeIdentitySessions)
    /** Monotonic mandatory wait gate BEFORE native Slot acquisition. */
    internal fun bindNativeSlotScopeWaitPolicy(scope:com.skammessenger.history.NativeAccountEntryScopeDrain) {
        scope.forbidWaitFromMonitor(identityLock)
        scope.forbidWaitFromMonitor(nativeIdentitySessions)
    }
    /** Fresh exact identity retained before field publication or any postcheck.
     * Callback is native metadata ONLY under identityLock. Legacy restore stays
     * byte-identical. Failed copies/converted secrets are producer-local. */
    internal fun restoreAccountFromNativeSlotCaptured(material:com.skammessenger.history.NativeAccountIdentity,
        beforeStart:(NativeIdentitySession)->Unit,nativeFault:(Throwable)->Unit):NativeIdentitySession=synchronized(identityLock) {
        check(nativeIdentitySessions.snapshot()==null && edSk==null) {"Account must be locked before slot opening"}
        material.useKeys {pk,sk->
            var public:ByteArray?=null;var secret:ByteArray?=null
            var convertedPk:ByteArray?=null;var convertedSk:ByteArray?=null
            var selected:NativeIdentitySession?=null
            try {
                val p=pk.copyOf();public=p
                val s=sk.copyOf();secret=s
                NativeCryptoInputs.edPublicKey(p);NativeCryptoInputs.edSecretKey(s)
                val cp=edToCurvePk(p);convertedPk=cp
                val cs=edToCurveSk(s);convertedSk=cs
                val identity=nativeIdentitySessions.replace(b64(p));selected=identity
                beforeStart(identity);identity.requireCurrent()
                check(nativeIdentitySessions.snapshot()===identity) {"Exact identity changed during native capture"}
                edPk=p;edSk=s;curvePk=cp;curveSk=cs;curveCache.clear()
                identity.requireCurrent();identity
            } catch(original:Throwable) {
                // EACH exact local acquisition attempted independently. A foreign
                // replacement is never cleared by this creator's compensation.
                val seen=java.util.IdentityHashMap<Throwable,Boolean>()
                fun reaches(from:Throwable,target:Throwable):Boolean {
                    seen.clear()
                    fun visit(value:Throwable):Boolean {
                        if(value===target)return true
                        if(seen.put(value,true)!=null)return false
                        return value.cause?.let(::visit)==true || value.suppressed.any(::visit)
                    }
                    return visit(from)
                }
                listOf<()->Unit>({selected?.let(::revokeAccountForNativeSlot)},
                    {public?.fill(0)},{secret?.fill(0)},{convertedPk?.fill(0)},{convertedSk?.fill(0)}).forEach {attempt->
                    try {attempt()} catch(cleanup:Throwable) {
                        nativeFault(cleanup)
                        if(cleanup!==original && !reaches(original,cleanup) && !reaches(cleanup,original))original.addSuppressed(cleanup)
                    }
                }
                throw original
            }
        }
    }

    /** Native typed request only: no , arbitrary message, key export or server call. */
    internal fun signKillTokenRegistrationForNative(request:com.skammessenger.history.KillTokenSigningRequest):ByteArray =
        synchronized(identityLock) {
            require(myPubkeyOrNull()==request.scope.account) { "Account is not unlocked" }
            val input=request.signingInput()
            try {
                val signature=signDetached(input,requireSk())
                if(!ls.cryptoSignVerifyDetached(signature,input,input.size,edPk!!)) {
                    signature.fill(0);throw IllegalStateException("Account signature mismatch")
                }
                signature
            } finally { input.fill(0) }
        }

    /** DM v2 device certificate or device list of THIS account (typed, parsed request; native only, no ). */
    internal fun signDeviceIdentityForNative(request:com.skammessenger.ratchet.DeviceIdentitySigningRequest):String =
        signDeviceIdentityForNative(request,null)
    internal fun signDeviceIdentityForNative(request:com.skammessenger.ratchet.DeviceIdentitySigningRequest,
                                              identity:NativeIdentitySession?):String =
        synchronized(identityLock) {
            identity?.let { it.requireCurrent();check(nativeIdentitySessions.snapshot()===it) }
            require(myPubkeyOrNull()==request.account) { "Account is not unlocked" }
            val input=request.signingInput()
            var signature:ByteArray?=null
            try {
                val sig=signDetached(input,requireSk());signature=sig
                check(ls.cryptoSignVerifyDetached(sig,input,input.size,edPk!!)) { "Account signature mismatch" }
                b64(sig)
            } finally { input.fill(0);signature?.fill(0) }
        }

    // Narrow native-only domain; the WebView cannot ask to sign arbitrary wallet data.
    fun signGiftProfileForPlugins(payload:String):String {
        require(payload.toByteArray().size<=2048)
        val profile=org.json.JSONObject(payload)
        require(profile.getInt("v")==1 && profile.getString("owner")==myPubkeyOrNull())
        return b64(signDetached(withDomain("SKAM-gift-profile-v1:",utf8(payload)),requireSk()))
    }
    fun verifyGiftProfileForPlugins(payload:String,signature:String,owner:String):Boolean {
        require(payload.toByteArray().size<=2048)
        val key=unb64(owner);NativeCryptoInputs.edPublicKey(key)
        val sig=unb64(signature);require(sig.size==Sign.BYTES)
        val bytes=withDomain("SKAM-gift-profile-v1:",utf8(payload))
        return ls.cryptoSignVerifyDetached(sig,bytes,bytes.size,key)
    }

    // «Пространства»: the space document, native only (NativeTextPlugin), and only a well-formed one of
    // this account's own space.
    fun signSpaceForPlugins(payload:String):String {
        val m=com.skammessenger.spaces.SpaceManifestWire.decode(payload)
        require(m.owner==myPubkeyOrNull())
        return b64(signDetached(withDomain(com.skammessenger.spaces.SpaceManifestWire.DOMAIN,utf8(payload)),requireSk()))
    }
    // Native-only pot events: WalletPlugin calls this only after an approved native activity result.
    fun signPotEventForPlugins(payload:String):String {
        require(com.skammessenger.wallet.PotBridgePolicy.actor(payload)==myPubkeyOrNull())
        return b64(signDetached(withDomain("SKAM-pot-event-v1:",utf8(payload)),requireSk()))
    }
    fun verifyPotEventForPlugins(payload:String,signature:String):Boolean {
        val owner=com.skammessenger.wallet.PotBridgePolicy.actor(payload)
        val key=unb64(owner);NativeCryptoInputs.edPublicKey(key)
        val sig=unb64(signature);require(sig.size==Sign.BYTES)
        val bytes=withDomain("SKAM-pot-event-v1:",utf8(payload))
        return ls.cryptoSignVerifyDetached(sig,bytes,bytes.size,key)
    }

    // ---------- вход и сверка ----------

    fun signChallenge(call: ModuleCall) = guard(call) {
        val challenge = unb64(call.getString("challenge") ?: "")
        JSObject().put("value", b64(signAuth(challenge)))
    }

    fun fingerprint(call: ModuleCall) = guard(call) {
        val hash = genericHash(unb64(call.getString("pubkey") ?: ""), 16)
        val hex = hash.joinToString("") { "%02X".format(it) }
        JSObject().put("value", hex.chunked(4).joinToString(" "))
    }

    // ---------- сигналы звонка аккаунта v2 ----------
    /** A call signal ({"call":true,"kind":…}) under the account keys: the same crypto_box as v1 call signaling, so a v1
     * and a v2 phone still reach each other. A v2 account's v1 message channel is retired, but this one carries nothing
     * except call signals ([NativeCallSignals]). Outside the forward-secrecy guarantee like v1 signaling (FORWARD-SECRECY-
     * ADR inventory); the call's media keys come from DTLS-SRTP. */
    fun sealCallSignal(call: ModuleCall) = guardCallSignal(call) {
        val (ciphertext,nonce)=sealSignal(call.getString("text") ?: throw IllegalArgumentException("нет сигнала"),call.getString("theirPubkey") ?: "")
        JSObject().put("ciphertext", ciphertext).put("nonce", nonce)
    }
    /** {ciphertext, nonce, theirPubkey} -> {text}: the signal, or null when it does not open or is not a call signal. */
    fun openCallSignal(call: ModuleCall) = guardCallSignal(call) {
        val text=openSignal(call.getString("ciphertext") ?: "",call.getString("nonce") ?: "",call.getString("theirPubkey") ?: "")
        JSObject().put("text", text ?: org.json.JSONObject.NULL)
    }
    /** The open v2 account only (v1 message crypto went 2026-11-30); its identity must stay current around the work. */
    private fun guardCallSignal(call:ModuleCall,body:()->JSObject)=guard(call) { underCallIdentity(body) }
    private fun <T> underCallIdentity(body:()->T):T=synchronized(identityLock) {
        val identity=nativeIdentitySession() ?: error("Account is locked")
        check(nativeIdentitySessions.snapshot()===identity) { "Account session revoked" }
        identity.requireCurrent();val result=body();identity.requireCurrent();result
    }
    private fun sealSignal(text:String,theirPubkey:String):Pair<String,String> {
        require(NativeCallSignals.valid(text)) { "это не сигнал звонка" }
        val their = theirCurve(theirPubkey)
        val sk = requireCurveSk()
        val nonce = rand(Box.NONCEBYTES)
        val plain = utf8(text)
        NativeCryptoInputs.box(nonce, their, sk)
        val out = ByteArray(NativeCryptoInputs.encryptedSize(plain.size, Box.MACBYTES))
        require(ls.cryptoBoxEasy(out, plain, plain.size.toLong(), nonce, their, sk)) { "не удалось зашифровать сигнал" }
        return b64(out) to b64(nonce)
    }
    private fun openSignal(ciphertext:String,nonceB64:String,theirPubkey:String):String? {
        val sk = requireCurveSk()
        val text = try {
            val ct = unb64(ciphertext)
            val nonce = unb64(nonceB64)
            val their = theirCurve(theirPubkey)
            NativeCryptoInputs.box(nonce, their, sk)
            val out = ByteArray(NativeCryptoInputs.openedSize(ct, Box.MACBYTES))
            if (ls.cryptoBoxOpenEasy(out, ct, ct.size.toLong(), nonce, their, sk)) str(out) else null
        } catch (_: Exception) { null }
        return text?.takeIf { NativeCallSignals.valid(it) }
    }
    /** The same seal and open for the app's own native call logic, in process only
     * (never a PluginMethod, so the page cannot reach them): call signals only, under the open v2 account's current identity,
     * exactly as the page's methods above. [sealCallSignalNative] gives (ciphertext, nonce); [openCallSignalNative] the
     * signal's text or null. Both throw while no v2 account is open. */
    internal fun sealCallSignalNative(me:String,text:String,theirPubkey:String):Pair<String,String> = underCallIdentity { requireAccount(me);sealSignal(text,theirPubkey) }
    internal fun openCallSignalNative(me:String,ciphertext:String,nonce:String,theirPubkey:String):String? = underCallIdentity { requireAccount(me);openSignal(ciphertext,nonce,theirPubkey) }
    /** Security review 2026-10-21: the caller names the account it works for; another open account refuses. */
    private fun requireAccount(me:String) { check(nativeIdentitySession()?.account==me) { "Account changed" } }

    // ---------- локальный кэш ----------

    private fun localCacheKey(): ByteArray = genericHash(requireSk(), 32)

    // Point 50 (audit 2026-10-13): the cache key (a hash of the secret key) and the plaintext buffers are wiped after each use.
    fun localEncrypt(call: ModuleCall) = guard(call) {
        val json = call.getString("json") ?: throw IllegalArgumentException("нет данных")
        val nonce = rand(SecretBox.NONCEBYTES)
        val key = localCacheKey()
        val plain = try { utf8(json) } catch (e: Throwable) { key.fill(0); throw e }
        val box = try { secretBox(plain, nonce, key) } finally { plain.fill(0); key.fill(0) }
        JSObject()
            .put("nonce", b64(nonce))
            .put("box", b64(box))
    }

    fun localDecrypt(call: ModuleCall) = guard(call) {
        val nonce = unb64(call.getString("nonce") ?: "")
        val box = unb64(call.getString("box") ?: "")
        val key = localCacheKey()
        val opened = try { secretBoxOpen(box, nonce, key) } finally { key.fill(0) }
        JSObject().put("json", opened?.let { try { str(it) } finally { it.fill(0) } })
    }

    // ---------- стенд сверки ----------

    /**
     * Только для проверки совместимости с браузерной версией: выдаёт сырые
     * результаты ДЕТЕРМИНИРОВАННЫХ примитивов (тех, где нет случайной соли и
     * одноразового номера), чтобы сравнить их побайтово. Случайные —
     * шифрование сигналов звонка и прочие — так сравнить нельзя, они
     * проверяются перекрёстно: одна сторона шифрует, другая расшифровывает.
     */
    fun benchPrimitives(call: ModuleCall) = guard(call) {
        val password = call.getString("password") ?: ""
        val salt = unb64(call.getString("salt") ?: "")
        val message = utf8(call.getString("message") ?: "")
        val sk = unb64(call.getString("privkey") ?: "")
        val pk = unb64(call.getString("pubkey") ?: "")
        JSObject()
            .put("kdf", b64(kdf(password, salt, 1)))
            .put("hash32", b64(genericHash(message, 32)))
            .put("hash16", b64(genericHash(message, 16)))
            .put("sig", b64(signDetached(message, sk)))
            .put("curvePk", b64(edToCurvePk(pk)))
            .put("curveSk", b64(edToCurveSk(sk)))
            // Проверка самой кодировки: строка должна вернуться к себе.
            .put("b64roundtrip", b64(unb64(call.getString("salt") ?: "")))
    }

    private fun clearIdentityKeys() {
        edSk?.fill(0);curveSk?.fill(0);edPk=null;edSk=null;curvePk=null;curveSk=null;curveCache.clear()
    }
    override fun handleOnDestroy() {
        try { synchronized(identityLock) {
            try { nativeIdentitySessions.invalidate() } finally { clearIdentityKeys() }
        } } finally { super.handleOnDestroy() }
    }

    // ---------- общая обёртка ----------
    // Без неё любая осечка внутри плагина уходила бы в WebView безымянной
    // ошибкой моста, а на этом уже были потеряны дни при отладке звонков.
    /** Public identity loaders are bootstrap only, never a pubkey-based Slot selector.
     * Capture the native page metadata BEFORE execute claims the original admitted
     * Call. Its Use stays held through KDF, the Store queue and exact compensation. */
    private fun guardIdentityLoader(call:ModuleCall,body:((ByteArray,ByteArray)->Unit)->JSObject) {
        val admitted=call as? NativeAccountEntryCryptoCall
        if(admitted==null) {call.reject("Недоступно","UNAVAILABLE");return}
        val source=runCatching {
            val text=module(NativeTextPlugin::class.java)
                ?: throw VaultException(VaultError.UNAVAILABLE)
            text to text.captureOrdinaryIdentitySource(this)
        }
        // Immutable public registration metadata only, captured before the worker/identity producer.
        val registrationName=runCatching {
            if(!call.data.has("name"))null else {
                val name=(call.data.opt("name") as? String)?.trim() ?: throw VaultException(VaultError.INVALID)
                demand(name.isNotEmpty() && name.length<=40 && name.none {it<' ' || it=='\u007f'},VaultError.INVALID)
                name
            }
        }
        // «Добавить аккаунт» - a new account beside the ones there (made with a code).
        val adding=call.data.opt("add")==true
        admitted.execute {
            val name=registrationName.getOrThrow()
            val (text,exactSource)=source.getOrThrow()
            exactSource.requireCurrent()
            val previous=nativeIdentitySession()
            var published:NativeIdentitySession?=null
            try {
                val result=body {pk,sk->
                    var transferred=false
                    try {
                        check(nativeSlotWaitAllowed()) {"Identity publication cannot wait under an identity monitor"}
                        // Caller-supplied public metadata can only REFUSE a different restored key.
                        // Vacancy/source/original cryptographic validation remain mandatory authority.
                        if(call.data.has("expectedPubkey"))demand(call.getString("expectedPubkey")==b64(pk),VaultError.WRONG_SCOPE)
                        text.withVacantIdentityBootstrap(exactSource,adding) {current->
                            synchronized(identityLock) {
                                current() // Source/interrupt metadata only; no Store access or wait.
                                demand(nativeIdentitySessions.snapshot()===previous,VaultError.LOCKED)
                                loadKeys(pk,sk) // Original verified-vacant bootstrap ONLY.
                                published=nativeIdentitySessions.snapshot()
                                current()
                            }
                        }
                        transferred=true
                    } finally {if(!transferred) {pk.fill(0);sk.fill(0)}}
                }
                exactSource.requireCurrent()
                if(published!=null) {
                    val exact=checkNotNull(published)
                    admitted.retainFirstSetup(identity={
                        exact.requireCurrent()
                        demand(nativeIdentitySession()===exact,VaultError.LOCKED)
                    },source={exactSource.requireCurrent()},registrationName=name,adding=adding)
                    text.addingFirstSetup.set(adding)
                    result.put("nativeEntryRequired",true)
                }
                result
            } catch(original:Throwable) {
                val exact=published
                if(exact!=null)try {revokeAccountForNativeSlot(exact)} catch(cleanup:Throwable) {
                    // Preserve exact cleanup identity without a reciprocal cause/suppression graph.
                    if(cleanup!==original)original.addSuppressed(IdentityPublicationCleanupFault(cleanup))
                }
                throw original
            }
        }
    }
    private class IdentityPublicationCleanupFault(val nativeError:Throwable):
        RuntimeException("Identity publication cleanup failed",null,false,false)

    private fun guard(call:ModuleCall,body:()->JSObject) {
        // Admission is captured by native ingress BEFORE the Capacitor queue.
        // No late current-epoch admission, and no unchecked ModuleCall.resolve hop.
        val admitted=call as? NativeAccountEntryCryptoCall
        if(admitted==null) { call.reject("Недоступно","UNAVAILABLE");return }
        admitted.execute(body)
    }

}
