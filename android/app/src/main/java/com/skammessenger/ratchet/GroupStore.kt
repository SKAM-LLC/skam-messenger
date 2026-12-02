package com.skammessenger.ratchet

/**
 * Durable home for Megolm state of one slot (one account on one server). Same rule as
 * [RatchetStore]: everything written inside one [transaction] lands together or not at
 * all. Tests use [MemoryGroupStore]; the phase-0 vault implements [VaultStore], whose
 * single transaction serves BOTH engines (see [VaultTx]).
 *
 * Indices and epochs are Long: Megolm indices are unsigned 32-bit (0..[RatchetNative.U32_MAX])
 * and device epochs / roster revisions are JavaScript-safe integers per the wire format.
 */
internal interface GroupStore {
    fun <T> transaction(block: GroupTx.() -> T): T
}

/** A sender device as the registry pins it: account key, device id, device epoch. */
internal data class SenderDevice(val account: String, val device: String, val epoch: Long)

internal interface GroupTx {
    /** Our sessions for the group, newest first: at most one is live, the rest are retired grants. */
    fun outboundSessions(group: Long): List<OutboundGroupSession>
    fun putOutbound(group: Long, session: OutboundGroupSession)
    fun deleteOutbound(group: Long, sessionId: String)
    fun inbound(group: Long, sender: SenderDevice, sessionId: String): InboundGroupSession?
    fun putInbound(group: Long, sender: SenderDevice, sessionId: String, session: InboundGroupSession)
    fun deleteInbound(group: Long, sender: SenderDevice, sessionId: String)
    fun journal(group: Long, sender: SenderDevice, sessionId: String, index: Long): JournalEntry?
    fun putJournal(group: Long, sender: SenderDevice, sessionId: String, index: Long, entry: JournalEntry)
    // Named apart from RatchetTx.outbox so one object can implement both interfaces.
    fun groupOutbox(envelopeId: String): GroupOutboxRecord?
    fun putGroupOutbox(envelopeId: String, record: GroupOutboxRecord)
}

/**
 * The slot's single transaction: Olm state ([RatchetTx]), Megolm state ([GroupTx]) and the
 * durable receipt that an ACK may later be retried from. The vault binds this to ONE physical
 * SQLite transaction; nested or independently opened transactions do not satisfy the contract.
 */
internal interface VaultTx : EnrollmentStateTx, GroupTx {
    fun receipt(id: String): DurableReceipt?
    fun putReceipt(id: String, receipt: DurableReceipt)
}

internal interface VaultStore {
    fun <T> transaction(block: VaultTx.() -> T): T
}

/** Scoped views so the engines' short forms run inside the vault's own transaction. */
internal fun VaultStore.ratchetView(): RatchetStore = object : RatchetStore {
    override fun <T> transaction(block: RatchetTx.() -> T): T = this@ratchetView.transaction { block() }
}
internal fun VaultStore.groupView(): GroupStore = object : GroupStore {
    override fun <T> transaction(block: GroupTx.() -> T): T = this@groupView.transaction { block() }
}

/** What the receiver committed about one envelope; the only thing an ACK retry is built from. */
internal class DurableReceipt(val digestHex: String, val kind: String, val at: Long)

/**
 * Our own sending session for one group.
 *  - [expiresAt] = createdAt + maxAge: immutable; the session is never reused at or after it.
 *  - [grantDeadline] = expiresAt + grant retention: immutable; [shareAtCreation] (the index-0
 *    SessionKey every entitled device receives) is unavailable at or after it and the record is
 *    deleted by the next cleanup. Nothing renews either deadline: not retirement, not retries,
 *    not restoration. The grant is emptied earlier by the engine once the fan-out is committed
 *    (retries use the exact Olm bytes in the DM outbox).
 *  - [lastObservedAt] / [bootToken] / [createdElapsed]: clock-rollback detection; a wall clock
 *    that moved backwards since the last use, or a monotonic age past maxAge, invalidates.
 *  - a retired session ([retiredAt] set) has an empty [pickle]: nothing can resume sending under it.
 */
internal data class OutboundGroupSession(
    val sessionId: String, val pickle: ByteArray, val rosterRevision: Long,
    val createdAt: Long, val expiresAt: Long, val grantDeadline: Long, val lastObservedAt: Long,
    val bootToken: String, val createdElapsed: Long,
    val messages: Long, val shareAtCreation: ByteArray, val retiredAt: Long? = null,
)

/**
 * A peer device's session as we hold it. [floor] = first index still decryptable. A session
 * whose every index is accounted for stays as a RETIRED tombstone (empty pickle, floor past
 * 2^32-1) so no later grant, whatever its first index, can recreate it.
 */
internal class InboundGroupSession(
    val pickle: ByteArray, val rosterRevision: Long, val floor: Long, val provenance: String, val receivedAt: Long,
) {
    val retired get() = provenance == RETIRED
    companion object { const val DIRECT = "direct"; const val RETIRED = "retired" }
}

/**
 * Replay journal row for (group, sender device, session, index). [digestHex] is the SHA-256
 * of the exact signed envelope so a retry (same digest) and an equivocation (different
 * ciphertext at the same index) are told apart; an EXPIRED row is a tombstone written by the
 * authenticated expiry policy so the floor can pass a gap that will never be filled.
 */
internal class JournalEntry(val kind: String, val digestHex: String?, val at: Long) {
    companion object { const val STORED = "stored"; const val EXPIRED = "expired" }
}

internal class GroupOutboxRecord(val group: Long, val sessionId: String, val index: Long, val ciphertext: ByteArray, val createdAt: Long)

/** Staged-write maps shared by the in-memory stores: a block that throws leaves nothing behind. */
internal class GroupStaging {
    val outbound = HashMap<String, OutboundGroupSession>()   // key: group|sessionId
    val inbound = HashMap<String, InboundGroupSession>()
    val journal = HashMap<String, JournalEntry>()
    val outbox = HashMap<String, GroupOutboxRecord>()

    fun key(group: Long, s: SenderDevice, sessionId: String) = "$group|${s.account}|${s.device}|${s.epoch}|$sessionId"

    /** A GroupTx over this base with its own staging; [commit] applies the staging. */
    inner class Tx : GroupTx {
        val stagedOutbound = HashMap<String, OutboundGroupSession?>()
        val stagedInbound = HashMap<String, InboundGroupSession?>()
        val stagedJournal = HashMap<String, JournalEntry>()
        val stagedOutbox = HashMap<String, GroupOutboxRecord>()

        override fun outboundSessions(group: Long): List<OutboundGroupSession> {
            val prefix = "$group|"
            val merged = HashMap<String, OutboundGroupSession?>()
            outbound.forEach { (k, v) -> if (k.startsWith(prefix)) merged[k] = v }
            stagedOutbound.forEach { (k, v) -> if (k.startsWith(prefix)) merged[k] = v }
            return merged.values.filterNotNull().sortedByDescending { it.createdAt }
        }
        override fun putOutbound(group: Long, session: OutboundGroupSession) { stagedOutbound["$group|${session.sessionId}"] = session }
        override fun deleteOutbound(group: Long, sessionId: String) { stagedOutbound["$group|$sessionId"] = null }
        override fun inbound(group: Long, sender: SenderDevice, sessionId: String): InboundGroupSession? {
            val k = key(group, sender, sessionId)
            return if (stagedInbound.containsKey(k)) stagedInbound[k] else inbound[k]
        }
        override fun putInbound(group: Long, sender: SenderDevice, sessionId: String, session: InboundGroupSession) { stagedInbound[key(group, sender, sessionId)] = session }
        override fun deleteInbound(group: Long, sender: SenderDevice, sessionId: String) { stagedInbound[key(group, sender, sessionId)] = null }
        override fun journal(group: Long, sender: SenderDevice, sessionId: String, index: Long) =
            (key(group, sender, sessionId) + "|" + index).let { stagedJournal[it] ?: journal[it] }
        override fun putJournal(group: Long, sender: SenderDevice, sessionId: String, index: Long, entry: JournalEntry) {
            stagedJournal[key(group, sender, sessionId) + "|" + index] = entry
        }
        override fun groupOutbox(envelopeId: String) = stagedOutbox[envelopeId] ?: outbox[envelopeId]
        override fun putGroupOutbox(envelopeId: String, record: GroupOutboxRecord) { stagedOutbox[envelopeId] = record }

        fun commit() {
            stagedOutbound.forEach { (k, v) -> if (v == null) outbound.remove(k) else outbound[k] = v }
            stagedInbound.forEach { (k, v) -> if (v == null) inbound.remove(k) else inbound[k] = v }
            journal.putAll(stagedJournal); outbox.putAll(stagedOutbox)
        }
    }
}

/**
 * In-memory vault for tests: ONE transaction over Olm state, Megolm state and receipts, so the
 * integrated receive (consume one-time key, accept group key, write receipt) can be shown to
 * commit or vanish as a whole. The real vault keeps the same shape over one SQLite transaction.
 */
internal class MemoryVaultStore : VaultStore {
    private val ratchet = RatchetStaging()
    private val group = GroupStaging()
    private val receipts = HashMap<String, DurableReceipt>()
    private val enrollment = EnrollmentStaging()
    private val lock = Any()
    /** Test hook: the next transaction runs its block, then fails instead of committing. */
    @Volatile var failNextCommit = false
    var commits = 0; private set

    override fun <T> transaction(block: VaultTx.() -> T): T = synchronized(lock) {
        val rtx = ratchet.Tx()
        val gtx = group.Tx()
        val etx = enrollment.Tx()
        val staged = HashMap<String, DurableReceipt>()
        val tx = object : VaultTx, RatchetTx by rtx, GroupTx by gtx, EnrollmentTx by etx {
            override fun receipt(id: String) = staged[id] ?: receipts[id]
            override fun putReceipt(id: String, receipt: DurableReceipt) { staged[id] = receipt }
        }
        val result = tx.block()
        if (failNextCommit) { failNextCommit = false; throw IllegalStateException("simulated commit failure") }
        rtx.commit(); gtx.commit(); etx.commit(); receipts.putAll(staged)
        commits++
        result
    }
}

/** In-memory group store for tests. */
internal class MemoryGroupStore : GroupStore {
    private val base = GroupStaging()
    private val lock = Any()
    /** Test hook: the next transaction runs its block, then fails instead of committing. */
    @Volatile var failNextCommit = false
    var commits = 0; private set

    override fun <T> transaction(block: GroupTx.() -> T): T = synchronized(lock) {
        val tx = base.Tx()
        val result = tx.block()
        if (failNextCommit) { failNextCommit = false; throw IllegalStateException("simulated commit failure") }
        tx.commit()
        commits++
        result
    }
}
