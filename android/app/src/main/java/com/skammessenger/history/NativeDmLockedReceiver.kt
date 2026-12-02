package com.skammessenger.history

import com.skammessenger.ratchet.IncomingEnvelope
import java.io.Closeable

/** Only an untrusted envelope rejection, never a server-identity or storage failure. */
internal class DmInboxMessageRejected:RuntimeException("Invalid sealed DM payload")

/** Write-only capability minted while this explicit slot is open. Holds NO account/Olm/history secret.
 * Queueing is unverified custody, never a receipt or a network operation. Store/slot/permit revocation
 * is checked on every FULL write, including after lock. Reopening/selecting a slot revokes it.
 */
internal class NativeDmLockedReceiver internal constructor(
    private val history:NativeHistoryStore, private val permit:InboxPermit,
    private val namespace:String, private val device:String, private val epoch:Long,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,private val nativeCreator:Any?=null,
):Closeable {
    private val nativeWork=nativeCreator?.let {creator->
        check(nativeClose!=null) { "Observed receiver requires captured cleanup ownership" }
        NativeAccountEntryReceiverWork(this,creator,history,permit)
    }
    fun queue(raw:IncomingEnvelope):InboxQueued {
        val work=nativeWork
        return if(work==null)synchronized(this) {queueOwned(raw)}
        else work.queue {synchronized(this) {queueOwned(raw)}}
    }
    private fun queueOwned(raw:IncomingEnvelope):InboxQueued {
        val bytes=DmLockedEnvelopeCodec.encode(DmLockedEnvelope(namespace,device,epoch,raw))
        return try { history.queueLocked(permit,bytes) } finally { bytes.fill(0) }
    }
    internal fun observedBy(capture:NativeAccountEntryCloseCapture,creator:NativeDmRuntime)=
        nativeClose?.belongsTo(capture)==true && nativeCreator===creator
    override fun close() {
        val work=nativeWork;val receipt=nativeClose
        if(work!=null)work.close {
            check(receipt!!.firstClose {history.revokeReceivePermit(permit)}) {
                "Observed receiver lost first-revoker ownership"
            }
        } else if(receipt!=null)receipt.firstClose {history.revokeReceivePermit(permit)}
        else history.revokeReceivePermit(permit)
    }
    /** Native producer only, before final access recheck/publication. Borrowed
     * history/creator are never closed here; this receiver owns its exact permit. */
    internal fun describeNative(capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,creator:Any) {
        val receipt=nativeClose ?: error("Receiver is not captured")
        check(receipt.belongsTo(capture)) { "Requires exact receiver capture" }
        val work=nativeWork ?: error("Receiver stacks are not observed")
        val receiverPorts=work.ports(drain,this,creator)
        val permitPorts=work.ports(drain,permit,creator)
        val producer=drain.producer(receipt,creator)
        producer.borrowed(history);producer.borrowed(creator)
        producer.owned(this,receiverPorts);producer.owned(permit,permitPorts)
    }
}

/** Native-only, session-bound ticket to one authenticated sealed row. No plaintext/history keys.
 * The final receive transaction rechecks the row's exact box AND payload before consuming it.
 */
internal class NativeDmInboxItem internal constructor(
    internal val owner:Any, internal val session:HistorySession, internal val namespace:HistoryNamespace,
    internal val id:String, internal val payload:ByteArray, internal val boxDigest:ByteArray,
):Closeable {
    internal var closed=false;private set
    @Synchronized override fun close() { closed=true;payload.fill(0);boxDigest.fill(0) }
}
