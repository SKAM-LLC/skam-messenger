package com.skammessenger.history

import android.os.Looper
import com.skammessenger.CryptoPlugin
import com.skammessenger.NetPlugin
import com.skammessenger.ratchet.*
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Explicit native first-start owner. Prepares empty history and enrolls a device, but never
 * admits messaging, ACKs, archive deletion or cutover. Not a Capacitor/JS API or auto-start hook.
 * A failure is resumed by code; it never creates another slot/device or erases the first one.
 * The borrowed store outlives this owner. No wallet or old message source is read/imported. */
internal class NativeAccountPreparation private constructor(private val slot:NativeAccountSlot):Closeable {
    /** The prepared account (its public key) and whether it opens without a code - for the start page's card. */
    internal fun accountId():String = slot.account.account
    internal fun opensWithoutCode():Boolean = runCatching { slot.deviceAccount() }.getOrDefault(false)
    private val closed=AtomicBoolean(false)
    private val namespace=slot.openHistoryNamespace()
    private val state=slot.history.namespaceDmState(slot.session,slot.account,namespace)
    data class Status(val account:HistoryAccount,val namespace:String,val device:String?,val epoch:Long?,val stage:String?) {
        val runtimeAllowed:Boolean get()=false
        val serverDeletionEligible:Boolean get()=false
    }
    /** Exact native owner cancellation only, without exporting slot/identity.
     * Listener may run under the identity monitor: fence/post only, never block. */
    fun onOwnerRevoked(listener:()->Unit):Closeable {
        demand(!closed.get(),VaultError.LOCKED)
        val subscription=slot.identity.onRevoked(listener)
        if(closed.get()) {
            subscription.close();throw VaultException(VaultError.LOCKED)
        }
        return subscription
    }
    private fun checkAccess() {
        check(Looper.myLooper()!=Looper.getMainLooper()) { "Native preparation must run off the UI thread" }
        demand(!closed.get(),VaultError.LOCKED)
        val current=slot.openHistoryNamespace()
        demand(current.id==namespace.id && current.intent==namespace.intent,VaultError.STALE)
        state.transaction { Unit }
    }
    private fun <T> guarded(action:()->T):T { checkAccess();val result=action();checkAccess();return result }
    fun status():Status=guarded { state.transaction {
        val r=enrollment()
        try { Status(slot.account,namespace.id,r?.deviceId,r?.epoch,r?.stage) }
        finally { r?.deviceSigningSecret?.fill(0) }
    } }
    /** Host cancellation is an atomic native predicate; no UI work under identity monitors. */
    private fun checkHostAccess(active:()->Boolean) {
        demand(active(),VaultError.LOCKED);checkAccess();demand(active(),VaultError.LOCKED)
    }
    /** Authentication must already bind THIS restored identity and origin, never a legacy socket. */
    fun enroll(net:NetPlugin,hostActive:()->Boolean={true}):Status=enrollSelectedSlot(slot,net) { checkHostAccess(hostActive) }
    /** Original native source and original selected namespace: publication precedes durable admission.
     * A server refusal never becomes a local FULL ACK or a writable policy override. */
    internal fun completeNativeCutover(net:NetPlugin,loan:NativeHistoryStore.EntryBorrow,hostActive:()->Boolean) {
        checkHostAccess(hostActive);loan.requireSourceRetiredFor(slot)
        val published=enroll(net,hostActive)
        demand(published.stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED,VaultError.UNAVAILABLE)
        checkHostAccess(hostActive);slot.completeV2Cutover(loan);checkHostAccess(hostActive)
    }
    /** Trusted native qualification backend only. No JS registration or production flag override. */
    internal fun enrollFixture(backend:DmV2Transport,hostActive:()->Boolean={true}):Status=enrollSelectedFixture(slot,backend) { checkHostAccess(hostActive) }
    /** Fixture only: the slot index and generation the phone's notification hold names (NativePushSlot). */
    internal fun notificationSlotFixture():Pair<Int,String> = slot.session.opened.slot.index to slot.session.generation
    /** Native phases on THIS genuine code/authorized-biometric Slot. Each fixed
     * provider keeps its own actors/ports; retain publishes the exact completed
     * handle to the existing Lease before any fallible caller/postcheck. */
    internal fun connectForNative(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,hostActive:()->Boolean,
        retain:(NetPlugin.NativeConnectionLease)->Unit,timeoutMillis:Long=30_000,name:String?=null):NetPlugin.NativeConnectionLease =
        // Review P2-2: a code entry without the network (a lost socket, a sign-in the
        // server refused) is the attempt's ordinary outcome: the root is not faulted, so the entry is not BLOCKED until a restart.
        // Every other failure is still recorded on the root through compensate, and every cleanup failure always is.
        slot.useNativeReconnect(capture,drain) {
            checkHostAccess(hostActive)
            var local:NetPlugin.NativeConnectionLease?=null
            try {
                val exact=net.connectForNative(slot,capture,drain,hostActive,timeoutMillis,name);local=exact
                exact.request {retain(exact);checkHostAccess(hostActive)}
                exact
            }catch(original:Throwable) {
                val ordinary=local?.ordinaryOutcome(original) ?: com.skammessenger.isOrdinaryNetOutcome(original,runCatching {!hostActive()}.getOrDefault(true))
                slot.compensateNativePreparation(capture,drain,original,listOf({local?.close()}),faultOriginal=!ordinary);throw original
            }
        }
    /** Consumes this Preparation using its EXISTING closed CAS. After exclusive
     * handoff the Preparation cannot close the transferred Slot. The Admission
     * retains cutover -> device enrollment -> owning Session order unchanged. */
    internal fun finishCaptured(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,hostActive:()->Boolean,
        retainAdmission:(NativeDmTextAdmission)->Unit,retainSession:(NativeDmTextAccountSession)->Unit):NativeDmTextAccountSession =
        finishPreparedNative(net,capture,drain,hostActive,retainAdmission,retainSession) {ticket->
            ticket.finishCaptured(net,capture,drain)
        }
    /** Fixed SHADOW qualification endpoint; never selected by production/UI,
     * ordinary flags, an exception, JS/options or a caller-supplied finish body. */
    internal fun finishNetFixtureCaptured(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,hostActive:()->Boolean,
        retainAdmission:(NativeDmTextAdmission)->Unit,retainSession:(NativeDmTextAccountSession)->Unit):NativeDmTextAccountSession =
        finishPreparedNative(net,capture,drain,hostActive,retainAdmission,retainSession) {ticket->
            ticket.finishNetFixtureCaptured(net,capture,drain)
        }
    private fun finishPreparedNative(net:NetPlugin,capture:NativeAccountEntryCloseCapture,
        drain:NativeAccountEntryScopeDrain,hostActive:()->Boolean,
        retainAdmission:(NativeDmTextAdmission)->Unit,retainSession:(NativeDmTextAccountSession)->Unit,
        finish:(NativeDmTextAdmission)->NativeDmTextAccountSession):NativeDmTextAccountSession =
        // Review P2-2 (2026-10-12): as connectForNative above, a lost network while finishing is not a root fault.
        slot.useNativeReconnect(capture,drain) {
            checkHostAccess(hostActive)
            // Before CAS this owner remains the caller's. Refused duplicate
            // completion must never reclaim somebody else's transferred Slot.
            demand(closed.compareAndSet(false,true),VaultError.LOCKED)
            var ticket:NativeDmTextAdmission?=null
            var session:NativeDmTextAccountSession?=null
            try {
                demand(hostActive(),VaultError.LOCKED)
                val admission=NativeDmTextAdmission.takePreparedForEnrollmentCaptured(slot,capture,drain);ticket=admission
                retainAdmission(admission);demand(hostActive(),VaultError.LOCKED)
                val owner=finish(admission);session=owner // Fixed Admission's owning handoff, before postchecks.
                owner.requireCapturedOwner(slot,capture,drain)
                retainSession(owner)
                demand(hostActive() && owner.status==NativeDmTextAccountSession.State.OPEN,VaultError.LOCKED)
                owner
            }catch(original:Throwable) {
                val ordinary=com.skammessenger.isOrdinaryNetOutcome(original,runCatching {!hostActive()}.getOrDefault(true))
                slot.compensateNativePreparation(capture,drain,original,listOf(
                    {session?.close()},{ticket?.close()},
                    {if(ticket==null)slot.close()}),faultOriginal=!ordinary)
                throw original
            }
        }

    override fun close() {
        if(!closed.compareAndSet(false,true))return
        slot.close()
    }
    companion object {
        /** Borrowed slot: the admission retains ownership throughout enrollment and attachment. */
        internal fun enrollSelectedSlot(slot:NativeAccountSlot,net:NetPlugin,requireOwner:()->Unit):Status {
            requireOwner();slot.openHistoryNamespace()
            // The socket is taken only when the
            // enrolment asks the server something. An enrolled device asks nothing and opens without a network; a new one still
            // needs it (no connection: an ordinary transport failure). The first request pins the socket of that moment.
            val connection=lazy {net.captureNativeConnection(slot.account.account,slot.identity,slot.account.server)}
            val backend=NetDmV2Transport(slot.account.account,{ request ->
                net.requestNative(slot.account.account,request,expectedIdentity=slot.identity,
                    expectedOrigin=slot.account.server,expectedConnection=connection.value)
            })
            // A lock while the device enrols revokes the
            // connection's identity, and its check threw a plain IllegalStateException - recorded as a lifecycle fault by the
            // admission's request and both compensations, so the page open stayed borrowed until a restart. A revoked
            // connection or identity is the entry ending: a bare LOCKED, the stop every layer already treats as no fault.
            return enrollSelectedFixture(slot,backend) {
                requireOwner()
                try { if(connection.isInitialized())connection.value.requireCurrent() else slot.identity.requireCurrent() }
                catch(revoked:IllegalStateException) { if(revoked is VaultException)throw revoked;throw VaultException(VaultError.LOCKED) }
            }
        }
        /** Whether the selected Slot's device enrolment is complete, read from its record only
         * (no network): such a device asks the server nothing when it is enrolled again at an open. */
        internal fun selectedSlotEnrolled(slot:NativeAccountSlot):Boolean=selectedSlotStage(slot)==DeviceEnrollment.STAGE_KEYS_PUBLISHED
        /** Whether another device of the account removed this one, as its enrolment
         * record already says (learned at an earlier open or by a worker); no network. */
        internal fun selectedSlotRevoked(slot:NativeAccountSlot):Boolean=selectedSlotStage(slot)==DeviceEnrollment.STAGE_REVOKED
        /** Review 2026-10-15 (point 25, M2): the removal of a revoked Slot's device proven by the account's signed own list
         * (DeviceEnrollment.revocationProven): from the record, or the server's list on this socket now. False without a
         * network or proof; never a lifecycle fault (outside the admission's transfer, ordinary request outcomes only). */
        internal fun selectedSlotRevocationProven(slot:NativeAccountSlot,net:NetPlugin):Boolean {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native preparation must run off the UI thread" }
            return try {
                val connection=lazy {net.captureNativeConnection(slot.account.account,slot.identity,slot.account.server)}
                val backend=NetDmV2Transport(slot.account.account,{ request ->
                    net.requestNative(slot.account.account,request,expectedIdentity=slot.identity,
                        expectedOrigin=slot.account.server,expectedConnection=connection.value)
                })
                val state=slot.history.namespaceDmState(slot.session,slot.account,slot.openHistoryNamespace())
                DeviceEnrollment(state.enrollmentView(),state.engine(),
                    AppAccountSigner(slot.account.account,slot.account.server,{ slot.crypto },slot.identity),backend,slot.account.server)
                    .revocationProven()
            } catch(_:Exception) { false }
        }
        private fun selectedSlotStage(slot:NativeAccountSlot):String? {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native preparation must run off the UI thread" }
            val state=slot.history.namespaceDmState(slot.session,slot.account,slot.openHistoryNamespace())
            return state.transaction { val r=enrollment();try { r?.stage } finally { r?.deviceSigningSecret?.fill(0) } }
        }
        internal fun enrollSelectedFixture(slot:NativeAccountSlot,backend:DmV2Transport,requireOwner:()->Unit):Status {
            check(Looper.myLooper()!=Looper.getMainLooper()) { "Native preparation must run off the UI thread" }
            requireOwner();qualify(slot.account)
            val namespace=slot.openHistoryNamespace()
            val state=slot.history.namespaceDmState(slot.session,slot.account,namespace)
            fun current() {
                requireOwner()
                val n=slot.openHistoryNamespace()
                demand(n.id==namespace.id && n.intent==namespace.intent,VaultError.STALE)
                state.transaction { Unit };requireOwner()
            }
            val transport=object:DmV2Transport {
                private fun <T> request(action:()->T):T { current();val r=action();current();return r }
                override fun publishDevice(certText:String,certSig:String,listText:String,listSig:String):Long=
                    request { backend.publishDevice(certText,certSig,listText,listSig) }
                override fun publishPrekeys(device:String,epoch:Long,keys:List<PrekeyBatchItem>,fallback:PrekeyBatchItem?):PrekeyCounters=
                    request { backend.publishPrekeys(device,epoch,keys,fallback) }
                override fun prekeyCount(device:String,epoch:Long):PrekeyCounters=request { backend.prekeyCount(device,epoch) }
                override fun ownDeviceList():OwnDeviceList?=request { backend.ownDeviceList() }
                override fun ownAuthorizationList():OwnDeviceList?=request { backend.ownAuthorizationList() }
            }
            current()
            val enrollment=DeviceEnrollment(state.enrollmentView(),state.engine(),
                AppAccountSigner(slot.account.account,slot.account.server,{ slot.crypto },slot.identity),transport,slot.account.server)
            val record=try { enrollment.ensure() } catch(error:EnrollmentException) {
                if(error.code=="revoked")try { slot.history.forgetNotificationsOfRevoked(slot.session) } catch(cleanup:Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
            try {
                current()
                val result=Status(slot.account,namespace.id,record.deviceId,record.epoch,record.stage)
                current();return result
            } finally { record.deviceSigningSecret.fill(0) }
        }
        private fun qualify(account:HistoryAccount) { demand(DeviceIdentity.isServerOrigin(account.server),VaultError.INVALID) }
        fun create(history:NativeHistoryStore,crypto:CryptoPlugin,index:Int,code:CharArray,
                   account:HistoryAccount):NativeAccountPreparation=owned(code) {
            qualify(account);NativeAccountSlot.provision(history,crypto,index,code,account)
        }
        fun resume(history:NativeHistoryStore,crypto:CryptoPlugin,code:CharArray):NativeAccountPreparation=owned(code) {
            NativeAccountSlot.open(history,crypto,code)
        }
        /** The same open by code inside the entry host: the slot comes from the host's native store loan (its genuine CODE
         * root, the vault-wide attempts and backoff), never a second store. */
        internal fun resumeFromLoan(loan:NativeHistoryStore.EntryBorrow,crypto:CryptoPlugin,code:CharArray):NativeAccountPreparation=
            owned(code) { loan.openCode(crypto,code) }
        /** Native first start after CODE confirmation, preserving the already-authenticated native identity. */
        internal fun createFromLoan(loan:NativeHistoryStore.EntryBorrow,crypto:CryptoPlugin,code:CharArray,
            server:String,adding:Boolean=false):NativeAccountPreparation=owned(code) {loan.createCode(crypto,code,server,adding)}
        /** The same first start without a code - the account opens by its
         * device record from then on; the header code is derived natively and never reaches the screen. */
        internal fun createDeviceFromLoan(loan:NativeHistoryStore.EntryBorrow,crypto:CryptoPlugin,
            server:String):NativeAccountPreparation=owned(CharArray(0)) {loan.createDevice(crypto,server)}
        /** The entry host's open without a code (the fallback when the page's own open found the cutover unfinished). */
        internal fun openDeviceFromLoan(loan:NativeHistoryStore.EntryBorrow,crypto:CryptoPlugin):NativeAccountPreparation=
            owned(CharArray(0)) {loan.openDevice(crypto)}
        private fun owned(code:CharArray,open:()->NativeAccountSlot):NativeAccountPreparation {
            var slot:NativeAccountSlot?=null
            try {
                slot=open();qualify(slot.account);slot.prepareHistoryNamespace()
                return NativeAccountPreparation(slot).also { it.status() }
            } catch(error:Throwable) {
                try { slot?.close() } catch(cleanup:Throwable) { if(cleanup!==error)error.addSuppressed(cleanup) }
                throw error
            } finally { code.fill('\u0000') }
        }
    }
}
