package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.GroupRosterV2Wire

/** A group this account is creating (GROUP-V2-SERVER-DESIGN §9.4): the reserved id and the exact signed genesis, kept
 * BEFORE the genesis goes to the server, so a retry after a lost reply submits the same bytes (the server's repeat receipt)
 * instead of a second genesis the server would refuse. */
internal data class DmGroupCreation(val group: Long, val roster: String, val sig: String)

/** Version 1: int version, long group, text roster, text sig. */
internal object DmGroupCreationCodec {
    private const val VERSION = 1
    private val SIG_64 = Regex("[A-Za-z0-9_-]{85}[AQgw]")
    const val MAX_BYTES = GroupRosterV2Wire.MAX_ROSTER_BYTES + 256

    fun validate(value: DmGroupCreation) {
        val r = try { GroupRosterV2Wire.parseRoster(value.roster.toByteArray(Charsets.UTF_8)) }
            catch (_: DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
        try { demand(r.group == value.group && r.revision == 1L && r.op.kind == "create" && SIG_64.matches(value.sig), VaultError.INVALID) }
        finally { r.bytes.fill(0) }
    }
    fun encode(value: DmGroupCreation): ByteArray {
        validate(value)
        val raw = VaultFormat.pack { int(VERSION); long(value.group); text(value.roster); text(value.sig) }
        if (raw.size !in 1..MAX_BYTES) { raw.fill(0); throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw: ByteArray): DmGroupCreation {
        demand(raw.size in 1..MAX_BYTES)
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupCreation(d.long(), d.text(GroupRosterV2Wire.MAX_ROSTER_BYTES), d.text(86))
        d.end()
        try { validate(value) } catch (e: VaultException) { if (e.code == VaultError.INVALID) throw VaultException(VaultError.CORRUPT); throw e }
        return value
    }
}
