package com.skammessenger

import com.skammessenger.host.*

import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class PushAdmissionException(val code:String):IllegalStateException(code)

/** What is left of the old named-push bridge (its page routes went with v1, 2026-11-30): the native operations cohort
 * the account entry retires and closes. */
class PushPrivacyPlugin: SkamModule() {
    private val nativeOperationsGate=Any()
    private val nativeOperationsToken=Any()
    private var nativeOperationsCohort=nativeNewOperationsCohort()
    private var operations=nativeOperationsCohort.executor
    private val page=AtomicLong()
    private val destroyed=AtomicBoolean(false)
    /** Native exact-cohort retirement only. The original single daemon executor
     * policy is retained. Actor/capture receipts are observation, never SDK,
     * receiver, writer, source-owner or whole-account disposal authority. */
    private fun nativeNewOperationsCohort():NativeOperationsCohort {
        val worker=ThreadLocal<Boolean>()
        // Same original factory/name/daemon/shutdown policy; the marker covers
        // the entire executor Worker Runnable, including exceptional replacement.
        val executor=Executors.newSingleThreadExecutor { command->
            Thread(Runnable {
                try {worker.set(true);command.run()} finally {worker.remove()}
            },"SKAM push bridge").apply {isDaemon=true}
        }
        // Successful acquisition is locally owned BEFORE binding/allocation.
        try {return NativeOperationsCohort(nativeOperationsToken,executor,worker)}
        catch(original:Throwable) {
            try {executor.shutdown()} catch(cleanup:Throwable) {nativePushSuppress(original,cleanup)}
            throw original
        }
    }

    private inner class NativeOperationsCohort(token:Any,
        val executor:java.util.concurrent.ExecutorService,val worker:ThreadLocal<Boolean>) {
        init {check(token===nativeOperationsToken)}
        val completion=com.skammessenger.history.NativeAccountEntryLifecycleCompletion()
        val binding=completion.bind(this,this@PushPrivacyPlugin,executor)
        @Volatile var fenced=false
        var retirement:NativeOperationsHandle?=null // nativeOperationsGate only
        var replacing=false // publication reservation only, not a completion machine
        @Volatile var providerFailure:Throwable?=null // Exact original, not completion evidence.

        fun rememberFailure(error:Throwable) {
            val prior=synchronized(nativeOperationsGate) {
                val old=providerFailure
                if(old==null)providerFailure=error
                old
            }
            val original=prior ?: error
            if(prior!=null)nativePushSuppress(original,error)
            try {binding.nativeFailure(error)} catch(metadata:Throwable) {nativePushSuppress(original,metadata)}
        }
        private fun fault(actor:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor,error:Throwable) {
            rememberFailure(error)
            try {actor.fault(error)} catch(metadata:Throwable) {
                nativePushSuppress(error,metadata);rememberFailure(metadata)
            }
        }
        private fun returned(actor:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor,original:Throwable?) {
            try {actor.returned()} catch(cleanup:Throwable) {
                rememberFailure(cleanup)
                if(original==null)throw cleanup else nativePushSuppress(original,cleanup)
            }
        }

        private fun request():com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor =
            synchronized(nativeOperationsGate) {
                if(destroyed.get() || fenced || nativeOperationsCohort!==this)
                    throw PushAdmissionException("LOCKED")
                binding.beginRequest() ?: throw PushAdmissionException("LOCKED")
            }

        /** Capture the exact cohort/request BEFORE the first trusted Main hop.
         * Inline Main runs on its actual REQUEST stack. A queued hop uses the
         * existing non-refusable terminal task and returns only in its finally. */
        fun onMain(post:(Runnable)->Unit,body:()->Unit) {
            val actor=request()
            var task:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Task?=null
            var attempted=false
            var primary:Throwable?=null
            try {
                if(Looper.myLooper()==Looper.getMainLooper()) {body();return}
                task=actor.reserveTerminalTask() ?: throw PushAdmissionException("LOCKED")
                val exact=requireNotNull(task)
                val command=Runnable {exact.run {
                    try {body()} catch(error:Throwable) {rememberFailure(error);throw error}
                }}
                attempted=true
                post(command)
            } catch(error:Throwable) {
                // A throwing Main provider after possible enqueue is UNKNOWN:
                // keep its exact terminal reservation until the real wrapper runs.
                if(!attempted)task?.refuseBeforeClaim()
                primary=error;fault(actor,error);throw error
            } finally {returned(actor,primary)}
        }

        /** Reserve BOTH original worker and possible reply before execute.
         * No new queue. Existing accepted commands run their complete original
         * body/finally after close; page/admission checks still guard private work. */
        fun execute(body:(NativeReplyHop)->Unit) {
            val actor=request()
            var task:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Task?=null
            var reply:NativeReplyHop?=null
            var attempted=false
            var primary:Throwable?=null
            try {
                task=actor.reserveTerminalTask() ?: throw PushAdmissionException("LOCKED")
                val replyTask=actor.reserveTerminalTask() ?: throw PushAdmissionException("LOCKED")
                val acquiredReply=try {NativeReplyHop(this,replyTask)}
                    catch(error:Throwable) {replyTask.refuseBeforeClaim();throw error}
                reply=acquiredReply
                val exact=requireNotNull(task);val finalHop=acquiredReply
                val command=Runnable {exact.run {
                    var failure:Throwable?=null
                    try {body(finalHop)}
                    catch(error:Throwable) {failure=error;rememberFailure(error);throw error}
                    finally {
                        try {finalHop.neverPosted()} catch(cleanup:Throwable) {
                            rememberFailure(cleanup)
                            val original=failure
                            if(original==null)throw cleanup else nativePushSuppress(original,cleanup)
                        }
                    }
                }}
                attempted=true
                executor.execute(command)
            } catch(error:Throwable) {
                // This exact original Java executor's rejection is a failed
                // enqueue. An unknown throw-after-accept is never a return proof.
                if(!attempted || error is java.util.concurrent.RejectedExecutionException) {
                    task?.refuseBeforeClaim();reply?.neverPosted()
                }
                primary=error;fault(actor,error);throw error
            } finally {returned(actor,primary)}
        }
    }

    private inner class NativeReplyHop(private val cohort:NativeOperationsCohort,
        private val task:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Task) {
        private val attempted=AtomicBoolean(false)
        fun onMain(post:(Runnable)->Unit,body:()->Unit) {
            check(attempted.compareAndSet(false,true)) {"Push reply already scheduled"}
            val command=Runnable {task.run {
                try {body()} catch(error:Throwable) {cohort.rememberFailure(error);throw error}
            }}
            try {
                if(Looper.myLooper()==Looper.getMainLooper())command.run() else post(command)
            } catch(error:Throwable) {
                cohort.rememberFailure(error)
                try {task.cleanupFault(error)} catch(metadata:Throwable) {nativePushSuppress(error,metadata);cohort.rememberFailure(metadata)}
                // Even a provider throw does not conceal a possibly queued Main hop.
                throw error
            }
        }
        fun neverPosted() {
            if(!attempted.get())task.refuseBeforeClaim() // Actual worker finally, no Main enqueue.
        }
    }

    /** No JS inputs, account selectors or current native identity lookup here.
     * ONE retirement handle per exact executor; foreign issuers cannot claim it. */
    internal fun retireOperationsForNative(
        capture:com.skammessenger.history.NativeAccountEntryCloseCapture,
        drain:com.skammessenger.history.NativeAccountEntryScopeDrain,
        retain:(NativeOperationsHandle)->Unit,
    ):NativeOperationsHandle = capture.producing {
        val record=capture.reserve() // BEFORE holder/resource capture.
        var handle:NativeOperationsHandle?=null
        var start:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor?=null
        var primary:Throwable?=null
        try {
            // Check SAME issuer before reading/claiming the plugin cohort.
            val producer=drain.producer(record,this)
            drain.forbidWaitFromMonitor(nativeOperationsGate)
            val cohort=synchronized(nativeOperationsGate) {
                if(destroyed.get() || nativeOperationsCohort.fenced ||
                    nativeOperationsCohort.retirement!=null)throw PushAdmissionException("LOCKED")
                nativeOperationsCohort
            }
            val acquired=NativeOperationsHandle(nativeOperationsToken,capture,drain,record,cohort)
            handle=acquired // BEFORE any fallible retained metadata.
            start=acquired.binding.beginStart() ?: error("Push retirement start refused")
            fun ports(subject:Any,kinds:List<com.skammessenger.history.NativeAccountEntryScopeDrain.Kind>)=
                kinds.map {kind->drain.port(subject,this,kind,
                    {_,ms->acquired.awaitReturns(ms)},{acquired.read()})}
            val life=com.skammessenger.history.NativeAccountEntryScopeDrain.Kind.LIFECYCLE
            val work=com.skammessenger.history.NativeAccountEntryScopeDrain.Kind.WORKER
            producer.owned(acquired,ports(acquired,listOf(life,work)))
            producer.owned(cohort,ports(cohort,listOf(life)))
            producer.owned(cohort.executor,ports(cohort.executor,listOf(work)))
            producer.owned(acquired.completion,ports(acquired.completion,listOf(life)))
            producer.owned(cohort.completion,ports(cohort.completion,listOf(life)))
            producer.borrowed(this);producer.borrowed(nativeOperationsGate)
            producer.borrowed(acquired.binding);producer.borrowed(cohort.binding)
            synchronized(nativeOperationsGate) {
                if(destroyed.get() || nativeOperationsCohort!==cohort || cohort.fenced ||
                    cohort.retirement!=null)throw PushAdmissionException("LOCKED")
                cohort.retirement=acquired;acquired.accepted=true
            }
            // Exact handle/executor declarations already retained before adoption
            // and external publication. A native retain callback may close early.
            retain(acquired)
            synchronized(nativeOperationsGate) {
                check(cohort.retirement===acquired && acquired.accepted)
            }
            acquired
        } catch(original:Throwable) {
            primary=original
            handle?.producingFailure=original // Local original BEFORE fallible fault metadata.
            try {handle?.binding?.nativeFailure(original)} catch(metadata:Throwable) {nativePushSuppress(original,metadata)}
            try {start?.fault(original)} catch(metadata:Throwable) {
                nativePushSuppress(original,metadata)
                // A stack-policy diagnostic can occur before faultLocked. Keep
                // that identity in the same native completion independently.
                try {handle?.binding?.nativeFailure(metadata)}
                catch(sink:Throwable) {nativePushSuppress(original,sink)}
            }
            if(handle!=null) {
                try {handle.requestClose()} catch(cleanup:Throwable) {nativePushSuppress(original,cleanup)}
            } else {
                // No physical ownership was acquired. Do not touch source/plugin.
                try {record.firstClose {throw original}} catch(cleanup:Throwable) {nativePushSuppress(original,cleanup)}
            }
            throw original
        } finally {
            try {start?.returned()} catch(cleanup:Throwable) {
                val original=primary
                if(original!=null)nativePushSuppress(original,cleanup) else {
                    handle?.producingFailure=cleanup
                    try {handle?.binding?.nativeFailure(cleanup)} catch(metadata:Throwable) {nativePushSuppress(cleanup,metadata)}
                    try {handle?.requestClose()} catch(compensation:Throwable) {nativePushSuppress(cleanup,compensation)}
                    throw cleanup
                }
            }
        }
    }

    internal inner class NativeOperationsHandle internal constructor(token:Any,
        val capture:com.skammessenger.history.NativeAccountEntryCloseCapture,
        val drain:com.skammessenger.history.NativeAccountEntryScopeDrain,
        internal val record:com.skammessenger.history.NativeAccountEntryCloseCapture.Record,
        exact:Any,
    ):java.io.Closeable {
        private val cohort=(exact as NativeOperationsCohort).also {check(token===nativeOperationsToken)}
        internal val completion=com.skammessenger.history.NativeAccountEntryLifecycleCompletion()
        internal val binding=completion.bind(this,this@PushPrivacyPlugin,cohort.executor)
        @Volatile internal var accepted=false // exact native adoption, not a terminal flag
        @Volatile internal var producingFailure:Throwable?=null // Original retained even if metadata refuses.
        @Volatile private var replacement:Any?=null // retained only; old handle never disposes it

        fun requestClose() {
            if(accepted) {nativeCloseOperations(cohort,true);return}
            // Partial holder/metadata refusal owns ONLY its empty loan receipt.
            val actor=binding.beginClose() ?: return
            try {record.firstClose {producingFailure?.let {throw it}}}
            catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        override fun close()=requestClose()

        fun read():com.skammessenger.history.NativeAccountEntryScopeDrain.Observation {
            val local=completion.snapshot();val old=cohort.completion.snapshot()
            fun ended(s:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Snapshot)=
                s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                s.state==com.skammessenger.history.NativeAccountEntryLifecycleCompletion.State.FAULTED
            val failures=ArrayList<Throwable>()
            producingFailure?.let {failures.add(it)}
            cohort.providerFailure?.let {if(failures.none {known->known===it})failures.add(it)}
            (local.failures+old.failures).forEach {if(failures.none {known->known===it})failures.add(it)}
            return com.skammessenger.history.NativeAccountEntryScopeDrain.Observation(
                accepted && ended(local) && ended(old) && cohort.executor.isTerminated,failures)
        }

        private fun waitPreflight() {
            check(Looper.myLooper()!=Looper.getMainLooper()) {"Push wait requires off Main"}
            check(!Thread.holdsLock(nativeOperationsGate)) {"Push wait under admission monitor"}
            check(cohort.worker.get()!=true) {"Push worker cannot await its own executor"}
            drain.requireWaitAllowed()
            // Refuse actual self stacks even with unsealed capture / zero budget.
            completion.awaitReturns(0);cohort.completion.awaitReturns(0)
            capture.awaitFirstReturns(0)
        }

        fun awaitReturns(timeoutMillis:Long):com.skammessenger.history.NativeAccountEntryScopeDrain.Observation {
            require(timeoutMillis in 0..60_000L);waitPreflight()
            val deadline=System.nanoTime()+timeoutMillis*1_000_000
            fun remaining()=(deadline-System.nanoTime()).coerceAtLeast(0)/1_000_000
            completion.awaitReturns(remaining())
            drain.requireWaitAllowed();cohort.completion.awaitReturns(remaining())
            drain.requireWaitAllowed()
            try {cohort.executor.awaitTermination(remaining(),java.util.concurrent.TimeUnit.MILLISECONDS)}
            catch(error:InterruptedException) {Thread.currentThread().interrupt();throw error}
            drain.requireWaitAllowed()
            return read()
        }

        /** Explicit native integration hook, off every old queue/monitor.
         * Only a CLEAN physical old cohort may publish a successor. This does
         * not grant terminal evidence for that new plugin-owned cohort. */
        fun replaceAfterReturns() {
            waitPreflight()
            val observed=read()
            check(observed.returned && observed.failures.isEmpty()) {"Push old cohort has not returned cleanly"}
            // The plugin went with its window (Back closed SKAM; emulators 2026-11-19, the log below said destroyed=true): its
            // destroy closed this cohort and no successor is wanted - the next window's plugin makes its own. Refused here, the
            // open's release stayed «not clean» and the next start restarted the process: the PIN again within the auto-lock time.
            if(destroyed.get())return
            synchronized(nativeOperationsGate) {
                // Which condition failed, in the log.
                check(!destroyed.get() && nativeOperationsCohort===cohort &&
                    cohort.retirement===this && !cohort.replacing) {"Push cohort replacement lost (destroyed="+destroyed.get()+
                    " current="+(nativeOperationsCohort===cohort)+" own="+(cohort.retirement===this)+" replacing="+cohort.replacing+")"}
                cohort.replacing=true
            }
            var delivery:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor?=null
            var fresh:NativeOperationsCohort?=null
            var published=false
            var primary:Throwable?=null
            try {
                delivery=binding.beginCleanup()
                val acquired=nativeNewOperationsCohort()
                fresh=acquired;replacement=acquired // BEFORE publication/postchecks.
                synchronized(nativeOperationsGate) {
                    check(!destroyed.get() && nativeOperationsCohort===cohort && cohort.retirement===this)
                    operations=acquired.executor
                    nativeOperationsCohort=acquired
                    published=true
                }
            } catch(original:Throwable) {
                primary=original;producingFailure=original
                try {binding.nativeFailure(original)} catch(metadata:Throwable) {nativePushSuppress(original,metadata)}
                try {delivery?.fault(original)} catch(metadata:Throwable) {nativePushSuppress(original,metadata)}
                if(!published && fresh!=null) {
                    try {nativeCloseOperations(fresh,false)}
                    catch(cleanup:Throwable) {nativePushSuppress(original,cleanup)}
                }
                throw original
            } finally {
                synchronized(nativeOperationsGate) {cohort.replacing=false}
                try {delivery?.returned()} catch(cleanup:Throwable) {
                    val original=primary
                    if(original!=null)nativePushSuppress(original,cleanup) else {
                        producingFailure=cleanup
                        try {binding.nativeFailure(cleanup)} catch(metadata:Throwable) {nativePushSuppress(cleanup,metadata)}
                        if(fresh!=null)try {nativeCloseOperations(fresh,true)}
                        catch(compensation:Throwable) {nativePushSuppress(cleanup,compensation)}
                        throw cleanup
                    }
                }
            }
        }
    }

    /** ONE first closer, shared by native handle, compensation and original
     * plugin destroy. Fences under the short native gate; all original page
     * invalidation/shutdown and retained metadata run outside that gate. */
    private fun nativeCloseOperations(cohort:NativeOperationsCohort,invalidate:Boolean) {
        val claim=synchronized(nativeOperationsGate) {
            cohort.fenced=true
            val actor=cohort.binding.beginClose() ?: return
            actor to cohort.retirement
        }
        val actor=claim.first;val handle=claim.second
        var local:com.skammessenger.history.NativeAccountEntryLifecycleCompletion.Actor?=null
        var first:Throwable?=null
        fun failed(error:Throwable) {
            val prior=first
            if(prior==null)first=error else nativePushSuppress(prior,error)
            try {cohort.binding.nativeFailure(error)} catch(metadata:Throwable) {nativePushSuppress(first!!,metadata)}
            if(handle!=null)try {handle.binding.nativeFailure(error)}
            catch(metadata:Throwable) {nativePushSuppress(first!!,metadata)}
        }
        fun attempt(body:()->Unit) {try {body()}catch(error:Throwable){failed(error)}}
        try {
            if(handle!=null)attempt {local=handle.binding.beginClose()}
            val body:()->Unit = {
                if(handle!=null) {
                    attempt {handle.record.retainClosing(handle)}
                    attempt {handle.record.retainClosing(cohort)}
                    attempt {handle.record.retainClosing(cohort.executor)}
                }
                if(invalidate) {
                    attempt {page.incrementAndGet()}
                }
                attempt {cohort.executor.shutdown()} // No await/shutdownNow/interrupt.
                first?.let {throw it}
            }
            if(handle==null)body() else handle.record.firstClose(body)
        } catch(error:Throwable) {failed(error)}
        finally {
            attempt {local?.returned()}
            attempt {actor.returned()}
        }
        first?.let {throw it}
    }

    private fun nativeDestroyOperations() {
        val exact=synchronized(nativeOperationsGate) {nativeOperationsCohort}
        // Original handleOnDestroy already moves the page on.
        nativeCloseOperations(exact,false)
    }

    /** Only graph-safe distinct cleanup faults, preserving the original object.
     * This helper owns no lifecycle/actor/admission/termination state. */
    private fun nativePushSuppress(original:Throwable,cleanup:Throwable) {
        if(original===cleanup)return
        fun reaches(from:Throwable,to:Throwable):Boolean {
            val seen=java.util.IdentityHashMap<Throwable,Boolean>()
            val pending=java.util.ArrayDeque<Throwable>();pending.add(from)
            while(pending.isNotEmpty()) {
                val error=pending.removeFirst()
                if(error===to)return true
                if(seen.put(error,true)!=null)continue
                error.cause?.let {pending.add(it)}
                error.suppressed.forEach {pending.add(it)}
            }
            return false
        }
        if(!reaches(original,cleanup) && !reaches(cleanup,original))original.addSuppressed(cleanup)
    }

    /** The activity is up. */
    fun bindPageLifecycle() {
        check(Looper.myLooper()==Looper.getMainLooper())
    }
    /** Entry host's cancel request: the page's push admission ends like
     * a reload. The host's exact first closer for the operations cohort is retireOperationsForNative. */
    fun cancelForNativeEntry() { page.incrementAndGet() }
    override fun handleOnDestroy() {
        destroyed.set(true);page.incrementAndGet()
        // The exact cohort's first closer; its queue shutdown is no completion proof - the cohort's own receipts stay its evidence.
        nativeDestroyOperations()
        super.handleOnDestroy()
    }
}
