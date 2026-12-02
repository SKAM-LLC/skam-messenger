package com.skammessenger.history

import java.security.MessageDigest

/** Bounded builders for public/js/kill-token-protocol.js; no network parsing or secret text. */
internal object KillTokenWire {
    private const val MAX_REVISION = 1_000_000_000L
    private const val MAX_REGISTRATION_BYTES = 1024
    private const val BASE64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val SIGNING_DOMAIN = "SKAM-kill-token-v1:".toByteArray(Charsets.UTF_8)
    private val HASH_DOMAIN = "SKAM-kill-token-hash-v1:".toByteArray(Charsets.UTF_8)

    // Frozen formats from public/js/device-identity.js, including zero base64 padding bits.
    private val ORIGIN = Regex("https://[a-z0-9][a-z0-9.-]{0,252}(:[1-9][0-9]{1,4})?")
    private val KEY_32 = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID_16 = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX_32 = Regex("[0-9a-f]{64}")

    fun registration(
        server: String,
        account: String,
        incarnation: String,
        prev: Long,
        hash: String,
        requestId: String
    ): ByteArray {
        validateScope(server, account, incarnation)
        demand(prev in 0 until MAX_REVISION, VaultError.INVALID)
        val next = prev + 1
        validateState(next, hash, requestId)
        // Every string is validated ASCII without JSON escapes; order matches registrationObject.
        val bytes = ("{\"v\":1,\"op\":\"register\",\"server\":\"$server\",\"account\":\"$account\"," +
            "\"incarnation\":\"$incarnation\",\"prev\":$prev,\"next\":$next," +
            "\"hash\":\"$hash\",\"requestId\":\"$requestId\"}").toByteArray(Charsets.UTF_8)
        demand(bytes.size in 1..MAX_REGISTRATION_BYTES, VaultError.INVALID)
        return bytes
    }

    /** SHA-256(domain || decoded account key || token); caller owns and wipes the token. */
    fun hash(account: String, token: ByteArray): String {
        demand(account.length == 43 && KEY_32.matches(account) && token.size == 32, VaultError.INVALID)
        val key = decodeAccount(account)
        val digest = MessageDigest.getInstance("SHA-256")
        return try {
            digest.update(HASH_DOMAIN)
            digest.update(key)
            val result = digest.digest(token)
            try { VaultFormat.hex(result) } finally { result.fill(0) }
        } finally {
            key.fill(0)
            digest.reset()
        }
    }

    /** Public 16-byte incarnation/request identifiers only; cannot encode a 32-byte token. */
    fun id(bytes: ByteArray): String {
        demand(bytes.size == 16, VaultError.INVALID)
        // Fixed-size codec also works on API 24 without android.util.Base64 or API-26 APIs.
        val out = CharArray(22)
        var accumulator = 0
        var bits = 0
        var position = 0
        for (byte in bytes) {
            accumulator = (accumulator shl 8) or (byte.toInt() and 255)
            bits += 8
            while (bits >= 6) {
                bits -= 6
                out[position++] = BASE64URL[(accumulator ushr bits) and 63]
            }
        }
        out[position] = BASE64URL[(accumulator shl (6 - bits)) and 63]
        return String(out)
    }

    /** Format only: the caller must compare this scope with its expected account lifecycle. */
    fun validateScope(server: String, account: String, incarnation: String) {
        validateOrigin(server)
        demand(account.length == 43 && KEY_32.matches(account), VaultError.INVALID)
        demand(incarnation.length == 22 && ID_16.matches(incarnation), VaultError.INVALID)
    }

    fun validateOrigin(server: String) {
        demand(server.length in 9..267 && ORIGIN.matches(server), VaultError.INVALID)
    }

    /** Decode only validated public identifiers, never secret token text. */
    fun accountBytes(account: String): ByteArray {
        demand(account.length == 43 && KEY_32.matches(account), VaultError.INVALID)
        return decodeAccount(account)
    }
    fun identifierBytes(id: String): ByteArray {
        demand(id.length == 22 && ID_16.matches(id), VaultError.INVALID)
        val out = ByteArray(16)
        var accumulator = 0
        var bits = 0
        var position = 0
        for (char in id) {
            accumulator = (accumulator shl 6) or BASE64URL.indexOf(char)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[position++] = (accumulator ushr bits).toByte()
            }
        }
        return out
    }

    fun validateState(revision: Long, hash: String?, requestId: String?) {
        demand(revision in 0..MAX_REVISION, VaultError.INVALID)
        if (revision == 0L) {
            demand(hash == null && requestId == null, VaultError.INVALID)
        } else {
            demand(hash != null && hash.length == 64 && HEX_32.matches(hash), VaultError.INVALID)
            demand(requestId != null && requestId.length == 22 && ID_16.matches(requestId), VaultError.INVALID)
        }
    }

    /** Prefix exact builder bytes without parsing or reserializing them. */
    fun signingInput(registrationBytes: ByteArray): ByteArray {
        demand(registrationBytes.size in 1..MAX_REGISTRATION_BYTES, VaultError.INVALID)
        return SIGNING_DOMAIN + registrationBytes
    }

    /** Input has already passed KEY_32; the only decoded text is a public account key. */
    private fun decodeAccount(account: String): ByteArray {
        val out = ByteArray(32)
        var accumulator = 0
        var bits = 0
        var position = 0
        for (char in account) {
            accumulator = (accumulator shl 6) or BASE64URL.indexOf(char)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[position++] = (accumulator ushr bits).toByte()
            }
        }
        return out
    }
}
