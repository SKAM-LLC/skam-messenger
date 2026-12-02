package com.skammessenger.history

import com.skammessenger.ratchet.GroupV2Wire

/** Metadata of one DM envelope handled as a group control in a committed native transaction (DEVICE-IDENTITY-WIRE-FORMAT §7.2,
 * GROUP-V2-SERVER-DESIGN §7а): the group and the roster revision the server routed it under ([routedRoster] 0: it came on the
 * ordinary DM route, where a key share is always refused; [group] 0: not even a readable control), the sender device, the shared
 * session when the plaintext was a `group-key` control (null otherwise) and whether its key entered Megolm (false: verified and
 * decrypted, then refused - another group, a revision this device has not pinned, a sender outside it, a conflicting ratchet, the
 * wrong route). Never the key: keys are not history (§7.2 amendment C). The receiver acknowledges the carrying envelope from this
 * binding after the commit; a `stored` ACK of it says the envelope was handled, never that the key is held. */
internal data class DmControlAcceptance(
    val group: Long,
    val routedRoster: Long,
    val senderAccount: String,
    val senderDevice: String,
    val senderEpoch: Long,
    val session: String?,
    val applied: Boolean,
)

/** Version 1: declaration-order fields (VaultFormat length-prefixed UTF-8 text, empty for no session; big-endian longs; 0/1 int). */
internal object DmControlAcceptanceCodec {
    const val MAX_BYTES = 512
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")

    fun validate(value: DmControlAcceptance) {
        demand(value.group in 0..SAFE && value.routedRoster in 0..SAFE && ACCOUNT.matches(value.senderAccount) &&
            ID.matches(value.senderDevice) && value.senderEpoch in 1..SAFE &&
            (value.session == null || GroupV2Wire.isSessionId(value.session)) &&
            (!value.applied || (value.session != null && value.group >= 1 && value.routedRoster >= 1)), VaultError.INVALID)
    }
    fun encode(value: DmControlAcceptance): ByteArray {
        validate(value)
        val raw = VaultFormat.pack {
            int(VERSION); long(value.group); long(value.routedRoster)
            text(value.senderAccount); text(value.senderDevice); long(value.senderEpoch); text(value.session ?: "")
            int(if (value.applied) 1 else 0)
        }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmControlAcceptance {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val group = d.long(); val roster = d.long()
        val account = d.text(43); val device = d.text(22); val epoch = d.long(); val session = d.text(43)
        val applied = d.int(); demand(applied in 0..1)
        d.end()
        val value = DmControlAcceptance(group, roster, account, device, epoch, session.ifEmpty { null }, applied == 1)
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}
