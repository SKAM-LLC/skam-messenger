package com.skammessenger.history

import com.skammessenger.ratchet.DeviceIdentity
import com.skammessenger.ratchet.SentReceipt

/** Transaction-local server admission journal, not recipient storage/delivery evidence. */
internal class NativeDmSendLedger(private val records:DmStateRecords) {
    private val id=DmIdPatterns.ID_16
    private fun scopeKey(f:DmStateFamily,device:String,epoch:Long)=DmStateKey(f,listOf(device,epoch.toString()))
    private fun workKey(logicalId:String,device:String,epoch:Long)=DmStateKey(DmStateFamily.SEND_WORK,listOf(device,epoch.toString(),logicalId))
    private fun <T> read(key:DmStateKey,decode:(ByteArray)->T):T? {
        val raw=records.get(key) ?: return null
        return try { decode(raw) } finally { raw.fill(0) }
    }
    private fun put(key:DmStateKey,raw:ByteArray) { try { records.put(key,raw) } finally { raw.fill(0) } }
    private fun putQueue(v:DmSendQueue)=put(scopeKey(DmStateFamily.SEND_QUEUE,v.device,v.epoch),DmSendQueueCodec.encode(v))
    private fun putWork(v:DmSendWork)=put(workKey(v.logicalId,v.device,v.epoch),DmSendWorkCodec.encode(v))
    private fun scope(device:String,epoch:Long) { DmSendQueueCodec.validate(DmSendQueue(device,epoch,1,emptyList())) }
    /** Seeded only with a genuinely new STAGE_CREATED enrollment in its existing FULL transaction. */
    fun seed(device:String,epoch:Long) {
        scope(device,epoch)
        val ready=records.get(scopeKey(DmStateFamily.SEND_READY,device,epoch))
        val queue=records.get(scopeKey(DmStateFamily.SEND_QUEUE,device,epoch))
        try {
            demand(ready==null && queue==null,VaultError.CORRUPT)
            putQueue(DmSendQueue(device,epoch,1,emptyList()))
            put(scopeKey(DmStateFamily.SEND_READY,device,epoch),byteArrayOf(1))
        } finally { ready?.fill(0);queue?.fill(0) }
    }
    private fun readWork(logicalId:String,device:String,epoch:Long):DmSendWork?=
        read(workKey(logicalId,device,epoch),DmSendWorkCodec::decode)?.also {
            demand(it.logicalId==logicalId && it.device==device && it.epoch==epoch,VaultError.CORRUPT)
        }
    fun queue(device:String,epoch:Long):DmSendQueue {
        scope(device,epoch)
        val ready=read(scopeKey(DmStateFamily.SEND_READY,device,epoch)) {
            demand(it.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);true
        }
        val queue=read(scopeKey(DmStateFamily.SEND_QUEUE,device,epoch),DmSendQueueCodec::decode)
        if(ready==null && queue==null)throw VaultException(VaultError.UNAVAILABLE)
        demand(ready!=null && queue!=null,VaultError.CORRUPT)
        val saved=queue ?: throw VaultException(VaultError.CORRUPT)
        demand(saved.device==device && saved.epoch==epoch,VaultError.CORRUPT)
        for(entry in saved.entries) {
            val work=readWork(entry.logicalId,device,epoch) ?: throw VaultException(VaultError.CORRUPT)
            demand(!work.settled && work.sequence==entry.sequence,VaultError.CORRUPT)
        }
        return saved
    }
    private fun workIn(queue:DmSendQueue,logicalId:String):DmSendWork? {
        val saved=readWork(logicalId,queue.device,queue.epoch)
        val entry=queue.entries.singleOrNull { it.logicalId==logicalId }
        if(saved==null)demand(entry==null,VaultError.CORRUPT)
        else {
            demand(saved.sequence<queue.nextSequence,VaultError.CORRUPT)
            if(saved.settled)demand(entry==null,VaultError.CORRUPT)
            else demand(entry==DmSendEntry(saved.sequence,logicalId),VaultError.CORRUPT)
        }
        return saved
    }
    fun work(logicalId:String,device:String,epoch:Long):DmSendWork? {
        demand(id.matches(logicalId),VaultError.INVALID)
        return workIn(queue(device,epoch),logicalId)
    }
    private fun manifestDigest(plan:DmFanoutManifest):String {
        val raw=DmFanoutCodec.encode(plan)
        return try { DeviceIdentity.sha256Hex(raw) } finally { raw.fill(0) }
    }
    private fun match(work:DmSendWork,plan:DmFanoutManifest,error:VaultError) {
        demand(work.logicalId==plan.key && work.device==plan.fromDevice && work.epoch==plan.fromEpoch &&
            work.admissions.size==plan.targets.size && work.manifestDigest==manifestDigest(plan),error)
    }
    fun requireManifest(work:DmSendWork,plan:DmFanoutManifest) { match(work,plan,VaultError.CORRUPT) }
    fun enqueue(plan:DmFanoutManifest):DmSendWork {
        DmFanoutCodec.validate(plan)
        val queue=queue(plan.fromDevice,plan.fromEpoch)
        workIn(queue,plan.key)?.let { match(it,plan,VaultError.CONFLICT);return it }
        demand(queue.entries.size<DmSendQueueCodec.MAX_ENTRIES && queue.nextSequence<9007199254740991L,VaultError.FULL)
        val work=DmSendWork(plan.key,plan.fromDevice,plan.fromEpoch,manifestDigest(plan),queue.nextSequence,List(plan.targets.size) { null })
        putWork(work)
        putQueue(queue.copy(nextSequence=queue.nextSequence+1,entries=queue.entries+DmSendEntry(work.sequence,work.logicalId)))
        return work
    }
    fun confirm(plan:DmFanoutManifest,index:Int,receipt:SentReceipt):DmSendWork {
        demand(index in plan.targets.indices,VaultError.INVALID)
        val queue=queue(plan.fromDevice,plan.fromEpoch) // Reread current state, never a pre-HTTP snapshot.
        val saved=workIn(queue,plan.key) ?: throw VaultException(VaultError.CORRUPT)
        match(saved,plan,VaultError.CORRUPT)
        val admission=DmSendAdmission(receipt.msgId,receipt.ts)
        val admissions=saved.admissions.toMutableList()
        admissions[index]?.let { demand(it==admission,VaultError.CONFLICT);return saved }
        demand(saved.refusal(index)==null,VaultError.CONFLICT)
        admissions[index]=admission
        val updated=saved.copy(admissions=admissions)
        DmSendWorkCodec.validate(updated)
        putWork(updated)
        if(updated.settled)putQueue(queue.copy(entries=queue.entries.filterNot { it.logicalId==saved.logicalId }))
        return updated
    }
    /** The server refused target [index] for good ([reason], its exact text): the target ends without an admission, and the
     * fanout leaves the queue once nothing is left to send. The same refusal again changes nothing. */
    fun refuse(plan:DmFanoutManifest,index:Int,reason:String):DmSendWork {
        demand(index in plan.targets.indices,VaultError.INVALID)
        val queue=queue(plan.fromDevice,plan.fromEpoch) // Reread current state, never a pre-HTTP snapshot.
        val saved=workIn(queue,plan.key) ?: throw VaultException(VaultError.CORRUPT)
        match(saved,plan,VaultError.CORRUPT)
        saved.refusal(index)?.let { demand(it==reason,VaultError.CONFLICT);return saved }
        demand(saved.admissions[index]==null,VaultError.CONFLICT)
        val updated=saved.refused(index,reason)
        DmSendWorkCodec.validate(updated)
        putWork(updated)
        if(updated.settled)putQueue(queue.copy(entries=queue.entries.filterNot { it.logicalId==saved.logicalId }))
        return updated
    }
}
