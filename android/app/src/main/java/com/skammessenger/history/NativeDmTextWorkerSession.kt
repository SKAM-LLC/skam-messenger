package com.skammessenger.history

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.skammessenger.NetPlugin
import com.skammessenger.NativeDmHint

/** Owns an explicitly attached runtime and two text lanes plus optional prekeys and delivery-proof lanes; no account opening,
 * enrollment, push parsing, UI bridge or cutover. No single executor/monitor can let held outgoing
 * HTTP starve incoming storage ACKs. Outgoing completion only wakes proof recovery; it cannot publish delivery status.
 * Native/UI owners inspect typed snapshots and recheck account scope before publishing.
 * Closing the session revokes runtime access before closing either borrowed worker. The caller
 * still owns the slot/store/CryptoPlugin and must separately lock them to erase loaded keys.
 */
internal class NativeDmTextWorkerSession(
    private val incoming:NativeDmTextIncomingWorker,
    private val outgoing:NativeDmTextOutgoingWorker,
    private val runtime:Closeable,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
):Closeable {
    data class Snapshot(val closed:Boolean,val incoming:NativeDmTextIncomingWorker.Snapshot,
        val outgoing:NativeDmTextOutgoingWorker.Snapshot,val prekeys:NativeDmPrekeysWorker.Snapshot?=null,
        val delivery:NativeDmDeliveryWorker.Snapshot?=null,
        val groups:NativeDmWorkerLoop.Snapshot<NativeGroupIncomingWorker.Result>?=null,
        val groupSends:NativeDmWorkerLoop.Snapshot<NativeGroupOutgoingWorker.Result>?=null)
    data class WakeResult(val incoming:Boolean,val outgoing:Boolean)
    private val closed=AtomicBoolean(false)
    private val hints=AtomicReference<Closeable?>(null)
    private val prekeys=AtomicReference<NativeDmPrekeysWorker?>(null)
    private val delivery=AtomicReference<NativeDmDeliveryWorker?>(null)
    private val groups=AtomicReference<NativeGroupIncomingWorker?>(null)
    private val groupSends=AtomicReference<NativeGroupOutgoingWorker?>(null)
    private var nativeLifetime:CapturedLifetime?=null
    private constructor(incoming:NativeDmTextIncomingWorker,outgoing:NativeDmTextOutgoingWorker,
        runtime:Closeable,receipt:NativeAccountEntryCloseCapture.Record,lifetime:CapturedLifetime):
        this(incoming,outgoing,runtime,receipt) {
        nativeLifetime=lifetime
        lifetime.bind(this) // All fields exist; no native acquisition in this constructor.
    }
    fun snapshot():Snapshot = nativeFacadeRead({throw VaultException(VaultError.LOCKED)}) {nativeBody_snapshot()}
    private fun nativeBody_snapshot():Snapshot=Snapshot(closed.get(),incoming.snapshot(),outgoing.snapshot(),prekeys.get()?.snapshot(),delivery.get()?.snapshot(),
        groups.get()?.snapshot(),groupSends.get()?.snapshot())
    // Do not hold a session monitor when entering a worker. A concurrent close revokes runtime
    // access, and each worker also protects its own terminal generation; no path reopens identity.
    fun wakeIncoming():Boolean = nativeFacadeRead({false}) {nativeBody_wakeIncoming()}
    private fun nativeBody_wakeIncoming():Boolean=!closed.get() && incoming.wake()
    fun wakeOutgoing():Boolean = nativeFacadeRead({false}) {nativeBody_wakeOutgoing()}
    private fun nativeBody_wakeOutgoing():Boolean=!closed.get() && outgoing.wake()
    /** Links without the internet: the other phone kept a copy over the direct link - the outgoing lane settles it now, even
     * while it waits out a network backoff. */
    fun linkDelivered():Boolean = nativeFacadeRead({false}) {nativeBody_linkDelivered()}
    private fun nativeBody_linkDelivered():Boolean=!closed.get() && (outgoing.expedite() or outgoing.wake())
    fun wakeAll():WakeResult = nativeFacadeRead({WakeResult(false,false)}) {nativeBody_wakeAll()}
    private fun nativeBody_wakeAll():WakeResult=WakeResult(wakeIncoming(),wakeOutgoing())
    fun retryIncoming():Boolean = nativeFacadeRead({false}) {nativeBody_retryIncoming()}
    private fun nativeBody_retryIncoming():Boolean=!closed.get() && incoming.retry()
    fun retryOutgoing():Boolean = nativeFacadeRead({false}) {nativeBody_retryOutgoing()}
    private fun nativeBody_retryOutgoing():Boolean=!closed.get() && outgoing.retry()
    fun wakePrekeys():Boolean = nativeFacadeRead({false}) {nativeBody_wakePrekeys()}
    private fun nativeBody_wakePrekeys():Boolean=!closed.get() && prekeys.get()?.wake()==true
    fun retryPrekeys():Boolean = nativeFacadeRead({false}) {nativeBody_retryPrekeys()}
    private fun nativeBody_retryPrekeys():Boolean=!closed.get() && prekeys.get()?.retry()==true
    fun wakeDelivery():Boolean = nativeFacadeRead({false}) {nativeBody_wakeDelivery()}
    private fun nativeBody_wakeDelivery():Boolean=!closed.get() && delivery.get()?.wake()==true
    /** A STORAGE_ACK hint: the delivery lane also asks its long-waiting targets again. */
    fun storageAckDelivery():Boolean = nativeFacadeRead({false}) {nativeBody_storageAckDelivery()}
    private fun nativeBody_storageAckDelivery():Boolean=!closed.get() && delivery.get()?.ackHint()==true
    fun retryDelivery():Boolean = nativeFacadeRead({false}) {nativeBody_retryDelivery()}
    private fun nativeBody_retryDelivery():Boolean=!closed.get() && delivery.get()?.retry()==true
    fun wakeGroups():Boolean = nativeFacadeRead({false}) {nativeBody_wakeGroups()}
    private fun nativeBody_wakeGroups():Boolean=!closed.get() && groups.get()?.wake()==true
    fun wakeGroupsSoon():Boolean = nativeFacadeRead({false}) {nativeBody_wakeGroupsSoon()}
    private fun nativeBody_wakeGroupsSoon():Boolean=!closed.get() && groups.get()?.wakeSoon()==true
    /** This account's device list changed: the group lane tells its other devices the groups this one is in now. */
    fun tellOwnDevicesSoon():Boolean = nativeFacadeRead({false}) {nativeBody_tellOwnDevicesSoon()}
    private fun nativeBody_tellOwnDevicesSoon():Boolean=!closed.get() && groups.get()?.tellOwnDevicesSoon()==true
    fun tellProfilesSoon():Boolean = nativeFacadeRead({false}) {nativeBody_tellProfilesSoon()}
    private fun nativeBody_tellProfilesSoon():Boolean=!closed.get() && groups.get()?.tellProfilesSoon()==true
    fun retryGroups():Boolean = nativeFacadeRead({false}) {nativeBody_retryGroups()}
    private fun nativeBody_retryGroups():Boolean=!closed.get() && groups.get()?.retry()==true
    fun wakeGroupSends():Boolean = nativeFacadeRead({false}) {nativeBody_wakeGroupSends()}
    private fun nativeBody_wakeGroupSends():Boolean=!closed.get() && groupSends.get()?.wake()==true
    fun retryGroupSends():Boolean = nativeFacadeRead({false}) {nativeBody_retryGroupSends()}
    private fun nativeBody_retryGroupSends():Boolean=!closed.get() && groupSends.get()?.retry()==true
    /** The entry's line has a socket again. Lanes waiting out a network backoff run
     * now (otherwise up to 60 s later), then every lane wakes once as at attach: hints sent while the line was down are lost. */
    fun reconnected():Boolean = nativeFacadeRead({false}) {nativeBody_reconnected()}
    private fun nativeBody_reconnected():Boolean {
        if(closed.get())return false
        incoming.expedite();outgoing.expedite();prekeys.get()?.expedite();delivery.get()?.expedite()
        groups.get()?.expedite();groupSends.get()?.expedite()
        wakeAll();wakePrekeys();wakeDelivery();wakeGroups();wakeGroupSends()
        return !closed.get()
    }
    private fun <T> nativeFacadeRead(refused:()->T,body:()->T):T {
        val lifetime=nativeLifetime
        return if(lifetime==null)body() else lifetime.request(refused,body)
    }
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,runtime:NativeDmRuntime,drain:NativeAccountEntryScopeDrain):Boolean=
        nativeClose?.belongsTo(capture)==true && nativeLifetime?.runtime===runtime && nativeLifetime?.drain===drain
    /** Exact native provenance only; never a disposal or sharing grant. */
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture):Boolean=
        nativeClose?.belongsTo(capture)==true
    /** Description BEFORE exact CAS-matched drop; a metadata fault still attempts
     * that exact cleanup independently. No replacement lookup after ownership loss. */
    private fun <T:Closeable> detachNativeCaptured(reference:AtomicReference<T?>,
        receipt:NativeAccountEntryCloseCapture.Record):T? {
        var pendingFault:Throwable?=null
        while(true) {
            val value=reference.get() ?: run {pendingFault?.let {throw it};return null}
            try {
                val lifetime=nativeLifetime
                if(lifetime==null)receipt.retainClosing(value) else lifetime.borrowedClosing(value)
            } catch(error:Throwable) {
                nativeLifetime?.nativeFailure(error) // Retain even if a late producer wins the CAS.
                val prior=pendingFault
                if(prior==null)pendingFault=error
                else if(error!==prior && prior.suppressed.none {it===error})prior.addSuppressed(error)
            }
            if(!reference.compareAndSet(value,null))continue
            val original=pendingFault
            if(original!=null) {
                nativeWorkerCapturedCompensate(original,listOf({value.close()}));throw original
            }
            return value
        }
    }
    private fun closeNativeCaptured(receipt:NativeAccountEntryCloseCapture.Record) {
        closed.set(true)
        nativeWorkerCapturedCloseAll(listOf(
            {nativeLifetime?.borrowedClosing(runtime) ?: receipt.retainClosing(runtime)},
            {nativeLifetime?.borrowedClosing(incoming) ?: receipt.retainClosing(incoming)},
            {nativeLifetime?.borrowedClosing(outgoing) ?: receipt.retainClosing(outgoing)},
            {runtime.close()},
            {detachNativeCaptured(hints,receipt)?.close()},
            {detachNativeCaptured(groupSends,receipt)?.close()},
            {detachNativeCaptured(groups,receipt)?.close()},
            {detachNativeCaptured(delivery,receipt)?.close()},
            {detachNativeCaptured(prekeys,receipt)?.close()},
            {incoming.close()},
            {outgoing.close()}))
    }

    override fun close() {
        nativeClose?.let {receipt->
            val lifetime=nativeLifetime
            if(lifetime==null)receipt.firstClose {closeNativeCaptured(receipt)}
            else lifetime.close {closeNativeCaptured(receipt)}
            return
        }
        if(!closed.compareAndSet(false,true))return
        closeAll(listOfNotNull(runtime,hints.getAndSet(null),groupSends.getAndSet(null),groups.getAndSet(null),delivery.getAndSet(null),
            prekeys.getAndSet(null),incoming,outgoing))
    }
    /** This aggregate owns no executor. Child native lane records join their
     * actual physical executors; these ports cover only THIS synchronous facade. */
    private class CapturedLifetime(val receipt:NativeAccountEntryCloseCapture.Record,
        val runtime:NativeDmRuntime,val capture:NativeAccountEntryCloseCapture,
        val drain:NativeAccountEntryScopeDrain) {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        private var runtimeAccepted=false
        @Volatile private var owner:NativeDmTextWorkerSession?=null
        fun initialize() {
            producer=drain.producer(receipt,runtime) // Issuer BEFORE exclusive runtime handoff.
            runtimeAccepted=true // No fallible operation between issuer acceptance and handoff.
            binding=completion.bind(this,runtime,receipt)
            borrowed(runtime);producer!!.owned(this,ports(this))
        }
        fun acceptedRuntime()=runtimeAccepted
        private fun ports(subject:Any):List<NativeAccountEntryScopeDrain.Port> {
            check(completion.boundTo(this,runtime,receipt)) {"Exact worker aggregate binding required"}
            fun value(s:NativeAccountEntryLifecycleCompletion.Snapshot)=NativeAccountEntryScopeDrain.Observation(
                s.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                    s.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,s.failures.toList())
            return listOf(drain.port(subject,runtime,NativeAccountEntryScopeDrain.Kind.LIFECYCLE,
                {_,ms->value(completion.awaitReturns(ms))},{value(completion.snapshot())}))
        }
        fun borrowed(value:Any) {producer!!.borrowed(value);receipt.retain(value)}
        fun borrowedClosing(value:Any) {producer?.borrowed(value);receipt.retainClosing(value)}
        fun bind(value:NativeDmTextWorkerSession) {
            check(owner==null && value.nativeLifetime===this && value.nativeClose===receipt)
            owner=value // All constructor fields exist; no resource production in this constructor.
            producer!!.owned(value,ports(value));receipt.retain(value)
        }
        fun requireOwner(value:NativeDmTextWorkerSession) {check(owner===value && value.nativeLifetime===this)}
        fun nativeFailure(error:Throwable) {binding?.nativeFailure(error)}
        fun <T> request(refused:()->T,body:()->T):T {
            val actor=checkNotNull(binding).beginRequest() ?: return refused()
            try {return body()}
            catch(error:Throwable) {error.suppressed.forEach(actor::fault);throw error}
            finally {actor.returned()}
        }
        fun callback(body:()->Unit) {
            val actor=checkNotNull(binding).beginRequest() ?: return
            try {body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun cleanup(body:()->Unit) {
            val actor=checkNotNull(binding).beginCleanup()
            try {body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun close(body:()->Unit) {
            receipt.firstClose {
                val exact=binding;val actor=exact?.beginClose()
                check(exact==null || actor!=null) {"Lost exact aggregate first closer"}
                try {nativeWorkerCapturedCloseAll(listOf(
                    {producer?.owned(this,ports(this));receipt.retainClosing(this)},
                    {owner?.let {producer?.owned(it,ports(it));receipt.retainClosing(it)};Unit},body))}
                catch(error:Throwable) {actor?.fault(error);throw error}
                finally {actor?.returned()}
            }
        }
        /** A separate borrower record BEFORE every fixed native producer. The
         * callee's exact owning record is mandatory and controls its first close. */
        fun <T:Closeable> acquire(create:()->T,valid:(T)->Boolean,publish:(T)->Unit):T = capture.producing {
            val record=capture.reserve();var local:T?=null
            var actor:NativeAccountEntryLifecycleCompletion.Actor?=null
            try {
                drain.producer(record,runtime).borrowed(runtime)
                actor=checkNotNull(binding).beginCleanup()
                val result=create()
                // A returned reference is not disposal authority. Fixed native creator first.
                demand(valid(result),VaultError.INVALID)
                local=result
                drain.producer(record,runtime).borrowed(result);record.retain(result);actor.retain(result)
                publish(result)
                result
            } catch(original:Throwable) {
                actor?.producerFault(original) // A lock that stopped the creation is no fault (points 32/33, source283).
                try {local?.close()} catch(cleanup:Throwable) {
                    actor?.fault(cleanup)
                    if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                }
                throw original
            } finally {
                try {record.firstClose {}} finally {actor?.returned()}
            }
        }
        /** Provider-local unpublished child. Both provider rollback and parent
         * disposal use this SAME first closer, including throw before return. */
        private inner class HintLease(val record:NativeAccountEntryCloseCapture.Record):Closeable {
            private var raw:Closeable?=null
            fun retain(value:Closeable) {
                check(raw==null || raw===value) {"Multiple native hint acquisitions"}
                raw=value // Before metadata can fail; exact native producer already owns it.
                drain.producer(record,runtime).owned(value,ports(value));record.retain(value)
            }
            fun returned(value:Closeable) {check(raw===value) {"Foreign returned hint handle"}}
            fun closeExact(value:Closeable) {check(raw===value);close()}
            override fun close() {record.firstClose {raw?.close()}}
        }
        fun hints(create:((Closeable)->Unit,(Closeable)->Unit)->Closeable,
            publish:(Closeable)->Unit):Closeable = capture.producing {
            val record=capture.reserve();var held:HintLease?=null
            var actor:NativeAccountEntryLifecycleCompletion.Actor?=null
            try {
                drain.producer(record,runtime).borrowed(runtime)
                actor=checkNotNull(binding).beginCleanup()
                val selected=HintLease(record);held=selected
                drain.producer(record,runtime).owned(selected,ports(selected));record.retain(selected)
                val result=create(selected::retain,selected::closeExact)
                selected.returned(result)
                publish(selected) // No parent-record acquisition after its first close returned.
                selected
            } catch(original:Throwable) {
                actor?.producerFault(original) // A lock that stopped the creation is no fault (points 32/33, source283).
                try {val local=held;if(local==null)record.firstClose {} else local.close()}
                catch(cleanup:Throwable) {
                    actor?.fault(cleanup)
                    if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                }
                throw original
            } finally {actor?.returned()}
        }
    }

    companion object {
        /** Ownership transfer: successful construction and failed construction both close the
         * supplied runtime on termination. Nothing here clears its slot or provisions an account.
         * The ordinary application has no route to this factory yet; shadow/native owners only.
         */
        fun take(runtime:NativeDmRuntime):NativeDmTextWorkerSession=takeRuntime(runtime,{}) {}
        /** The profile lane is woken when a new chat partner is due the photo ([NativeDmRuntime.photoPeersDue]); side work. */
        private fun photoPeers(runtime:NativeDmRuntime,session:NativeDmTextWorkerSession?) {
            if(session==null)return
            // Advisory only: a locked vault or anything else here never touches the DM lane that asked.
            runCatching { if(runtime.photoPeersDue())session.tellProfilesSoon() }
        }
        private fun takeRuntime(runtime:NativeDmRuntime,onGroupWork:()->Unit,onOutgoingAttempt:()->Unit):NativeDmTextWorkerSession {
            var incoming:NativeDmTextIncomingWorker?=null
            var outgoing:NativeDmTextOutgoingWorker?=null
            try {
                // A key share taken from the DM queue can make group messages that waited for it readable; a group root from
                // another device of this account gives the group lane a group to pin.
                incoming=NativeDmTextIncomingWorker.forRuntime(runtime) { result -> if(result.controls>0 || result.textControls>0)onGroupWork() }
                outgoing=NativeDmTextOutgoingWorker.forRuntime(runtime) { result ->
                    // Advisory wake only; the delivery lane rediscovers its FULL native journal.
                    // A lost ACK push cannot strand work that appeared after the initial wake.
                    if(result.submissionCalls>0)onOutgoingAttempt()
                }
                return NativeDmTextWorkerSession(incoming,outgoing,runtime)
            } catch(failure:Throwable) {
                try { closeAll(listOfNotNull(runtime,incoming,outgoing)) }
                catch(cleanup:Throwable) { if(cleanup!==failure)failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        /** Connect only an explicitly attached socket-bound runtime. INCOMING wakes authoritative
         * polling; PREKEYS_LOW wakes a separate existing-device replenishment worker; STORAGE_ACK
         * wakes independent authoritative proof recovery, never trusts the push body. All lanes wake once at attach
         * so hints missed before subscription cannot strand durable work. No automatic reconnect here: the page asks for one,
         * and a reconnected socket on the same line calls [reconnected]. */
        /** Native caller exclusively hands over this captured runtime. Provenance
         * alone grants no sharing, source/admission or JS authority. Local acquisitions
         * compensate even when asynchronous detach already started the session's close. */
        /** Fixed native creators, no JS-selected factory/account/source. */
        internal fun takeConnectedCaptured(runtime:NativeDmRuntime,net:NetPlugin,
            capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):NativeDmTextWorkerSession {
            demand(runtime.capturedBy(capture),VaultError.UNAVAILABLE)
            return createConnectedCaptured(runtime,capture,drain,
                {owner->NativeDmTextIncomingWorker.forRuntimeCaptured(runtime,capture,drain) {result->
                    if(result.controls>0 || result.textControls>0)owner.get()?.wakeGroups()
                    // A new message may open a chat with someone the profile photo is for («Все»).
                    if(result.committed.any { !it.duplicateEnvelope && !it.duplicateLogical })photoPeers(runtime,owner.get())}},
                {owner->NativeDmTextOutgoingWorker.forRuntimeCaptured(runtime,capture,drain) {result->
                    if(result.submissionCalls>0) { owner.get()?.wakeDelivery();photoPeers(runtime,owner.get()) }}},
                {NativeDmPrekeysWorker.forRuntimeCaptured(runtime,capture,drain)},
                {NativeDmDeliveryWorker.forRuntimeCaptured(runtime,capture,drain)},
                {NativeGroupIncomingWorker.forRuntimeCaptured(runtime,capture,drain)},
                {NativeGroupOutgoingWorker.forRuntimeCaptured(runtime,capture,drain)},
                {selected,lifetime,retain,closeExact->
                    // The hints of the entry's line, which outlive a lost socket.
                    net.watchNativeHintsCaptured(runtime.lineScope(),onHint={hint->lifetime.callback {
                        when(hint) {
                            NativeDmHint.INCOMING->{selected.wakeIncoming();selected.wakeGroups()}
                            NativeDmHint.PREKEYS_LOW->selected.wakePrekeys()
                            NativeDmHint.STORAGE_ACK->selected.storageAckDelivery()
                            NativeDmHint.OWN_DEVICES->{selected.tellOwnDevicesSoon();selected.wakePrekeys()} // 2026-11-04: also whether this phone is still on it
                            NativeDmHint.GROUP_ROSTER->{runtime.refreshGroupRosterSoon();selected.wakeGroups()}
                        }
                    }},onDetached={lifetime.cleanup {selected.close()}},
                        onUnavailable={lifetime.cleanup {runtime.revokeAccess()}},retain=retain,closeExact=closeExact)
                },{runtime.lineScope();Unit})
        }
        private fun allocateCapturedLifetime(record:NativeAccountEntryCloseCapture.Record,
            create:()->CapturedLifetime):CapturedLifetime {
            try {return create()} catch(original:Throwable) {
                // No issuer acceptance/native acquisition: caller Runtime stays caller-owned.
                try {record.firstClose {throw original}} catch(cleanup:Throwable) {
                    if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                };throw original
            }
        }
        /** Private fixture ports never become a production auth/source authority. */
        private fun createConnectedCaptured(runtime:NativeDmRuntime,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,
            intake:(AtomicReference<NativeDmTextWorkerSession?>)->NativeDmTextIncomingWorker,
            output:(AtomicReference<NativeDmTextWorkerSession?>)->NativeDmTextOutgoingWorker,
            keys:()->NativeDmPrekeysWorker,proofs:()->NativeDmDeliveryWorker,
            groups:()->NativeGroupIncomingWorker,sends:()->NativeGroupOutgoingWorker,
            watch:(NativeDmTextWorkerSession,CapturedLifetime,(Closeable)->Unit,(Closeable)->Unit)->Closeable,
            current:()->Unit):NativeDmTextWorkerSession = capture.producing {
                val record=capture.reserve()
                val lifetime=allocateCapturedLifetime(record) {CapturedLifetime(record,runtime,capture,drain)}
                // A bad issuer has no exclusive runtime disposal authority.
                try {lifetime.initialize()} catch(original:Throwable) {
                    lifetime.nativeFailure(original)
                    try {lifetime.close {if(lifetime.acceptedRuntime())runtime.close()}} catch(cleanup:Throwable) {
                        if(cleanup!==original && original.suppressed.none {it===cleanup})original.addSuppressed(cleanup)
                    };throw original
                }
                val owner=AtomicReference<NativeDmTextWorkerSession?>(null)
                var incoming:NativeDmTextIncomingWorker?=null;var outgoing:NativeDmTextOutgoingWorker?=null
                var session:NativeDmTextWorkerSession?=null
                try {
                    incoming=lifetime.acquire({intake(owner)},{it.capturedBy(capture,runtime,drain)},{})
                    outgoing=lifetime.acquire({output(owner)},{it.capturedBy(capture,runtime,drain)},{})
                    val selected=NativeDmTextWorkerSession(incoming,outgoing,runtime,record,lifetime)
                    session=selected;owner.set(selected);lifetime.requireOwner(selected)
                    demand(!selected.closed.get(),VaultError.LOCKED);current()
                    lifetime.acquire(keys,{it.capturedBy(capture,runtime,drain)},{
                        demand(!selected.closed.get(),VaultError.LOCKED);selected.prekeys.set(it)
                        if(selected.closed.get() && selected.prekeys.compareAndSet(it,null))it.close()
                        demand(!selected.closed.get(),VaultError.LOCKED)})
                    lifetime.acquire(proofs,{it.capturedBy(capture,runtime,drain)},{
                        demand(!selected.closed.get(),VaultError.LOCKED);selected.delivery.set(it)
                        if(selected.closed.get() && selected.delivery.compareAndSet(it,null))it.close()
                        demand(!selected.closed.get(),VaultError.LOCKED)})
                    lifetime.acquire(groups,{it.capturedBy(capture,runtime,drain)},{
                        demand(!selected.closed.get(),VaultError.LOCKED);selected.groups.set(it)
                        if(selected.closed.get() && selected.groups.compareAndSet(it,null))it.close()
                        demand(!selected.closed.get(),VaultError.LOCKED)})
                    lifetime.acquire(sends,{it.capturedBy(capture,runtime,drain)},{
                        demand(!selected.closed.get(),VaultError.LOCKED);selected.groupSends.set(it)
                        if(selected.closed.get() && selected.groupSends.compareAndSet(it,null))it.close()
                        demand(!selected.closed.get(),VaultError.LOCKED)})
                    lifetime.hints({retain,closeExact->watch(selected,lifetime,retain,closeExact)},{
                        demand(!selected.closed.get(),VaultError.LOCKED)
                        demand(selected.hints.compareAndSet(null,it),VaultError.INVALID)
                        if(selected.closed.get() && selected.hints.compareAndSet(it,null))it.close()
                        demand(!selected.closed.get(),VaultError.LOCKED)})
                    selected.wakeAll();selected.wakePrekeys();selected.wakeDelivery();selected.wakeGroups();selected.wakeGroupSends()
                    demand(!selected.closed.get(),VaultError.LOCKED);selected
                } catch(original:Throwable) {
                    lifetime.nativeFailure(original)
                    nativeWorkerCapturedCompensate(original,listOf({
                        val selected=session
                        if(selected!=null)selected.close() else lifetime.close {
                            nativeWorkerCapturedCloseAll(listOf({runtime.close()},{incoming?.close()},{outgoing?.close()}))
                        }
                    }))
                    throw original
                }
            }

        fun takeConnected(runtime:NativeDmRuntime,net:NetPlugin):NativeDmTextWorkerSession {
            val owner=AtomicReference<NativeDmTextWorkerSession?>(null)
            val session=takeRuntime(runtime,{ owner.get()?.wakeGroups() }) { owner.get()?.wakeDelivery() };owner.set(session)
            try {
                runtime.connectionScope()
                val keys=NativeDmPrekeysWorker.forRuntime(runtime)
                session.prekeys.set(keys)
                if(session.closed.get())session.prekeys.getAndSet(null)?.close()
                val proofs=NativeDmDeliveryWorker.forRuntime(runtime)
                session.delivery.set(proofs)
                if(session.closed.get())session.delivery.getAndSet(null)?.close()
                val groups=NativeGroupIncomingWorker.forRuntime(runtime)
                session.groups.set(groups)
                if(session.closed.get())session.groups.getAndSet(null)?.close()
                val sends=NativeGroupOutgoingWorker.forRuntime(runtime)
                session.groupSends.set(sends)
                if(session.closed.get())session.groupSends.getAndSet(null)?.close()
                val binding=net.watchNativeHints(runtime.connectionScope(),onHint={ hint ->
                    when(hint) {
                        NativeDmHint.INCOMING->{ session.wakeIncoming();session.wakeGroups() }
                        NativeDmHint.PREKEYS_LOW->session.wakePrekeys()
                        NativeDmHint.STORAGE_ACK->session.storageAckDelivery()
                        NativeDmHint.OWN_DEVICES->{session.tellOwnDevicesSoon();session.wakePrekeys()} // 2026-11-04: also whether this phone is still on it
                        NativeDmHint.GROUP_ROSTER->{runtime.refreshGroupRosterSoon();session.wakeGroups()}
                    }
                },onDetached={ session.close() },onUnavailable={ runtime.revokeAccess() })
                session.hints.set(binding)
                // Async detach can race the ownership transfer. Never leave a live orphan binding.
                if(session.closed.get())session.hints.getAndSet(null)?.close()
                else { session.wakeAll();session.wakePrekeys();session.wakeDelivery();session.wakeGroups();session.wakeGroupSends() }
                return session
            } catch(failure:Throwable) {
                try { session.close() } catch(cleanup:Throwable) { if(cleanup!==failure)failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        private fun closeAll(resources:List<Closeable>) {
            var failure:Throwable?=null
            resources.forEach { resource ->
                try { resource.close() } catch(error:Throwable) {
                    val previous=failure
                    if(previous==null)failure=error else if(previous!==error)previous.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }
}
