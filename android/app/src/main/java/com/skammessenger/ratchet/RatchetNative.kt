package com.skammessenger.ratchet

import java.nio.ByteBuffer

/**
 * Narrow JNI surface over vodozemac (Olm: X3DH + Double Ratchet). Stateless by design:
 * every call takes an encrypted pickle in and returns the advanced pickle out, so the
 * caller can commit new state and ciphertext in ONE transaction before any network send.
 * No handles, no native globals, nothing survives between calls. Pickle keys are 32 bytes
 * from the caller's Keystore-wrapped material; they never leave native memory unzeroized.
 *
 * Multi-value results are packed as frames: u32 big-endian length + bytes, repeated.
 * Failures throw [RatchetException] with a short code and never include key material.
 */
internal object RatchetNative {
    init { System.loadLibrary("skam_ratchet") }

    external fun version(): String

    // ---- account (long-term device identity + one-time keys) ----
    /** Returns an encrypted account pickle. */
    external fun accountNew(pickleKey: ByteArray): ByteArray
    /** Frames: ed25519 public key (32), curve25519 identity key (32). */
    external fun accountIdentityKeys(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Ed25519 signature (64) over message by the account identity key. */
    external fun accountSign(pickle: ByteArray, pickleKey: ByteArray, message: ByteArray): ByteArray
    /** Frames: new pickle, then (keyId utf8, curve25519 32) per created key. Throws `capacity` (nothing saved) if the store would evict. */
    external fun accountGenerateOneTimeKeys(pickle: ByteArray, pickleKey: ByteArray, count: Int): ByteArray
    /** Frames: (keyId utf8, curve25519 32) per unpublished key. */
    external fun accountOneTimeKeys(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: new pickle, fallback curve25519 (32). */
    external fun accountGenerateFallbackKey(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Returns the new pickle after marking current keys as published. */
    external fun accountMarkPublished(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: stored one-time keys, unpublished one-time keys, recommended publication target (u32 BE each). */
    external fun accountKeyCounts(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: new pickle, forgot flag (1 byte). Drops only the PREVIOUS fallback key; no scheduled caller exists yet. */
    external fun accountForgetFallbackKey(pickle: ByteArray, pickleKey: ByteArray): ByteArray

    // ---- sessions ----
    /** Returns a session pickle. The first message it encrypts is a pre-key message. */
    external fun sessionCreateOutbound(
        accountPickle: ByteArray, pickleKey: ByteArray, theirIdentityKey: ByteArray, theirOneTimeKey: ByteArray
    ): ByteArray
    /** Frames: new account pickle (OTK consumed), session pickle, plaintext of the pre-key message. */
    external fun sessionCreateInbound(
        accountPickle: ByteArray, pickleKey: ByteArray, theirIdentityKey: ByteArray, preKeyMessage: ByteArray
    ): ByteArray
    /** Frames: new session pickle, message type (1 byte: 0 pre-key, 1 normal), ciphertext. */
    external fun sessionEncrypt(sessionPickle: ByteArray, pickleKey: ByteArray, plaintext: ByteArray): ByteArray
    /** Frames: new session pickle, plaintext. */
    external fun sessionDecrypt(sessionPickle: ByteArray, pickleKey: ByteArray, messageType: Int, ciphertext: ByteArray): ByteArray
    external fun sessionId(sessionPickle: ByteArray, pickleKey: ByteArray): String

    // ---- pre-key message routing (no secrets involved) ----
    /** Frames: session id utf8, sender identity curve25519 (32), one-time key used (32). */
    external fun preKeyMessageInfo(preKeyMessage: ByteArray): ByteArray

    // ---- Megolm (groups): sender-side outbound sessions, receiver-side inbound sessions ----
    // Megolm does NOT reject replays; callers dedup by (session id, message index).
    external fun groupOutboundNew(pickleKey: ByteArray): ByteArray
    /** Frames: session id utf8, next message index (u32 BE), session key bytes (secret: share only over Olm). */
    external fun groupOutboundInfo(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: new pickle, message index used (u32 BE), Megolm message bytes. */
    external fun groupEncrypt(pickle: ByteArray, pickleKey: ByteArray, plaintext: ByteArray): ByteArray
    external fun groupInboundNew(sessionKey: ByteArray, pickleKey: ByteArray): ByteArray
    external fun groupInboundImport(exportedKey: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: session id utf8, first known index (u32 BE). */
    external fun groupInboundInfo(pickle: ByteArray, pickleKey: ByteArray): ByteArray
    /** Frames: new pickle, plaintext, message index (u32 BE). */
    external fun groupDecrypt(pickle: ByteArray, pickleKey: ByteArray, message: ByteArray): ByteArray
    /** One byte: 0 unconnected (another ratchet, even under the same session id), 1 equal, 2 [pickle] starts earlier, 3 later. */
    external fun groupInboundCompare(pickle: ByteArray, other: ByteArray, pickleKey: ByteArray): ByteArray
    /** Exported key readable from [index] on (0..2^32-1); throws invalid_argument when unreachable. */
    external fun groupExportAt(pickle: ByteArray, pickleKey: ByteArray, index: Long): ByteArray
    /** Frames: new pickle, advanced flag (1 byte). Drops the ability to decrypt below [index] (0..2^32-1). */
    external fun groupAdvanceTo(pickle: ByteArray, pickleKey: ByteArray, index: Long): ByteArray

    /** Megolm indices are unsigned 32-bit: read a u32 BE frame into a Long so 0x80000000.. stays positive. */
    fun u32(frame: ByteArray): Long = ByteBuffer.wrap(frame).int.toLong() and 0xFFFFFFFFL
    const val U32_MAX = 0xFFFFFFFFL

    /** Splits a framed result. Throws on truncation so a corrupt frame never yields a short key. */
    fun frames(packed: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val buffer = ByteBuffer.wrap(packed)
        while (buffer.hasRemaining()) {
            check(buffer.remaining() >= 4) { "truncated frame header" }
            val length = buffer.int
            check(length in 0..buffer.remaining()) { "truncated frame body" }
            out.add(ByteArray(length).also { buffer.get(it) })
        }
        return out
    }
}

class RatchetException(val code: String) : RuntimeException(code)
