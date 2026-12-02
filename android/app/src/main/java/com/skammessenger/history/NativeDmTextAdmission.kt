package com.skammessenger.history

import android.os.Looper
import com.skammessenger.CryptoPlugin
import com.skammessenger.NativeDmLine
import com.skammessenger.NetPlugin
import com.skammessenger.ratchet.DmV2Transport
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Two-phase native admission: code selects/restores a slot, THEN the app authenticates a socket
 * with that exact loaded identity, THEN finish transfers ownership to its text workers. An old
 * socket cannot authenticate a new identity even when the public account is the same.
 * First-start enrollment finishes before text workers attach. This object does not provision
 * custody, import messages or reconnect automatically; ordinary and native cutover gates remain.
 */
internal class NativeDmTextAdmission private constructor(private val slot:NativeAccountSlot,
                                                        private val enrollBeforeAttach:Boolean=false,
    private val nativeClose:NativeAccountEntryCloseCapture.Record?=null,
    private val nativeCapture:NativeAccountEntryCloseCapture?=null,
    private val nativeDrain:NativeAccountEntryScopeDrain?=null,
    private val nativeObservation:CapturedAdmission?=null):Closeable {
    init {nativeClose?.retain(this);demand((nativeCapture==null)==(nativeDrain==null),VaultError.INVALID)
        if(nativeClose!=null)demand(nativeCapture!=null && nativeClose.belongsTo(nativeCapture),VaultError.INVALID)
        nativeObservation?.constructed(this)}
    enum class State { OPEN, ATTACHING, TRANSFERRED, CLOSED }
    private val state=AtomicReference(State.OPEN)
    private val slotClosed=AtomicBoolean(false)
    private val cleaned=AtomicBoolean(false)
    private val cleanupError=AtomicBoolean(false)
    private val legacyLifecycle=if(nativeCapture==null)NativeDmAccountLifecycle(slot.identity,signal={revoke()},cleanup={closeSlot()}) else null
    private val lifecycle:NativeDmAccountLifecycle get()=nativeLifecycle ?: checkNotNull(legacyLifecycle)
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture)=nativeClose?.belongsTo(capture)==true && nativeCapture===capture
    val status:State get()=state.get()
    val cleanupComplete:Boolean get()=cleaned.get()
    val cleanupFailed:Boolean get()=cleanupError.get() || lifecycle.failed

    /** Public routing metadata only, while this ticket owns the selected slot. No account hint. */
    fun account():HistoryAccount = nativeRead {accountOwned()}
    private fun accountOwned():HistoryAccount {
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        slot.openHistoryNamespace() // Check current account/server/generation/storage admission too.
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        return slot.account
    }

    /** This account's interface settings, read from its own
     * encrypted storage while the code's admission is open - before the page signs in. Read only, nothing else. */
    fun uiSettings():String? = nativeRead {
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        val text=slot.history.namespaceDmState(slot.session,slot.account,slot.openHistoryNamespace()).transaction { uiSettings() }
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        text
    }

    /** Ordinary gate is rechecked, then NetPlugin requires the newly authenticated exact identity. */
    fun finish(net:NetPlugin):NativeDmTextAccountSession = transfer(
        { slot.requireV2Cutover();if(enrollBeforeAttach)NativeAccountPreparation.enrollSelectedSlot(slot,net,::requireAttaching) }
    ) { NativeDmTextAccountSession.take(it,net) }
    internal fun finishNetFixture(net:NetPlugin):NativeDmTextAccountSession =
        transfer({ if(enrollBeforeAttach)NativeAccountPreparation.enrollSelectedSlot(slot,net,::requireAttaching) }) {
            NativeDmTextAccountSession.takeNetFixture(it,net)
        }
    internal fun finishFixture(attach:(NativeAccountSlot)->NativeDmRuntime):NativeDmTextAccountSession =
        transfer({ demand(!enrollBeforeAttach,VaultError.CONFLICT) }) {
            NativeDmTextAccountSession.takeFixture(it,attach(it))
        }
    internal fun finishEnrollmentFixture(backend:DmV2Transport,
                                         attach:(NativeAccountSlot)->NativeDmRuntime):NativeDmTextAccountSession =
        transfer({ NativeAccountPreparation.enrollSelectedFixture(slot,backend,::requireAttaching) }) {
            NativeDmTextAccountSession.takeFixture(it,attach(it))
        }

    private fun requireAttaching() { demand(state.get()==State.ATTACHING,VaultError.LOCKED) }
    /** [line] is the entry's own line, possibly without a socket (opened offline). */
    internal fun finishCaptured(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,line:NativeDmLine?=null):NativeDmTextAccountSession = nativeRead {finishCapturedOwned(net,capture,drain,line)}
    /** Fixed SHADOW counterpart of finishNetFixture through the complete
     * captured owning factory. Existing enrollment-before-attach order and sticky
     * TRANSFERRED/local late-failure compensation are shared with production.
     * Native fixture only; never product admission or a cutover/auth fallback. */
    internal fun finishNetFixtureCaptured(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain):NativeDmTextAccountSession = nativeRead {
        demand(capturedBy(capture,drain),VaultError.INVALID)
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        capture.producing {
            transfer({
                if(enrollBeforeAttach)NativeAccountPreparation.enrollSelectedSlot(slot,net,::requireAttaching)
            },capture) {NativeDmTextAccountSession.takeNetFixtureCaptured(it,net,capture,drain)}
        }
    }
    private fun finishCapturedOwned(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,line:NativeDmLine?):NativeDmTextAccountSession {
        demand(capturedBy(capture) && nativeDrain===drain,VaultError.INVALID)
        if(nativeObservation!=null)demand(capturedBy(capture,drain),VaultError.INVALID)
        demand(state.get()==State.OPEN,VaultError.LOCKED)
        return capture.producing {
            transfer({
                slot.requireV2Cutover()
                if(enrollBeforeAttach)NativeAccountPreparation.enrollSelectedSlot(slot,net,::requireAttaching)
            },capture) {NativeDmTextAccountSession.takeCaptured(it,net,capture,drain,line)}
        }
    }
    private fun transfer(prepare:()->Unit,nativeCapture:NativeAccountEntryCloseCapture?=null,
        take:(NativeAccountSlot)->NativeDmTextAccountSession):NativeDmTextAccountSession {
        if(nativeCapture==null) {
            demand(nativeObservation==null,VaultError.UNAVAILABLE) // Observed owner may use only exact captured transfer.
            return transferOwned(prepare,take) // Original legacy body and ordering.
        }
        if(nativeCapture!=null) {
            demand(capturedBy(nativeCapture) && nativeDrain!=null,VaultError.INVALID)
        }
        check(Looper.myLooper()!=Looper.getMainLooper()) {"Native text attachment must run off the UI thread"}
        // Refused OPEN -> ATTACHING is outside compensation, never reclaims an owner.
        demand(state.compareAndSet(State.OPEN,State.ATTACHING),VaultError.LOCKED)
        return completeTransfer(nativeCapture) {
            slot.openHistoryNamespace();requireAttaching();prepare()
            requireAttaching();slot.openHistoryNamespace();take(slot)
        }
    }
    private fun completeTransfer(nativeCapture:NativeAccountEntryCloseCapture,
        create:()->NativeDmTextAccountSession):NativeDmTextAccountSession {
        demand(capturedBy(nativeCapture) && nativeDrain!=null,VaultError.INVALID)
        var owner:NativeDmTextAccountSession?=null
        try {
            requireAttaching()
            val returned=create()
            returned.requireCapturedOwner(slot,nativeCapture,nativeDrain!!)
            owner=returned // Only the exact fixed creator's handoff grants local compensation ownership.
            demand(state.compareAndSet(State.ATTACHING,State.TRANSFERRED),VaultError.LOCKED)
            nativeObservation?.transferred(returned)
            close()
            return returned
        } catch(failure:Throwable) {
            state.compareAndSet(State.ATTACHING,State.CLOSED) // TRANSFERRED never demotes.
            val cleanup=listOf<()->Unit>(
                {if(owner!=null)owner!!.close() else closeSlot()},
                {close()})
            val observed=nativeObservation
            if(observed==null)nativeWorkerCapturedCompensate(failure,cleanup) else observed.compensate(failure,cleanup)
            throw failure
        }
    }

    private fun transferOwned(prepare:()->Unit,take:(NativeAccountSlot)->NativeDmTextAccountSession):NativeDmTextAccountSession {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native text attachment must run off the UI thread" }
        demand(state.compareAndSet(State.OPEN,State.ATTACHING),VaultError.LOCKED)
        var owner:NativeDmTextAccountSession?=null
        try {
            slot.openHistoryNamespace()
            requireAttaching()
            prepare() // Durable enrollment, with owner/identity/socket checks around every request.
            requireAttaching();slot.openHistoryNamespace()
            owner=take(slot)
            demand(state.compareAndSet(State.ATTACHING,State.TRANSFERRED),VaultError.LOCKED)
            lifecycle.close() // The text owner now has its own identity/lock binding.
            return owner
        } catch(error:Throwable) {
            state.set(State.CLOSED)
            // Even a late close/revocation must dispose a just-created owner; never publish it.
            try { if(owner!=null)owner.close() else closeSlot() }
            catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
            try { lifecycle.close() } catch(cleanup:Throwable) {
                if(cleanup!==error)error.addSuppressed(cleanup)
            }
            throw error
        }
    }
    /** Atomic only, suitable for the identity callback. TRANSFERRED belongs to the new owner. */
    private fun revoke():Boolean {
        nativeObservation?.fence()
        while(true) {
            val current=state.get()
            if(current==State.CLOSED || current==State.TRANSFERRED)return false
            if(state.compareAndSet(current,State.CLOSED))return true
        }
    }
    internal fun fenceAccess() {
        val observed=nativeObservation
        if(observed==null)fenceAccessOwned() else observed.delivery {fenceAccessOwned()}
    }
    private fun fenceAccessOwned() {
        if(revoke())slot.history.invalidateAccess(slot.session)
    }
    private fun closeSlot() {
        if(!slotClosed.compareAndSet(false,true))return
        try { slot.close() } catch(error:Throwable) { cleanupError.set(true);throw error }
        finally { cleaned.set(true) }
    }
    override fun close() {
        val observed=nativeObservation
        if(observed!=null) {
            demand(observed.completed(this),VaultError.UNAVAILABLE) // Partial capture never grants external close authority.
            observed.close {closeNativeOwned()};return
        }
        val receipt=nativeClose
        if(receipt==null)closeOwned() else receipt.firstClose {receipt.retainClosing(this);closeOwned()}
    }
    private fun closeOwned() {
        revoke() // TRANSFERRED is sticky: even repeated close cannot retake the new owner's slot.
        var error:Throwable?=null
        try { if(state.get()!=State.TRANSFERRED)closeSlot() } catch(failure:Throwable) { error=failure }
        try { lifecycle.close() } catch(failure:Throwable) {
            val first=error
            if(first==null)error=failure else if(first!==failure)first.addSuppressed(failure)
        }
        error?.let { throw it }
    }

    /** Metadata/actors for THIS fixed native prepared ticket, not another owner
     * or a completion state machine. Its caller transfers the exact captured Slot
     * only after initialize succeeds. Partial this never grants close authority. */
    private class CapturedAdmission(val receipt:NativeAccountEntryCloseCapture.Record,
        val slot:NativeAccountSlot,val capture:NativeAccountEntryCloseCapture,
        val drain:NativeAccountEntryScopeDrain) {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        private var acceptsSlot=false
        private var completed:NativeDmTextAdmission?=null
        fun initialize() {
            demand(receipt.belongsTo(capture) && slot.capturedBy(capture,drain),VaultError.INVALID)
            val owner=drain.producer(receipt,slot)
            binding=completion.bind(this,slot.identity,receipt)
            producer=owner
            owner.owned(this,ports(this));owner.borrowed(slot)
            acceptsSlot=true // Explicit exclusive handoff only AFTER exact native issuer/metadata.
        }
        fun acceptedSlot()=acceptsSlot
        fun constructed(value:NativeDmTextAdmission) {
            demand(value.nativeObservation===this && value.nativeClose===receipt && value.slot===slot &&
                value.nativeCapture===capture && value.nativeDrain===drain,
                VaultError.INVALID)
            checkNotNull(producer).owned(value,ports(value)) // Before the next field/provider.
        }
        fun complete(value:NativeDmTextAdmission) {
            demand(value.nativeObservation===this && value.nativeClose===receipt && value.slot===slot &&
                value.nativeCapture===capture && value.nativeDrain===drain,
                VaultError.INVALID)
            check(completed==null);completed=value
            checkNotNull(producer).borrowed(value.lifecycle) // Independent owning lifecycle receipt.
        }
        fun completed(value:NativeDmTextAdmission)=completed===value
        fun nativeFailure(error:Throwable) {binding?.nativeFailure(error)}
        fun fence() {binding?.fenceRequests()}
        fun transferred(recipient:NativeDmTextAccountSession) {
            checkNotNull(producer).transferred(slot,recipient) // AFTER sticky successful CAS only.
        }
        fun <T> produce(body:()->T):T {
            val actor=checkNotNull(binding).beginStart() ?: throw VaultException(VaultError.LOCKED)
            try {return body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun <T> request(body:()->T):T {
            val actor=checkNotNull(binding).beginRequest() ?: throw VaultException(VaultError.LOCKED)
            try {return body()} catch(error:Throwable) {
                // Existing policy/transport refusals keep the same outcome. Attached
                // cleanup faults still refuse native proof; other unexpected errors fault.
                if(error !is VaultException && error !is com.skammessenger.ratchet.DmV2TransportFailure)
                    actor.fault(error)
                error.suppressed.forEach {actor.fault(it)}
                throw error
            } finally {actor.returned()}
        }
        fun delivery(body:()->Unit) {
            val actor=checkNotNull(binding).beginCleanup()
            try {body()} catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun close(body:()->Unit) {
            val selected=binding
            if(selected==null) {receipt.firstClose(body);return}
            val actor=selected.beginClose() ?: return
            try {
                if(!receipt.firstClose {
                    // Metadata refusal cannot skip independent exact disposal.
                    closeAll(listOf({checkNotNull(producer).owned(this,ports(this))},body))
                })throw IllegalStateException("Captured prepared ticket lost first-close claim")
            } catch(error:Throwable) {actor.fault(error);throw error}
            finally {actor.returned()}
        }
        fun abandonUnaccepted(original:Throwable) {
            nativeFailure(original)
            // Allocation/issuer/metadata refusal never gained caller Slot disposal.
            close {throw original}
        }
        fun compensate(original:Throwable,actions:List<()->Unit>) {
            nativeFailure(original)
            actions.forEach {action->try {action()} catch(cleanup:Throwable) {
                nativeFailure(cleanup);attach(original,cleanup)
            }}
        }
        fun closeAll(actions:List<()->Unit>) {
            var first:Throwable?=null
            actions.forEach {action->try {action()} catch(error:Throwable) {
                nativeFailure(error)
                val previous=first
                if(previous==null)first=error else attach(previous,error)
            }}
            first?.let {throw it}
        }
        private fun attach(original:Throwable,cleanup:Throwable) {
            if(!reaches(original,cleanup) && !reaches(cleanup,original))original.addSuppressed(cleanup)
        }
        private fun reaches(from:Throwable,target:Throwable):Boolean {
            val seen=java.util.IdentityHashMap<Throwable,Boolean>()
            fun visit(value:Throwable):Boolean {
                if(value===target)return true
                if(seen.put(value,true)!=null)return false
                return value.cause?.let(::visit)==true || value.suppressed.any(::visit)
            }
            return visit(from)
        }
        fun ports(subject:Any):List<NativeAccountEntryScopeDrain.Port> {
            fun observation(value:NativeAccountEntryLifecycleCompletion.Snapshot)=
                NativeAccountEntryScopeDrain.Observation(
                    value.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                        value.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,value.failures)
            return listOf(NativeAccountEntryScopeDrain.Kind.READS,NativeAccountEntryScopeDrain.Kind.LIFECYCLE)
                .map {kind->drain.port(subject,slot,kind,{_,ms->
                    drain.requireWaitAllowed()
                    com.skammessenger.wallet.NativeWalletSourceGate.requireNotHeld()
                    observation(completion.awaitReturns(ms))
                },{observation(completion.snapshot())})}
        }
    }

    private fun <T> nativeRead(body:()->T):T {
        val observed=nativeObservation
        return if(observed==null)body() else observed.request(body)
    }
    internal fun capturedBy(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):Boolean=
        capturedBy(capture) && nativeDrain===drain && slot.capturedBy(capture,drain) &&
            nativeObservation?.completed(this)==true
    internal fun nativePorts(capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):
        List<NativeAccountEntryScopeDrain.Port> {
        demand(capturedBy(capture,drain),VaultError.INVALID)
        return nativeObservation!!.ports(this)
    }
    private fun closeNativeOwned() {
        revoke()
        val observed=checkNotNull(nativeObservation)
        observed.closeAll(listOf(
            {if(state.get()!=State.TRANSFERRED)closeSlot()},
            {lifecycle.close()}))
    }

    private val nativeLifecycle=if(nativeCapture!=null)NativeDmAccountLifecycle.createCaptured(slot.identity,
        signal={revoke()},cleanup={closeSlot()},capture=nativeCapture,drain=nativeDrain!!) else null
    companion object {
        /** Exact native prepared-owner handoff, AFTER a code/authorized biometric
         * root was opened and its namespace prepared by the caller. No selection,
         * enrollment, socket login, cutover change, ordinary flag or JS endpoint.
         * Failed issuer/metadata setup leaves caller Slot owned by that caller. */
        internal fun takePreparedCaptured(slot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain):NativeDmTextAdmission =
            takePreparedCapturedOwned(slot,capture,drain,false)

        /** Prepared entry which still needs the ORIGINAL device enrollment phase.
         * Issuance does not enroll/login or change any product/cutover flag.
         * finishCaptured requires the exact authenticated connection, enrolls before worker
         * transfer and retains the existing durable device/prekey protocol.
         * Same guarded native issuer/ownership and compensation as prepared entry. */
        internal fun takePreparedForEnrollmentCaptured(slot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain):NativeDmTextAdmission =
            takePreparedCapturedOwned(slot,capture,drain,true)

        private fun takePreparedCapturedOwned(slot:NativeAccountSlot,capture:NativeAccountEntryCloseCapture,
            drain:NativeAccountEntryScopeDrain,enrollBeforeAttach:Boolean):NativeDmTextAdmission {
            check(Looper.myLooper()!=Looper.getMainLooper()) {"Prepared native admission must run off Main"}
            demand(slot.capturedBy(capture,drain),VaultError.INVALID)
            return capture.producing {
                val receipt=capture.reserve()
                var observed:CapturedAdmission?=null
                var ticket:NativeDmTextAdmission?=null
                fun compensate(original:Throwable) {
                    val held=observed
                    if(held==null) {
                        try {receipt.firstClose {throw original}} catch(cleanup:Throwable) {
                            if(cleanup!==original)original.addSuppressed(cleanup)
                        }
                    } else if(!held.acceptedSlot())held.compensate(original,listOf({held.abandonUnaccepted(original)}))
                    else held.compensate(original,listOf({held.close {
                        val complete=ticket
                        if(complete==null)slot.close() else complete.closeNativeOwned()
                    }}))
                }
                var entered=false
                try {
                    val held=CapturedAdmission(receipt,slot,capture,drain);observed=held
                    held.initialize()
                    held.produce {
                        entered=true
                        try {
                            slot.openHistoryNamespace() // Caller prepared it; never create/re-enroll here.
                            val result=NativeDmTextAdmission(slot,enrollBeforeAttach,receipt,capture,drain,held)
                            ticket=result // Only complete constructor grants its close-method authority.
                            held.complete(result)
                            result.lifecycle.start();result.account();result
                        } catch(original:Throwable) {compensate(original);throw original}
                    }
                } catch(original:Throwable) {
                    if(!entered)compensate(original) // Refused START still owns only accepted exact Slot.
                    throw original
                }
            }
        }


        /** Consumes code before any socket login. Ordinary policy refuses before issuing a ticket. */
        fun open(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray):NativeDmTextAdmission {
            // Refuse before selecting a slot, revoking a legacy identity or writing preparation.
            try { demand(NativeDmBridgeWire.ORDINARY_AVAILABLE,VaultError.UNAVAILABLE) }
            catch(error:Throwable) { code.fill('\u0000');throw error }
            return openOwned(history,crypto,code,true) { it.requireV2Cutover();it.prepareHistoryNamespace();Unit }
        }
        /** The fingerprint of the one chosen account: the same product gate, cutover check and preparation. */
        fun openBiometric(history:NativeHistoryStore,crypto:CryptoPlugin,authorized:javax.crypto.Cipher):NativeDmTextAdmission {
            demand(NativeDmBridgeWire.ORDINARY_AVAILABLE,VaultError.UNAVAILABLE)
            return openSlot(true,{ NativeAccountSlot.openBiometric(history,crypto,authorized) }) { it.requireV2Cutover();it.prepareHistoryNamespace();Unit }
        }
        /** Native-only captured producer; ordinary and cutover remain unchanged.
         * A receipt exists before the nested Slot producer can fail or close. */
        internal fun openBiometricCaptured(history:NativeHistoryStore,crypto:CryptoPlugin,
            authorized:javax.crypto.Cipher,capture:NativeAccountEntryCloseCapture,drain:NativeAccountEntryScopeDrain):NativeDmTextAdmission =
            capture.producing {
                demand(NativeDmBridgeWire.ORDINARY_AVAILABLE,VaultError.UNAVAILABLE)
                val receipt=capture.reserve()
                var slot:NativeAccountSlot?=null;var admission:NativeDmTextAdmission?=null
                try {
                    val selected=NativeAccountSlot.openBiometricCaptured(history,crypto,authorized,capture)
                    demand(selected.capturedBy(capture),VaultError.INVALID)
                    slot=selected;receipt.retain(selected)
                    selected.requireV2Cutover();selected.prepareHistoryNamespace()
                    val opened=NativeDmTextAdmission(selected,true,receipt,capture,drain)
                    admission=opened;receipt.retain(opened);receipt.retain(opened.lifecycle)
                    opened.lifecycle.start();opened.account();opened
                } catch(error:Throwable) {
                    try {receipt.firstClose {
                        val opened=admission
                        if(opened!=null)opened.closeOwned() else slot?.close()
                    }} catch(cleanup:Throwable) {if(cleanup!==error)error.addSuppressed(cleanup)}
                    throw error
                }
            }

        /** Explicit native SHADOW only; namespace and device were prepared by the disposable fixture. */
        internal fun openFixture(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray):NativeDmTextAdmission =
            openOwned(history,crypto,code,false) { it.openHistoryNamespace();Unit }
        /** Native shadow qualification of code -> preparation -> socket login -> enrollment.
         * Custody already exists; never provisions a new slot or imports old messages. */
        internal fun openFirstStartFixture(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray):NativeDmTextAdmission =
            openOwned(history,crypto,code,true) {
                demand(com.skammessenger.ratchet.DeviceIdentity.isServerOrigin(it.account.server),VaultError.INVALID)
                it.prepareHistoryNamespace();Unit
            }

        private fun openOwned(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray,
                              enrollBeforeAttach:Boolean,
                              ready:(NativeAccountSlot)->Unit):NativeDmTextAdmission =
            try { openSlot(enrollBeforeAttach,{ NativeAccountSlot.open(history,crypto,code).also { code.fill('\u0000') } },ready) }
            finally { code.fill('\u0000') }
        private fun openSlot(enrollBeforeAttach:Boolean,open:()->NativeAccountSlot,
                             ready:(NativeAccountSlot)->Unit):NativeDmTextAdmission {
            var slot:NativeAccountSlot?=null
            var admission:NativeDmTextAdmission?=null
            try {
                slot=open()
                ready(slot)
                admission=NativeDmTextAdmission(slot,enrollBeforeAttach)
                admission.lifecycle.start()
                admission.account() // Lock racing registration cannot issue a usable OPEN ticket.
                return admission
            } catch(error:Throwable) {
                try { if(admission!=null)admission.close() else slot?.close() }
                catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}
