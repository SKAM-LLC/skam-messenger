package com.skammessenger.history

import com.skammessenger.ratchet.GroupV2Wire

/** One device a key share was prepared for: its prepared DM packet is [envelopeId]. */
internal data class DmKeyShareTarget(val account: String, val device: String, val epoch: Long, val envelopeId: String)

/** The distribution of this device's outbound Megolm session [session] of [group] (DEVICE-IDENTITY-WIRE-FORMAT §7.2): every
 * device of the roster revision's members it was prepared for, all in the transaction that dropped the raw key
 * (GroupSessionEngine.grantDeliveredIn). A retry sends the same prepared packets; a device that appears later waits for the
 * next session. No target at all is a group of this one device: nothing to send, the key is dropped all the same. Never
 * the key. */
internal data class DmGroupKeyShare(val group: Long, val session: String, val rosterRevision: Long, val at: Long,
                                    val targets: List<DmKeyShareTarget>)

/** Version 1: int version, long group, text session, long rosterRevision, long at, int count, then per target text account,
 * text device, long epoch, text envelopeId (sorted by account, then device). */
internal object DmGroupKeyShareCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    /** 200 members with five devices each; the record stays inside one DM state row. */
    const val MAX_TARGETS = 1000
    const val MAX_BYTES = 120 * 1024
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")

    fun validate(value: DmGroupKeyShare) {
        demand(value.group in 1..SAFE && GroupV2Wire.isSessionId(value.session) && value.rosterRevision in 1..SAFE &&
            value.at in 0..SAFE && value.targets.size in 0..MAX_TARGETS, VaultError.INVALID)
        demand(value.targets.all { ACCOUNT.matches(it.account) && ID.matches(it.device) && it.epoch in 1..SAFE && ID.matches(it.envelopeId) },
            VaultError.INVALID)
        demand(value.targets.zipWithNext().all { (a, b) -> a.account < b.account || (a.account == b.account && a.device < b.device) } &&
            value.targets.map { it.envelopeId }.toSet().size == value.targets.size, VaultError.INVALID)
    }
    fun encode(value: DmGroupKeyShare): ByteArray {
        validate(value)
        val raw = VaultFormat.pack {
            int(VERSION); long(value.group); text(value.session); long(value.rosterRevision); long(value.at); int(value.targets.size)
            value.targets.forEach { text(it.account); text(it.device); long(it.epoch); text(it.envelopeId) }
        }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmGroupKeyShare {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val group = d.long(); val session = d.text(43); val revision = d.long(); val at = d.long()
        val count = d.int(); demand(count in 0..MAX_TARGETS)
        val targets = List(count) { DmKeyShareTarget(d.text(43), d.text(22), d.long(), d.text(22)) }
        d.end()
        val value = DmGroupKeyShare(group, session, revision, at, targets)
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}
