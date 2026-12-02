package com.skammessenger

import com.goterl.lazysodium.interfaces.AEAD
import com.goterl.lazysodium.interfaces.Box
import com.goterl.lazysodium.interfaces.PwHash
import com.goterl.lazysodium.interfaces.SecretBox
import com.goterl.lazysodium.interfaces.Sign

/** Validate before JNA: libsodium receives pointers, not Java array lengths. */
internal object NativeCryptoInputs {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun decodeBase64Url(text: String): ByteArray {
        val clean = text.trim()
        require(clean.length % 4 != 1) { "неверная длина base64url" }
        val out = ByteArray((clean.length.toLong() * 6 / 8).toInt())
        var acc = 0
        var bits = 0
        var position = 0
        for (ch in clean) {
            val value = ALPHABET.indexOf(ch)
            require(value >= 0) { "не base64url, посторонний символ" }
            acc = (acc shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[position++] = ((acc ushr bits) and 0xff).toByte()
            }
        }
        require(bits == 0 || acc and ((1 shl bits) - 1) == 0) { "неверное окончание base64url" }
        return out
    }

    private fun exact(bytes: ByteArray, size: Int, name: String) {
        require(bytes.size == size) { "$name: неверная длина" }
    }

    /** Capacitor PluginCall.getString is strict, unlike JSONObject.getString.
     * Server group IDs are JSON numbers; use one conversion on both crypto paths. */
    fun groupId(value: Any?): String {
        val id = when (value) {
            is String -> value
            is Number -> positiveInteger(value, 9_007_199_254_740_991L, "номер группы").toString()
            else -> throw IllegalArgumentException("нет номера группы")
        }
        require(id.isNotBlank() && id.length <= 256 && !id.contains('\u0000')) { "неверный номер группы" }
        return id
    }

    fun groupVersion(value: Any?): Int {
        val version = when (value) {
            is Number -> positiveInteger(value, Int.MAX_VALUE.toLong(), "версия ключа")
            is String -> value.toLongOrNull() ?: throw IllegalArgumentException("неверная версия ключа")
            else -> throw IllegalArgumentException("нет версии ключа")
        }
        require(version in 1..Int.MAX_VALUE.toLong()) { "неверная версия ключа" }
        return version.toInt()
    }

    private fun positiveInteger(value: Number, max: Long, name: String): Long {
        val number = value.toDouble()
        val integer = value.toLong()
        require(number.isFinite() && integer in 1..max && number == integer.toDouble()) { "$name: нужно целое положительное число" }
        return integer
    }

    fun salt(bytes: ByteArray) = exact(bytes, PwHash.SALTBYTES, "соль")
    fun edPublicKey(bytes: ByteArray) = exact(bytes, Sign.PUBLICKEYBYTES, "публичный ключ")
    fun edSecretKey(bytes: ByteArray) = exact(bytes, Sign.SECRETKEYBYTES, "секретный ключ")
    fun curvePublicKey(bytes: ByteArray) = exact(bytes, Box.PUBLICKEYBYTES, "публичный ключ X25519")
    fun curveSecretKey(bytes: ByteArray) = exact(bytes, Box.SECRETKEYBYTES, "секретный ключ X25519")
    fun groupKey(bytes: ByteArray) = exact(bytes, AEAD.XCHACHA20POLY1305_IETF_KEYBYTES, "ключ группы")

    fun signature(signature: ByteArray, publicKey: ByteArray) {
        exact(signature, Sign.BYTES, "подпись")
        edPublicKey(publicKey)
    }

    fun encryptedSize(plainSize: Int, overhead: Int): Int {
        require(plainSize >= 0 && overhead >= 0 && plainSize <= Int.MAX_VALUE - overhead) {
            "сообщение слишком большое"
        }
        return plainSize + overhead
    }

    fun openedSize(ciphertext: ByteArray, overhead: Int): Int {
        require(overhead >= 0 && ciphertext.size >= overhead) { "шифротекст слишком короткий" }
        return ciphertext.size - overhead
    }

    fun secretBox(nonce: ByteArray, key: ByteArray) {
        exact(nonce, SecretBox.NONCEBYTES, "одноразовый номер")
        exact(key, SecretBox.KEYBYTES, "ключ шифрования")
    }

    fun box(nonce: ByteArray, publicKey: ByteArray, secretKey: ByteArray) {
        exact(nonce, Box.NONCEBYTES, "одноразовый номер")
        curvePublicKey(publicKey)
        curveSecretKey(secretKey)
    }

    fun group(nonce: ByteArray, key: ByteArray) {
        exact(nonce, AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES, "одноразовый номер группы")
        groupKey(key)
    }
}
