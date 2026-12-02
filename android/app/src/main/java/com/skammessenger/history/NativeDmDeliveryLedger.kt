package com.skammessenger.history

/** Recovery index only, in the owner's encrypted DmStateRecords namespace.
 * The caller's FULL transaction owns these writes, fresh-enrollment admission and all source/proof
 * checks. This index grants no delivery authority and never starts a transaction or inspects proofs.
 */
internal class NativeDmDeliveryLedger(private val records:DmStateRecords) {
    private val id=DmIdPatterns.ID_16
    private fun scopeKey(family:DmStateFamily,device:String,epoch:Long)=
        DmStateKey(family,listOf(device,epoch.toString()))
    private fun validateScope(device:String,epoch:Long) {
        DmDeliveryQueueCodec.validate(DmDeliveryQueue(device,epoch,1,emptyList()))
    }
    private fun <T> read(key:DmStateKey,decode:(ByteArray)->T):T? {
        val raw=records.get(key) ?: return null
        return try { decode(raw) } finally { raw.fill(0) }
    }
    private fun put(key:DmStateKey,raw:ByteArray) {
        try { records.put(key,raw) } finally { raw.fill(0) }
    }
    private fun putQueue(queue:DmDeliveryQueue)=
        put(scopeKey(DmStateFamily.DELIVERY_QUEUE,queue.device,queue.epoch),DmDeliveryQueueCodec.encode(queue))

    /** Only for genuinely fresh enrollment, inside its existing FULL transaction. Never repairs. */
    fun seed(device:String,epoch:Long) {
        validateScope(device,epoch)
        val ready=records.get(scopeKey(DmStateFamily.DELIVERY_READY,device,epoch))
        var queued:ByteArray?=null
        try {
            queued=records.get(scopeKey(DmStateFamily.DELIVERY_QUEUE,device,epoch))
            demand(ready==null && queued==null,VaultError.CORRUPT)
            putQueue(DmDeliveryQueue(device,epoch,1,emptyList()))
            put(scopeKey(DmStateFamily.DELIVERY_READY,device,epoch),byteArrayOf(1))
        } finally { ready?.fill(0);queued?.fill(0) }
    }

    fun queue(device:String,epoch:Long):DmDeliveryQueue {
        validateScope(device,epoch)
        val ready=read(scopeKey(DmStateFamily.DELIVERY_READY,device,epoch)) {
            demand(it.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);true
        }
        val queue=read(scopeKey(DmStateFamily.DELIVERY_QUEUE,device,epoch),DmDeliveryQueueCodec::decode)
        if(ready==null && queue==null)throw VaultException(VaultError.UNAVAILABLE)
        demand(ready!=null && queue!=null,VaultError.CORRUPT)
        val saved=queue ?: throw VaultException(VaultError.CORRUPT)
        demand(saved.device==device && saved.epoch==epoch,VaultError.CORRUPT)
        return saved
    }

    fun enqueue(logicalId:String,device:String,epoch:Long):DmDeliveryEntry {
        demand(id.matches(logicalId),VaultError.INVALID)
        val queue=queue(device,epoch)
        queue.entries.singleOrNull { it.logicalId==logicalId }?.let { return it }
        demand(queue.entries.size<DmDeliveryQueueCodec.MAX_ENTRIES &&
            queue.nextSequence<9007199254740991L,VaultError.FULL)
        val entry=DmDeliveryEntry(queue.nextSequence,logicalId)
        putQueue(queue.copy(nextSequence=queue.nextSequence+1,entries=queue.entries+entry))
        return entry
    }

    fun remove(logicalId:String,device:String,epoch:Long) {
        demand(id.matches(logicalId),VaultError.INVALID)
        val queue=queue(device,epoch) // Read current state; an earlier dispatch snapshot may omit new entries.
        val entry=queue.entries.singleOrNull { it.logicalId==logicalId } ?: return
        putQueue(queue.copy(entries=queue.entries.filterNot { it==entry }))
    }
}
