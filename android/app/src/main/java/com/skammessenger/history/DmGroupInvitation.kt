package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.DmV2Refusal
import com.skammessenger.ratchet.DmV2TransportFailure
import com.skammessenger.ratchet.GroupRosterRefused
import com.skammessenger.ratchet.GroupRosterV2Wire
import com.skammessenger.ratchet.GroupV2ReadRefused
import com.skammessenger.ratchet.GroupV2WriteRefused
import com.skammessenger.ratchet.InviteControl

/** An invitation this account accepted (GROUP-V2-SERVER-DESIGN §9.1): the inviter device's exact `group-invite` control, as
 * it arrived inside Olm, and the server's receipt of `accept_group_invite_v2`. Kept apart from the chat (a cleared chat keeps
 * it) for the chain acceptance after the inviter's `add`, whose proof names this invitation (GroupRosterChain). */
internal data class DmGroupInvitation(val control: String, val acceptedAt: Long, val expiresAt: Long) {
    fun invite(): InviteControl = DmGroupInvitationCodec.invite(control)
}

/** An invitation this account sent as a group's owner: the exact control (its invitation id is what the `add` names), kept
 * before it is sent so a retry sends the same bytes to the same envelopes. */
internal data class DmGroupSentInvite(val control: String) {
    fun invite(): InviteControl = DmGroupInvitationCodec.invite(control)
}

/** Version 1: int version, text control. */
internal object DmGroupSentInviteCodec {
    private const val VERSION = 1
    const val MAX_BYTES = GroupRosterV2Wire.MAX_INVITE_BYTES + 32
    fun encode(value: DmGroupSentInvite): ByteArray {
        DmGroupInvitationCodec.invite(value.control).bytes.fill(0)
        val raw = VaultFormat.pack { int(VERSION); text(value.control) }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmGroupSentInvite {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupSentInvite(d.text(GroupRosterV2Wire.MAX_INVITE_BYTES))
        d.end()
        try { DmGroupInvitationCodec.invite(value.control).bytes.fill(0) } catch (e: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}

/** Version 1: int version, text control, long acceptedAt, long expiresAt. */
internal object DmGroupInvitationCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    const val MAX_BYTES = GroupRosterV2Wire.MAX_INVITE_BYTES + 64

    fun invite(control: String): InviteControl =
        try { GroupRosterV2Wire.parseInviteControl(control.toByteArray(Charsets.UTF_8)) }
        catch (_: DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
    fun validate(value: DmGroupInvitation) {
        invite(value.control).bytes.fill(0)
        demand(value.acceptedAt in 0..SAFE && value.expiresAt in 1..SAFE && value.expiresAt > value.acceptedAt, VaultError.INVALID)
    }
    fun encode(value: DmGroupInvitation): ByteArray {
        validate(value)
        val raw = VaultFormat.pack { int(VERSION); text(value.control); long(value.acceptedAt); long(value.expiresAt) }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmGroupInvitation {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupInvitation(d.text(GroupRosterV2Wire.MAX_INVITE_BYTES), d.long(), d.long())
        d.end()
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}

/**
 * Membership steps this device still owes (2026-10-07): [joins] are invitations this account accepted whose group it has not
 * pinned yet (it joins once the owner's `add` is in, until the acceptance expires); [adds] are invitations this owner sent
 * whose invitee it has not added yet (it adds once the server lists the acceptance). The group lane works them off.
 */
internal data class DmGroupMembershipWork(val joins: List<DmPendingJoin>, val adds: List<DmPendingAdd>)
internal data class DmPendingJoin(val group: Long, val invitationId: String, val expiresAt: Long)
internal data class DmPendingAdd(val group: Long, val invitee: String, val invitationId: String, val sentAt: Long)

/** Version 1: int version, int joins, per join long group, text invitationId, long expiresAt; int adds, per add long group,
 * text invitee, text invitationId, long sentAt. */
internal object DmGroupMembershipWorkCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    const val MAX_JOINS = 50
    const val MAX_ADDS = 200
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    fun validate(value: DmGroupMembershipWork) {
        demand(value.joins.size <= MAX_JOINS && value.adds.size <= MAX_ADDS, VaultError.FULL)
        demand(value.joins.all { it.group in 1..SAFE && ID.matches(it.invitationId) && it.expiresAt in 0..SAFE } &&
            value.joins.map { it.group to it.invitationId }.toSet().size == value.joins.size &&
            value.adds.all { it.group in 1..SAFE && ACCOUNT.matches(it.invitee) && ID.matches(it.invitationId) && it.sentAt in 0..SAFE } &&
            value.adds.map { it.group to it.invitee }.toSet().size == value.adds.size, VaultError.INVALID)
    }
    fun encode(value: DmGroupMembershipWork): ByteArray {
        validate(value)
        return VaultFormat.pack {
            int(VERSION); int(value.joins.size); value.joins.forEach { long(it.group); text(it.invitationId); long(it.expiresAt) }
            int(value.adds.size); value.adds.forEach { long(it.group); text(it.invitee); text(it.invitationId); long(it.sentAt) }
        }
    }
    fun decode(raw: ByteArray): DmGroupMembershipWork {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val joinCount = d.int(); demand(joinCount in 0..MAX_JOINS)
        val joins = List(joinCount) { DmPendingJoin(d.long(), d.text(22), d.long()) }
        val addCount = d.int(); demand(addCount in 0..MAX_ADDS)
        val adds = List(addCount) { DmPendingAdd(d.long(), d.text(43), d.text(22), d.long()) }
        d.end()
        val value = DmGroupMembershipWork(joins, adds)
        try { validate(value) } catch (e: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}

/** How a membership step goes on after a failure: [WAIT] (the server's "not yet") and [RETRY] keep it for the next round, [DROP]
 * removes it. One step's failure is that step's and never holds up the group queue; only a network failure and a locked, damaged
 * or foreign vault end the round (thrown on by [of]). */
internal enum class DmMembershipFailure {
    WAIT, DROP, RETRY;
    companion object {
        /** Server answers after which a step is tried again next round: a concurrent roster change, a pending departure batch,
         * the hourly roster quota. */
        val TRANSIENT = setOf("roster_stale", "departures_pending", "departure_stale", "batch_mismatch", "no_pending_departure",
            "Too many roster submissions", "retry_later")
        private val GLOBAL = setOf(VaultError.LOCKED, VaultError.CORRUPT, VaultError.WRONG_SCOPE, VaultError.PROTECTED)
        /** [waiting]: the server answer that means "not yet" for this step (a join before the owner's add: "Not a member"). A
         * refused chain, a missing local record (UNAVAILABLE) or any other server answer drops the step; anything else retries. */
        fun of(e: Exception, waiting: String?): DmMembershipFailure {
            if (e is DmV2TransportFailure) throw e
            if (e is VaultException && e.code in GLOBAL) throw e
            // The production socket delivers a server refusal as DmV2Refusal text; the typed transports as their own classes.
            val refusal = when (e) { is GroupV2ReadRefused -> e.error; is GroupV2WriteRefused -> e.error; is DmV2Refusal -> e.message; else -> null }
            return when {
                waiting != null && refusal == waiting -> WAIT
                refusal != null && refusal in TRANSIENT -> RETRY
                refusal != null || e is GroupRosterRefused -> DROP
                e is VaultException && e.code == VaultError.UNAVAILABLE -> DROP
                else -> RETRY
            }
        }
    }
}
