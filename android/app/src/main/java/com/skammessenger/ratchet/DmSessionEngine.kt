package com.skammessenger.ratchet

/**
 * Olm session orchestration for one local device. Pure state logic on top of the
 * stateless adapter; persistence is whatever [RatchetStore] the caller provides.
 *
 * Contract (docs/security/RATCHET-ADAPTER-2026-10-01.md, section 2):
 *  - the advanced pickle and the exact outgoing ciphertext are committed in ONE
 *    store transaction before the caller may send; a retry with the same
 *    envelope id returns identical bytes and advances nothing;
 *  - the Olm message type is whatever the adapter reported, never guessed;
 *  - an incoming pre-key message is routed by its session id to an existing
 *    session when there is one; only an unknown session id consumes a one-time
 *    key, and the expected sender identity comes from the peer's CERTIFICATE,
 *    not from the message itself;
 *  - a failed decrypt persists nothing and never resets a session.
 *
 * Peer authentication (device certificate, device list, envelope signature) is
 * the caller's job before anything reaches this class.
 */
internal class DmSessionEngine(
    private val store: RatchetStore,
    private val keys: RatchetKeySource,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Legacy/test callers own this key; the native vault uses the operation-scoped constructor. */
    constructor(store: RatchetStore, pickleKey: ByteArray, now: () -> Long = System::currentTimeMillis) :
        this(store, FixedRatchetKeySource(pickleKey), now)


    companion object {
        /** Older sessions stay readable for late messages, but not without bound. */
        const val MAX_SESSIONS_PER_DEVICE = 5
        /** How many of the newest sessions a normal message is tried against. */
        const val DECRYPT_TRIES = 4
    }

    class IdentityKeys(val ed25519: ByteArray, val curve25519: ByteArray)
    class PublishedKey(val id: String, val curve25519: ByteArray)
    class KeyBatch(val oneTime: List<PublishedKey>, val fallback: PublishedKey?)
    /** A peer device's bundle after certificate/list verification by the caller. */
    class PeerBundle(val identityCurve25519: ByteArray, val oneTimeKey: ByteArray)
    class Outgoing(val envelopeId: String, val sessionId: String, val type: Int, val ciphertext: ByteArray, val replayed: Boolean)

    private fun RatchetTx.requireAccount(pickleKey: ByteArray): ByteArray = account() ?: RatchetNative.accountNew(pickleKey).also { putAccount(it) }

    fun identityKeys(): IdentityKeys = store.transaction { identityKeysIn(this) }
    /** [identityKeys] inside a transaction the caller holds (enrollment commits the Olm account with the device materials). */
    fun identityKeysIn(tx: RatchetTx): IdentityKeys = keys.use(tx) { pickleKey -> with(tx) {
        val f = RatchetNative.frames(RatchetNative.accountIdentityKeys(requireAccount(pickleKey), pickleKey))
        IdentityKeys(f[0], f[1])
    } }

    /** Olm identity signature (used for published one-time keys, see DmV2Wire.prekeyInput). */
    fun sign(message: ByteArray): ByteArray = store.transaction { signIn(this, message) }
    fun signIn(tx: RatchetTx, message: ByteArray): ByteArray = keys.use(tx) { pickleKey -> with(tx) { RatchetNative.accountSign(requireAccount(pickleKey), pickleKey, message) } }

    /** Generates keys and persists the account that owns them; publish, then call [markPublished]. */
    fun generateKeys(count: Int, withFallback: Boolean): KeyBatch = store.transaction { generateKeysIn(this, count, withFallback) }
    /** [generateKeys] inside a transaction the caller holds, so the batch record lands with the new account pickle. */
    fun generateKeysIn(tx: RatchetTx, count: Int, withFallback: Boolean): KeyBatch = keys.use(tx) { pickleKey -> with(tx) {
        var pickle = requireAccount(pickleKey)
        val oneTime = ArrayList<PublishedKey>()
        if (count > 0) {
            val f = RatchetNative.frames(RatchetNative.accountGenerateOneTimeKeys(pickle, pickleKey, count))
            pickle = f[0]
            var i = 1
            while (i + 1 < f.size) { oneTime.add(PublishedKey(String(f[i], Charsets.UTF_8), f[i + 1])); i += 2 }
        }
        var fallback: PublishedKey? = null
        if (withFallback) {
            val f = RatchetNative.frames(RatchetNative.accountGenerateFallbackKey(pickle, pickleKey))
            pickle = f[0]
            if (f.size >= 3) fallback = PublishedKey(String(f[1], Charsets.UTF_8), f[2])
        }
        putAccount(pickle)
        KeyBatch(oneTime, fallback)
    } }

    fun markPublished() { store.transaction { markPublishedIn(this) } }
    /** Replaces the Olm account with a brand-new one (new identity keys, no one-time keys); only enrollment reset calls it. */
    fun resetAccountIn(tx: RatchetTx) { keys.use(tx) { pickleKey -> tx.putAccount(RatchetNative.accountNew(pickleKey)) } }
    fun markPublishedIn(tx: RatchetTx) { keys.use(tx) { pickleKey -> with(tx) { putAccount(RatchetNative.accountMarkPublished(requireAccount(pickleKey), pickleKey)) } } }

    class KeyCounts(val stored: Long, val unpublished: Long, val publicationTarget: Long)
    /** Advisory counts for the replenishment policy; `stored` is bounded by the library (5000) and generation never evicts silently. */
    fun keyCounts(): KeyCounts = store.transaction { keys.use(this) { pickleKey ->
        val f = RatchetNative.frames(RatchetNative.accountKeyCounts(requireAccount(pickleKey), pickleKey))
        KeyCounts(RatchetNative.u32(f[0]), RatchetNative.u32(f[1]), RatchetNative.u32(f[2]))
    } }
    /** Narrow primitive (review 3ffb069 D1): forgets only the previous fallback key. No policy calls it yet. Returns whether one was forgotten. */
    fun forgetPreviousFallbackKey(): Boolean = store.transaction { keys.use(this) { pickleKey ->
        val f = RatchetNative.frames(RatchetNative.accountForgetFallbackKey(requireAccount(pickleKey), pickleKey))
        putAccount(f[0])
        f[1][0].toInt() == 1
    } }

    /**
     * Encrypts for one peer device. Uses the newest session, or opens one from [bundle].
     * Returns after the new session pickle and the exact ciphertext are committed.
     */
    fun encrypt(peer: String, device: String, plaintext: ByteArray, bundle: PeerBundle?, envelopeId: String): Outgoing =
        store.transaction { encryptIn(this, peer, device, plaintext, bundle, envelopeId) }

    /** [encrypt] inside a transaction the caller already holds (phase-0 vault: one commit with history and outbox). */
    fun encryptIn(tx: RatchetTx, peer: String, device: String, plaintext: ByteArray, bundle: PeerBundle?, envelopeId: String): Outgoing = keys.use(tx) { pickleKey -> with(tx) {
        outbox(envelopeId)?.let { prior ->
            require(prior.peer == peer && prior.device == device) { "envelope id reused for another recipient" }
            return@with Outgoing(envelopeId, prior.sessionId, prior.type, prior.ciphertext, replayed = true)
        }
        val existing = sessions(peer, device).firstOrNull()
        val (sessionId, pickle) = if (existing != null) existing.sessionId to existing.pickle else {
            val b = bundle ?: throw RatchetException("no_session")
            val fresh = RatchetNative.sessionCreateOutbound(requireAccount(pickleKey), pickleKey, b.identityCurve25519, b.oneTimeKey)
            RatchetNative.sessionId(fresh, pickleKey) to fresh
        }
        val f = RatchetNative.frames(RatchetNative.sessionEncrypt(pickle, pickleKey, plaintext))
        val type = f[1][0].toInt()
        val at = now()
        putSession(peer, device, sessionId, f[0], at)
        prune(peer, device)
        putOutbox(envelopeId, OutboxRecord(peer, device, sessionId, type, f[2], at))
        Outgoing(envelopeId, sessionId, type, f[2], replayed = false)
    } }

    /**
     * Decrypts one authenticated envelope from [peer]/[device]. [peerIdentityCurve25519]
     * is the Olm identity key from that device's verified certificate.
     */
    fun decrypt(peer: String, device: String, peerIdentityCurve25519: ByteArray, type: Int, ciphertext: ByteArray): ByteArray =
        store.transaction { decryptIn(this, peer, device, peerIdentityCurve25519, type, ciphertext) }

    /**
     * [decrypt] inside a transaction the caller already holds. The vault uses this so the
     * consumed one-time key, the advanced Olm pickle, an accepted group key and the receipt
     * commit together; the ACK goes out only after that commit.
     */
    fun decryptIn(tx: RatchetTx, peer: String, device: String, peerIdentityCurve25519: ByteArray, type: Int, ciphertext: ByteArray): ByteArray = keys.use(tx) { pickleKey -> with(tx) {
        require(peerIdentityCurve25519.size == 32) { "peer identity key" }
        if (type == 0) {
            val info = RatchetNative.frames(RatchetNative.preKeyMessageInfo(ciphertext))
            val sessionId = String(info[0], Charsets.UTF_8)
            if (!info[1].contentEquals(peerIdentityCurve25519)) throw RatchetException("identity_mismatch")
            val known = session(peer, device, sessionId)
            if (known != null) return@with advance(peer, device, sessionId, known, type, ciphertext, pickleKey)
            // Point 50 (2026-10-12): the packed native result holds the plaintext too; frames are copies, the buffer is wiped.
            val raw = RatchetNative.sessionCreateInbound(requireAccount(pickleKey), pickleKey, peerIdentityCurve25519, ciphertext)
            val f = try { RatchetNative.frames(raw) } finally { raw.fill(0) }
            // Point 50 (audit 2026-10-13): a plaintext whose state cannot be saved never reaches the caller: wiped.
            try {
                putAccount(f[0])
                putSession(peer, device, sessionId, f[1], now())
                prune(peer, device)
            } catch (e: Throwable) { f[2].fill(0); throw e }
            f[2]
        } else {
            var last: RatchetException? = null
            for (candidate in sessions(peer, device).take(DECRYPT_TRIES)) {
                try { return@with advance(peer, device, candidate.sessionId, candidate.pickle, type, ciphertext, pickleKey) }
                catch (e: RatchetException) { if (e.code != "decrypt") throw e; last = e }
            }
            throw last ?: RatchetException("no_session")
        }
    } }

    private fun RatchetTx.advance(peer: String, device: String, sessionId: String, pickle: ByteArray, type: Int, ciphertext: ByteArray, pickleKey: ByteArray): ByteArray {
        val raw = RatchetNative.sessionDecrypt(pickle, pickleKey, type, ciphertext)
        val f = try { RatchetNative.frames(raw) } finally { raw.fill(0) } // Point 50: the packed plaintext copy is wiped.
        try { putSession(peer, device, sessionId, f[0], now()) } catch (e: Throwable) { f[1].fill(0); throw e }
        return f[1]
    }

    private fun RatchetTx.prune(peer: String, device: String) {
        sessions(peer, device).drop(MAX_SESSIONS_PER_DEVICE).forEach { deleteSession(peer, device, it.sessionId) }
    }
}
