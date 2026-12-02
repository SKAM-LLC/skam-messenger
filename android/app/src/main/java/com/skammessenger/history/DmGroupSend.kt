package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.GroupEnvelope
import com.skammessenger.ratchet.GroupV2Wire

/** The server's receipt for one accepted group envelope (`send_group_v2`). */
internal data class DmGroupSendReceipt(val msgId: Long, val acceptedAt: Long, val expiresAt: Long, val recipients: Long)

/**
 * One of this account's group messages (group, logicalId, revision) on its way to the server: the exact unsigned group
 * envelope of the current [attempt] (DEVICE-IDENTITY-WIRE-FORMAT 7.1: its envelope id and Megolm frame are fixed, so a
 * retry sends the same bytes and the server answers with its first receipt), then the server's [receipt] or its final
 * [refusal]. A roster change before the server accepted the envelope starts the next attempt under a new envelope.
 */
internal data class DmGroupSend(val group: Long, val logicalId: String, val revision: Long, val attempt: Int, val envelope: String,
                                val receipt: DmGroupSendReceipt? = null, val refusal: String? = null) {
    val pending get() = receipt == null && refusal == null
    fun parsed(): GroupEnvelope = try { GroupV2Wire.parseEnvelope(envelope.toByteArray(Charsets.UTF_8)) }
        catch (_: DeviceIdentityException) { throw VaultException(VaultError.CORRUPT) }
}

/** The group messages of this account still pending on this device, oldest first: what the outgoing lane resumes. */
internal data class DmGroupSendQueue(val entries: List<DmGroupSendKey>)
internal data class DmGroupSendKey(val group: Long, val logicalId: String, val revision: Long)

/** Every prepared key share packet of [session] was sent once, each answered with a receipt or a refusal. */
internal data class DmGroupKeyShareSent(val group: Long, val session: String, val at: Long)

/** Version 1: int version, long group, text logicalId, long revision, int attempt, text envelope, int state (0 pending,
 * 1 receipt: long msgId, long acceptedAt, long expiresAt, long recipients; 2 refusal: text reason). */
internal object DmGroupSendCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    const val MAX_ATTEMPTS = 1000
    const val MAX_BYTES = 120 * 1024
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")

    fun validate(value: DmGroupSend) {
        demand(value.group in 1..SAFE && ID.matches(value.logicalId) && value.revision in 0..1_000_000_000L &&
            value.attempt in 1..MAX_ATTEMPTS && (value.receipt == null || value.refusal == null), VaultError.INVALID)
        val env = try { GroupV2Wire.parseEnvelope(value.envelope.toByteArray(Charsets.UTF_8)) }
            catch (_: DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
        demand(env.group == value.group && env.logicalId == value.logicalId && env.revision == value.revision, VaultError.INVALID)
        value.receipt?.let { demand(it.msgId in 1..SAFE && it.acceptedAt in 0..SAFE && it.expiresAt in 1..SAFE &&
            it.expiresAt > it.acceptedAt && it.recipients in 0..SAFE, VaultError.INVALID) }
        value.refusal?.let { demand(it.isNotEmpty() && it.length <= 256, VaultError.INVALID) }
    }
    fun encode(value: DmGroupSend): ByteArray {
        validate(value)
        val raw = VaultFormat.pack {
            int(VERSION); long(value.group); text(value.logicalId); long(value.revision); int(value.attempt); text(value.envelope)
            when {
                value.receipt != null -> { int(1); long(value.receipt.msgId); long(value.receipt.acceptedAt); long(value.receipt.expiresAt); long(value.receipt.recipients) }
                value.refusal != null -> { int(2); text(value.refusal) }
                else -> int(0)
            }
        }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmGroupSend {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val group = d.long(); val logicalId = d.text(22); val revision = d.long(); val attempt = d.int(); val envelope = d.text(MAX_BYTES)
        val value = when (d.int()) {
            0 -> DmGroupSend(group, logicalId, revision, attempt, envelope)
            1 -> DmGroupSend(group, logicalId, revision, attempt, envelope, DmGroupSendReceipt(d.long(), d.long(), d.long(), d.long()))
            2 -> DmGroupSend(group, logicalId, revision, attempt, envelope, refusal = d.text(1024))
            else -> throw VaultException(VaultError.CORRUPT)
        }
        d.end()
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}

/** Version 1: int version, int count, then per entry long group, text logicalId, long revision (distinct). */
internal object DmGroupSendQueueCodec {
    private const val VERSION = 1
    /** Pending group messages one device keeps at most; a send beyond it is refused until the lane catches up. */
    const val MAX_ENTRIES = 500
    private val ID = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    fun encode(value: DmGroupSendQueue): ByteArray {
        demand(value.entries.size in 0..MAX_ENTRIES && value.entries.toSet().size == value.entries.size && value.entries.all {
            it.group in 1..9007199254740991L && ID.matches(it.logicalId) && it.revision in 0..1_000_000_000L }, VaultError.INVALID)
        return VaultFormat.pack { int(VERSION); int(value.entries.size); value.entries.forEach { long(it.group); text(it.logicalId); long(it.revision) } }
    }
    fun decode(raw: ByteArray): DmGroupSendQueue {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val count = d.int(); demand(count in 0..MAX_ENTRIES)
        val entries = List(count) { DmGroupSendKey(d.long(), d.text(22), d.long()) }
        d.end()
        val value = DmGroupSendQueue(entries)
        try { encode(value).fill(0) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}

/** Version 1: int version, long group, text session, long at. */
internal object DmGroupKeyShareSentCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    fun encode(value: DmGroupKeyShareSent): ByteArray {
        demand(value.group in 1..SAFE && GroupV2Wire.isSessionId(value.session) && value.at in 0..SAFE, VaultError.INVALID)
        return VaultFormat.pack { int(VERSION); long(value.group); text(value.session); long(value.at) }
    }
    fun decode(raw: ByteArray): DmGroupKeyShareSent {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupKeyShareSent(d.long(), d.text(43), d.long()); d.end()
        demand(value.group in 1..SAFE && GroupV2Wire.isSessionId(value.session) && value.at in 0..SAFE)
        return value
    }
}
