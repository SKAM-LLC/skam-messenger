package com.skammessenger.history

import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest

/** A pinned public context supplied by the native manifest, never by the JS bridge. */
internal class KillPoolContext(install: ByteArray, descriptor: ByteArray, val slot: Int, generation: ByteArray) {
    private val install = install.copyOf()
    private val descriptor = descriptor.copyOf()
    private val generation = generation.copyOf()
    init {
        demand(install.size == 32 && descriptor.size == 64 && generation.size == 32 &&
            slot in 0 until VaultFormat.SLOTS, VaultError.INVALID)
    }
    fun publicKey(): ByteArray = descriptor.copyOfRange(32, 64)
    fun binding(cell: Int): ByteArray {
        demand(cell in 0..1, VaultError.INVALID)
        return MessageDigest.getInstance("SHA-256").run {
            update("SKAM-kill-pool-cell-v1:".toByteArray(Charsets.US_ASCII))
            update(install); update(descriptor); update(slot.toByte()); update(generation)
            digest(byteArrayOf(cell.toByte()))
        }
    }
}

/** Owns one binary candidate; no bearer getter, data-class rendering or token text conversion. */
internal class KillPoolCandidate private constructor(private val fields: ByteArray, val revision: Long) : Closeable {
    private var closed = false
    private val serverLength get() = ((fields[0].toInt() and 255) shl 8) or (fields[1].toInt() and 255)
    private fun checkOpen() = demand(!closed, VaultError.STALE)
    internal fun writeTo(out: ByteBuffer) { checkOpen(); out.put(fields) }
    internal fun byteCount(): Int { checkOpen(); return fields.size }
    internal fun follows(active: KillPoolCandidate): Boolean {
        checkOpen(); active.checkOpen()
        if (revision != active.revision + 1 || fields.size != active.fields.size) return false
        // Exact server/account/lifecycle prefix, excluding revision/request/token.
        val prefix = 2 + serverLength + 32 + 16
        var scopeDiff = 0
        for (i in 0 until prefix) scopeDiff = scopeDiff or (fields[i].toInt() xor active.fields[i].toInt())
        var requestDiff = 0
        var tokenDiff = 0
        for (i in fields.size - 48 until fields.size - 32)
            requestDiff = requestDiff or (fields[i].toInt() xor active.fields[i].toInt())
        for (i in fields.size - 32 until fields.size)
            tokenDiff = tokenDiff or (fields[i].toInt() xor active.fields[i].toInt())
        return scopeDiff == 0 && requestDiff != 0 && tokenDiff != 0
    }
    override fun close() { fields.fill(0); closed = true }
    /** The redemption's parts - its server, account key (32) and token (32); copies. */
    internal fun origin(): String { checkOpen(); return String(fields, 2, serverLength, Charsets.US_ASCII) }
    internal fun accountKey(): ByteArray { checkOpen(); return fields.copyOfRange(2 + serverLength, 2 + serverLength + 32) }
    internal fun token(): ByteArray { checkOpen(); return fields.copyOfRange(fields.size - 32, fields.size) }

    companion object {
        /** Copies the borrowed journal token; closing the snapshot cannot erase the durable journal. */
        fun fromJournal(scope: HistoryAccount, lifecycle: String, revision: Long,
            requestId: String, token: ByteArray): KillPoolCandidate {
            KillTokenWire.validateScope(scope.server, scope.account, lifecycle)
            demand(scope.server.length <= 256 && revision in 1..1_000_000_000L && token.size == 32, VaultError.INVALID)
            val account = KillTokenWire.accountBytes(scope.account)
            var life: ByteArray? = null
            var request: ByteArray? = null
            var raw: ByteArray? = null
            try {
                life = KillTokenWire.identifierBytes(lifecycle)
                request = KillTokenWire.identifierBytes(requestId)
                raw = ByteArray(102 + scope.server.length)
                ByteBuffer.wrap(raw).putShort(scope.server.length.toShort()).put(scope.server.toByteArray(Charsets.US_ASCII))
                    .put(account).put(life).putInt(revision.toInt()).put(request).put(token)
                return take(raw).also { raw = null }
            } finally { account.fill(0); life?.fill(0); request?.fill(0); raw?.fill(0) }
        }
        /** Consumes and wipes the entire buffer on any failure. */
        internal fun take(raw: ByteArray): KillPoolCandidate {
            try {
                demand(raw.size in 111..358)
                val b = ByteBuffer.wrap(raw)
                val n = b.short.toInt() and 65535
                demand(n in 9..256 && raw.size == 102 + n)
                demand((2 until 2 + n).all { raw[it].toInt() in 0..127 })
                val origin = String(raw, 2, n, Charsets.US_ASCII)
                try { KillTokenWire.validateOrigin(origin) }
                catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
                b.position(2 + n + 32 + 16)
                val revision = b.int.toLong() and 0xffffffffL
                demand(revision in 1..1_000_000_000L)
                return KillPoolCandidate(raw, revision)
            } catch (e: Throwable) { raw.fill(0); throw e }
        }
    }
}

/** Owns both candidates, including on rejected construction. Never accepts a partially valid pair. */
internal class KillPoolPair private constructor(private val active: KillPoolCandidate?,
    private val pending: KillPoolCandidate?) : Closeable {
    private var closed = false
    internal fun candidate(cell: Int): KillPoolCandidate? {
        demand(!closed, VaultError.STALE); demand(cell in 0..1, VaultError.INVALID)
        return if (cell == 0) active else pending
    }
    override fun close() { active?.close(); pending?.close(); closed = true }
    companion object {
        fun take(active: KillPoolCandidate?, pending: KillPoolCandidate?): KillPoolPair {
            try {
                active?.byteCount(); pending?.byteCount()
                demand(pending == null || (if (active == null) pending.revision == 1L else pending.follows(active)), VaultError.CONFLICT)
                return KillPoolPair(active, pending)
            } catch (e: Throwable) { active?.close(); pending?.close(); throw e }
        }
    }
}

/** Layout only. Authentication is provided by libsodium before decode, not by the context digest. */
internal object KillTokenPoolCodec {
    const val PLAIN_BYTES = 464
    const val CELL_BYTES = 512
    const val ENTRY_BYTES = 1024
    private const val PREFIX_BYTES = 34

    /** [erase] - this account is hidden, the duress code erases it. The layout byte says so
     * (1 kept, 2 erased); it is inside the sealed box, so only the duress header's pool key reads it. */
    fun encode(context: KillPoolContext, cell: Int, candidate: KillPoolCandidate?, random: (Int) -> ByteArray): ByteArray =
        encode(context, cell, candidate, false, random)
    fun encode(context: KillPoolContext, cell: Int, candidate: KillPoolCandidate?, erase: Boolean, random: (Int) -> ByteArray): ByteArray {
        val binding = context.binding(cell)
        val out = random(PLAIN_BYTES)
        try {
            demand(out.size == PLAIN_BYTES, VaultError.INVALID)
            val payloadLength = PREFIX_BYTES + (candidate?.byteCount() ?: 0)
            ByteBuffer.wrap(out).apply {
                putShort(payloadLength.toShort()); put(if (erase) 2.toByte() else 1.toByte()); put(if (candidate == null) 0.toByte() else 1.toByte())
                put(binding); candidate?.writeTo(this)
            }
            return out
        } catch (e: Throwable) { out.fill(0); throw e }
        finally { binding.fill(0) }
    }

    /** Whether an opened (authenticated) cell asks the duress code to erase its account. */
    fun erases(plain: ByteArray): Boolean { demand(plain.size == PLAIN_BYTES); return plain[2].toInt() == 2 }
    /** Caller still owns/wipes the opened cell. Returned candidate owns an independent copy. */
    fun decode(context: KillPoolContext, cell: Int, plain: ByteArray): KillPoolCandidate? {
        demand(plain.size == PLAIN_BYTES)
        val b = ByteBuffer.wrap(plain)
        val n = b.short.toInt() and 65535
        demand(n in PREFIX_BYTES..392)
        demand(b.get().toInt() in 1..2)
        val kind = b.get().toInt(); demand(kind in 0..1)
        val binding = ByteArray(32); b.get(binding)
        val expected = context.binding(cell)
        try { demand(VaultFormat.equal(binding, expected), VaultError.WRONG_SCOPE) }
        finally { binding.fill(0); expected.fill(0) }
        if (kind == 0) { demand(n == PREFIX_BYTES); return null }
        demand(n in (PREFIX_BYTES + 111)..392)
        return KillPoolCandidate.take(plain.copyOfRange(2 + PREFIX_BYTES, 2 + n))
    }
}
