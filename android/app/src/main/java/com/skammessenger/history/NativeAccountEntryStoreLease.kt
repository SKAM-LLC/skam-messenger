package com.skammessenger.history

import java.io.Closeable

/** The entry host's Lease over the retained-loan contract. It is created as
 * metadata only — its capture, no loan yet — and retained by the Host on the ORIGINAL borrower stack (attachWithOwner)
 * BEFORE any acquisition. The store producer hands its fully initialized exact loan in through [acceptLoan] inside its own
 * START (borrowForNativeEntryRetained), before publication and postchecks; every later resource this entry actually
 * acquires on that same capture is handed in the same way, on its provider's stack, before the caller's postchecks: the
 * operations retirement of Push, the code entry's preparation (its Slot), and from the preparation's native phases the exact Net connection, Admission ticket and owning Session.
 * Pending/releasing state is one monitor: anything handed in after release began is closed at once by this Lease and can
 * never mount or reopen the page.
 * release, on the Host's cleanup thread (outside every actor, queue, monitor and source lease): every acquired resource gets
 * its own first-close request in the cohort's order (Session, Admission, Net, Push, preparation, others), one failure never
 * skipping the next; then the loan's; THEN the capture is sealed and the loan's scope drain observed. Only COMPLETE with every actor returned and no fault is success; UNKNOWN
 * (a mandatory domain missing), a fault, a timeout or no loan keeps the page reserved (BLOCKED). The borrowed store itself
 * is never closed here. */
internal class NativeAccountEntryStoreLease(
    internal val capture:NativeAccountEntryCloseCapture,
    private val mountScreen:(NativeAccountEntryStoreLease,()->Boolean,()->Unit)->NativeAccountEntryHost.Screen,
    private val joinMillis:Long=20_000,
    private val sourceReturned:()->Boolean={true}
):NativeAccountEntryHost.Lease {
    private val monitor=Any()
    private var loan:NativeHistoryStore.EntryBorrow?=null // monitor
    private val acquired=ArrayList<Closeable>() // monitor
    private var preparation:NativeAccountPreparation?=null // monitor
    private var session:NativeDmTextAccountSession?=null // monitor
    private var releasing=false // monitor
    private class ReleaseRequest(val done:(Boolean,Boolean)->Unit,val deadline:Long,
        val erasure:NativeHistoryStore.OwnedErasure?=null) {
        val started=java.util.concurrent.atomic.AtomicBoolean()
    }
    private var releaseRequest:ReleaseRequest?=null // monitor: one original cleanup continuation



    /** The producer's callback (its thread, inside its START): the exact completed loan. After release began it is closed
     * here instead, independently of the producer's own compensation. */
    fun acceptLoan(completed:NativeHistoryStore.EntryBorrow) {
        val late=synchronized(monitor) {
            if(releasing) true else {demand(loan==null,VaultError.CONFLICT);loan=completed;false}
        }
        if(late)completed.close()
    }
    /** A resource this entry acquired on the loan's capture (its provider's stack): closed by release, or at once when late. */
    fun acquired(resource:Closeable)=hold(resource) {}
    fun acquiredPreparation(owner:NativeAccountPreparation)=hold(owner) {preparation=owner}
    fun acquiredSession(owner:NativeDmTextAccountSession)=hold(owner) {session=owner}

    /** Native confirmed erasure only, on its worker BEFORE cleanup is queued.
     * Snapshot metadata under the monitor; selected-slot work stays outside it. */
    internal fun captureErasure(owner:NativeDmTextAccountSession):NativeHistoryStore.OwnedErasure {
        val exact=synchronized(monitor) {
            demand(!releasing && owner===session,VaultError.LOCKED)
            loan ?: throw VaultException(VaultError.UNAVAILABLE)
        }
        var retained:NativeHistoryStore.OwnedErasure?=null
        try {
            val ticket=owner.withCapturedSlot {slot,c,d->
                demand(c===capture && exact.capture===c && exact.drain===d,VaultError.WRONG_SCOPE)
                slot.captureOwnedErasure(exact).also {retained=it} // BEFORE Session postchecks.
            }
            synchronized(monitor) {demand(!releasing && owner===session && loan===exact,VaultError.LOCKED)}
            retained=null
            return ticket
        } finally {retained?.close()}
    }
    private fun hold(resource:Closeable,remember:()->Unit) {
        val late=synchronized(monitor) { if(releasing) true else {acquired.add(resource);remember();false} }
        if(late)resource.close()
    }
    /** The loan once handed in, while this Lease still holds the entry (null otherwise). */
    fun loan():NativeHistoryStore.EntryBorrow?=synchronized(monitor) { if(releasing) null else loan }

    override fun mount(active:()->Boolean,onDisposed:()->Unit):NativeAccountEntryHost.Screen {
        demand(loan()!=null,VaultError.LOCKED) // The Host mounts only after the borrower returned with a loan.
        return mountScreen(this,active,onDisposed)
    }
    override fun release(done:(Boolean)->Unit) {beginRelease(null) {clean,_->done(clean)}}
    /** Same original cleanup continuation. Clean physical return and successful
     * erasure are separate results; a refused erase never certifies erased=true. */
    /** [withoutSession]: The erase of a phone removed from its account, whose open
     * was refused before any session: the same release a cancelled pre-session open takes, then the erase. */
    internal fun releaseForErasure(ticket:NativeHistoryStore.OwnedErasure,withoutSession:Boolean=false,done:(Boolean,Boolean)->Unit) {
        beginRelease(ticket,withoutSession,done)
    }
    private fun beginRelease(ticket:NativeHistoryStore.OwnedErasure?,withoutSession:Boolean=false,done:(Boolean,Boolean)->Unit) {
        var discard=false
        val request=synchronized(monitor) {
            val previous=releaseRequest
            val exact=loan
            if(previous!=null || (ticket!=null && (exact==null || (session==null)!=withoutSession || !ticket.belongsTo(exact)))) {
                // An identical repeated proposal must not cancel the first caller's ticket.
                discard=ticket!=null && previous?.erasure!==ticket
                null
            } else {
                releasing=true
                ReleaseRequest(done,System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(joinMillis),ticket)
                    .also {releaseRequest=it}
            }
        }
        if(request==null) {
            android.util.Log.w("SKAM","release refused: a release already began="+(synchronized(monitor) {releaseRequest!=null})+" erasure="+(ticket!=null))
            if(discard)ticket?.close();done(false,false);return
        }
        finishRelease(request)
    }
    private fun remaining(request:ReleaseRequest):Long=((request.deadline-System.nanoTime()).coerceAtLeast(0)+999_999)/1_000_000
    private fun finishRelease(request:ReleaseRequest) {
        if(!request.started.compareAndSet(false,true))return
        var completed=false
        var erased=false
        try {
            var faulted=false
            var pushNeverAcquired=false
            val held=synchronized(monitor) {
                demand(releaseRequest===request,VaultError.CONFLICT)
                pushNeverAcquired=session==null && acquired.none {it is com.skammessenger.PushPrivacyPlugin.NativeOperationsHandle}
                Held(loan,acquired.toList(),preparation,session)
            }
            val owner=held.session;val exact=held.loan
            // Every actual first close is requested independently in the cohort's order; one failure never skips the next, nor
            // the seal and the observation after it.
            try { NativeAccountEntryCloseCapture.closeAll(held.resources.sortedBy(::rank).map { resource -> { resource.close() } }+
                listOfNotNull(exact?.let { { it.close() } })) }
            catch(_:Throwable) { faulted=true }
            try { capture.sealCapture() } catch(_:Throwable) { faulted=true }
            // No loan was ever handed in: nothing proves the producer's scope, so the page stays reserved.
            // An entry that never received its session
            // (an open stopped by a lock while admitting, a wrong code or a cancelled fingerprint followed by a lock) never
            // produced the session's writer and receiver; their absence is expected then, so that release can be clean. Every
            // port that does exist is still observed, and an undeclared actor still keeps the page reserved.
            // The same holds for WORKER. Before its session the
            // only WORKER producer of a page open is its push retirement (initialize, after the store borrow); an open stopped by a lock between the borrow and that retirement (the recovery phrase open at 0 ms)
            // had no WORKER port at all, so its release read UNKNOWN ("no-port:WORKER") and every later open was refused until a
            // restart. A WORKER port that does exist is still observed, and a reservation without its description stays UNKNOWN.
            val absent=if(owner==null)buildSet {
                add(NativeAccountEntryScopeDrain.Kind.WRITER);add(NativeAccountEntryScopeDrain.Kind.RECEIVER)
                if(pushNeverAcquired)add(NativeAccountEntryScopeDrain.Kind.WORKER)
            } else emptySet()
            val result=exact?.awaitScopeReturns(remaining(request),absent)
            completed=!faulted && complete(result) && sourceReturned() && remaining(request)>0
            if(!completed)android.util.Log.w("SKAM","release: faulted="+faulted+" scope="+result?.state+" returned="+result?.allReturned+
                " failures="+result?.failures?.map { it.javaClass.simpleName+"/"+(it as? VaultException)?.code }+" session="+(owner!=null)+
                " push="+!pushNeverAcquired+" unknown="+result?.unknown)
            if(completed) {
                // The original page Use is still held. No Push successor or new
                // resource is created before this exact target's erase attempt.
                request.erasure?.let {ticket->
                    try {ticket.commitAfterScopeReturns(absent);erased=true}
                    catch(failure:Throwable) {
                        android.util.Log.w("SKAM","owned erase refused: "+failure.javaClass.simpleName+
                            "/"+(failure as? VaultException)?.code)
                    }
                }
                // Still under the ORIGINAL Host reservation, outside all actors/monitors: replacement is a fallible
                // cleanup delivery on the exact old Push handle. A failure must never follow Owner.finishDisposed.
                NativeAccountEntryCloseCapture.closeAll(held.resources.filterIsInstance<com.skammessenger.PushPrivacyPlugin.NativeOperationsHandle>()
                    .map { retired -> { retired.replaceAfterReturns() } })
                val again=exact?.awaitScopeReturns(remaining(request),absent)
                completed=complete(again) && remaining(request)>0
                if(!completed)android.util.Log.w("SKAM","release: after the push handoff scope="+again?.state+" returned="+again?.allReturned+
                    " unknown="+again?.unknown+" timeLeft="+remaining(request))
            }
        } catch(failure:Throwable) {
            completed=false // A fault, an interrupted or uncertain join is never success.
            android.util.Log.w("SKAM","release threw: "+failure.javaClass.simpleName+"/"+(failure as? VaultException)?.code+
                " ("+(failure as? IllegalStateException)?.message?.take(80)+") "+
                failure.stackTrace.take(4).joinToString(" < "))
        } finally {try {request.erasure?.close()} finally {request.done(completed,erased)}}
    }
    private fun complete(result:NativeAccountEntryScopeDrain.Result?)=result!=null &&
        result.state==NativeAccountEntryScopeDrain.State.COMPLETE && result.allReturned && result.successful && result.failures.isEmpty()
    private class Held(val loan:NativeHistoryStore.EntryBorrow?,val resources:List<Closeable>,val preparation:NativeAccountPreparation?,
                       val session:NativeDmTextAccountSession?)
    /** The cohort's close order: Session, Admission, Net, Push, preparation. */
    private fun rank(resource:Closeable):Int=when(resource) {
        is NativeDmTextAccountSession->0
        is NativeDmTextAdmission->1
        is com.skammessenger.NetPlugin.NativeConnectionLease->3
        is com.skammessenger.PushPrivacyPlugin.NativeOperationsHandle->4
        is NativeAccountPreparation->5
        else->6
    }
}
