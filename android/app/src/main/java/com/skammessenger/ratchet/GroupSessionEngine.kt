package com.skammessenger.ratchet

/**
 * Megolm session orchestration for one local device in one slot. Pure state logic on
 * top of the stateless adapter; persistence is whatever [GroupStore] the caller gives.
 *
 * Contract (docs/security/RATCHET-ADAPTER-2026-10-01.md 2.1, GROUP-MEGOLM-INTEGRATION-REVIEW
 * including the 134061c findings):
 *  - one live outbound session per (this device, group, accepted roster revision). It is
 *    never reused at or after its immutable [OutboundGroupSession.expiresAt]
 *    (createdAt + [RotationPolicy.maxAgeMs]), after [RotationPolicy.maxMessages]
 *    encryptions, on any roster change, on a forced rotation, when the wall clock is seen
 *    to move backwards since the session's last use, when the monotonic clock says it is
 *    older than maxAge or ran backwards, or when it was created under another boot/process
 *    token so its age cannot be established ([BootClock]). A roster revision lower than the
 *    live session's is refused on EVERY rotation path before anything is written;
 *  - the index-0 grant (raw SessionKey) is readable only until the earlier of
 *    [grantDelivered] (fan-out committed: retries use the exact Olm bytes in the DM outbox,
 *    so that call belongs in the same transaction) and the immutable
 *    [OutboundGroupSession.grantDeadline]; every retrieval checks the deadline and cleanup
 *    runs on every outbound path. Nothing renews a deadline. The record is erased by the
 *    next cleanup after the deadline, not by the deadline itself;
 *  - the advanced outbound pickle and the exact ciphertext commit in ONE transaction
 *    before sending; a retry with the same envelope id returns the same bytes and does
 *    not consume an index;
 *  - a key share is accepted only when the session id and first index the LIBRARY derives
 *    from the key match what the sender claimed. The same session may be granted again with
 *    different key bytes (the SessionKey carries the current ratchet): a grant whose ratchet
 *    CONNECTS to what we hold is a repeat and changes nothing - never the floor, never a gap;
 *    an unconnected ratchet under the same session id is a conflict; a grant for a session
 *    whose first index is already in the journal would recreate a retired floor and is refused;
 *  - every decrypt is admitted through the replay journal keyed by
 *    (group, sender device, session, index): same digest = retry, different digest =
 *    equivocation; the journal row is written only after the library decrypted the frame
 *    and its index equals the signed external index, so an untrusted index never poisons it;
 *  - the floor ([InboundGroupSession.floor]) only moves to the end of the CONTIGUOUS
 *    journal prefix - stored rows or expiry tombstones written by the caller's
 *    authenticated expiry policy. Packets below the floor are answered by the journal.
 *    When every index up to 2^32-1 is accounted for, the session is retired, not wrapped: its
 *    keys are replaced by a tombstone that refuses every later grant for that session.
 *
 * Indices, floors and epochs are Long (unsigned 32-bit indices, JavaScript-safe epochs).
 * Every operation exists in two forms: `xIn(tx, ...)` participates in a transaction the
 * caller already holds (the vault's [VaultTx] carries Olm state, this state, history and
 * the receipt; ACK after commit); the short form opens its own transaction. Authentication
 * of the sender device, roster membership, destination and envelope signature happens
 * before anything reaches this class. A `replayed` result is admission evidence only: an
 * ACK retry comes from the caller's durable receipt, never from the journal.
 */
internal class GroupSessionEngine(
    private val store: GroupStore,
    private val pickleKey: ByteArray,
    private val now: () -> Long = System::currentTimeMillis,
    private val policy: RotationPolicy = RotationPolicy(),
    /** Monotonic milliseconds, comparable only under the same [bootToken] (see [BootClock]); shared process-wide by default. */
    private val elapsed: () -> Long = BootClock::elapsed,
    private val bootToken: String = BootClock.token,
) {
    init { require(pickleKey.size == 32) { "pickle key must be 32 bytes" } }

    class RotationPolicy(
        val maxMessages: Long = 100,
        val maxAgeMs: Long = 7L * 24 * 60 * 60 * 1000,
        /** How long after a session's expiry its grant may still serve late devices: the server queue life. */
        val grantRetentionMs: Long = 7L * 24 * 60 * 60 * 1000,
    )

    /** What every entitled device must receive (inside a DM v2 Olm envelope) to read the session. */
    class KeyShare(val sessionId: String, val key: ByteArray, val fromIndex: Long, val rosterRevision: Long, val deadline: Long)
    /** [share] is non-null when this send opened a new session: distribute it before or with the message. */
    class Outgoing(val envelopeId: String, val sessionId: String, val index: Long, val ciphertext: ByteArray, val replayed: Boolean, val share: KeyShare?)
    /** [plaintext] is null for a replay (same digest already admitted): nothing to store, nothing to show twice. */
    class Incoming(val plaintext: ByteArray?, val index: Long, val replayed: Boolean)

    companion object {
        const val U32_MAX = RatchetNative.U32_MAX
        /** Returned by [advanceFloor] when the session was retired because every index is accounted for. */
        const val TERMINAL = U32_MAX + 1
        /** Floor advances are bounded per call so one transaction never walks an unbounded journal. */
        const val MAX_FLOOR_STEP = 4096
        private const val UNCONNECTED = 0
    }

    // ---- short forms ----

    fun currentShare(group: Long, rosterRevision: Long): KeyShare = store.transaction { currentShareIn(this, group, rosterRevision) }
    fun rotate(group: Long, rosterRevision: Long): KeyShare = store.transaction { rotateIn(this, group, rosterRevision) }
    fun shareFor(group: Long, sessionId: String): KeyShare? = store.transaction { shareForIn(this, group, sessionId) }
    fun grantDelivered(group: Long, sessionId: String) = store.transaction { grantDeliveredIn(this, group, sessionId) }
    fun encrypt(group: Long, rosterRevision: Long, envelopeId: String, plaintext: ByteArray): Outgoing =
        store.transaction { encryptIn(this, group, rosterRevision, envelopeId, plaintext) }
    fun acceptKeyShare(group: Long, sender: SenderDevice, rosterRevision: Long, claimedSessionId: String, key: ByteArray, claimedFromIndex: Long): Boolean =
        store.transaction { acceptKeyShareIn(this, group, sender, rosterRevision, claimedSessionId, key, claimedFromIndex) }
    fun decrypt(group: Long, sender: SenderDevice, sessionId: String, claimedIndex: Long, envelopeDigestHex: String, ciphertext: ByteArray): Incoming =
        store.transaction { decryptIn(this, group, sender, sessionId, claimedIndex, envelopeDigestHex, ciphertext) }
    fun markExpired(group: Long, sender: SenderDevice, sessionId: String, index: Long) = store.transaction { markExpiredIn(this, group, sender, sessionId, index) }
    fun advanceFloor(group: Long, sender: SenderDevice, sessionId: String): Long = store.transaction { advanceFloorIn(this, group, sender, sessionId) }
    /** Current floor, or null when the session is unknown or retired. */
    fun floor(group: Long, sender: SenderDevice, sessionId: String): Long? = store.transaction { inbound(group, sender, sessionId)?.takeUnless { it.retired }?.floor }

    // ---- sending ----

    /** The grant for the live outbound session of [group] under [rosterRevision], rotating if policy says so. */
    fun currentShareIn(tx: GroupTx, group: Long, rosterRevision: Long): KeyShare = ensureOutbound(tx, group, rosterRevision).first.share()

    /** Forces a fresh session (device revoked or replaced, suspected compromise). Never lowers the accepted roster. */
    fun rotateIn(tx: GroupTx, group: Long, rosterRevision: Long): KeyShare {
        val live = liveSession(tx, group)
        if (live != null && rosterRevision < live.rosterRevision) throw RatchetException("roster_rollback")
        return openOutbound(tx, group, rosterRevision).share()
    }

    /** Grant for a late entitled device: live or retired, still unconsumed and before its deadline; null otherwise. */
    fun shareForIn(tx: GroupTx, group: Long, sessionId: String): KeyShare? {
        val at = now()
        sweep(tx, group, at)
        return tx.outboundSessions(group).firstOrNull { it.sessionId == sessionId && it.shareAtCreation.isNotEmpty() && at < it.grantDeadline }?.share()
    }

    /**
     * The fan-out for [sessionId] is committed in this same transaction: every entitled device's
     * share envelope sits in the DM outbox as exact encrypted bytes, so the raw key is dropped now.
     * A device that turns up later gets the next rotation, never a resurrected early key.
     */
    fun grantDeliveredIn(tx: GroupTx, group: Long, sessionId: String) {
        val s = tx.outboundSessions(group).firstOrNull { it.sessionId == sessionId } ?: return
        if (s.shareAtCreation.isEmpty()) return
        if (s.retiredAt != null) tx.deleteOutbound(group, sessionId)
        else tx.putOutbound(group, s.copy(shareAtCreation = ByteArray(0)))
    }

    fun encryptIn(tx: GroupTx, group: Long, rosterRevision: Long, envelopeId: String, plaintext: ByteArray): Outgoing {
        tx.groupOutbox(envelopeId)?.let { prior ->
            require(prior.group == group) { "envelope id reused for another group" }
            return Outgoing(envelopeId, prior.sessionId, prior.index, prior.ciphertext, replayed = true, share = null)
        }
        val (session, fresh) = ensureOutbound(tx, group, rosterRevision)
        val f = RatchetNative.frames(RatchetNative.groupEncrypt(session.pickle, pickleKey, plaintext))
        val index = RatchetNative.u32(f[1])
        if (index != session.messages) throw RatchetException("index_mismatch")
        val at = now()
        tx.putOutbound(group, session.copy(pickle = f[0], messages = index + 1, lastObservedAt = at))
        tx.putGroupOutbox(envelopeId, GroupOutboxRecord(group, session.sessionId, index, f[2], at))
        return Outgoing(envelopeId, session.sessionId, index, f[2], replayed = false, share = if (fresh) session.share() else null)
    }

    private fun OutboundGroupSession.share(): KeyShare {
        if (shareAtCreation.isEmpty()) throw RatchetException("grant_consumed")
        if (now() >= grantDeadline) throw RatchetException("grant_expired")
        return KeyShare(sessionId, shareAtCreation, 0, rosterRevision, grantDeadline)
    }

    private fun liveSession(tx: GroupTx, group: Long) = tx.outboundSessions(group).firstOrNull { it.retiredAt == null }

    /**
     * Age policy: immutable wall-clock deadline, no observed rollback, and the monotonic clock.
     * A session from another boot/process token has an age that cannot be established: rotate.
     * A negative monotonic difference is invalid: rotate.
     */
    private fun fresh(s: OutboundGroupSession, at: Long): Boolean {
        if (at < s.createdAt || at < s.lastObservedAt || at >= s.expiresAt) return false
        if (s.bootToken != bootToken) return false
        val age = elapsed() - s.createdElapsed
        return age >= 0 && age < policy.maxAgeMs
    }

    /** Returns the usable live session (touched) and whether this call opened it. */
    private fun ensureOutbound(tx: GroupTx, group: Long, rosterRevision: Long): Pair<OutboundGroupSession, Boolean> {
        val live = liveSession(tx, group)
        if (live != null && rosterRevision < live.rosterRevision) throw RatchetException("roster_rollback")
        val at = now()
        if (live != null && live.rosterRevision == rosterRevision && live.messages < policy.maxMessages && fresh(live, at)) {
            val touched = live.copy(lastObservedAt = at)
            tx.putOutbound(group, touched)
            return touched to false
        }
        return openOutbound(tx, group, rosterRevision) to true
    }

    private fun retire(tx: GroupTx, group: Long, s: OutboundGroupSession, at: Long) {
        // The ratchet goes now; the grant stays only while unconsumed and before its deadline.
        if (s.shareAtCreation.isEmpty() || at >= s.grantDeadline) tx.deleteOutbound(group, s.sessionId)
        else tx.putOutbound(group, s.copy(pickle = ByteArray(0), retiredAt = at))
    }

    /** Cleanup on every outbound path: expired live sessions retire, finished grants are erased. */
    private fun sweep(tx: GroupTx, group: Long, at: Long) {
        for (s in tx.outboundSessions(group)) {
            if (s.retiredAt == null) { if (at >= s.expiresAt || at < s.lastObservedAt) retire(tx, group, s, at) }
            else if (s.shareAtCreation.isEmpty() || at >= s.grantDeadline) tx.deleteOutbound(group, s.sessionId)
        }
    }

    private fun openOutbound(tx: GroupTx, group: Long, rosterRevision: Long): OutboundGroupSession {
        val at = now()
        for (old in tx.outboundSessions(group)) {
            if (old.retiredAt == null) retire(tx, group, old, at)
            else if (old.shareAtCreation.isEmpty() || at >= old.grantDeadline) tx.deleteOutbound(group, old.sessionId)
        }
        val pickle = RatchetNative.groupOutboundNew(pickleKey)
        // Point 50 (2026-10-12): the packed info carries the session key; its frames are copies (info[2] is kept as the
        // session's shareAtCreation), the packed buffer itself is wiped.
        val infoRaw = RatchetNative.groupOutboundInfo(pickle, pickleKey)
        val info = try { RatchetNative.frames(infoRaw) } finally { infoRaw.fill(0) }
        check(RatchetNative.u32(info[1]) == 0L) { "fresh session must start at index 0" }
        val session = OutboundGroupSession(
            sessionId = String(info[0], Charsets.UTF_8), pickle = pickle, rosterRevision = rosterRevision,
            createdAt = at, expiresAt = at + policy.maxAgeMs, grantDeadline = at + policy.maxAgeMs + policy.grantRetentionMs,
            lastObservedAt = at, bootToken = bootToken, createdElapsed = elapsed(), messages = 0, shareAtCreation = info[2],
        )
        tx.putOutbound(group, session)
        return session
    }

    // ---- receiving ----

    /**
     * Accepts a direct key share from an authenticated [sender] that the caller has already
     * checked against the accepted roster [rosterRevision] and the destination snapshot.
     * Returns false when the session was already held (repeat grant, state untouched).
     */
    fun acceptKeyShareIn(tx: GroupTx, group: Long, sender: SenderDevice, rosterRevision: Long, claimedSessionId: String, key: ByteArray, claimedFromIndex: Long): Boolean {
        require(claimedFromIndex in 0..U32_MAX) { "claimed first index" }
        val candidate = RatchetNative.groupInboundNew(key, pickleKey)
        val info = RatchetNative.frames(RatchetNative.groupInboundInfo(candidate, pickleKey))
        if (String(info[0], Charsets.UTF_8) != claimedSessionId) throw RatchetException("session_mismatch")
        val first = RatchetNative.u32(info[1])
        if (first != claimedFromIndex) throw RatchetException("index_mismatch")
        val existing = tx.inbound(group, sender, claimedSessionId)
        if (existing != null) {
            // A retired session keeps its tombstone: no grant, whatever its first index, brings it back.
            if (existing.retired) throw RatchetException("session_retired")
            if (existing.rosterRevision != rosterRevision) throw RatchetException("roster_mismatch")
            val ordering = RatchetNative.groupInboundCompare(existing.pickle, candidate, pickleKey)[0].toInt()
            if (ordering == UNCONNECTED) throw RatchetException("session_conflict")
            return false
        }
        // A journal row at the first index means this session was already accounted for from
        // there: a stale or replayed grant must not recreate a floor the journal has retired.
        if (tx.journal(group, sender, claimedSessionId, first) != null) throw RatchetException("session_retired")
        tx.putInbound(group, sender, claimedSessionId, InboundGroupSession(candidate, rosterRevision, first, InboundGroupSession.DIRECT, now()))
        return true
    }

    /**
     * Decrypts one authenticated group envelope. [envelopeDigestHex] is the SHA-256 of the
     * exact signed envelope bytes; [claimedIndex] is the signed external index.
     */
    fun decryptIn(tx: GroupTx, group: Long, sender: SenderDevice, sessionId: String, claimedIndex: Long, envelopeDigestHex: String, ciphertext: ByteArray): Incoming {
        require(claimedIndex in 0..U32_MAX && envelopeDigestHex.length == 64) { "claimed index / digest" }
        val session = tx.inbound(group, sender, sessionId) ?: throw RatchetException("no_session")
        tx.journal(group, sender, sessionId, claimedIndex)?.let { row ->
            if (row.kind == JournalEntry.EXPIRED) throw RatchetException("expired")
            if (row.digestHex == envelopeDigestHex) return Incoming(null, claimedIndex, replayed = true)
            throw RatchetException("equivocation")
        }
        if (session.retired) throw RatchetException("session_retired")
        if (claimedIndex < session.floor) throw RatchetException("below_floor")
        val raw = RatchetNative.groupDecrypt(session.pickle, pickleKey, ciphertext)
        val f = try { RatchetNative.frames(raw) } finally { raw.fill(0) } // Point 50: the packed plaintext copy is wiped.
        if (RatchetNative.u32(f[2]) != claimedIndex) { f[1].fill(0); throw RatchetException("index_mismatch") }
        // Point 50 (audit 2026-10-13): a plaintext whose state cannot be saved never reaches the caller: wiped.
        try {
            tx.putJournal(group, sender, sessionId, claimedIndex, JournalEntry(JournalEntry.STORED, envelopeDigestHex, now()))
            tx.putInbound(group, sender, sessionId, InboundGroupSession(f[0], session.rosterRevision, session.floor, session.provenance, session.receivedAt))
        } catch (e: Throwable) { f[1].fill(0); throw e }
        return Incoming(f[1], claimedIndex, replayed = false)
    }

    /**
     * Tombstone for an index the authenticated expiry policy has given up on (seven-day
     * deadline passed on the server). Never overrides a stored row.
     */
    fun markExpiredIn(tx: GroupTx, group: Long, sender: SenderDevice, sessionId: String, index: Long) {
        require(index in 0..U32_MAX) { "index" }
        if (tx.journal(group, sender, sessionId, index) == null) tx.putJournal(group, sender, sessionId, index, JournalEntry(JournalEntry.EXPIRED, null, now()))
    }

    /**
     * Moves the floor to the end of the contiguous journal prefix and drops the keys below it.
     * Call after the history rows for those indices are durable. Returns the new floor, or
     * [TERMINAL] when every index up to 2^32-1 is accounted for and the session was retired.
     */
    fun advanceFloorIn(tx: GroupTx, group: Long, sender: SenderDevice, sessionId: String): Long {
        val session = tx.inbound(group, sender, sessionId) ?: throw RatchetException("no_session")
        var floor = session.floor
        var steps = 0
        while (steps < MAX_FLOOR_STEP && floor <= U32_MAX && tx.journal(group, sender, sessionId, floor) != null) { floor++; steps++ }
        if (floor == session.floor) return floor
        if (floor > U32_MAX) {
            // Nothing left that this session could ever decrypt: drop the keys and keep a tombstone
            // in their place, in the same write, so no later grant can recreate the session.
            tx.putInbound(group, sender, sessionId, InboundGroupSession(ByteArray(0), session.rosterRevision, TERMINAL, InboundGroupSession.RETIRED, session.receivedAt))
            return TERMINAL
        }
        val f = RatchetNative.frames(RatchetNative.groupAdvanceTo(session.pickle, pickleKey, floor))
        tx.putInbound(group, sender, sessionId, InboundGroupSession(f[0], session.rosterRevision, floor, session.provenance, session.receivedAt))
        return floor
    }
}
