package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.GroupV2Wire
import com.skammessenger.ratchet.SenderDevice

/**
 * The storage acknowledgement of one received group envelope (DEVICE-IDENTITY-WIRE-FORMAT 7.3): its exact unsigned [ack],
 * written in the receive transaction with whatever the envelope left in history, signed and sent after the commit. A
 * repeat of the envelope (a lost request, a second fetch) answers with these same bytes. [msgId] is the server's row and
 * [digest] the SHA-256 of the exact envelope; [status] moves once from PENDING to CONFIRMED or GONE. [msgId] 0 is an envelope kept over the direct link whose server row has not come yet -
 * PENDING and never sent; the row, when it comes, gives its id once and is acknowledged as usual.
 */
internal data class DmGroupAck(val group: Long, val from: SenderDevice, val envelopeId: String, val msgId: Long, val digest: String,
                               val ack: String, val status: DmAckStatus)

/** Version 1: int version, long group, text account, text device, long epoch, text envelopeId, long msgId, text digest,
 * text ack, int status. */
internal object DmGroupAckCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val HEX = Regex("[0-9a-f]{64}")

    fun validate(value: DmGroupAck) {
        demand(value.group in 1..SAFE && ACCOUNT.matches(value.from.account) && ID.matches(value.from.device) &&
            value.from.epoch in 1..SAFE && ID.matches(value.envelopeId) && value.msgId in 0..SAFE && HEX.matches(value.digest) &&
            (value.msgId != 0L || value.status == DmAckStatus.PENDING), VaultError.INVALID)
        val a = try { GroupV2Wire.parseAck(value.ack.toByteArray(Charsets.UTF_8)) } catch (_: DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
        demand(a.group == value.group && a.peer == value.from.account && a.peerDevice == value.from.device &&
            a.peerEpoch == value.from.epoch && a.envelopeId == value.envelopeId && a.digest == value.digest, VaultError.INVALID)
    }
    fun encode(value: DmGroupAck): ByteArray {
        validate(value)
        return VaultFormat.pack {
            int(VERSION); long(value.group); text(value.from.account); text(value.from.device); long(value.from.epoch)
            text(value.envelopeId); long(value.msgId); text(value.digest); text(value.ack); int(value.status.code)
        }
    }
    fun decode(raw: ByteArray): DmGroupAck {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val group = d.long(); val from = SenderDevice(d.text(43), d.text(22), d.long())
        val envelopeId = d.text(22); val msgId = d.long(); val digest = d.text(64); val ack = d.text(GroupV2Wire.MAX_ACK_BYTES)
        val code = d.int(); d.end()
        val status = DmAckStatus.values().firstOrNull { it.code == code } ?: throw VaultException(VaultError.CORRUPT)
        val value = DmGroupAck(group, from, envelopeId, msgId, digest, ack, status)
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}
