package com.skammessenger.history

import java.io.Closeable

/** Authenticated transport observation; the caller must obtain it for this exact account/server. */
internal data class KillTokenServerState(val scope: HistoryAccount, val incarnation: String,
    val revision: Long, val hash: String?, val requestId: String?) {
    init {
        KillTokenWire.validateScope(scope.server, scope.account, incarnation)
        KillTokenWire.validateState(revision, hash, requestId)
    }
}
internal enum class KillTokenPhase { PREPARED, CURRENT, DISPLACED }
/** Only public registration bytes leave the journal. No token, alias, slot index or root is exposed. */
internal class KillTokenProgress(val phase: KillTokenPhase, val revision: Long, bytes: ByteArray?) {
    private val registration = bytes?.copyOf()
    fun registrationBytes(): ByteArray? = registration?.copyOf()
    // A sealed pool and native signer/transport must be integrated before this may be enabled.
    val serverRegistrationAllowed: Boolean get() = false
    val deletionReady: Boolean get() = false
}

/** Pre-emergency rotation journal, not a post-emergency delivery queue. Owns and wipes secrets. */
internal class KillTokenRotation private constructor(val scope: HistoryAccount, val incarnation: String,
    private var active: Candidate?, private var pending: Candidate?, private var bytes: ByteArray?,
    private var displaced: Boolean, private var signature:ByteArray?=null,
    private var publication:ByteArray?=null) : Closeable {
    private class Candidate(val revision: Long, val requestId: String, val token: ByteArray) : Closeable {
        override fun close() { token.fill(0) }
        fun matches(s: KillTokenServerState, account: String) = revision == s.revision &&
            requestId == s.requestId && KillTokenWire.hash(account, token) == s.hash
    }
    private var closed = false
    private fun checkOpen() = demand(!closed, VaultError.STALE)
    private fun sameScope(s: KillTokenServerState) = demand(scope == s.scope, VaultError.WRONG_SCOPE)
    private fun currentMatches(s: KillTokenServerState) = active?.matches(s, scope.account) ?: (s.revision == 0L)
    private fun clearAuthorization() { signature?.fill(0);publication?.fill(0);signature=null;publication=null }
    private fun rejectDisplacement() { displaced = true;clearAuthorization() }

    /** Retry a pending transition exactly; even an apparent receipt cannot silently start a third. */
    fun prepare(s: KillTokenServerState, random: (Int) -> ByteArray): KillTokenProgress {
        checkOpen(); sameScope(s)
        if (displaced) return progress()
        if (s.incarnation != incarnation || (!currentMatches(s) && pending?.matches(s, scope.account) != true)) {
            rejectDisplacement(); return progress()
        }
        if (pending == null) {
            val prev = active?.revision ?: 0L
            demand(prev < 1_000_000_000L, VaultError.FULL)
            val token = random(32)
            var candidate: Candidate? = null
            try {
                demand(token.size == 32, VaultError.INVALID)
                demand(active == null || !VaultFormat.equal(active!!.token, token), VaultError.CONFLICT)
                val requestBytes = random(16)
                val request = try { KillTokenWire.id(requestBytes) } finally { requestBytes.fill(0) }
                demand(request != active?.requestId, VaultError.CONFLICT)
                val hash = KillTokenWire.hash(scope.account, token)
                val canonical = KillTokenWire.registration(scope.server, scope.account, incarnation, prev, hash, request)
                candidate = Candidate(prev + 1, request, token)
                pending = candidate; bytes = canonical
            } finally { if (candidate == null) token.fill(0) }
        }
        return progress()
    }

    /** Conflict is sticky, including across process restart. No automatic re-enrollment/reset API. */
    fun observe(s: KillTokenServerState): KillTokenProgress {
        checkOpen(); sameScope(s)
        if (displaced) return progress()
        if (s.incarnation != incarnation) rejectDisplacement()
        else if (pending?.matches(s, scope.account) == true) {
            active?.close(); active = pending; pending = null; bytes?.fill(0); bytes = null;clearAuthorization()
        } else if (!currentMatches(s)) rejectDisplacement()
        return progress()
    }
    fun progress(): KillTokenProgress {
        checkOpen()
        return KillTokenProgress(if (displaced) KillTokenPhase.DISPLACED else if (pending != null)
            KillTokenPhase.PREPARED else KillTokenPhase.CURRENT, active?.revision ?: 0,
            if (displaced) null else bytes)
    }
    /** Short-lived native snapshot; DISPLACED deliberately publishes two genuine dummies. */
    fun poolPair(): KillPoolPair {
        checkOpen()
        if (displaced) return KillPoolPair.take(null, null)
        var first: KillPoolCandidate? = null
        var second: KillPoolCandidate? = null
        try {
            first = active?.let { KillPoolCandidate.fromJournal(scope, incarnation, it.revision, it.requestId, it.token) }
            second = pending?.let { KillPoolCandidate.fromJournal(scope, incarnation, it.revision, it.requestId, it.token) }
            return KillPoolPair.take(first, second).also { first = null; second = null }
        } finally { first?.close(); second?.close() }
    }

    fun signingRequest():KillTokenSigningRequest {
        checkOpen();demand(!displaced && pending!=null,VaultError.UNAVAILABLE)
        val c=pending!!
        return KillTokenSigningRequest.pending(scope,incarnation,c.revision-1,
            KillTokenWire.hash(scope.account,c.token),c.requestId).also {
            demand(bytes?.let { raw -> VaultFormat.equal(raw,it.registrationBytes()) }==true)
        }
    }
    /** Store computes this only after sealing the exact pair, in the journal's FULL transaction. */
    fun bindPublication(marker:ByteArray?) {
        checkOpen()
        if(displaced || pending==null) { demand(marker==null,VaultError.INVALID);clearAuthorization();return }
        demand(marker?.size==32,VaultError.INVALID)
        publication?.fill(0);publication=marker!!.copyOf()
    }
    fun requirePublication(marker:ByteArray) {
        checkOpen();demand(marker.size==32,VaultError.INVALID)
        demand(!displaced && pending!=null && publication?.let { VaultFormat.equal(it,marker) }==true,VaultError.STALE)
    }
    fun signature(marker:ByteArray):ByteArray? { requirePublication(marker);return signature?.copyOf() }
    fun rememberSignature(marker:ByteArray,value:ByteArray) {
        requirePublication(marker);demand(value.size==64,VaultError.INVALID)
        demand(signature?.let { VaultFormat.equal(it,value) }!=false,VaultError.CONFLICT)
        if(signature==null)signature=value.copyOf()
    }
    fun signedRegistration(marker:ByteArray):SignedKillTokenRegistration {
        requirePublication(marker)
        val value=signature ?: throw VaultException(VaultError.UNAVAILABLE)
        return SignedKillTokenRegistration(signingRequest(),value)
    }

    fun encode(): ByteArray {
        checkOpen()
        return VaultFormat.pack {
            int(2); text(scope.server); text(scope.account); text(incarnation); int(if (displaced) 1 else 0)
            listOf(active, pending).forEach { c ->
                int(if (c == null) 0 else 1)
                if (c != null) { long(c.revision); text(c.requestId); bytes(c.token) }
            }
            bytes(bytes ?: byteArrayOf());bytes(signature ?: byteArrayOf());bytes(publication ?: byteArrayOf())
        }
    }
    override fun close() {
        active?.close(); pending?.close(); bytes?.fill(0);clearAuthorization(); active = null; pending = null; bytes = null; closed = true
    }
    companion object {
        fun fresh(s: KillTokenServerState): KillTokenRotation {
            demand(s.revision == 0L, VaultError.CONFLICT) // An unknown live token must never be overwritten.
            return KillTokenRotation(s.scope, s.incarnation, null, null, null, false)
        }
        fun decode(raw: ByteArray, expected: HistoryAccount): KillTokenRotation {
            demand(raw.size in 1..2048)
            val d = VaultFormat.Decoder(raw)
            val version=d.int();demand(version in 1..2)
            val scope = HistoryAccount(d.text(256), d.text(43))
            demand(scope == expected, VaultError.WRONG_SCOPE)
            val incarnation = d.text(22); KillTokenWire.validateScope(scope.server, scope.account, incarnation)
            val displaced = d.int(); demand(displaced in 0..1)
            val owned = mutableListOf<Candidate>()
            var frozen: ByteArray? = null
            var signature:ByteArray?=null;var publication:ByteArray?=null
            try {
                fun read(): Candidate? {
                    val present = d.int(); demand(present in 0..1)
                    if (present == 0) return null
                    val revision = d.long(); val request = d.text(22); val token = d.bytes(32)
                    val c = Candidate(revision, request, token); owned.add(c)
                    demand(token.size == 32 && revision in 1..1_000_000_000L)
                    KillTokenWire.validateState(revision, KillTokenWire.hash(scope.account, token), request)
                    return c
                }
                val active = read(); val pending = read(); frozen = d.bytes(1024)
                if(version==2) { signature=d.bytes(64);publication=d.bytes(32) };d.end()
                demand(signature==null || signature!!.size in listOf(0,64))
                demand(publication==null || publication!!.size in listOf(0,32))
                if((signature?.isNotEmpty()==true))demand(publication?.size==32)
                if(displaced==1 || pending==null)demand((signature==null || signature!!.isEmpty()) && (publication==null || publication!!.isEmpty()))
                demand(active != null || pending != null)
                if (pending == null) demand(frozen.isEmpty())
                else {
                    demand(pending.revision == (active?.revision ?: 0L) + 1)
                    demand(active == null || (!VaultFormat.equal(active.token, pending.token) && active.requestId != pending.requestId))
                    val canonical = KillTokenWire.registration(scope.server, scope.account, incarnation,
                        pending.revision - 1, KillTokenWire.hash(scope.account, pending.token), pending.requestId)
                    try { demand(VaultFormat.equal(frozen, canonical)) } finally { canonical.fill(0) }
                }
                return KillTokenRotation(scope, incarnation, active, pending, if (frozen.isEmpty()) null else frozen, displaced == 1, signature?.takeIf { it.isNotEmpty() }, publication?.takeIf { it.isNotEmpty() })
            } catch (e: Throwable) { owned.forEach { it.close() }; frozen?.fill(0);signature?.fill(0);publication?.fill(0); throw e }
        }
    }
}
