package com.skammessenger.history

/** Transaction-local metadata journal in the owner's encrypted DmStateRecords namespace.
 * Never starts a transaction or performs network work. The caller's FULL transaction owns all writes.
 * This journal does NOT prove source authorization, canonical history admission or a server ACK;
 * the flow must prove those separately before dispatch and before confirming committed acceptance.
 */
internal class NativeDmAckLedger(private val records:DmStateRecords) {
    /** In a run of receives in one commit (NativeDmMessageFlow.receiveTexts) the
     * index was read and written whole by every receive - a run of 100 wrote it 100 times, each a larger record. While a run's
     * thread holds one of these, the index of its scopes lives here: read once, changed here, written once by [flushDeferred]
     * inside the same commit. The run takes a [snapshot] before each receive and [restore]s it when that receive's savepoint
     * is undone, so what is here always matches the work records the commit holds. */
    internal class Deferred {
        private val queues=HashMap<Pair<String,Long>,DmAckQueue>()
        private val dirty=HashSet<Pair<String,Long>>()
        internal fun get(device:String,epoch:Long)=queues[device to epoch]
        internal fun keep(queue:DmAckQueue) { queues[queue.device to queue.epoch]=queue }
        internal fun change(queue:DmAckQueue) { keep(queue);dirty.add(queue.device to queue.epoch) }
        internal fun take():List<DmAckQueue> = dirty.mapNotNull { queues[it] }.also { dirty.clear() }
        /** What is here now (the queues are immutable): [restore] puts it back. */
        fun snapshot():Pair<Map<Pair<String,Long>,DmAckQueue>,Set<Pair<String,Long>>> = HashMap(queues) to HashSet(dirty)
        fun restore(mark:Pair<Map<Pair<String,Long>,DmAckQueue>,Set<Pair<String,Long>>>) {
            queues.clear();queues.putAll(mark.first);dirty.clear();dirty.addAll(mark.second)
        }
    }
    companion object {
        /** The run's [Deferred] on the thread receiving it; null everywhere else (the index is read and written as stored). */
        val deferred=ThreadLocal<Deferred?>()
    }
    /** The deferred index of this thread's run, written into this transaction (the run's last, inside its commit). */
    fun flushDeferred() { deferred.get()?.take()?.forEach { putQueueStored(it) } }
    private fun scopeKey(family:DmStateFamily,device:String,epoch:Long)=
        DmStateKey(family,listOf(device,epoch.toString()))
    private fun workKey(key:String,device:String,epoch:Long)=
        DmStateKey(DmStateFamily.ACK_WORK,listOf(device,epoch.toString(),key))
    private fun validateScope(device:String,epoch:Long) {
        DmAckQueueCodec.validate(DmAckQueue(device,epoch,emptyList()))
    }
    private fun <T> read(key:DmStateKey,decode:(ByteArray)->T):T? {
        val raw=records.get(key) ?: return null
        return try { decode(raw) } finally { raw.fill(0) }
    }
    private fun put(key:DmStateKey,raw:ByteArray) {
        try { records.put(key,raw) } finally { raw.fill(0) }
    }
    /** Called only for a genuinely new STAGE_CREATED enrollment, inside that same FULL transaction. */
    fun seed(device:String,epoch:Long) {
        validateScope(device,epoch)
        val ready=records.get(scopeKey(DmStateFamily.ACK_READY,device,epoch))
        var queued:ByteArray?=null
        try {
            queued=records.get(scopeKey(DmStateFamily.ACK_QUEUE,device,epoch))
            demand(ready==null && queued==null,VaultError.CORRUPT)
            putQueue(DmAckQueue(device,epoch,emptyList()))
            put(scopeKey(DmStateFamily.ACK_READY,device,epoch),byteArrayOf(1))
        } finally { ready?.fill(0);queued?.fill(0) }
    }
    private fun readWork(key:String,device:String,epoch:Long):DmAckWork? =
        read(workKey(key,device,epoch),DmAckWorkCodec::decode)?.also {
            demand(it.receiptKey==key && it.device==device && it.epoch==epoch,VaultError.CORRUPT)
        }
    /** Every indexed entry must name exactly one matching PENDING work record. No repair or import. */
    fun queue(device:String,epoch:Long):DmAckQueue {
        val saved=readQueue(device,epoch)
        for(entry in saved.entries) {
            val work=readWork(entry.receiptKey,device,epoch) ?: throw VaultException(VaultError.CORRUPT)
            demand(work.status==DmAckStatus.PENDING && work.msgId==entry.msgId,VaultError.CORRUPT)
        }
        return saved
    }
    /** The queue index alone. S23 2026-11-20: [work], [enqueue] and [settle] read every entry's record through [queue] - three
     * or four times per message, each decrypting up to 128 records - and a page of 25 waiting acks made each ack ~0.4 s.
     * They check the one record they touch ([workIn]); the whole index is still checked wherever it is read as a whole. */
    fun index(device:String,epoch:Long):DmAckQueue=readQueue(device,epoch)
    private fun readQueue(device:String,epoch:Long):DmAckQueue {
        val run=deferred.get() ?: return readQueueStored(device,epoch)
        run.get(device,epoch)?.let { return it }
        return readQueueStored(device,epoch).also { run.keep(it) }
    }
    private fun readQueueStored(device:String,epoch:Long):DmAckQueue {
        validateScope(device,epoch)
        val ready=read(scopeKey(DmStateFamily.ACK_READY,device,epoch)) {
            demand(it.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);true
        }
        val queue=read(scopeKey(DmStateFamily.ACK_QUEUE,device,epoch),DmAckQueueCodec::decode)
        if(ready==null && queue==null)throw VaultException(VaultError.UNAVAILABLE)
        demand(ready!=null && queue!=null,VaultError.CORRUPT)
        val saved=queue ?: throw VaultException(VaultError.CORRUPT)
        demand(saved.device==device && saved.epoch==epoch,VaultError.CORRUPT)
        return saved
    }
    private fun membership(queue:DmAckQueue,work:DmAckWork) {
        val byKey=queue.entries.singleOrNull { it.receiptKey==work.receiptKey }
        val byId=queue.entries.singleOrNull { it.msgId==work.msgId }
        if(work.status==DmAckStatus.PENDING) {
            val expected=DmAckEntry(work.msgId,work.receiptKey)
            demand(byKey==expected && byId==expected,VaultError.CORRUPT)
        } else demand(byKey==null && byId==null,VaultError.CORRUPT)
    }
    private fun workIn(queue:DmAckQueue,key:String):DmAckWork? {
        val saved=readWork(key,queue.device,queue.epoch)
        if(saved==null)demand(queue.entries.none { it.receiptKey==key },VaultError.CORRUPT)
        else membership(queue,saved)
        return saved
    }
    fun work(key:String,device:String,epoch:Long):DmAckWork? {
        // Validate the requested receipt key even when no persisted work exists.
        DmAckWorkCodec.validate(DmAckWork(1,key,device,epoch,DmAckStatus.PENDING))
        return workIn(readQueue(device,epoch),key)
    }
    private fun immutableMatch(saved:DmAckWork,requested:DmAckWork) {
        demand(saved.msgId==requested.msgId && saved.receiptKey==requested.receiptKey &&
            saved.device==requested.device && saved.epoch==requested.epoch,VaultError.CONFLICT)
    }
    /** [checked]: the caller proved [queue] storable itself (see [enqueue]) - not encoded again here. */
    private fun putQueue(queue:DmAckQueue,checked:Boolean=false) {
        val run=deferred.get()
        // Encoded (and so validated) now, as when written: a queue that could not be stored is refused at once.
        if(run!=null) { if(!checked)DmAckQueueCodec.encode(queue).fill(0);run.change(queue) } else putQueueStored(queue)
    }
    private fun putQueueStored(queue:DmAckQueue)=
        put(scopeKey(DmStateFamily.ACK_QUEUE,queue.device,queue.epoch),DmAckQueueCodec.encode(queue))
    private fun putWork(work:DmAckWork)=
        put(workKey(work.receiptKey,work.device,work.epoch),DmAckWorkCodec.encode(work))
    fun enqueue(work:DmAckWork):DmAckWork {
        DmAckWorkCodec.validate(work)
        demand(work.status==DmAckStatus.PENDING,VaultError.INVALID)
        val queue=readQueue(work.device,work.epoch)
        workIn(queue,work.receiptKey)?.let { saved ->
            immutableMatch(saved,work)
            return saved // CONFIRMED never requeues, even when every pending slot is occupied.
        }
        demand(queue.entries.none { it.msgId==work.msgId || it.receiptKey==work.receiptKey },VaultError.CONFLICT)
        demand(queue.entries.size<DmAckQueueCodec.MAX_ENTRIES,VaultError.FULL)
        // The new entry goes in at its place. The index was valid, the
        // work is validated above, its msgId and key are new and at most MAX_ENTRIES entries of at most MAX_RECEIPT_BYTES keys
        // always fit MAX_BYTES - so it stays storable; its one write at the run's end encodes and checks it whole.
        val at=queue.entries.binarySearch { it.msgId.compareTo(work.msgId) }.let { if(it<0)-it-1 else throw VaultException(VaultError.CONFLICT) }
        val entries=ArrayList<DmAckEntry>(queue.entries.size+1)
        entries.addAll(queue.entries.subList(0,at));entries.add(DmAckEntry(work.msgId,work.receiptKey))
        entries.addAll(queue.entries.subList(at,queue.entries.size))
        putWork(work);putQueue(queue.copy(entries=java.util.Collections.unmodifiableList(entries)),checked=true)
        return work
    }
    fun confirm(work:DmAckWork):DmAckWork=settle(work,DmAckStatus.CONFIRMED)
    /** [confirm] for several works of one device and epoch. Each work is checked exactly as [settle] checks it,
     * against the index as the ones before it left it; the index is written once, at the end. */
    fun confirmAll(works:List<DmAckWork>):List<DmAckWork> {
        if(works.isEmpty())return emptyList()
        val device=works[0].device;val epoch=works[0].epoch
        var queue=readQueue(device,epoch)
        var changed=false
        val out=works.map { work ->
            DmAckWorkCodec.validate(work)
            demand(work.device==device && work.epoch==epoch,VaultError.INVALID)
            val saved=workIn(queue,work.receiptKey) ?: throw VaultException(VaultError.CORRUPT)
            immutableMatch(saved,work)
            if(saved.status!=DmAckStatus.PENDING)saved
            else {
                val settled=saved.copy(status=DmAckStatus.CONFIRMED)
                val target=DmAckEntry(saved.msgId,saved.receiptKey)
                putWork(settled);queue=queue.copy(entries=queue.entries.filterNot { it==target });changed=true
                settled
            }
        }
        if(changed)putQueue(queue)
        return out
    }
    /** The server no longer holds the envelope: the work ends without a delivery. */
    fun gone(work:DmAckWork):DmAckWork=settle(work,DmAckStatus.GONE)
    /** A settled work keeps its first terminal state; only PENDING moves, and leaves the queue in the same write. */
    private fun settle(work:DmAckWork,status:DmAckStatus):DmAckWork {
        DmAckWorkCodec.validate(work)
        // Always reread the current queue; an HTTP-era snapshot may omit newly accepted work.
        val queue=readQueue(work.device,work.epoch)
        val saved=workIn(queue,work.receiptKey) ?: throw VaultException(VaultError.CORRUPT)
        immutableMatch(saved,work)
        if(saved.status!=DmAckStatus.PENDING)return saved
        val settled=saved.copy(status=status)
        val target=DmAckEntry(saved.msgId,saved.receiptKey)
        putWork(settled);putQueue(queue.copy(entries=queue.entries.filterNot { it==target }))
        return settled
    }
}
