package com.skammessenger.history

import java.util.IdentityHashMap

/** Native failure-local references and FIRST synchronous close receipts. No SDK,
 * scheduler, writer, callback or account-scope termination is inferred here.
 * Acquire a record before the producer; retain each returned acquisition before
 * validation/cleanup. Do not expose references/faults through a bridge or logs.
 * Records keep those exact references even after the first close returns.
 * A later native adapter must join the captured actors separately, off Main and
 * outside their execution queues, before releasing any private page barrier. */
internal class NativeAccountEntryCloseCapture {
    enum class State { CAPTURING, PENDING, FIRST_CLOSE_RETURNED, FIRST_CLOSE_FAULTED }
    data class Entry(val references:List<Any>,val returned:Boolean,val failure:Throwable?)
    data class Snapshot(val state:State,val entries:List<Entry>)
    internal data class Description(val record:Record,val reference:Any,val value:Any)

    private val monitor=java.lang.Object()
    private val producers=IdentityHashMap<Thread,Int>()
    private val records=ArrayList<Record>()
    private var sealed=false

    /** Own the actual producing stack. Sealing/cancellation cannot conceal late
     * captures by that stack; it only refuses a NEW producer. Nested production
     * on the same exact thread belongs to the existing stack, even after seal. */
    fun <T> producing(body:()->T):T {
        val thread=Thread.currentThread()
        synchronized(monitor) {
            check(!sealed || producers.containsKey(thread)) { "Capture is sealed" }
            producers[thread]=(producers[thread] ?: 0)+1
        }
        try {return body()}
        finally {
            synchronized(monitor) {
                val depth=producers[thread]!!-1
                if(depth==0)producers.remove(thread) else producers[thread]=depth
                monitor.notifyAll()
            }
        }
    }

    fun reserve():Record=synchronized(monitor) {
        requireProducer()
        Record(monitor).also {records.add(it)}
    }

    /** Only ends capture admission, never closes resources or cancels a worker.
     * Existing producing stacks must actually return before a snapshot settles. */
    fun sealCapture()=synchronized(monitor) {sealed=true;monitor.notifyAll()}

    fun snapshot():Snapshot=synchronized(monitor) {snapshotLocked()}

    /** Native producer metadata, read only after all producing/first-close stacks
     * settle. Unknown or missing descriptions are NOT scope proof. */
    internal fun descriptions():List<Description> =synchronized(monitor) {
        records.flatMap {it.descriptionsLocked()}
    }

    internal fun references():List<Pair<Record,Any>> =synchronized(monitor) {
        records.flatMap {record->record.referencesLocked().map {record to it}}
    }
    internal fun nativeRecords():List<Record> =synchronized(monitor) {records.toList()}

    /** Bounded observation of actual FIRST close returns. Off Main, and never on
     * a queue needed by those producers/cleanup actors. Duplicate close, timeout,
     * cancellation or interruption cannot change their receipts. This is not an
     * SDK join; FIRST_CLOSE_RETURNED must not be used as full scope proof. */
    fun awaitFirstReturns(timeoutMillis:Long):Snapshot {
        require(timeoutMillis in 0..60_000)
        val thread=Thread.currentThread()
        val deadline=System.nanoTime()+timeoutMillis*1_000_000
        synchronized(monitor) {
            while(true) {
                if(thread.isInterrupted)throw InterruptedException("Capture wait interrupted")
                check(!producers.containsKey(thread) && records.none {it.running===thread}) {
                    "Cannot wait from the captured producer or cleanup stack"
                }
                val value=snapshotLocked()
                if(value.state==State.FIRST_CLOSE_RETURNED || value.state==State.FIRST_CLOSE_FAULTED)return value
                val remaining=deadline-System.nanoTime()
                if(remaining<=0)return value
                try {monitor.wait(remaining/1_000_000,(remaining%1_000_000).toInt())}
                catch(error:InterruptedException) {thread.interrupt();throw error}
            }
        }
    }

    inner class Record internal constructor(token:Any) {
        init {check(token===monitor) {"Record must be registered by its capture"}}
        private val references=ArrayList<Any>()
        private val descriptions=ArrayList<Description>()
        internal var running:Thread?=null;private set
        private var started=false
        private var returned=false
        private var failure:Throwable?=null
        fun belongsTo(capture:NativeAccountEntryCloseCapture):Boolean=capture===this@NativeAccountEntryCloseCapture

        /** Never calls equals/hashCode, providers, cleanup or user callbacks.
         * Strong exact references are retained beyond receipt completion. */
        fun retain(reference:Any)=synchronized(monitor) {
            requireProducer()
            check(!started) { "Cannot add acquisitions after first cleanup starts" }
            if(references.none {it===reference})references.add(reference)
        }

        /** The first exact closer captures late pending/owner references BEFORE
         * getAndSet/drop cleanup can lose them. A duplicate closer has no such
         * authority. Adding this reference is still not permission to destroy it. */
        fun retainClosing(reference:Any)=synchronized(monitor) {
            check(running===Thread.currentThread() && !returned) { "Requires first cleanup stack" }
            if(references.none {it===reference})references.add(reference)
        }

        /** Atomically retain the subject and its native producer declaration.
         * No provider callback, evidence read, wait or disposal occurs here.
         * The first closer can declare a late acquisition before losing it. */
        internal fun describe(reference:Any,value:Any)=synchronized(monitor) {
            if(started)check(running===Thread.currentThread() && !returned) {"Requires first cleanup stack"}
            else requireProducer()
            if(references.none {it===reference})references.add(reference)
            descriptions.add(Description(this,reference,value))
        }

        /** Nonblocking duplicates preserve legacy close behavior. Their return
         * says NOTHING about the first actor. Only its body terminal updates the
         * receipt; failures remain native even when another close already returned. */
        fun firstClose(body:()->Unit):Boolean {
            synchronized(monitor) {
                if(started)return false
                started=true;running=Thread.currentThread()
            }
            var fault:Throwable?=null
            try {body();return true}
            catch(error:Throwable) {fault=error;throw error}
            finally {
                synchronized(monitor) {
                    failure=fault;returned=true;running=null;monitor.notifyAll()
                }
            }
        }
        internal fun entryLocked()=Entry(references.toList(),returned,failure)
        internal fun descriptionsLocked()=descriptions.toList()
        internal fun referencesLocked()=references.toList()
    }

    private fun requireProducer() {
        check(producers.containsKey(Thread.currentThread())) { "Capture requires its producing stack" }
    }
    private fun snapshotLocked():Snapshot {
        val entries=records.map {it.entryLocked()}
        val state=when {
            !sealed || producers.isNotEmpty()->State.CAPTURING
            entries.any {!it.returned}->State.PENDING
            entries.any {it.failure!=null}->State.FIRST_CLOSE_FAULTED
            else->State.FIRST_CLOSE_RETURNED
        }
        return Snapshot(state,entries)
    }

    companion object {
        /** Independent exact cleanup actions; one fault cannot skip the rest.
         * This does not join asynchronous actors created by those actions. */
        fun closeAll(actions:List<()->Unit>) {
            var first:Throwable?=null
            actions.forEach {action->
                try {action()} catch(error:Throwable) {
                    val previous=first
                    if(previous==null)first=error else if(previous!==error)previous.addSuppressed(error)
                }
            }
            first?.let {throw it}
        }
    }
}
