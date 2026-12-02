package com.skammessenger.history

import java.util.IdentityHashMap

/** Mandatory native observation, never a resource closer or an auth/admission
 * authority. Reuses capture/actor receipts; it owns no completion state machine.
 * Each producer declares exact subjects before postchecks/ownership loss. Ports
 * must fence further admission and observe ALL actual stacks/physical actors of
 * their named domain, including faults. JS/status/duplicate close are not ports.
 * No full-scope binding may be installed while any provider remains unknown. */
internal class NativeAccountEntryScopeDrain(
    private val capture:NativeAccountEntryCloseCapture,
    private val root:Any,
    private val waitAllowed:()->Boolean,
) {
    enum class Kind { READS, WRITER, RECEIVER, LIFECYCLE, WORKER }
    enum class State { COMPLETE, PENDING, UNKNOWN, FAULTED, REFUSED }
    data class Observation(val returned:Boolean,val failures:List<Throwable> =emptyList())
    /** [unknown]: why the state is UNKNOWN (which check failed, which domains had no port); metadata for the log only. */
    data class Result(val state:State,val allReturned:Boolean,val failures:List<Throwable>,val unknown:String="") {
        val successful:Boolean get()=state==State.COMPLETE
    }
    private enum class Role { BORROWED, OWNED, TRANSFERRED }
    private val token=Any()
    private val waitMonitors=ArrayList<Any>()
    /** Native providers may only strengthen this issuer's wait policy. Register
     * their exact actor monitor BEFORE acquisition; no selector or join authority. */
    internal fun forbidWaitFromMonitor(monitor:Any) {
        synchronized(waitMonitors) {if(waitMonitors.none {it===monitor})waitMonitors.add(monitor)}
    }
    private fun mayWait():Boolean = waitAllowed() &&
        synchronized(waitMonitors) {waitMonitors.none {Thread.holdsLock(it)}}

    /** Native continuation may join exact local actors BEFORE taking a file
     * lease. Reuse THIS issuer's mandatory queue/monitor policy, never a default
     * or a caller-supplied replacement. This grants no domain proof. */
    internal fun requireWaitAllowed() {
        if(Thread.currentThread().isInterrupted)throw InterruptedException("Native observation interrupted")
        check(mayWait()) {"Native observation forbidden on this queue/monitor"}
    }

    class Port private constructor(
        private val token:Any,private val creator:Any,private val subject:Any,internal val kind:Kind,
        internal val await:(Long)->Observation,internal val read:()->Observation,
    ) {
        internal fun matches(scope:Any,creator:Any,subject:Any)=
            token===scope && this.creator===creator && this.subject===subject
        companion object {
            internal fun make(token:Any,creator:Any,subject:Any,kind:Kind,
                await:(Long)->Observation,read:()->Observation)=Port(token,creator,subject,kind,await,read)
        }
    }
    private class Description(val token:Any,val record:NativeAccountEntryCloseCapture.Record,
        val creator:Any,val subject:Any,val role:Role,val ports:List<Port>,val recipient:Any?)

    /** Resource-specific native ports must capture this subject/creator, never
     * look up the current owner. Both callbacks run outside capture monitors.
     * read is nonblocking. await consumes ONLY its supplied remaining budget.
     * An implementation throwing/returning after possible actor start is not a
     * terminal proof. Receiver/writer implementations are mandatory, no default. */
    fun <R:Any> port(subject:R,creator:Any,kind:Kind,
        await:(R,Long)->Observation,read:(R)->Observation):Port =
        Port.make(token,creator,subject,kind,{remaining->await(subject,remaining)},{read(subject)})

    fun workerPort(subject:NativeAccountEntryObservedScheduler,creator:Any):Port {
        check(subject.ownedBy(creator)) {"Requires exact worker creator"}
        fun observation(value:NativeAccountEntryObservedScheduler.Snapshot)=
            Observation(value.returned,value.actors.failures.toList())
        return port(subject,creator,Kind.WORKER,{resource,ms->observation(resource.awaitReturns(ms))},
            {resource->observation(resource.snapshot())})
    }

    /** Native fixed lane producer only. Its loop/pass/returned handle are covered
     * by the SAME exact admitted stacks and physical scheduler. This describes
     * WORKER only; it never supplies receiver/writer or disposal authority. */
    fun workerProducer(record:NativeAccountEntryCloseCapture.Record,creator:Any,
        pass:Any,scheduler:NativeAccountEntryObservedScheduler):WorkerProducer {
        check(record.belongsTo(capture)) {"Requires exact worker capture"}
        check(scheduler.boundTo(pass,creator)) {"Requires exact worker pass and runtime"}
        return WorkerProducer(token,producer(record,creator),creator,pass,scheduler)
    }
    inner class WorkerProducer internal constructor(boundToken:Any,private val producer:Producer,
        private val creator:Any,pass:Any,private val scheduler:NativeAccountEntryObservedScheduler) {
        init {check(boundToken===token && scheduler.boundTo(pass,creator)) {"Requires native worker issuer"}}
        /** Exact native provenance only, never cleanup/admission/completion authority. */
        internal fun createdBy(expected:Any,scope:NativeAccountEntryScopeDrain):Boolean=
            creator===expected && scope===this@NativeAccountEntryScopeDrain
        fun borrowed(subject:Any)=producer.borrowed(subject)
        /** Invoke while this exact producer/first closer owns the reference,
         * BEFORE postcheck/drop. Capture is metadata, never permission to close it. */
        fun owned(subject:Any) {
            fun observation(value:NativeAccountEntryObservedScheduler.Snapshot)=
                Observation(value.returned,value.actors.failures.toList())
            val exact=port(subject,creator,Kind.WORKER,
                {_,ms->observation(scheduler.awaitReturns(ms))},{observation(scheduler.snapshot())})
            producer.owned(subject,listOf(exact))
        }
    }

    /** Actual lifecycle stacks AND its exact physical executor. Neither this nor
     * workerPort supplies receiver/writer proof. Ownership checked before reads. */
    fun lifecyclePort(subject:Any,creator:Any,identity:Any,
        completion:NativeAccountEntryLifecycleCompletion,scheduler:NativeAccountEntrySchedulerTermination):Port {
        check(subject===creator && completion.boundTo(creator,identity,scheduler)) {"Requires exact lifecycle binding"}
        fun read():Observation {
            val actor=completion.snapshot()
            val ended=scheduler.isTerminated()
            return Observation(ended && (actor.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                actor.state==NativeAccountEntryLifecycleCompletion.State.FAULTED),actor.failures.toList())
        }
        return port(subject,creator,Kind.LIFECYCLE,{_,ms->
            val deadline=System.nanoTime()+ms*1_000_000
            completion.awaitReturns(ms)
            scheduler.awaitTermination((deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000)
            read()
        },{read()})
    }

    inner class Producer internal constructor(boundToken:Any,private val record:NativeAccountEntryCloseCapture.Record,
        private val creator:Any) {
        init {check(boundToken===token && record.belongsTo(capture)) {"Requires exact native producer binding"}}
        fun borrowed(subject:Any)=declare(subject,Role.BORROWED,emptyList(),null)
        fun owned(subject:Any,ports:List<Port>) {
            check(ports.isNotEmpty()) {"Owned resource requires terminal evidence"}
            // Reject foreign port BEFORE registering/describing the subject.
            check(ports.all {it.matches(token,creator,subject)}) {
                "Requires exact scope, creator and subject evidence"
            }
            declare(subject,Role.OWNED,ports.toList(),null)
        }
        /** Declare ONLY after successful native transfer to this exact recipient.
         * Immutable, never disposal authority. Recipient MUST have its own owned
         * declaration/evidence; retirement of the old ticket cannot settle it. */
        fun transferred(subject:Any,recipient:Any) {
            check(subject!==recipient) {"Transfer requires a distinct recipient"}
            declare(subject,Role.TRANSFERRED,emptyList(),recipient)
        }
        private fun declare(subject:Any,role:Role,ports:List<Port>,recipient:Any?) {
            record.describe(subject,Description(token,record,creator,subject,role,ports,recipient))
        }
    }
    fun producer(record:NativeAccountEntryCloseCapture.Record,creator:Any):Producer {
        check(record.belongsTo(capture)) {"Requires exact capture record"}
        return Producer(token,record,creator)
    }

    /** Observe off Main, outside ALL covered actor queues/monitors. The required
     * native gate and exact port self-wait checks must refuse unsafe execution.
     * One monotonic budget covers capture + every domain, including final checks.
     * Zero is a nonblocking observation. No close/cancel/retry/current lookup. */
    /** [absentAllowed]: domains this scope may lack entirely because their only producer never ran (the entry's session
     * for WRITER/RECEIVER). Any port of such a domain that does exist is observed as usual; undeclared records, references
     * or an unowned root still make the result UNKNOWN. */
    fun awaitReturns(timeoutMillis:Long,absentAllowed:Set<Kind> = emptySet()):Result {
        require(timeoutMillis in 0..60_000)
        val poll=timeoutMillis==0L
        val deadline=System.nanoTime()+timeoutMillis*1_000_000
        val failures=ArrayList<Throwable>()
        var refused=false
        fun fault(error:Throwable) {if(failures.none {it===error})failures.add(error)}
        fun allowed():Boolean {
            if(refused)return false
            if(Thread.currentThread().isInterrupted) {refused=true;return false}
            return try {mayWait().also {if(!it)refused=true}}
            catch(error:Throwable) {fault(error);refused=true;false}
        }
        fun remaining()=(deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000
        fun overdue()=!poll && System.nanoTime()-deadline>=0
        if(!allowed())return Result(State.REFUSED,false,failures.toList())
        val initial=try {capture.awaitFirstReturns(if(poll)0 else remaining())}
        catch(error:Throwable) {
            if(error is InterruptedException)Thread.currentThread().interrupt()
            fault(error);return Result(State.REFUSED,false,failures.toList())
        }
        initial.entries.forEach {it.failure?.let(::fault)}
        if(initial.state!=NativeAccountEntryCloseCapture.State.FIRST_CLOSE_RETURNED &&
            initial.state!=NativeAccountEntryCloseCapture.State.FIRST_CLOSE_FAULTED)
            return Result(if(failures.isEmpty())State.PENDING else State.FAULTED,false,failures.toList())

        val descriptors=capture.descriptions()
        val references=capture.references()
        val declared=ArrayList<Description>()
        val why=LinkedHashSet<String>()
        var unknown=false
        fun unknown(reason:String) {unknown=true;why.add(reason)}
        descriptors.forEach {entry->
            val value=entry.value as? Description
            if(value==null || value.token!==token || value.record!==entry.record || value.subject!==entry.reference)
                unknown("foreign-description")
            else declared.add(value)
        }
        // A failed/partial producer can leave a returned reservation with no
        // reference. Flattening only resources would silently omit that actor.
        if(capture.nativeRecords().any {record->declared.none {it.record===record}})unknown("record-without-description")
        references.forEach {(record,reference)->
            if(declared.none {it.record===record && it.subject===reference})unknown("undeclared-reference")
        }
        val owned=declared.filter {it.role==Role.OWNED}
        if(owned.none {it.subject===root})unknown("root-not-owned")
        declared.filter {it.role==Role.TRANSFERRED}.forEach {transfer->
            if(owned.none {it.subject===transfer.recipient})unknown("transfer-without-recipient")
        }
        val ports=ArrayList<Port>();val seen=IdentityHashMap<Port,Boolean>()
        owned.forEach {entry->entry.ports.forEach {port->
            if(!port.matches(token,entry.creator,entry.subject))unknown("foreign-port")
            else if(seen.put(port,true)==null)ports.add(port)
        }}
        Kind.entries.filter {kind->kind !in absentAllowed && ports.none {it.kind==kind}}.takeIf {it.isNotEmpty()}
            ?.let {missing->unknown("no-port:"+missing.joinToString("+"))}
        var returned=true
        fun observe(port:Port,waiting:Boolean) {
            if(!allowed()) {returned=false;return}
            val value=try {if(waiting && !poll && !overdue())port.await(remaining()) else port.read()}
            catch(error:Throwable) {
                if(error is InterruptedException)Thread.currentThread().interrupt()
                fault(error);returned=false;return
            }
            value.failures.forEach(::fault)
            if(!value.returned)returned=false
        }
        // Failure/unknown in one domain never conceals evidence from another.
        ports.forEach {observe(it,true)}
        // Fresh reads AFTER all joins catch faults arriving during later joins.
        ports.forEach {observe(it,false)}
        val end=capture.snapshot()
        end.entries.forEach {it.failure?.let(::fault)}
        if(end.state!=NativeAccountEntryCloseCapture.State.FIRST_CLOSE_RETURNED &&
            end.state!=NativeAccountEntryCloseCapture.State.FIRST_CLOSE_FAULTED)returned=false
        if(!allowed() || overdue())returned=false
        val state=when {
            refused->State.REFUSED
            failures.isNotEmpty()->State.FAULTED
            unknown->State.UNKNOWN
            !returned->State.PENDING
            else->State.COMPLETE
        }
        return Result(state,returned && !unknown && !refused,failures.toList(),why.joinToString(","))
    }
}
