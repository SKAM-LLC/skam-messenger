package com.skammessenger.history

import com.skammessenger.ratchet.GroupDeliveryStatus

/** The server's signed terminal outcome of one group envelope this device sent (GROUP-V2-SERVER-DESIGN §10), verified under a
 * pinned delivery-status key: the outcome, and what it names of the envelope (the sender epoch, the roster revision and the
 * digest of its exact bytes), which must match the kept send before the outcome is shown for it. */
internal data class DmGroupOutcome(val outcome: String, val epoch: Long, val roster: Long, val digest: String, val at: Long)

/** Version 1: int version, text outcome, long epoch, long roster, text digest, long at. */
internal object DmGroupOutcomeCodec {
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private val HEX = Regex("[0-9a-f]{64}")
    fun validate(value: DmGroupOutcome) {
        demand(value.outcome in GroupDeliveryStatus.OUTCOMES && value.epoch in 1..SAFE && value.roster in 1..SAFE &&
            HEX.matches(value.digest) && value.at in 0..SAFE, VaultError.INVALID)
    }
    fun encode(value: DmGroupOutcome): ByteArray {
        validate(value)
        return VaultFormat.pack { int(VERSION); text(value.outcome); long(value.epoch); long(value.roster); text(value.digest); long(value.at) }
    }
    fun decode(raw: ByteArray): DmGroupOutcome {
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val value = DmGroupOutcome(d.text(32), d.long(), d.long(), d.text(64), d.long())
        d.end()
        try { validate(value) } catch (_: VaultException) { throw VaultException(VaultError.CORRUPT) }
        return value
    }
}
