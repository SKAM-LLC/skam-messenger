package com.skammessenger.ratchet

/** Untrusted read-only recovery of the exact stored recipient ACK, never a delivery decision. */
internal class RawStorageAck(val msgId:Long,val account:String,val device:String,val epoch:Long,
    val ackText:String,val sig:String,val listText:String,val listSig:String,val certText:String,val certSig:String)
internal interface DmV2DeliveryTransport {
    /** null means no proof available on the server, NOT an undelivered/expired conclusion. */
    fun storageAck(device:String,epoch:Long,msgId:Long):RawStorageAck?
}

/** Must participate in the owner's FULL transaction with the exact durable packet and receipt.
 * The caller supplies bindings read from its vault, never from the recovered ACK or a push.
 * No history write or delivery side effect: throwing must roll back any registry updates.
 */
internal object DmV2StorageAcks {
    fun verifyIn(tx:DeviceRegistryTx,raw:RawStorageAck,registry:DeviceRegistry,server:String,
        myAccount:String,myDevice:String,envelope:ByteArray,expectedMsgId:Long,logicalId:String,
        revision:Long,recipientEpoch:Long,now:Long=System.currentTimeMillis()):StorageAck {
        fun need(ok:Boolean,code:String) { if(!ok)throw DeviceIdentityException(code) }
        need(expectedMsgId in 1..9007199254740991L && raw.msgId==expectedMsgId,"receipt")
        val env=DeviceIdentity.parseEnvelope(envelope)
        need(env.server==server && env.fromAccount==myAccount && env.fromDevice==myDevice,"scope")
        need(raw.account==env.toAccount && raw.device==env.toDevice && raw.epoch==recipientEpoch,"recipient")
        need(raw.listText.length in 1..DeviceIdentity.MAX_LIST_BYTES &&
            raw.certText.length in 1..DeviceIdentity.MAX_BYTES && raw.ackText.length in 1..DeviceIdentity.MAX_BYTES,"size")
        val listBytes=raw.listText.toByteArray(Charsets.UTF_8)
        val certBytes=raw.certText.toByteArray(Charsets.UTF_8)
        val ackBytes=raw.ackText.toByteArray(Charsets.UTF_8)
        try {
            need(listBytes.size in 1..DeviceIdentity.MAX_LIST_BYTES &&
                certBytes.size in 1..DeviceIdentity.MAX_BYTES && ackBytes.size in 1..DeviceIdentity.MAX_BYTES,"size")
            registry.acceptListIn(tx,raw.account,listBytes,raw.listSig)
            val cert=registry.acceptCertificateIn(tx,raw.account,certBytes,raw.certSig)
            need(cert.device==raw.device && cert.epoch==recipientEpoch,"epoch")
            val peer=registry.peerDeviceIn(tx,raw.account,raw.device) ?: throw DeviceIdentityException("revoked")
            need(peer.epoch==recipientEpoch && "storage-ack-v1" in cert.capabilities,"capabilities")
            need(cert.issued.toEpochMilli()<=now+300000 && cert.expires.toEpochMilli()>=now-300000,"validity")
            need(DeviceIdentity.verify(DmV2Wire.STORAGE_ACK_DOMAIN,ackBytes,raw.sig,peer.signingKey),"signature")
            val ack=DeviceIdentity.parseStorageAck(ackBytes)
            try {
                need(ack.server==server && ack.account==raw.account && ack.device==raw.device &&
                    ack.epoch==recipientEpoch && ack.peer==myAccount && ack.peerDevice==myDevice,"scope")
                need(ack.envelopeId==env.envelopeId && ack.logicalId==logicalId && ack.revision==revision &&
                    ack.digest==DeviceIdentity.sha256Hex(envelope),"binding")
                return ack
            } catch(failure:Throwable) { ack.bytes.fill(0);throw failure }
        } finally { listBytes.fill(0);certBytes.fill(0);ackBytes.fill(0);env.bytes.fill(0) }
    }
}
