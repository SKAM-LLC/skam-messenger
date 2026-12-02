package com.skammessenger.history

import com.skammessenger.ratchet.IncomingEnvelope

/** Unverified ciphertext and route metadata only; authentication and scope belong to the owner. */
internal data class DmLockedEnvelope(
    val namespace: String,
    val device: String,
    val epoch: Long,
    val incoming: IncomingEnvelope
)

/** DMI1: magic, namespace/device, epoch/msgId/ts, signature, exact UTF-8 envelope bytes.
 * No purpose field, JSON parsing, signature verification or normalization is performed here.
 */
internal object DmLockedEnvelopeCodec {
    const val MAX_BYTES = VaultFormat.MAX_ENVELOPE
    const val HEADER_BYTES = 216
    const val MAX_ENVELOPE_BYTES = MAX_BYTES - HEADER_BYTES
    private const val MAGIC = 0x444D4931
    private const val SAFE = 9007199254740991L
    private val NAMESPACE = Regex("[0-9a-f]{64}")
    private val DEVICE = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val SIGNATURE = Regex("[A-Za-z0-9_-]{85}[AQgw]")

    fun encode(value: DmLockedEnvelope): ByteArray {
        val incoming = value.incoming
        demand(NAMESPACE.matches(value.namespace) && DEVICE.matches(value.device) &&
            value.epoch in 1..SAFE && incoming.msgId in 1..SAFE && incoming.ts in 0..SAFE &&
            SIGNATURE.matches(incoming.sig) && incoming.purpose == null &&
            incoming.envelopeText.length <= MAX_ENVELOPE_BYTES, VaultError.INVALID)
        // Bound characters before allocating strict UTF-8; then enforce its actual byte length.
        val envelope = VaultFormat.utf8(incoming.envelopeText)
        try {
            demand(envelope.size <= MAX_ENVELOPE_BYTES, VaultError.INVALID)
            val encoded = VaultFormat.pack {
                int(MAGIC); text(value.namespace); text(value.device); long(value.epoch)
                long(incoming.msgId); long(incoming.ts); text(incoming.sig); bytes(envelope)
            }
            if (encoded.size !in HEADER_BYTES..MAX_BYTES) {
                encoded.fill(0)
                throw VaultException(VaultError.INVALID)
            }
            return encoded
        } finally { envelope.fill(0) }
    }

    fun decode(bytes: ByteArray): DmLockedEnvelope {
        demand(bytes.size in HEADER_BYTES..MAX_BYTES) // Before parsing/decoded-field allocation.
        val d = VaultFormat.Decoder(bytes)
        demand(d.int() == MAGIC)
        val namespace = d.text(64).also { demand(NAMESPACE.matches(it)) }
        val device = d.text(22).also { demand(DEVICE.matches(it)) }
        val epoch = d.long().also { demand(it in 1..SAFE) }
        val msgId = d.long().also { demand(it in 1..SAFE) }
        val ts = d.long().also { demand(it in 0..SAFE) }
        val sig = d.text(86).also { demand(SIGNATURE.matches(it)) }
        // Decoder.text wipes its temporary bytes on success and every strict UTF-8 failure.
        val envelope = d.text(MAX_ENVELOPE_BYTES)
        d.end()
        return DmLockedEnvelope(namespace, device, epoch, IncomingEnvelope(msgId, envelope, sig, ts, null))
    }
}
