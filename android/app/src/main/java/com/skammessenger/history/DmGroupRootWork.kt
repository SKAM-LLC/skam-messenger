package com.skammessenger.history

/**
 * Groups another device of this account is in and this device has not pinned yet (2026-10-07): the root that device sent in
 * its `group-member` control (the genesis digest and first owner), the cards this account joined by (kept as invitations
 * under [invitationIds]) and until when this device keeps trying. The group lane pins each from its root once the server lets
 * this account read the chain; nothing here is trusted beyond being this account's own word.
 */
internal data class DmGroupRootWork(val roots: List<DmPendingRoot>)
internal data class DmPendingRoot(val group: Long, val genesis: String, val owner: String, val invitationIds: List<String>, val expiresAt: Long)
/** What this device last told another device of this account about one group: the chain revision this account's membership
 * began at, and when (the phone in the group tells again after a week: the server keeps an undelivered envelope that long). */
internal data class DmMemberTold(val since: Long, val at: Long)

/** Version 1: int version, int count, per root long group, text genesis, text owner, int ids, ids x text invitationId, long
 * expiresAt. */
internal object DmGroupRootWorkCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    const val MAX_ROOTS = 256
    const val MAX_INVITATIONS = 4
    /** How long a phone keeps a root step (and the cards that came with it) while the step cannot be taken. */
    const val FOLLOW_MS = 7L * 24 * 60 * 60 * 1000
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val DIGEST = Regex("[0-9a-f]{64}")
    fun validate(value: DmGroupRootWork) {
        demand(value.roots.size <= MAX_ROOTS, VaultError.FULL)
        demand(value.roots.all { r ->
            r.group in 1..SAFE && DIGEST.matches(r.genesis) && ACCOUNT.matches(r.owner) && r.expiresAt in 0..SAFE &&
                r.invitationIds.size <= MAX_INVITATIONS && r.invitationIds.all { ID.matches(it) } && r.invitationIds.toSet().size == r.invitationIds.size
        } && value.roots.map { it.group }.toSet().size == value.roots.size, VaultError.INVALID)
    }
    fun encode(value: DmGroupRootWork): ByteArray {
        validate(value)
        return VaultFormat.pack {
            int(VERSION); int(value.roots.size)
            value.roots.forEach { r ->
                long(r.group); text(r.genesis); text(r.owner); int(r.invitationIds.size); r.invitationIds.forEach { text(it) }; long(r.expiresAt)
            }
        }
    }
    fun decode(raw: ByteArray): DmGroupRootWork {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val count = d.int(); demand(count in 0..MAX_ROOTS)
        val roots = List(count) {
            val group = d.long(); val genesis = d.text(64); val owner = d.text(43)
            val ids = d.int(); demand(ids in 0..MAX_INVITATIONS)
            DmPendingRoot(group, genesis, owner, List(ids) { d.text(22) }, d.long())
        }
        d.end()
        val value = DmGroupRootWork(roots)
        try { validate(value) } catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}
