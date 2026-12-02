package com.skammessenger.history

import com.skammessenger.ratchet.RawStorageAck

/** Durable metadata shape only. Authentication, scope and authority are checked by the owner
 * with DmV2StorageAcks in its FULL transaction; this codec grants none of them.
 */
internal data class DmDeliveryProof(val receivedAt: Long, val raw: RawStorageAck)

/** Version 1: int version, long receivedAt/msgId, text account/device, long epoch,
 * text ackText/sig/listText/listSig/certText/certSig. Signed strings retain their exact bytes.
 */
internal object DmDeliveryProofCodec {
    const val MAX_BYTES = 18432
    private const val VERSION = 1
    private const val SAFE = 9007199254740991L
    private const val MAX_EPOCH = 1000000000L
    private const val MAX_SIGNED_TEXT = 4096
    private const val MAX_LIST_TEXT = 8192
    private val ACCOUNT = Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val DEVICE = Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val SIGNATURE = Regex("[A-Za-z0-9_-]{86}")

    private fun signedText(value: String, maximum: Int) {
        demand(value.length in 1..maximum, VaultError.INVALID) // Before any UTF-8 allocation.
        VaultFormat.textBound(value, maximum)
    }

    fun validate(value: DmDeliveryProof) {
        val r = value.raw
        demand(value.receivedAt in 0..SAFE && r.msgId in 1..SAFE && r.epoch in 1..MAX_EPOCH &&
            ACCOUNT.matches(r.account) && DEVICE.matches(r.device) &&
            SIGNATURE.matches(r.sig) && SIGNATURE.matches(r.listSig) && SIGNATURE.matches(r.certSig),
            VaultError.INVALID)
        signedText(r.ackText, MAX_SIGNED_TEXT)
        signedText(r.listText, MAX_LIST_TEXT)
        signedText(r.certText, MAX_SIGNED_TEXT)
    }

    fun encode(value: DmDeliveryProof): ByteArray {
        validate(value)
        val r = value.raw
        val encoded = VaultFormat.pack {
            int(VERSION); long(value.receivedAt); long(r.msgId)
            text(r.account); text(r.device); long(r.epoch)
            text(r.ackText); text(r.sig); text(r.listText); text(r.listSig)
            text(r.certText); text(r.certSig)
        }
        if (encoded.size !in 1..MAX_BYTES) {
            encoded.fill(0)
            throw VaultException(VaultError.INVALID)
        }
        return encoded
    }

    private fun nonempty(d: VaultFormat.Decoder, maximum: Int): String =
        d.text(maximum).also { demand(it.isNotEmpty()) }

    fun decode(raw: ByteArray): DmDeliveryProof {
        demand(raw.size in 1..MAX_BYTES) // Before parsing or allocating decoded fields.
        val d = VaultFormat.Decoder(raw)
        demand(d.int() == VERSION)
        val receivedAt = d.long().also { demand(it in 0..SAFE) }
        val msgId = d.long().also { demand(it in 1..SAFE) }
        val account = d.text(43).also { demand(ACCOUNT.matches(it)) }
        val device = d.text(22).also { demand(DEVICE.matches(it)) }
        val epoch = d.long().also { demand(it in 1..MAX_EPOCH) }
        val ackText = nonempty(d, MAX_SIGNED_TEXT)
        val sig = d.text(86).also { demand(SIGNATURE.matches(it)) }
        val listText = nonempty(d, MAX_LIST_TEXT)
        val listSig = d.text(86).also { demand(SIGNATURE.matches(it)) }
        val certText = nonempty(d, MAX_SIGNED_TEXT)
        val certSig = d.text(86).also { demand(SIGNATURE.matches(it)) }
        d.end()
        return DmDeliveryProof(receivedAt, RawStorageAck(msgId, account, device, epoch,
            ackText, sig, listText, listSig, certText, certSig))
    }
}
