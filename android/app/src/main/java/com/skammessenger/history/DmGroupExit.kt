package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.GroupRosterV2Wire

/** This account's exit from one v2 group: the exact canonical exit statement and the ACCOUNT key's
 * signature of it, kept before it is submitted so a retry after a lost reply submits the same bytes and gets the server's
 * first receipt. */
internal data class DmGroupExit(val statement: String, val sig: String)

/** Version 1: int version, text statement, text signature (base64url of 64 bytes). */
internal object DmGroupExitCodec {
    private const val VERSION = 1
    private val SIG = Regex("[A-Za-z0-9_-]{85}[AQgw]")
    fun validate(value: DmGroupExit) {
        demand(SIG.matches(value.sig), VaultError.INVALID)
        val st = try { GroupRosterV2Wire.parseExitStatement(value.statement.toByteArray(Charsets.UTF_8)) }
            catch (_: DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
        st.bytes.fill(0)
    }
    fun encode(value: DmGroupExit): ByteArray {
        validate(value)
        return VaultFormat.pack { int(VERSION); text(value.statement); text(value.sig) }
    }
    fun decode(raw: ByteArray): DmGroupExit {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupExit(d.text(GroupRosterV2Wire.MAX_STATEMENT_BYTES), d.text(86))
        d.end()
        try { validate(value) } catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}
