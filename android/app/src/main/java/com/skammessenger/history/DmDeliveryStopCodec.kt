package com.skammessenger.history

internal enum class DmDeliveryStopReason(val code:Int) {
    LOCAL_WINDOW_ENDED(1), RECIPIENT_REVOKED(2)
}

/** Recovery-stop metadata only. The native owner seals generation and verifies admission, scope
 * and any revocation evidence. This shape is neither a storage proof nor delivery authority.
 */
internal data class DmDeliveryStop(
    val sourceDevice:String,
    val sourceEpoch:Long,
    val logicalId:String,
    val index:Int,
    val manifestDigest:String,
    val envelopeId:String,
    val envelopeDigest:String,
    val account:String,
    val device:String,
    val epoch:Long,
    val msgId:Long,
    val admittedAt:Long,
    val stoppedAt:Long,
    val reason:DmDeliveryStopReason,
    val listText:String?=null,
    val listSig:String?=null
)

/** V1: int version, declaration-order fields with int reason.code, then int list-pair presence
 * (exactly 0/1); 1 is followed by text listText/listSig. Strings are never parsed or normalized.
 * Signature validation here concerns only its canonical encoding, not authenticity or authority.
 */
internal object DmDeliveryStopCodec {
    const val MAX_BYTES=10240
    private const val MAX_LIST_BYTES=8192
    private const val VERSION=1
    private const val SAFE=9007199254740991L
    private const val MAX_EPOCH=1000000000L
    private const val LOCAL_WINDOW_MS=604800000L
    private val ID=Regex("[A-Za-z0-9_-]{21}[AQgw]")
    private val ACCOUNT=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private val DIGEST=Regex("[0-9a-f]{64}")
    private val SIGNATURE=Regex("[A-Za-z0-9_-]{85}[AQgw]")

    private fun validateFields(value:DmDeliveryStop,error:VaultError) {
        demand(ID.matches(value.sourceDevice) && ID.matches(value.logicalId) &&
            ID.matches(value.envelopeId) && ID.matches(value.device) && ACCOUNT.matches(value.account) &&
            DIGEST.matches(value.manifestDigest) && DIGEST.matches(value.envelopeDigest) &&
            value.sourceEpoch in 1..MAX_EPOCH && value.epoch in 1..MAX_EPOCH &&
            value.index in 0..62 && value.msgId in 1..SAFE &&
            value.admittedAt in 0..SAFE && value.stoppedAt in 0..SAFE,error)
        when(value.reason) {
            DmDeliveryStopReason.LOCAL_WINDOW_ENDED->demand(value.listText==null && value.listSig==null &&
                value.stoppedAt>=value.admittedAt && value.stoppedAt-value.admittedAt>=LOCAL_WINDOW_MS,error)
            DmDeliveryStopReason.RECIPIENT_REVOKED-> {
                val list=value.listText;val signature=value.listSig
                demand(list!=null && list.length in 1..MAX_LIST_BYTES &&
                    signature!=null && SIGNATURE.matches(signature),error)
            }
        }
    }
    fun validate(value:DmDeliveryStop) {
        validateFields(value,VaultError.INVALID) // Includes char bounds before UTF-8 allocation.
        value.listText?.let { VaultFormat.textBound(it,MAX_LIST_BYTES) }
    }
    fun encode(value:DmDeliveryStop):ByteArray {
        validate(value)
        val raw=VaultFormat.pack {
            int(VERSION);text(value.sourceDevice);long(value.sourceEpoch);text(value.logicalId)
            int(value.index);text(value.manifestDigest);text(value.envelopeId);text(value.envelopeDigest)
            text(value.account);text(value.device);long(value.epoch);long(value.msgId)
            long(value.admittedAt);long(value.stoppedAt);int(value.reason.code)
            val list=value.listText
            int(if(list==null)0 else 1)
            if(list!=null) { text(list);text(value.listSig ?: throw VaultException(VaultError.INVALID)) }
        }
        if(raw.size !in 1..MAX_BYTES) { raw.fill(0);throw VaultException(VaultError.INVALID) }
        return raw
    }
    fun decode(raw:ByteArray):DmDeliveryStop {
        demand(raw.size in 1..MAX_BYTES) // Before parsing or allocating decoded fields.
        val d=VaultFormat.Decoder(raw)
        demand(d.int()==VERSION)
        val sourceDevice=d.text(22);val sourceEpoch=d.long();val logicalId=d.text(22)
        val index=d.int();val manifestDigest=d.text(64);val envelopeId=d.text(22);val envelopeDigest=d.text(64)
        val account=d.text(43);val device=d.text(22);val epoch=d.long();val msgId=d.long()
        val admittedAt=d.long();val stoppedAt=d.long();val code=d.int()
        val reason=DmDeliveryStopReason.values().firstOrNull { it.code==code } ?: throw VaultException(VaultError.CORRUPT)
        val pair=d.int()
        demand(pair in 0..1 && pair==(if(reason==DmDeliveryStopReason.RECIPIENT_REVOKED)1 else 0))
        val list=if(pair==1)d.text(MAX_LIST_BYTES) else null
        val signature=if(pair==1)d.text(86) else null
        d.end()
        return DmDeliveryStop(sourceDevice,sourceEpoch,logicalId,index,manifestDigest,envelopeId,envelopeDigest,
            account,device,epoch,msgId,admittedAt,stoppedAt,reason,list,signature).also {
            validateFields(it,VaultError.CORRUPT) // Decoder already checked strict UTF-8/byte bounds.
        }
    }
}
