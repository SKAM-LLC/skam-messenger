package com.skammessenger.ratchet

/**
 * Durable home for Olm state. Everything written inside one [transaction] becomes
 * visible together or not at all: the engine relies on this to commit the advanced
 * session pickle and the exact outgoing ciphertext before anything is sent.
 *
 * The phase-0 vault binds this to NativeHistoryStore (record kinds 11-13, see
 * docs/security/RATCHET-ADAPTER-2026-10-01.md) through [VaultTx], one transaction that
 * also carries Megolm state and receipts; tests use [MemoryRatchetStore] / [MemoryVaultStore].
 */
internal interface RatchetStore {
    fun <T> transaction(block: RatchetTx.() -> T): T
}

internal interface RatchetTx {
    fun account(): ByteArray?
    fun putAccount(pickle: ByteArray)
    fun session(peer: String, device: String, sessionId: String): ByteArray?
    /** Newest first by last use. */
    fun sessions(peer: String, device: String): List<StoredSession>
    fun putSession(peer: String, device: String, sessionId: String, pickle: ByteArray, lastUsed: Long)
    fun deleteSession(peer: String, device: String, sessionId: String)
    fun outbox(envelopeId: String): OutboxRecord?
    fun putOutbox(envelopeId: String, record: OutboxRecord)
}

internal class StoredSession(val sessionId: String, val pickle: ByteArray, val lastUsed: Long)
internal class OutboxRecord(val peer: String, val device: String, val sessionId: String, val type: Int, val ciphertext: ByteArray, val createdAt: Long)

/** Staged-write maps for the in-memory Olm stores: a block that throws leaves nothing behind. */
internal class RatchetStaging {
    var account: ByteArray? = null
    val sessions = HashMap<String, StoredSession>()      // key: peer|device|sessionId
    val outbox = HashMap<String, OutboxRecord>()

    private fun key(peer: String, device: String, sessionId: String) = "$peer|$device|$sessionId"

    /** A RatchetTx over this base with its own staging; [commit] applies the staging. */
    inner class Tx : RatchetTx {
        private var stagedAccount: ByteArray? = null
        private var accountStaged = false
        private val stagedSessions = HashMap<String, StoredSession?>()
        private val stagedOutbox = HashMap<String, OutboxRecord>()

        override fun account() = if (accountStaged) stagedAccount else account
        override fun putAccount(pickle: ByteArray) { stagedAccount = pickle.copyOf(); accountStaged = true }
        override fun session(peer: String, device: String, sessionId: String): ByteArray? {
            val k = key(peer, device, sessionId)
            return (if (stagedSessions.containsKey(k)) stagedSessions[k] else sessions[k])?.pickle?.copyOf()
        }
        override fun sessions(peer: String, device: String): List<StoredSession> {
            val prefix = "$peer|$device|"
            val merged = HashMap<String, StoredSession?>()
            sessions.forEach { (k, v) -> if (k.startsWith(prefix)) merged[k] = v }
            stagedSessions.forEach { (k, v) -> if (k.startsWith(prefix)) merged[k] = v }
            return merged.values.filterNotNull().sortedByDescending { it.lastUsed }.map { StoredSession(it.sessionId, it.pickle.copyOf(), it.lastUsed) }
        }
        override fun putSession(peer: String, device: String, sessionId: String, pickle: ByteArray, lastUsed: Long) {
            stagedSessions[key(peer, device, sessionId)] = StoredSession(sessionId, pickle.copyOf(), lastUsed)
        }
        override fun deleteSession(peer: String, device: String, sessionId: String) { stagedSessions[key(peer, device, sessionId)] = null }
        override fun outbox(envelopeId: String) = stagedOutbox[envelopeId] ?: outbox[envelopeId]
        override fun putOutbox(envelopeId: String, record: OutboxRecord) { stagedOutbox[envelopeId] = record }

        fun commit() {
            if (accountStaged) account = stagedAccount
            stagedSessions.forEach { (k, v) -> if (v == null) sessions.remove(k) else sessions[k] = v }
            outbox.putAll(stagedOutbox)
        }
    }
}

/** In-memory Olm store for tests. */
internal class MemoryRatchetStore : RatchetStore {
    private val base = RatchetStaging()
    private val lock = Any()
    /** Test hook: the next transaction runs its block, then fails instead of committing. */
    @Volatile var failNextCommit = false
    var commits = 0; private set

    override fun <T> transaction(block: RatchetTx.() -> T): T = synchronized(lock) {
        val tx = base.Tx()
        val result = tx.block()
        if (failNextCommit) { failNextCommit = false; throw IllegalStateException("simulated commit failure") }
        tx.commit()
        commits++
        result
    }
}
