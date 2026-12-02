package com.skammessenger.history

import java.util.IdentityHashMap

/** Native observation of ONE lifecycle's actual publication/cleanup/first-close
 * stacks. This is neither a physical executor join nor SDK/account-scope proof.
 * A refused task can never enter its guarded owner body even if its executor
 * invokes the wrapper later. A claimed task stays held through its finally.
 * No callbacks, scheduling, resource close or wait occurs under the short gate.
 * All references/faults stay native; capture alone grants no disposal authority. */
internal class NativeAccountEntryLifecycleCompletion {
    enum class State { OPEN, PENDING, RETURNED, FAULTED }
    data class Snapshot(val state:State,val references:List<Any>,val failures:List<Throwable>)
    internal enum class Phase { START, REQUEST, TASK, CLOSE, CLEANUP }
    private enum class TaskState { WAITING, RUNNING, RETURNED, REFUSED }
    private val gate=java.lang.Object()
    private val live=IdentityHashMap<Actor,Thread>()
    private val references=ArrayList<Any>()
    private val failures=ArrayList<Throwable>()
    private val tasks=ArrayList<Task>()
    private var bound=false
    private var boundOwner:Any?=null
    private var boundIdentity:Any?=null
    private var boundScheduler:Any?=null
    private var closeClaimed=false
    private var closeReturned=false
    private var requestsFenced=false

    /** Bind before publishing the lifecycle. Constructors/providers that throw
     * before this point still need compensation by their exact creator. */
    fun bind(owner:Any,identity:Any,scheduler:Any):Binding=synchronized(gate) {
        check(!bound) {"Lifecycle observation already bound"}
        bound=true
        boundOwner=owner;boundIdentity=identity;boundScheduler=scheduler
        retainLocked(owner);retainLocked(identity);retainLocked(scheduler)
        Binding(gate)
    }

    internal fun boundTo(owner:Any,identity:Any,scheduler:Any)=synchronized(gate) {
        bound && boundOwner===owner && boundIdentity===identity && boundScheduler===scheduler
    }

    inner class Binding internal constructor(token:Any) {
        init {check(token===gate) {"Requires exact lifecycle binding"}}
        /** Exact native binding may retain a late closer/producer fault even
         * when no new request is admitted. Recording never grants admission,
         * ownership or terminal authority, and can only refuse success. */
        internal fun nativeFailure(error:Throwable)=synchronized(gate) {faultLocked(error)}
        /** Native delivery of already-owned cleanup only. This does not reopen
         * request/start/task admission; the exact cleanup stack still needs its
         * actual finally. Duplicate cancellation delivery can outlive close. */
        internal fun beginCleanup():Actor=synchronized(gate) {actorLocked(Phase.CLEANUP)}
        fun beginStart():Actor?=begin(Phase.START)
        fun beginRequest():Actor?=begin(Phase.REQUEST)
        /** Admission snapshot only, for an already-admitted producer retaining
         * its exact reply before publication. Never a return/ownership proof. */
        internal fun requestsOpen():Boolean=synchronized(gate) {!closeClaimed && !requestsFenced}
        /** Admission and registration share the gate: no complete snapshot can
         * slip between a publication actor's admission and its registration. */
        private fun begin(phase:Phase):Actor?=synchronized(gate) {
            if(closeClaimed || requestsFenced)null else actorLocked(phase)
        }
        /** A synchronous identity/access fence stops new publication WITHOUT
         * claiming or proving the later first cleanup stack. Existing actors
         * remain held; snapshot cannot be terminal until beginClose/return. */
        fun fenceRequests()=synchronized(gate) {
            requestsFenced=true
            tasks.toList().forEach {it.refuseOnFence()}
        }
        fun beginClose():Actor?=synchronized(gate) {
            if(closeClaimed)return@synchronized null
            closeClaimed=true
            requestsFenced=true
            tasks.toList().forEach {it.refuseOnFence()}
            actorLocked(Phase.CLOSE)
        }
    }

    inner class Actor internal constructor(token:Any,private val phase:Phase,private val task:Task?) {
        init {check(token===gate) {"Actor must be registered by exact lifecycle"}}
        fun retain(reference:Any)=synchronized(gate) {requireStack();retainLocked(reference)}
        // Review 2026-10-13 (P2-1): a lock stops start/request/task work; in close and cleanup every failure is a fault.
        fun fault(error:Throwable)=synchronized(gate) {requireStack();faultLocked(error,lockIsStop=phase==Phase.START||phase==Phase.REQUEST||phase==Phase.TASK)}
        /** A producer's OWN original error - the work that creates a
         * resource (an acquisition, the hint lease, a subscription) under a cleanup actor, so that it stays admitted after a
         * request fence. A bare LOCKED there is a lock that stopped the creation, the "producer's own original" faultLocked
         * exempts; recorded as a CLEANUP fault it kept a page open stopped by a lock borrowed until a restart. A failure of
         * the producer's compensation still goes to [fault]. */
        fun producerFault(original:Throwable)=synchronized(gate) {requireStack();faultLocked(original,lockIsStop=true)}
        /** Reserve BEFORE schedule. A close that won admission refuses the
         * acquisition. Existing admitted stacks still capture late resources. */
        fun reserveTask():Task?=synchronized(gate) {
            requireStack();check(phase==Phase.REQUEST)
            if(closeClaimed || requestsFenced)null else Task(gate,this).also {tasks.add(it)}
        }
        /** Already-created transport cleanup command: admit before delegate
         * enqueue, then allow its original cancellation/finally to run after a
         * request fence. This is NOT future-admission or physical proof. */
        internal fun reserveTerminalTask():Task?=synchronized(gate) {
            requireStack();check(phase==Phase.REQUEST)
            if(closeClaimed || requestsFenced)null else Task(gate,this,true).also {tasks.add(it)}
        }
        fun returned()=synchronized(gate) {
            check(phase!=Phase.TASK) {"Only task wrapper can record its return"}
            finishLocked()
        }
        internal fun taskReturned(token:Any)=synchronized(gate) {
            check(token===gate && phase==Phase.TASK) {"Requires task wrapper terminal authority"}
            finishLocked()
        }
        private fun finishLocked() {
            requireStack();live.remove(this)
            if(phase==Phase.CLOSE)closeReturned=true
            if(phase==Phase.TASK)task!!.returnedLocked()
            gate.notifyAll()
        }
        private fun requireStack() {
            check(live[this]===Thread.currentThread()) {"Requires exact live lifecycle stack"}
        }
    }

    inner class Task internal constructor(token:Any,private val producer:Actor,private val terminalCommand:Boolean=false) {
        internal fun refuseOnFence() {if(!terminalCommand)refuseBeforeClaim()}
        init {check(token===gate) {"Task must be reserved by exact request"}}
        private var state=TaskState.WAITING
        internal fun pendingLocked():Boolean=state==TaskState.WAITING || state==TaskState.RUNNING
        internal fun returnedLocked() {
            check(state==TaskState.RUNNING);state=TaskState.RETURNED
            tasks.remove(this) // Terminal task no longer contributes to future drain or admission.
        }
        /** Exact retained native task may record its handle's cleanup fault even
         * after guarded refusal/return. Recording is not cleanup completion or
         * admission for a new task; its caller still owns the actual close stack. */
        fun cleanupFault(error:Throwable)=synchronized(gate) {faultLocked(error,lockIsStop=false)}
        /** Only winning BEFORE claim is evidence of owner-body refusal. It is
         * not evidence that a future/thread/SDK has terminated. */
        fun refuseBeforeClaim():Boolean=synchronized(gate) {
            if(state!=TaskState.WAITING)return@synchronized false
            state=TaskState.REFUSED;tasks.remove(this);gate.notifyAll();true
        }
        fun run(body:(Actor)->Unit) {
            val actor=synchronized(gate) {
                if(state!=TaskState.WAITING)return
                // A defective queue must not enter private cleanup under the
                // identity callback's monitor. Other threads may legitimately
                // start before schedule returns; only the exact inline stack refuses.
                if(live[producer]===Thread.currentThread()) {
                    state=TaskState.REFUSED
                    tasks.remove(this)
                    faultLocked(IllegalStateException("Lifecycle scheduler ran inline"))
                    gate.notifyAll();return
                }
                state=TaskState.RUNNING;actorLocked(Phase.TASK,this)
            }
            try {body(actor)}
            catch(error:Throwable) {
                // Diagnostics must never replace the exact original body fault.
                // Insertion faults are already retained by faultLocked; a stack
                // policy diagnostic is independently recorded through the same gate.
                try {actor.fault(error)} catch(metadata:Throwable) {
                    synchronized(gate) {try {faultLocked(metadata)} catch(_:Throwable) {
                        // Its original/diagnostic markers precede the failing list insertion.
                    }}
                }
                throw error
            }
            finally {actor.taskReturned(gate)}
        }
    }

    fun snapshot():Snapshot=synchronized(gate) {snapshotLocked()}

    /** Caller must be off Main and outside all queues/monitors required by the
     * observed actors. Timeout/cancel/interrupt never manufactures a receipt. */
    fun awaitReturns(timeoutMillis:Long):Snapshot {
        require(timeoutMillis in 0..60_000)
        val deadline=System.nanoTime()+timeoutMillis*1_000_000
        val thread=Thread.currentThread()
        synchronized(gate) {
            while(true) {
                if(thread.isInterrupted)throw InterruptedException("Lifecycle observation interrupted")
                check(live.values.none {it===thread}) {"Cannot await own lifecycle stack"}
                val value=snapshotLocked()
                if(value.state==State.RETURNED || value.state==State.FAULTED)return value
                val remaining=deadline-System.nanoTime()
                if(remaining<=0)return value
                try {gate.wait(remaining/1_000_000,(remaining%1_000_000).toInt())}
                catch(error:InterruptedException) {thread.interrupt();throw error}
            }
        }
    }

    private fun actorLocked(phase:Phase,task:Task?=null):Actor=
        Actor(gate,phase,task).also {live[it]=Thread.currentThread()}
    private fun retainLocked(reference:Any) {
        if(references.none {it===reference})references.add(reference)
    }
    /** Fallback in the EXISTING retained references, before fallible diagnostic
     * list insertion. Only these markers are faults; borrowed Throwable metadata
     * never becomes a fault merely by being retained. Repeated heap exhaustion
     * is not an accepted observation/cleanup guarantee. */
    private class RetainedFault(val error:Throwable)
    private fun retainFaultLocked(error:Throwable) {
        if(references.none {it is RetainedFault && it.error===error})
            references.add(RetainedFault(error))
    }
    private fun faultLocked(error:Throwable,lockIsStop:Boolean=true) {
        // A lock is the ordinary end of an entry, not a fault. A bare LOCKED
        // (no cause, no suppressed cleanup failure) reported by any layer (the slot, the admission's transfer, the page's
        // finish) is not recorded; completion still needs every actor returned, and cleanup failures and every other error
        // are recorded as before. Recording it kept a page open stopped by a lock borrowed until a restart. Review 2026-10-13
        // (P2-1): LOCKED also reports other refusals, so the exemption holds only for work that starts, requests or runs a
        // task (or a producer's own original), never for a close, a cleanup or a task's cleanup fault.
        if(lockIsStop && error is VaultException && error.code==VaultError.LOCKED && error.cause==null && error.suppressed.isEmpty()) {
            try { android.util.Log.w("SKAM","lifecycle: a lock ended this work (not a fault)") } catch(_:Throwable) { }
            return
        }
        // Fold5 2026-10-19 08:48: a code tried during the pause after wrong codes (BACKOFF, refused before any derivation) is
        // the code entry's ordinary answer - the pad shows the wait - not a fault that leaves the entry FAULTED.
        if(lockIsStop && error is VaultException && error.code==VaultError.BACKOFF && error.cause==null && error.suppressed.isEmpty()) {
            try { android.util.Log.w("SKAM","lifecycle: the pause after wrong codes refused this attempt (not a fault)") } catch(_:Throwable) { }
            return
        }
        try { android.util.Log.w("SKAM","lifecycle fault: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code+" at "+
            Throwable().stackTrace.drop(1).take(8).joinToString(" < ") { it.className.substringAfterLast('.')+"."+it.methodName+":"+it.lineNumber }+
            " | thrown at "+error.stackTrace.take(10).joinToString(" < ") { it.className.substringAfterLast('.')+"."+it.methodName+":"+it.lineNumber }+
            (error.cause?.let { " | cause "+it.javaClass.simpleName } ?: "")) } catch(_:Throwable) { }
        retainFaultLocked(error)
        try {if(failures.none {it===error})failures.add(error)}
        catch(metadata:Throwable) {retainFaultLocked(metadata);throw metadata}
    }
    private fun snapshotLocked():Snapshot {
        val faults=ArrayList<Throwable>()
        failures.forEach {if(faults.none {known->known===it})faults.add(it)}
        references.filterIsInstance<RetainedFault>().forEach {
            if(faults.none {known->known===it.error})faults.add(it.error)
        }
        val state=when {
            !closeClaimed->State.OPEN
            !closeReturned || live.isNotEmpty() || tasks.any {it.pendingLocked()}->State.PENDING
            faults.isNotEmpty()->State.FAULTED
            else->State.RETURNED
        }
        return Snapshot(state,references.toList(),faults)
    }
}
