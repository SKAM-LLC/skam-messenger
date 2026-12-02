package com.skammessenger.history

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

internal enum class VaultError { LOCKED, UNAVAILABLE, CORRUPT, WRONG_SCOPE, STALE, CONFLICT, FULL, INVALID, PROTECTED, BACKOFF }
internal class VaultException(val code: VaultError) : IllegalStateException("Native history: ${code.name}")
internal fun demand(value: Boolean, error: VaultError = VaultError.CORRUPT) {
    if (!value) throw VaultException(error)
}
internal enum class HistoryProtection { KEYSTORE_BASE, KEYSTORE_UNLOCKED }

/** Public layout is identical for empty, account and reserved duress positions. */
internal object VaultFormat {
    const val VERSION = 1
    const val SLOTS = 4 // Future duress header consumes one position, not an extra public slot.
    const val PROFILE = 1 // Argon2id 1.3, 3 passes, 64 MiB, sodium's p=1. Never caller-selected cost.
    const val HEADER_BYTES = 4096
    const val ALLOCATION_BYTES = 256
    const val POOL_ENTRY_BYTES = 1024 // Two reserved 512-byte candidate cells.
    // One opaque journal per slot; its public size must not reveal rotation phase.
    const val KILL_JOURNAL_BOX_BYTES = 4096
    const val MAX_RECORD = 524288
    // Full Olm account (5000 retained OTKs) exceeds 1.6 MiB; not a wire/message limit.
    const val MAX_DM_RECORD = 4 * 1024 * 1024
    const val MAX_DM_PICKLE = MAX_DM_RECORD - 4096
    const val MAX_MEDIA = 16 * 1024 * 1024
    const val MAX_BODY = 65536
    const val MAX_ENVELOPE = 131072
    const val MAX_CODE_BYTES = 1024
    const val INBOX_ROWS = 256
    const val INBOX_BYTES = 8 * 1024 * 1024
    const val UNRECOGNIZED_ROWS = 64
    const val UNRECOGNIZED_BYTES = 4 * 1024 * 1024
    const val MAX_RETAINED_INBOX_BOX = MAX_RECORD / 2

    fun context(domain: String, vararg fields: ByteArray): ByteArray = pack {
        text("SKAM-history-v1:$domain")
        int(VERSION)
        fields.forEach { bytes(it) }
    }
    fun int(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
    /** A new strict encoder per field (ICU underneath, through JNI) was a large share of a
     * received message's CPU. Plain ASCII - every key, token, id and protocol field here - is its own UTF-8, byte for byte;
     * anything else still goes through the strict encoder (an unpaired surrogate is refused as before). */
    fun utf8(value: String): ByteArray {
        if (ascii(value)) return ByteArray(value.length) { value[it].code.toByte() }
        val buffer=try { Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value)) }
            catch(_:Exception) { throw VaultException(VaultError.INVALID) }
        return try { ByteArray(buffer.remaining()).also { buffer.get(it) } }
        finally { if(buffer.hasArray())buffer.array().fill(0) }
    }
    private fun ascii(value: String): Boolean { for (i in 0 until value.length) if (value[i].code >= 0x80) return false; return true }
    /** [bytes] as text when every byte is ASCII (their own UTF-8 decoding); null otherwise (the strict decoder decides). */
    internal fun asciiText(bytes: ByteArray): String? {
        for (b in bytes) if (b < 0) return null
        return String(CharArray(bytes.size) { bytes[it].toInt().toChar() })
    }
    fun textBound(value:String,maximum:Int,empty:Boolean=false) {
        val raw=utf8(value)
        try { demand(raw.size in (if(empty)0 else 1)..maximum,VaultError.INVALID) } finally { raw.fill(0) }
    }
    fun code(chars: CharArray): ByteArray {
        demand(chars.isNotEmpty() && chars.size <= MAX_CODE_BYTES, VaultError.INVALID)
        // Point 50 (audit 2026-10-13): a pre-sized output (at most 3 bytes per UTF-16 unit) that is wiped; the encoder never
        // grows (and drops) a buffer of its own.
        val encoded = java.nio.ByteBuffer.allocate(chars.size * 3)
        return try {
            val encoder = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            try {
                val result = encoder.encode(CharBuffer.wrap(chars), encoded, true)
                if (!result.isUnderflow) result.throwException()
                val flushed = encoder.flush(encoded)
                if (!flushed.isUnderflow) flushed.throwException()
            } catch (_: Exception) { throw VaultException(VaultError.INVALID) }
            encoded.flip()
            demand(encoded.remaining() <= MAX_CODE_BYTES, VaultError.INVALID)
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } finally { encoded.array().fill(0) }
    }
    fun bucket(needed: Int, maximum:Int=MAX_RECORD): Int {
        demand(maximum in listOf(MAX_RECORD,MAX_DM_RECORD,MAX_MEDIA) && needed in 1..maximum, VaultError.INVALID)
        var size = 512
        while (size < needed) size *= 2
        return size
    }
    fun recordMaximum(kind: Int): Int = if (kind == 11 || kind == 12) MAX_DM_RECORD else MAX_RECORD
    /** Includes the length prefix, nonce and tag; never fall back to a larger phase-dependent bucket. */
    fun recordBoxBytes(kind: Int, rawBytes: Int): Int {
        val maximum=recordMaximum(kind)
        demand(rawBytes in 1..maximum - 44, VaultError.INVALID)
        if (kind == 14) {
            demand(rawBytes <= KILL_JOURNAL_BOX_BYTES - 44, VaultError.INVALID)
            return KILL_JOURNAL_BOX_BYTES
        }
        return bucket(rawBytes + 44,maximum)
    }
    /** HMAC-SHA256 (RFC 2104). Point 50: computed over pads this function owns and wipes, so no
     * SecretKeySpec/Mac copy of [key] (slot index key, PRKs, pepper) stays on the heap; the caller still wipes [key]. */
    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val block = 64
        val k = if (key.size > block) digest(key) else key.copyOf()
        val ipad = ByteArray(block); val opad = ByteArray(block)
        try {
            for (i in 0 until block) {
                val b = if (i < k.size) k[i].toInt() else 0
                ipad[i] = (b xor 0x36).toByte(); opad[i] = (b xor 0x5c).toByte()
            }
            val md = MessageDigest.getInstance("SHA-256")
            md.update(ipad); md.update(data); val inner = md.digest()
            try { md.update(opad); md.update(inner); return md.digest() } finally { inner.fill(0) }
        } finally { k.fill(0); ipad.fill(0); opad.fill(0) }
    }
    /** RFC 5869 extract+expand; only the required 32-byte output is exposed internally. */
    fun hkdf(input: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(salt, input)
        return try { hmac(prk, info + byteArrayOf(1)) } finally { prk.fill(0) }
    }
    fun digest(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)
    fun equal(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
    /** Every record's lookup token is written in hex - with String.format per byte (the
     * locale machinery each time) that was ~15 % of a received message's CPU on the emulator. The same lowercase digits. */
    fun hex(value: ByteArray): String {
        val out = CharArray(value.size * 2)
        for (i in value.indices) { val v = value[i].toInt() and 255; out[2 * i] = HEX[v ushr 4]; out[2 * i + 1] = HEX[v and 15] }
        return String(out)
    }
    private val HEX = "0123456789abcdef".toCharArray()
    private val ID = Regex("[0-9a-f]{64}")
    /** The account field of a history scope; compiled once (it was compiled again for every check). */
    internal val ACCOUNT = Regex("[A-Za-z0-9_-]{43}")
    fun id(value: String) { demand(value.matches(ID), VaultError.INVALID) }
    fun pack(block: Encoder.() -> Unit): ByteArray = Encoder().use { it.block();it.finish() }

    /** Point 50 (audit 2026-10-13): ByteArrayOutputStream grows by copying and drops the old array with every byte written
     * so far (a device secret, the duress pool secret, a whole plaintext row); this buffer grows itself and wipes it. */
    private class WipingBuffer:ByteArrayOutputStream(64) {
        private fun ensure(extra:Int) {
            val needed=count+extra
            if(needed<0)throw OutOfMemoryError()
            if(needed<=buf.size)return
            val grown=buf.copyOf(maxOf(buf.size*2,needed))
            buf.fill(0);buf=grown
        }
        @Synchronized override fun write(b:Int) { ensure(1);buf[count]=b.toByte();count++ }
        @Synchronized override fun write(b:ByteArray,off:Int,len:Int) {
            if(off<0 || len<0 || off>b.size-len)throw IndexOutOfBoundsException()
            ensure(len);System.arraycopy(b,off,buf,count,len);count+=len
        }
        override fun close() { buf.fill(0);reset() }
    }
    class Encoder:java.io.Closeable {
        private val out = WipingBuffer()
        private val data = DataOutputStream(out)
        fun int(n: Int) { data.writeInt(n) }
        fun long(n: Long) { data.writeLong(n) }
        fun bytes(b: ByteArray) { data.writeInt(b.size); data.write(b) }
        fun text(s: String) { val encoded=utf8(s);try { bytes(encoded) } finally { encoded.fill(0) } }
        fun finish(): ByteArray = out.toByteArray()
        override fun close() { out.close() }
    }
    class Decoder(bytes: ByteArray) {
        private val input = ByteBuffer.wrap(bytes)
        fun int(): Int { demand(input.remaining() >= 4); return input.int }
        fun long(): Long { demand(input.remaining() >= 8); return input.long }
        fun bytes(max: Int): ByteArray {
            val n = int(); demand(n in 0..max && n <= input.remaining())
            return ByteArray(n).also { input.get(it) }
        }
        fun text(max: Int): String {
            val bytes = bytes(max)
            return try {
                asciiText(bytes) ?: Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: Exception) { throw VaultException(VaultError.CORRUPT) }
            finally { bytes.fill(0) }
        }
        fun end() { demand(!input.hasRemaining()) }
    }
}

internal data class HistoryAccount(val server: String, val account: String) {
    init {
        VaultFormat.textBound(server,256)
        val uri=try { java.net.URI(server) } catch(_:Exception) { throw VaultException(VaultError.INVALID) }
        demand(uri.scheme=="https" && !uri.host.isNullOrEmpty() && uri.userInfo==null &&
            !server.any { it <= ' ' || it == '#' || it == '?' || it == '@' }, VaultError.INVALID)
        demand(account.matches(VaultFormat.ACCOUNT), VaultError.INVALID)
    }
    fun encoded() = VaultFormat.pack { text(server); text(account) }
}
