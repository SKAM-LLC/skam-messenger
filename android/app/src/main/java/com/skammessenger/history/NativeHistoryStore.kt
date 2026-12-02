package com.skammessenger.history

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.skammessenger.ratchet.DmChatText
import com.skammessenger.ratchet.DeviceIdentity
import com.skammessenger.ratchet.DmChatContent
import com.skammessenger.ratchet.DmChatMessage
import com.skammessenger.ratchet.DmChatBody
import com.skammessenger.ratchet.DmChatHeader
import com.skammessenger.ratchet.DeviceIdentityException
import com.skammessenger.ratchet.DeviceEnrollment
import com.skammessenger.ratchet.DmV2Wire
import com.skammessenger.ratchet.GroupRosterV2Wire
import com.skammessenger.ratchet.GroupChatHeader
import com.skammessenger.ratchet.GroupChatMessage
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher

internal data class HistoryMessage(val chat: String, val logicalId: String, val revision: Long,
    val timestamp: Long, val body: ByteArray, val envelope: ByteArray) {
    init {
        VaultFormat.textBound(chat,256);VaultFormat.textBound(logicalId,128)
        demand(revision>=0 && timestamp>=0,VaultError.INVALID)
        demand(body.size<=VaultFormat.MAX_BODY && envelope.size<=VaultFormat.MAX_ENVELOPE,VaultError.INVALID)
    }
    fun wipe() { body.fill(0);envelope.fill(0) }
}
internal data class HistoryPage(val messages: List<HistoryMessage>, val nextSequence: Long?)
/** Render metadata only. No message bodies, keys, envelopes, delivery claims or contact permissions. */
internal data class HistoryChat(val peer:String,val messageCount:Long,val lastTimestamp:Long)
internal data class HistoryChatPage(val chats:List<HistoryChat>,val nextRecordId:String?)
internal data class HistoryGroupChat(val group:Long,val messageCount:Long,val lastTimestamp:Long)
internal data class HistoryGroupChatPage(val chats:List<HistoryGroupChat>,val nextRecordId:String?)
/** [variant]: another body kept under an identity already stored (the chat folds the first one; nothing it shows moves). */
internal data class LocalCommit(val recordId:String, val duplicate:Boolean, val variant:Boolean=false) {
    // Package 3 must supply authenticated network admission/device receipts, not a UI flag.
    val serverDeletionEligible: Boolean get() = false
}
/** Native provider failure keeps its exact original and distinct cleanup faults. No receipt, wait or join. */
private fun nativeHistoryProviderCompensate(original:Throwable,nativeFault:(Throwable)->Unit,cleanup:()->Unit) {
    try { cleanup() } catch(error:Throwable) {
        nativeFault(error)
        val seen=java.util.IdentityHashMap<Throwable,Boolean>()
        fun reaches(from:Throwable,target:Throwable):Boolean {
            seen.clear()
            fun visit(value:Throwable):Boolean {
                if(value===target)return true
                if(seen.put(value,true)!=null)return false
                return value.cause?.let(::visit)==true || value.suppressed.any(::visit)
            }
            return visit(from)
        }
        if(error!==original && !reaches(original,error) && !reaches(error,original))original.addSuppressed(error)
    }
}

internal class HistorySession internal constructor(internal val owner:Any, internal val opened:OpenedSlot, internal val epoch:Long,
    /** Opened by the background opener for intake only
     * (NativeHistoryStore.unlockWithBackground); [reader] is that opener's key, which wraps [opened]'s header. */
    internal val background:Boolean=false, internal val reader:String?=null) {
    private val revoked=AtomicBoolean(false)
    private val accountLock=AtomicReference<(() -> Unit)?>(null)
    internal val closed:Boolean get()=revoked.get()
    val account:HistoryAccount get()=opened.account
    val generation:String get()=VaultFormat.hex(opened.slot.generation)
    /** One restored account binding. Never invoked from the identity's atomic epoch callback. */
    internal fun onStoreLocked(action:()->Unit):Closeable {
        demand(!closed,VaultError.LOCKED);demand(accountLock.compareAndSet(null,action),VaultError.CONFLICT)
        if(closed) { accountLock.getAndSet(null)?.invoke();throw VaultException(VaultError.LOCKED) }
        return Closeable { accountLock.compareAndSet(action,null);Unit }
    }
    /** Native-only: retain the exact remover BEFORE registration. beforeStart is metadata only.
     * The wrapper itself is a unique CAS key, even when the same action is reused. */
    internal fun onStoreLockedCaptured(action:()->Unit,beforeStart:(Closeable)->Unit,nativeFault:(Throwable)->Unit):Closeable {
        val removed=AtomicBoolean(false)
        val wrapper=object:()->Unit { override fun invoke() { action() } }
        val remover=Closeable { removed.set(true);accountLock.compareAndSet(wrapper,null);Unit }
        var ownCas=false
        try {
            beforeStart(remover) // Remover strongly retains wrapper/action; no provider monitor held here.
            demand(!closed && !removed.get(),VaultError.LOCKED)
            ownCas=accountLock.compareAndSet(null,wrapper)
            demand(ownCas,VaultError.CONFLICT)
            demand(!closed && !removed.get(),VaultError.LOCKED)
            return remover
        } catch(original:Throwable) {
            removed.set(true) // An early remover cannot be followed by an unnoticed late registration.
            if(ownCas)nativeHistoryProviderCompensate(original,nativeFault) {
                // Only our successful CAS can be undone. Never take a current/replacement action.
                if(accountLock.compareAndSet(wrapper,null) && closed)wrapper()
            }
            throw original
        }
    }
    internal fun lockRestoredAccount() { accountLock.getAndSet(null)?.invoke() }
    internal fun revoke() {
        if(revoked.compareAndSet(false,true)) { opened.wrapped.fill(0);lockRestoredAccount() }
    }
}
internal class ProtectedHistorySlot internal constructor(internal val owner:Any,internal val position:Int,
    internal val generation:ByteArray,internal val account:HistoryAccount)
internal class InboxPermit internal constructor(internal val owner:Any,internal val slot:SlotPosition,
    internal val account:HistoryAccount,internal val publicKey:ByteArray,internal val token:String,
    internal val descriptor:ByteArray,internal val mac:ByteArray)
internal enum class InboxIssueReason { CORRUPT_PAYLOAD, UNRECOGNIZED_ENVELOPE, INVALID_ENVELOPE, CONFLICTING_MESSAGE }
internal data class InboxIssue(val recordId:String,val reason:InboxIssueReason,val attempts:Int,val canRetry:Boolean)
internal data class InboxStatus(val queued:Int,val unrecognized:Int,val discarded:Long)
internal data class InboxQueued(val recordId:String) { val serverDeletionEligible:Boolean get()=false }

/** Native-only, serialized store. Not a Capacitor plugin and never reads the legacy account. */
internal class NativeHistoryStore private constructor(private val context:Context, private val db:VaultDatabase,
    private val slots:VaultSlots, private val crypto:VaultCrypto, private val fault:(String)->Unit) : Closeable {
    /** The 12-word phrase's row (accountPhrase). */
    private val PHRASE="account-phrase-v1"
    // Separate from the SQLite/key monitor: HTTP never holds the history monitor.
    // Shared by every state view of this store, so two runtimes cannot dispatch the same
    // unconfirmed fanout concurrently. Lock/identity revocation does not wait for HTTP.
    internal val dmSendDispatchMonitor=Any()
    // Enrollment/publication is independent of message dispatch and SQLite. An older response
    // cannot race a second runtime's next key batch in this same open store/session.
    internal val dmEnrollmentDispatchMonitor=Any()
    private val epoch=AtomicLong(0)
    @Volatile private var active:HistorySession?=null
    /** The person's own session, set aside while a background intake runs - it
     * cannot work with the phone locked anyway (checkOwned) - and given back when the run ends (endBackground), unless a
     * lock or a new opening ended it meanwhile. Every lock revokes it with the active one. */
    @Volatile private var parked:HistorySession?=null
    private var permit:InboxPermit?=null
    @Volatile private var closed=false
    internal val lockPolicy=HistoryLockPolicy(SystemClock::elapsedRealtime)
    /** The context this store was opened with: an open account's push lane reads the installation's token and retained hints
     * beside the store's own files through it (NativePushLane.kt). */
    internal fun fileContext():Context=context
    private val lifecycleHandler=Handler(Looper.getMainLooper())
    private val lockDeadline=Runnable {
        if(!closed) {
            if(lockPolicy.expired())lockForeground()
            else scheduleBackgroundLock() // Remote watchdog pulses may move the next bounded deadline.
        }
    }
    private fun scheduleBackgroundLock() {
        lifecycleHandler.post {
            lifecycleHandler.removeCallbacks(lockDeadline)
            if(!closed) lockPolicy.remaining()?.let { remaining ->
                // Zero may be a remote watchdog, not the user's history deadline.
                // Always recheck expired() in the runnable before locking.
                if(remaining==0L)lifecycleHandler.post(lockDeadline)
                else lifecycleHandler.postDelayed(lockDeadline,remaining)
            }
        }
    }
    /** Main only, from a callback that runs only while [activity] is on screen (WebChromeClient.onShowFileChooser): the
     * same add-only bootstrap as a pause for a store opened after this activity's onStart. Never touches a deadline; the
     * activity's own onStop removes it again. */
    internal fun noteWindowVisible(activity:Activity):Boolean {
        check(Looper.myLooper()==Looper.getMainLooper()) { "Window visibility is noted on Main" }
        // Review 2026-10-12: only a window that is started NOW, and never while a background deadline runs.
        val started=(activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)==true
        return started && !activity.isFinishing && lockPolicy.noteForeground(activity)
    }
    private fun activityVisible(activity:Activity) {
        // SKAM's window in front: a background intake gives the account back to the person's own session at once.
        active?.takeIf { it.background }?.let { endBackground(it) }
        if(lockPolicy.started(activity) { epoch.incrementAndGet() }) lock()
        scheduleBackgroundLock()
    }
    val protection:HistoryProtection get()=slots.mode
    // The screen going off is leaving SKAM, so «Автоблокировка» decides (the stopped activity starts its
    // deadline); only «Сразу» locks here at once, as every screen-off did before (a voice message stopped with it).
    private val receiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context?,intent:Intent?) { if(intent?.action==Intent.ACTION_SCREEN_OFF && lockPolicy.immediate()) lockForeground() }
    }
    internal val callbacks=object:Application.ActivityLifecycleCallbacks {
        override fun onActivityPaused(activity:Activity) { lockPolicy.paused(activity) }
        override fun onActivityCreated(a:Activity,b:Bundle?) {}
        override fun onActivityStarted(a:Activity) { activityVisible(a) }
        override fun onActivityResumed(a:Activity) { activityVisible(a) }
        override fun onActivityStopped(a:Activity) {
            lockPolicy.stopped(a,a.isChangingConfigurations)
            if(lockPolicy.expired()) lockForeground() else scheduleBackgroundLock()
        }
        override fun onActivitySaveInstanceState(a:Activity,b:Bundle) {}
        override fun onActivityDestroyed(a:Activity) {}
    }
    init {
        ContextCompat.registerReceiver(context,receiver,IntentFilter(Intent.ACTION_SCREEN_OFF),ContextCompat.RECEIVER_NOT_EXPORTED)
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(callbacks)
    }
    companion object {
        /** The SKAM-sealed wallet's seal key. */
        internal const val WALLET_SEAL_BYTES=32
        internal const val BACKGROUND_WINDOW_MS=24L*60*60*1000
        /** Context supplies noBackupFilesDir; tests use a confined fixture Context in the same main APK. */
        fun open(context:Context):NativeHistoryStore = open(context) { }
        internal fun open(context:Context,fault:(String)->Unit):NativeHistoryStore {
            val db=VaultDatabase(context)
            return try {
                val crypto=VaultCrypto();val slots=VaultSlots(db,VaultKeystore(context),crypto,fault)
                // Review 2026-10-27: a deletion's erase of the rest that was cut off (a crash, a lock) goes on now - after the
                // whole store is built (its init blocks run before its later properties exist).
                NativeHistoryStore(context,db,slots,crypto,fault).also { runCatching { it.finishTheRest() } }
            } catch(e:Throwable) { db.close();throw e }
        }
    }
    /** Safe inside an identity-change callback: no monitor acquisition, no key/file access. */
    internal fun invalidateAccess() { epoch.incrementAndGet() }
    internal fun invalidateAccess(session:HistorySession) {
        if(session.owner!==this)return
        // A background intake session ends by itself (atomic, no monitor) - never by the epoch, which the
        // person's parked session of the same epoch still holds (endBackground gives it back).
        if(session.background) { session.revoke();return }
        epoch.compareAndSet(session.epoch,session.epoch+1)
    }
    /** Close only the supplied admission. A late owner of an old slot must never lock a
     * replacement selected by another code. Clear its restored identity before waiting for SQLite. */
    internal fun lockSession(session:HistorySession) {
        demand(session.owner===this,VaultError.WRONG_SCOPE)
        if(session.background) { endBackground(session);return } // Never the epoch: a parked session of the same epoch comes back.
        slots.forgetVacancy()
        invalidateAccess(session)
        try { session.lockRestoredAccount() }
        finally { try { synchronized(this) {
            if(active===session)active=null
            session.revoke()
        } } finally { dropSecretsCache() } }
    }
    fun lock() { slots.forgetVacancy();lockKeepingProofs() }
    /** [lock] that keeps the slots' vacancy proofs: a creation locks right before it occupies the slot it has just proved
     * vacant. */
    private fun lockKeepingProofs() {
        invalidateAccess() // Revoke in-flight operations even before acquiring the store monitor.
        try { closeLockedSession() }
        // The notices shown while it was open lose their photo and their sending buttons.
        finally { runCatching { com.skammessenger.UnlockedNotices.locked() }
            // A voice message playing on ends with the account: its decrypted bytes go too.
            runCatching { Handler(Looper.getMainLooper()).post { com.skammessenger.chats.VoicePlayback.stop() } } }
    }
    /** The screen going off and the auto-lock deadline end the account the person
     * opened, never the background intake's own session - it runs with the screen off by design and is bounded by its opener
     * instead. Every other lock (an explicit one, a new opening, an erase) ends it too. */
    private fun lockForeground() { if(active?.background==true)return;lock() }
    private fun closeLockedSession() {
        // Clear restored account keys BEFORE waiting for an in-flight vault operation.
        try { active?.lockRestoredAccount();parked?.lockRestoredAccount() }
        finally { try { synchronized(this) {
            val previous=active;val aside=parked;active=null;parked=null;previous?.revoke();aside?.revoke()
        } } finally { dropSecretsCache() } }
    }
    /** A background intake session ends (its run is over, or SKAM's window came to the front): revoked atomically - every
     * later check refuses it - and the parked session of the person comes back if nothing ended it meanwhile. Off this
     * store's monitor (Main may call it): only the short policy monitor and the secrets lock. */
    private fun endBackground(bg:HistorySession) {
        if(!bg.background || bg.owner!==this)return
        bg.revoke()
        var declined:HistorySession?=null;var restored=false
        synchronized(lockPolicy) {
            if(active===bg) {
                val aside=parked;parked=null
                if(aside!=null && !aside.closed && aside.epoch==epoch.get()) { active=aside;restored=true }
                else { active=null;declined=aside }
            }
        }
        dropSecretsCache()
        // Review 2026-11-22: a session not given back is closed as a lock closes it (its restored identity, notices, voice).
        declined?.let { aside -> runCatching { aside.lockRestoredAccount() };aside.revoke();runCatching { com.skammessenger.UnlockedNotices.locked() } }
        // Its auto-lock may have passed during the run (the deadline spared the background session): it applies now.
        if(restored) { if(lockPolicy.expired())lock() else scheduleBackgroundLock() }
    }
    /** Exact borrowed CODE producer may adopt ONLY its own atomic transition, never any intervening revocation. */
    private fun lockCapturedCode(expected:Long):Long {
        demand(expected<Long.MAX_VALUE && epoch.compareAndSet(expected,expected+1),VaultError.LOCKED)
        val own=expected+1
        closeLockedSession()
        demand(epoch.get()==own,VaultError.LOCKED)
        return own
    }
    private fun available() { demand(!closed,VaultError.UNAVAILABLE) }
    private fun check(session:HistorySession,account:HistoryAccount) = IntakeClock.spot("check") { checkOwned(session,account) }
    private fun checkOwned(session:HistorySession,account:HistoryAccount) {
        available()
        // The background intake's session runs while the phone is locked and
        // after the auto-lock; its own opener bounds it (24 h, wiped on reboot, erase, duress, the switch off).
        if(!session.background) {
            if(lockPolicy.expired()) { lock();throw VaultException(VaultError.LOCKED) }
            demand(IntakeClock.spot("unlocked") { slots.keys.deviceUnlocked() },VaultError.LOCKED)
        }
        demand(session.owner===this && active===session && !session.closed && session.epoch==epoch.get(),VaultError.LOCKED)
        demand(account==session.account,VaultError.WRONG_SCOPE)
        val opened=session.opened.slot
        demand(IntakeClock.spot("slots") { slots.stillReady(opened.index,opened.generation,opened.header,opened.aliases) },VaultError.STALE)
    }
    /** While an account is open its slot secrets stay unwrapped here, for that exact active
     * session only; every operation still gets its own copy and wipes it. The held copy is wiped when the session ends (a lock,
     * a revocation, a failed open, the store closing) or another session asks. */
    private val secretsLock=Any()
    private var secretsCache:Pair<HistorySession,SlotSecrets>?=null
    private fun copySecrets(k:SlotSecrets,tokens:TokenMemo?=k.tokens)=SlotSecrets(k.kind,k.account,k.root.copyOf(),k.history.copyOf(),k.index.copyOf(),k.inboxPublic.copyOf(),k.inboxSecret.copyOf(),
        k.restricted?.mapValues { it.value.copyOf() },tokens)
    private fun openedSecrets(session:HistorySession):SlotSecrets = synchronized(secretsLock) {
        val held=secretsCache
        if(held!=null && held.first===session && !session.closed && active===session)return copySecrets(held.second)
        dropSecretsCache()
        val fresh=if(session.reader!=null)backgroundSecrets(session) else slots.secrets(session.opened.slot,session.opened.wrapped)
        if(!session.closed && active===session)secretsCache=session to copySecrets(fresh,TokenMemo())
        fresh
    }
    private fun dropSecretsCache() { synchronized(secretsLock) { secretsCache?.second?.let { it.tokens?.clear();it.close() };secretsCache=null } }
    private fun <T> material(session:HistorySession,account:HistoryAccount,block:(SlotSecrets)->T):T {
        check(session,account)
        return openedSecrets(session).use {
            demand(it.kind==1 && it.account==account,VaultError.WRONG_SCOPE)
            val result=block(it)
            try { check(session,account);result } catch(e:Throwable) {
                if(result is ByteArray)result.fill(0)
                if(result is HistoryPage)result.messages.forEach { m -> m.wipe() }
                if(result is List<*>)result.forEach { page -> (page as? HistoryPage)?.messages?.forEach { m -> m.wipe() } }
                throw e
            }
        }
    }
    /** Test clock for the vault attempt counter; the system clock otherwise. */
    internal var unlockClock:VaultUnlockAttempts.Clock?=null
    private fun attempts()=VaultUnlockAttempts(db,unlockClock ?: VaultUnlockAttempts.System(context))
    /** Milliseconds until the next code attempt is allowed (vault-wide, never per slot). */
    @Synchronized fun unlockWait():Long { available();return attempts().remaining() }
    /** Consecutive wrong code attempts so far (vault-wide), for the unlock screen's warning. */
    @Synchronized fun unlockFailures():Int { available();return attempts().failures() }

    /** Native loan of THIS Store and an actual opaque page/native source. No
     * source, Store, session, account, key or returned Slot disposal is granted
     * by retaining these references. Only this loan's synchronous stacks are
     * declared READS/LIFECYCLE; all other mandatory domains remain independent.
     * The explicit wait policy must exclude every caller-owned execution queue.
     * Concrete Slot hooks must strengthen THIS drain before acquiring material. */
    internal class EntryBorrow private constructor(
        private val store:NativeHistoryStore,
        private val owner:NativeAccountEntryBarrier.Owner?,
        private val use:NativeAccountEntryPrivatePage.Use?,
        internal val capture:NativeAccountEntryCloseCapture,
        private val receipt:NativeAccountEntryCloseCapture.Record,
        borrowedEpoch:Long,waitAllowed:()->Boolean,
    ):Closeable {
        private val completion=NativeAccountEntryLifecycleCompletion()
        private var binding:NativeAccountEntryLifecycleCompletion.Binding?=null
        private var producer:NativeAccountEntryScopeDrain.Producer?=null
        private val fenced=AtomicBoolean(false)
        private val expectedEpoch=AtomicLong(borrowedEpoch)
        // Constructor registers no START, callback, owner subscription or actor.
        internal val drain=NativeAccountEntryScopeDrain(capture,this,{
            if(Looper.myLooper()==Looper.getMainLooper() || Thread.holdsLock(store))false
            else {
                com.skammessenger.wallet.NativeWalletSourceGate.requireNotHeld()
                waitAllowed()
            }
        })

        private fun sourceCurrent() {
            demand((owner!=null)!=(use!=null),VaultError.INVALID)
            owner?.requireCurrent();use?.requireCurrent()
        }
        private fun worker() {
            check(Looper.myLooper()!=Looper.getMainLooper()) {"Native entry Store work must run off Main"}
        }
        private fun currentLocked() {
            check(Thread.holdsLock(store)) {"Exact borrowed Store monitor required"}
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            store.available()
            demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
        }
        private fun current() {
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            synchronized(store) {currentLocked()}
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
        }
        private fun initialize() {
            demand(receipt.belongsTo(capture),VaultError.INVALID)
            binding=completion.bind(this,store,receipt)
            drain.forbidWaitFromMonitor(store)
            producer=drain.producer(receipt,this)
            // Exact own/borrowed declarations precede every publication check.
            producer!!.owned(this,ports())
            producer!!.borrowed(store)
            owner?.let {producer!!.borrowed(it)}
            use?.let {producer!!.borrowed(it)}
        }
        private fun ports(subject:Any=this):List<NativeAccountEntryScopeDrain.Port> {
            check(completion.boundTo(this,store,receipt)) {"Exact entry loan binding required"}
            fun observed(value:NativeAccountEntryLifecycleCompletion.Snapshot)=
                NativeAccountEntryScopeDrain.Observation(
                    value.state==NativeAccountEntryLifecycleCompletion.State.RETURNED ||
                        value.state==NativeAccountEntryLifecycleCompletion.State.FAULTED,value.failures)
            return listOf(NativeAccountEntryScopeDrain.Kind.READS,NativeAccountEntryScopeDrain.Kind.LIFECYCLE)
                .map {kind->drain.port(subject,this,kind,{_,ms->
                    drain.requireWaitAllowed()
                    observed(completion.awaitReturns(ms))
                },{observed(completion.snapshot())})}
        }
        /** Fault recorder failure must not replace the same provider original.
         * Graph attachment is the existing Store helper, including repeated
         * metadata refusal during compensation; no reciprocal Throwable edges. */
        private fun remember(original:Throwable,error:Throwable=original) {
            nativeHistoryProviderCompensate(original,{}) {binding?.nativeFailure(error);Unit}
        }
        private fun compensate(original:Throwable,action:()->Unit) {
            remember(original)
            nativeHistoryProviderCompensate(original,{remember(original,it)},action)
        }
        private fun publish(retainCompleted:((EntryBorrow)->Unit)?=null):EntryBorrow {
            val actor=checkNotNull(binding).beginStart() ?: throw VaultException(VaultError.LOCKED)
            var failure:Throwable?=null
            try {
                // Existing START spans retention, postchecks and compensation.
                // Complete custody is not publication or source admission.
                if(retainCompleted!=null) {
                    check(!Thread.holdsLock(store)) {"Native loan retention under Store monitor"}
                    retainCompleted(this)
                }
                current()
                demand(receipt.belongsTo(capture) && completion.boundTo(this,store,receipt),VaultError.INVALID)
                current();return this
            } catch(original:Throwable) {
                failure=original
                compensate(original) {closeLoan(original)}
                throw original
            } finally {
                val original=failure
                if(original!=null)compensate(original) {actor.returned()}
                else try {actor.returned()} catch(error:Throwable) {
                    compensate(error) {closeLoan(error)};throw error
                }
            }
        }
        private fun <T> request(body:()->T):T {
            val actor=checkNotNull(binding).beginRequest() ?: throw VaultException(VaultError.LOCKED)
            var failure:Throwable?=null
            try {return body()} catch(original:Throwable) {
                failure=original;remember(original);throw original
            } finally {
                val original=failure
                if(original!=null)compensate(original) {actor.returned()}
                else try {actor.returned()} catch(error:Throwable) {remember(error);throw error}
            }
        }
        internal fun requireCurrentOnMain()=request {
            check(Looper.myLooper()==Looper.getMainLooper()) {"Native entry Main dispatch required"}
            // Exact short native guard only: never acquire the Store monitor or
            // enter its getters/KDF/SQL from the UI dispatch.
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            store.available()
            demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            store.available()
            demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
        }
        internal fun requireCurrentOnWorker()=request {worker();current()}
        /** Same exact source/volatile closed/atomic epoch checks as the original Main guard.
         * SDK cold-source callbacks may not acquire the Store monitor or perform SQL/KDF/waits.
         * This metadata check grants no selected account, admission or disposal authority. */
        internal fun requireCurrentForSdkFence()=request {
            worker();sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);store.available()
            demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);store.available()
            demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
        }

        private fun <T> status(read:()->T):T=request {
            worker();sourceCurrent()
            val result=synchronized(store) {
                currentLocked()
                val value=read() // Original @Synchronized getter; same exact Store.
                currentLocked();value
            }
            current();result
        }
        // These remain separate original reads, never an atomic status snapshot.
        internal fun unlockFailures():Int=status {store.unlockFailures()}
        internal fun unlockWait():Long=status {store.unlockWait()}
        internal fun hasAccounts():Boolean=status {store.hasAccounts()}
        /** Room for another account (at most 3; one position stays for the duress header). */
        internal fun roomForAccount():Boolean=status {store.roomForAccount()}
        internal fun biometricUnlockOffered():Boolean=status {store.biometricUnlockOffered()}
        /** Whether this phone opens its one account without a code. */
        internal fun deviceUnlockOffered():Boolean=status {store.deviceUnlockOffered()}
        /** Fixed first-volume cipher for the genuine OS prompt. The selected
         * durable alias/Cipher is borrowed, not a new Slot/key/disposal grant.
         * Hold the exact reference before any metadata/source postcheck. */
        internal fun beginBiometricUnlock():Cipher=captureCipher {store.beginBiometricUnlock()}
        /** Fixed native provider only. Reserve an independent acquisition before
         * calling it, so a late return never reopens the closed parent record.
         * No key/Cipher close is invented: durable selected material is borrowed. */
        private fun captureCipher(create:()->Cipher):Cipher=request {
            worker()
            capture.producing {
                val child=capture.reserve()
                var original:Throwable?=null
                try {
                    val exact=drain.producer(child,this)
                    exact.owned(child,ports(child));exact.borrowed(this)
                    val result=synchronized(store) {
                        currentLocked()
                        val cipher=create() // ONLY original Store provider in production.
                        child.retain(cipher);exact.borrowed(cipher)
                        currentLocked();cipher
                    }
                    current();result
                } catch(error:Throwable) {original=error;throw error}
                finally {
                    val failure=original
                    if(failure!=null)compensate(failure) {child.firstClose {};Unit}
                    else child.firstClose {} // Actual producing cleanup; no borrowed disposition.
                }
            }
        }

        /** Original selected Slot and original borrower/source, BEFORE any queue,
         * revocation or release. No account selector or caller-supplied proof. */
        internal fun requireOwnedEraseCapture(slot:NativeAccountSlot)=request {
            worker();current()
            demand(slot.history===store && slot.capturedBy(capture,drain),VaultError.WRONG_SCOPE)
            slot.requireWalletOwner()
            synchronized(store) {currentLocked();store.check(slot.session,slot.account)}
            slot.requireWalletOwner();current()
        }
        /** The ticket already owns its selected authorization. The old loan is
         * CLOSED now: recheck only its original STILL-HELD page Use/reservation.
         * This never reopens loan requests or advances Owner.finishDisposed.
         * The caller must commit before releasing that original source handle. */
        internal fun requireOwnedEraseSourceAfterReturns() {
            worker();sourceCurrent()
        }

        /** Only a native Owner can attest the old source's actual retirement. A page-use loan,
         * same-account replacement, foreign Store or different capture cannot authorize cutover. */
        internal fun requireSourceRetiredFor(slot:NativeAccountSlot) {
            worker();current()
            val exactOwner=owner ?: throw VaultException(VaultError.UNAVAILABLE)
            exactOwner.requireSourceRetired()
            demand(slot.history===store && slot.capturedBy(capture,drain),VaultError.WRONG_SCOPE)
            slot.requireWalletOwner()
            synchronized(store) {
                currentLocked();store.check(slot.session,slot.account)
                demand(slot.session.epoch==expectedEpoch.get(),VaultError.LOCKED)
            }
            slot.requireWalletOwner();current();exactOwner.requireSourceRetired()
        }

        /** Fixed native first-start hook. The source guard intentionally excludes the Store epoch
         * advanced by THIS genuine creation; produceSlot adopts only its returned exact Session. */
        internal fun createCode(crypto:com.skammessenger.CryptoPlugin,code:CharArray,server:String,adding:Boolean=false):NativeAccountSlot=
            produceSlot {_,_->NativeAccountSlot.provisionNewCodeOwnedInScope(store,crypto,code,server,capture,drain,adding) {
                sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            }}
        internal fun openCode(crypto:com.skammessenger.CryptoPlugin,code:CharArray):NativeAccountSlot=
            produceSlot {previous,refused->NativeAccountSlot.openCodeOwnedInScope(store,crypto,code,capture,drain,refused,previous)}
        /** Review P2-3: the code an account without a PIN derives from its recovery phrase's seed; opened through [openCode]
         * like any typed code (counted). The caller wipes both. */
        internal fun phraseCode(seed:ByteArray):CharArray { sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);return store.phraseHeaderCode(seed) }
        /** Negative original auth outcome only. This OPEN loan is NOT COMPLETE/disposable; a retry keeps it. */
        internal inner class CodeRefusal internal constructor(val error:Throwable,private val rootReturned:()->Boolean) {
            private val requestReturned=AtomicBoolean(false)
            internal fun actualRequestReturned(){requestReturned.set(true)}
            internal fun rootActuallyReturned()=rootReturned() && error.suppressed.isEmpty()
            fun valid():Boolean=runCatching {
                // Final reply runs on Main: exact atomic/source checks only, no Store monitor/SQL/wait.
                sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);store.available()
                demand(store.epoch.get()==expectedEpoch.get(),VaultError.LOCKED)
                val actual=completion.snapshot()
                val clean=requestReturned.get() && lastCodeRefusal===this && rootActuallyReturned() &&
                    actual.state==NativeAccountEntryLifecycleCompletion.State.OPEN && actual.failures.isEmpty()
                sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);store.available()
                clean && store.epoch.get()==expectedEpoch.get()
            }.getOrDefault(false)
            fun status():Pair<Int,Long> =request {
                worker();demand(valid(),VaultError.LOCKED)
                val result=synchronized(store) {
                    currentLocked();val value=store.unlockFailures() to store.unlockWait()
                    demand(valid(),VaultError.LOCKED);value
                }
                demand(valid(),VaultError.LOCKED);result
            }
        }
        @Volatile private var lastCodeRefusal:CodeRefusal?=null
        internal fun codeRefusal(error:Throwable)=lastCodeRefusal?.takeIf {it.error===error && it.valid()}
        internal fun openBiometric(crypto:com.skammessenger.CryptoPlugin,authorized:Cipher):NativeAccountSlot=
            produceSlot {_,_->NativeAccountSlot.openBiometricOwnedInScope(store,crypto,authorized,capture,drain)}
        /** The fixed native hook of the opening without a
         * code - the store's record and its Keystore key select the slot; no code, prompt or page value. */
        internal fun openDevice(crypto:com.skammessenger.CryptoPlugin):NativeAccountSlot=
            produceSlot {previous,refused->NativeAccountSlot.openDeviceOwnedInScope(store,crypto,capture,drain,refused,previous)}
        /** The same first start as [createCode] without a code: the header
         * code is derived natively from the identity and the account opens by its device record from then on. */
        internal fun createDevice(crypto:com.skammessenger.CryptoPlugin,server:String):NativeAccountSlot=
            produceSlot {_,_->NativeAccountSlot.provisionNewDeviceOwnedInScope(store,crypto,server,capture,drain) {
                sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
            }}

        /** Only the fixed native hooks above (code, fingerprint, device key, first start) can invoke this private producer.
         * Their raw/throw-before-return compensation remains with that exact
         * Slot creator. Successful returned references are local BEFORE checks;
         * foreign references never confer close authority. The caller owns a
         * successful Slot; loan.close() never retains it as a disposal target. */
        private fun produceSlot(create:(Long,(Throwable,Long,()->Boolean)->Unit)->NativeAccountSlot):NativeAccountSlot {
            val actor=checkNotNull(binding).beginRequest() ?: throw VaultException(VaultError.LOCKED)
            var returned:NativeAccountSlot?=null
            var exact:NativeAccountSlot?=null
            var failure:Throwable?=null
            var refused:CodeRefusal?=null
            lastCodeRefusal=null
            try {
                worker()
                return capture.producing {
                    try {
                        current()
                        val previous=synchronized(store) {currentLocked();expectedEpoch.get()}
                        val slot=create(previous) {error,witness,rootReturned ->
                            // Fixed original CODE producer only; never infer refusal from generic LOCKED.
                            synchronized(store) {
                                sourceCurrent();demand(!fenced.get(),VaultError.LOCKED);store.available()
                                demand(returned==null && exact==null && refused==null && store.active==null &&
                                    store.epoch.get()==witness && expectedEpoch.get()==previous && previous<Long.MAX_VALUE && witness==previous+1,VaultError.LOCKED)
                                demand(expectedEpoch.compareAndSet(previous,witness),VaultError.LOCKED)
                                currentLocked()
                                val proof=CodeRefusal(error,rootReturned);refused=proof;lastCodeRefusal=proof
                            }
                            current()
                        };returned=slot // BEFORE issuer/provenance/session checks.
                        demand(slot.history===store && slot.capturedBy(capture,drain),VaultError.WRONG_SCOPE)
                        exact=slot // Only THIS fixed creator's proven result may be compensated.
                        synchronized(store) {
                            sourceCurrent();demand(!fenced.get(),VaultError.LOCKED)
                            // Genuine unlock locks/advances the Store epoch. Adopt ONLY
                            // the returned exact current session, never a current lookup.
                            store.check(slot.session,slot.account)
                            val witnessed=slot.session.epoch
                            demand(store.epoch.get()==witnessed && expectedEpoch.get()==previous,VaultError.LOCKED)
                            demand(expectedEpoch.compareAndSet(previous,witnessed),VaultError.LOCKED)
                            store.check(slot.session,slot.account);currentLocked()
                        }
                        current();slot
                    } catch(original:Throwable) {
                        // Cleanup stays inside the actual capture producer AND loan
                        // REQUEST, including source fencing after concrete acquisition.
                        exact?.let {value->compensate(original) {value.close()}}
                        throw original
                    }
                }
            } catch(original:Throwable) {
                failure=original
                if(refused?.let {it.error===original && it.rootActuallyReturned()}!=true)remember(original)
                // Also covers capture admission/finally faults. Exact repeated close
                // is a duplicate only; foreign/unreturned resources remain untouched.
                exact?.let {value->compensate(original) {value.close()}}
                throw original
            } finally {
                val original=failure
                val expected=original!=null && refused?.let {it.error===original && it.rootActuallyReturned()}==true
                if(original!=null && !expected)compensate(original) {actor.returned()}
                else try {
                    actor.returned()
                    if(expected) {
                        current();demand(completion.snapshot().failures.isEmpty(),VaultError.UNAVAILABLE)
                        refused!!.actualRequestReturned()
                    }
                } catch(error:Throwable) {
                    remember(error)
                    exact?.let {value->compensate(error) {value.close()}}
                    if(original==null)throw error
                    if(error!==original)nativeHistoryProviderCompensate(original,{}) {throw error}
                }
                // Local returned (including foreign) references survive all checks
                // and compensation. They are never installed as loan close targets.
                returned=null;exact=null
            }
        }

        override fun close() {closeLoan()}
        private fun closeLoan(original:Throwable?=null) {
            receipt.firstClose {
                var first:Throwable?=original
                var actor:NativeAccountEntryLifecycleCompletion.Actor?=null
                fun attempt(body:()->Unit) {
                    val previous=first
                    if(previous!=null)nativeHistoryProviderCompensate(previous,{remember(previous,it)},body)
                    else try {body()} catch(error:Throwable) {first=error;remember(error)}
                }
                attempt {fenced.set(true)}
                attempt {
                    val selected=binding
                    actor=selected?.beginClose()
                    check(selected==null || actor!=null) {"Lost exact entry loan first closer"}
                }
                // Independent declarations, before any ownership/reference loss.
                // Even repeated metadata refusal cannot skip the exact own fence.
                attempt {producer?.owned(this,ports());Unit}
                attempt {producer?.borrowed(store);Unit}
                attempt {owner?.let {producer?.borrowed(it)};Unit}
                attempt {use?.let {producer?.borrowed(it)};Unit}
                attempt {actor?.returned();Unit}
                first?.let {throw it}
            }
        }
        private fun abandon(original:Throwable) {compensate(original) {closeLoan(original)}}

        companion object {
            /** The private factory is the only constructor caller. A reservation
             * exists before allocation/Main/source/metadata checks. Partial this
             * never grants caller source/Store/Slot cleanup authority. */
            private fun create(store:NativeHistoryStore,owner:NativeAccountEntryBarrier.Owner?,
                use:NativeAccountEntryPrivatePage.Use?,capture:NativeAccountEntryCloseCapture,
                waitAllowed:()->Boolean,retainCompleted:((EntryBorrow)->Unit)?=null):EntryBorrow=capture.producing {
                val receipt=capture.reserve()
                var local:EntryBorrow?=null
                try {
                    check(Looper.myLooper()!=Looper.getMainLooper()) {"Native entry Store borrowing must run off Main"}
                    demand((owner!=null)!=(use!=null),VaultError.INVALID)
                    owner?.requireCurrent();use?.requireCurrent()
                    val borrowedEpoch=synchronized(store) {
                        store.available()
                        owner?.requireCurrent();use?.requireCurrent()
                        store.epoch.get()
                    }
                    val loan=EntryBorrow(store,owner,use,capture,receipt,borrowedEpoch,waitAllowed)
                    local=loan // BEFORE binding/description or any fallible postcheck.
                    loan.initialize();loan.publish(retainCompleted)
                } catch(original:Throwable) {
                    val loan=local
                    if(loan==null)nativeHistoryProviderCompensate(original,{}) {
                        receipt.firstClose {throw original};Unit
                    } else loan.abandon(original)
                    throw original
                }
            }
            internal fun fromOwner(store:NativeHistoryStore,owner:NativeAccountEntryBarrier.Owner,
                capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean):EntryBorrow=
                create(store,owner,null,capture,waitAllowed)
            internal fun fromOwnerRetained(store:NativeHistoryStore,owner:NativeAccountEntryBarrier.Owner,
                capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,
                retainCompleted:(EntryBorrow)->Unit):EntryBorrow=
                create(store,owner,null,capture,waitAllowed,retainCompleted)
            internal fun fromUse(store:NativeHistoryStore,use:NativeAccountEntryPrivatePage.Use,
                capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean):EntryBorrow=
                create(store,null,use,capture,waitAllowed)
            internal fun fromUseRetained(store:NativeHistoryStore,use:NativeAccountEntryPrivatePage.Use,
                capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,retainCompleted:(EntryBorrow)->Unit):EntryBorrow=
                create(store,null,use,capture,waitAllowed,retainCompleted)
        }
        /** Pure mandatory observation: no close, seal, source selector, auth or
         * proof synthesis. Unsafe waits/self-joins refuse in the existing ports.
         * Returning local stacks never manufactures SDK/WRITER/account proof. */
        internal fun awaitScopeReturns(timeoutMillis:Long,
            absentAllowed:Set<NativeAccountEntryScopeDrain.Kind> = emptySet()):NativeAccountEntryScopeDrain.Result {
            require(timeoutMillis in 0..60_000)
            drain.requireWaitAllowed()
            // Mandatory even while unsealed: ScopeDrain may return PENDING before
            // reaching ports. Observe actual native stack attribution first.
            completion.awaitReturns(0)
            capture.awaitFirstReturns(0)
            return drain.awaitReturns(timeoutMillis,absentAllowed)
        }
    }

    internal fun borrowForNativeEntry(owner:NativeAccountEntryBarrier.Owner,
        capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean):EntryBorrow=
        EntryBorrow.fromOwner(this,owner,capture,waitAllowed)
    internal fun borrowForNativeEntry(use:NativeAccountEntryPrivatePage.Use,
        capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean):EntryBorrow=
        EntryBorrow.fromUse(this,use,capture,waitAllowed)

    /** Existing asynchronous native Store producer only. The original Host
     * borrower must pre-retain its metadata Lease before queueing this call.
     * On THIS producer thread, retainCompleted receives the fully initialized
     * exact loan BEFORE publication/postcheck/return. Never pass Host.retain here.
     * The callback only retains metadata (or closes this exact loan on late
     * cancellation); it grants no Store/source/Slot/authentication authority.
     * A callback/postcheck fault independently abandons the local exact loan. */
    internal fun borrowForNativeEntryRetained(owner:NativeAccountEntryBarrier.Owner,
        capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,
        retainCompleted:(EntryBorrow)->Unit):EntryBorrow=
        EntryBorrow.fromOwnerRetained(this,owner,capture,waitAllowed,retainCompleted)

    /** Same retained producer for the exact native page operation. The caller
     * holds Use through the scope's actual returns; this loan only borrows it. */
    internal fun borrowForNativeEntryRetained(use:NativeAccountEntryPrivatePage.Use,
        capture:NativeAccountEntryCloseCapture,waitAllowed:()->Boolean,
        retainCompleted:(EntryBorrow)->Unit):EntryBorrow=
        EntryBorrow.fromUseRetained(this,use,capture,waitAllowed,retainCompleted)

    @Synchronized fun unlock(code:CharArray):HistorySession {
        available();sweepDevice();lock();revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE)
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED) // A locked phone is not a code attempt.
        val attempts=attempts();attempts.begin() // Counted before any derivation; BACKOFF while paused.
        val attempt=epoch.get();val bytes=VaultFormat.code(code)
        val opened=try { slots.unlock(bytes,{ afterWrongCode() },::duressOpen) } finally { bytes.fill(0) }
        if(attempt!=epoch.get() || !slots.keys.deviceUnlocked()) { opened.wrapped.fill(0);throw VaultException(VaultError.LOCKED) }
        try { attempts.succeeded() } catch(e:Throwable) { opened.wrapped.fill(0);throw e }
        return activateWithPool(opened,attempt)
    }
    /** Same native code policy as unlock. Fresh opened/session resources are
     * owned locally until the exact captured activation producer takes them.
     * beforeStart is native metadata only, before active-session publication. */
    @Synchronized internal fun unlockCaptured(code:CharArray,
        beforeStart:(HistorySession)->Unit,nativeFault:(Throwable)->Unit,
        codeRefused:((Throwable,Long)->Unit)?=null,expectedCodeEpoch:Long?=null):HistorySession {
        available();sweepDevice() // A retired device key that refused its delete goes before any open (review P2-1).
        val attempt=if(codeRefused!=null)lockCapturedCode(expectedCodeEpoch ?: throw VaultException(VaultError.INVALID))
            else {lock();epoch.get()}
        revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE)
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED) // A locked phone is not a code attempt.
        val attempts=attempts()
        var ownedOpened:OpenedSlot?=null
        var refusal:Throwable?=null
        try {
            if(codeRefused==null)attempts.begin() else attempts.beginCaptured {refusal=it}
            val bytes=VaultFormat.code(code)
            val opened=try {
                val fresh=slots.unlock(bytes,{refusal=it;afterWrongCode()},::duressOpen);ownedOpened=fresh;fresh
            } finally {bytes.fill(0)}
            demand(attempt==epoch.get() && slots.keys.deviceUnlocked(),VaultError.LOCKED)
            attempts.succeeded()
            // This fixed private callee owns opened even if its constructor fails.
            ownedOpened=null
            return activateWithPoolCaptured(opened,attempt,beforeStart,nativeFault)
        } catch(original:Throwable) {
            val opened=ownedOpened
            if(opened!=null)nativeHistoryProviderCompensate(original,nativeFault) {opened.wrapped.fill(0)}
            if(codeRefused!=null && original===refusal && opened==null && original.suppressed.isEmpty())
                nativeHistoryProviderCompensate(original,nativeFault) {
                    // Original provider has returned: full candidates/KDF buffers wiped, or original durable pause.
                    available();demand(active==null && epoch.get()==attempt && slots.keys.deviceUnlocked(),VaultError.LOCKED)
                    codeRefused(original,attempt)
                }
            throw original
        }
    }
    /** The open ordinary account changes its own code. The old code must open exactly this slot (a wrong one
     * counts in the vault attempt counter and answers LOCKED); the new code must differ and open no other slot.
     * The same secrets are re-wrapped under the new code in one transaction and verified by a full candidate
     * pass; then the session ends (its header changed), so the next unlock already needs the new code. */
    /** Whether [code] opens THIS open account (read-only). Counts as a vault attempt like an unlock; a
     * wrong code answers false (and is counted), a right one true. No write, no account change. */
    @Synchronized fun verifyOpenCode(s:HistorySession,a:HistoryAccount,code:CharArray):Boolean {
        check(s,a)
        val bytes=VaultFormat.code(code)
        try {
            val attempts=attempts();attempts.begin()
            val matches=slots.candidates(bytes)
            val ok=try { matches.size==1 && matches.single().first.index==s.opened.slot.index } finally { matches.forEach { it.second.fill(0) } }
            if(ok)attempts.succeeded()
            return ok
        } finally { bytes.fill(0) }
    }
    @Synchronized fun changeCode(s:HistorySession,a:HistoryAccount,oldCode:CharArray,newCode:CharArray) {
        check(s,a)
        val old=VaultFormat.code(oldCode);val new=try { VaultFormat.code(newCode) } catch(e:Throwable) { old.fill(0);throw e }
        try {
            demand(!VaultFormat.equal(old,new),VaultError.INVALID)
            val attempts=attempts();attempts.begin()
            val matches=slots.candidates(old)
            try { demand(matches.size==1 && matches.single().first.index==s.opened.slot.index,VaultError.LOCKED) }
            finally { matches.forEach { it.second.fill(0) } }
            attempts.succeeded() // The old code was right: it is not a guess.
            // The new code is checked against every header and the answer says whether another account uses it:
            // counted like a guess, outside the transaction so a refused change still counts.
            attempts.probe()
            db.tx {
                check(s,a) // rewrapAccount also refuses STALE if the header changed meanwhile.
                slots.rewrapAccount(s.opened.slot,s.opened.wrapped,new)
                // Verified by decryption BEFORE the commit: exactly this slot opens with the new code. A failure here (a
                // damaged wrap, or keys unavailable as the screen locks during the derivations) changes nothing; after
                // the commit there is nothing left to fail, so the page never reports a change that happened as failed.
                fault("change-code-verify")
                val opened=slots.candidates(new)
                try { demand(opened.size==1 && opened.single().first.index==s.opened.slot.index,VaultError.CORRUPT) }
                finally { opened.forEach { it.second.fill(0) } }
                fault("change-code-before-commit")
            }
        } finally { old.fill(0);new.fill(0) }
        lock() // Committed: the old session is over; the page signs in again with the new code.
    }
    /** Native bootstrap boolean only. Does not enumerate or unlock accounts.
     * Only an entirely verified vacant vault answers false; opaque occupied or
     * unreadable allocation capsules answer true, never permission to provision. */
    @Synchronized fun hasAccounts():Boolean {
        available()
        val rows=slotRows()
        if(vacantRows?.let { java.security.MessageDigest.isEqual(it,rows) }==true) { demand(slots.keys.deviceUnlocked(),VaultError.LOCKED);return false }
        val has=slots.hasAccounts()
        vacantRows=if(has)null else rows
        return has
    }
    // Only a wholly proved vacant vault
    // answers false - Argon2 for every slot, about 1 s on a phone - and one start asked three times (the start look, the
    // entry's check, the page's capabilities). That «false» is kept for exactly the slot rows it was proved on: any write (an
    // account made, an erase, a slot replaced) gives other rows and the proof runs again. An occupied vault answers at once
    // anyway. The bootstrap's own proof (withVacantIdentityBootstrap: slots.hasAccounts) does not use it, but since
    // 2026-11-27 the slots keep their own proofs for the same rows (VaultSlots.vacantWith) until a write or a lock.
    private var vacantRows:ByteArray?=null
    /** SHA-256 of every slot row as stored (the vacancy proof's whole input besides the Keystore). */
    private fun slotRows():ByteArray=java.security.MessageDigest.getInstance("SHA-256").run {
        for(s in slots.positions()) {
            update(VaultFormat.int(s.index));update(s.generation);update(VaultFormat.int(s.aliases.size))
            for(alias in s.aliases) { val bytes=alias.toByteArray(Charsets.UTF_8);update(VaultFormat.int(bytes.size));update(bytes) }
            update(s.header);update(s.allocation);update(VaultFormat.int(s.state));update(s.replacement)
        }
        digest()
    }

    /** Ordinary Crypto has no selected-slot restore authority. Only the original
     * verified-vacant bootstrap may publish an identity; occupied/opaque state
     * must go through native CODE/BIO, which reads its encrypted fresh-start policy.
     * The Store monitor spans the vacancy proof and the short publication callback.
     * sourceCurrent/publish must not wait or call back into Store from identityLock. */
    @Synchronized internal fun <T> withVacantIdentityBootstrap(sourceCurrent:()->Unit,adding:Boolean=false,publish:(()->Unit)->T):T {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        available();sourceCurrent()
        val expected=epoch.get()
        demand(active==null,VaultError.UNAVAILABLE)
        // «Добавить аккаунт» bootstraps beside the accounts there while there is room.
        demand(if(adding) roomLocked() else !slots.hasAccounts(),VaultError.UNAVAILABLE)
        fun metadataCurrent() {
            available();sourceCurrent()
            demand(active==null && epoch.get()==expected,VaultError.LOCKED)
        }
        metadataCurrent();demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        // Rechecked inside identityLock without acquiring Store/SQL/key monitors.
        val result=publish(::metadataCurrent)
        metadataCurrent();demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        return result
    }

    /** At most TWO accounts on a phone - one visible and one hidden. A second account (the new
     * visible one made during «Скрыть аккаунт») fits only while just one account exists; a third never does. With four slots
     * that is three proven-vacant positions. */
    @Synchronized fun roomForAccount():Boolean { available();return roomLocked() }
    private fun roomLocked():Boolean = slots.vacantCount()>=3
    /** Whether THIS open account is the phone's one opened without a code (the device record opens its
     * position); another account beside it has its own PIN. */
    private fun pinless(s:HistorySession)=db.meta(DEVICE)!=null && deviceOpens(s.opened.slot.index)
    /** Native only: where a new ordinary account goes (FULL when every position is taken). */
    @Synchronized fun vacantSlot():Int { available();return slots.firstVacant() }
    @Synchronized fun createAccount(index:Int,code:CharArray,account:HistoryAccount):HistorySession {
        // A coded account may be made beside the one opened without a code (up to 3 accounts).
        available()
        prepareCreate(index);attempts().probe() // The new code is checked against every header: counted.
        return occupyAccount(index,code,account)
    }
    private fun prepareCreate(index:Int) {
        available();lockKeepingProofs();revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE);demand(index in 0 until VaultFormat.SLOTS,VaultError.INVALID)
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED) // A locked phone is not an attempt.
    }
    private fun occupyAccount(index:Int,code:CharArray,account:HistoryAccount):HistorySession {
        val attempt=epoch.get();val bytes=VaultFormat.code(code)
        val opened=try { slots.occupy(index,bytes,account) } finally { bytes.fill(0) }
        if(attempt!=epoch.get() || !slots.keys.deviceUnlocked()) { opened.wrapped.fill(0);throw VaultException(VaultError.LOCKED) }
        return activateWithPool(opened,attempt)
    }
    /** First-start custody: the occupied header, pool cell and account key commit together.
     * Nested helpers' fault points are not commit boundaries here; only provision-committed is.
     * On a lost reply the caller reopens by code, never overwrites or erases the occupied slot. */
    @Synchronized internal fun createAccountWithIdentity(index:Int,code:CharArray,account:HistoryAccount,
        identity:NativeAccountIdentity,onCreated:(HistorySession)->Unit,requireCurrent:()->Unit,prepareV2:Boolean=false,
        phrase:NativeAccountPhrase?=null):HistorySession {
        identity.requireAccount(account.account);requireCurrent()
        // A coded account may be made beside the one opened without a code (up to 3 accounts).
        available()
        return createWithIdentity(index,code,account,identity,onCreated,requireCurrent,prepareV2,null,phrase)
    }
    /** The same first-start custody for an account
     * without an opening PIN. Its header code is derived from [identity] (VaultDeviceRecord.headerCode, never stored), and
     * its device record, a fresh Keystore key's seal of the new slot, commits with the header, identity and v2 policy. The
     * caller proved the vault vacant just before; a record left by an erase interrupted before its own cleanup is stale and
     * dropped here, refused while any account exists. A key made for a creation that did not commit is deleted; a failure
     * after the commit keeps the key its committed record names (the account's only opener). A lost reply reopens by that
     * record, never creates again. */
    @Synchronized internal fun createDeviceAccountWithIdentity(index:Int,account:HistoryAccount,identity:NativeAccountIdentity,
        onCreated:(HistorySession)->Unit,requireCurrent:()->Unit,phrase:NativeAccountPhrase?=null):HistorySession {
        identity.requireAccount(account.account);requireCurrent();available()
        // Review P3: an unreadable record in a vault without accounts opens nothing and must not block the first start.
        val stale=try { deviceAlias() } catch(damaged:VaultException) {
            if(damaged.code!=VaultError.CORRUPT)throw damaged
            demand(!slots.hasAccounts(),VaultError.CONFLICT)
            db.tx { db.sql.delete("meta","name=?",arrayOf(DEVICE)) };null
        }
        stale?.let { demand(!slots.hasAccounts(),VaultError.CONFLICT);dropDevice(it) }
        val code=deviceCode(identity)
        var key:DeviceKey?=null
        var returned=false
        try {
            val fresh=newDeviceKey();key=fresh
            val session=createWithIdentity(index,code,account,identity,onCreated,requireCurrent,true,fresh,phrase)
            returned=true;return session
        } finally {
            code.fill('\u0000')
            val made=key
            if(!returned && made!=null) try { if(deviceAlias()!=made.alias)deviceKeys.delete(made.alias) } catch(_:Exception) { }
        }
    }
    private fun createWithIdentity(index:Int,code:CharArray,account:HistoryAccount,identity:NativeAccountIdentity,
        onCreated:(HistorySession)->Unit,requireCurrent:()->Unit,prepareV2:Boolean,device:DeviceKey?,
        phrase:NativeAccountPhrase?=null):HistorySession {
        identity.requireAccount(account.account);requireCurrent()
        // A 12-word account's phrase must make exactly this key - refused before anything is counted.
        phrase?.requireIdentity(identity)
        // Counted before the transaction: a refused (rolled-back) creation must still count. The code derived for an account
        // without a PIN is no guess and its answer tells nothing: not counted.
        prepareCreate(index);if(device==null)attempts().probe()
        var owned:HistorySession?=null
        try {
            val result=db.tx {
                val session=occupyAccount(index,code,account);owned=session;onCreated(session)
                requireCurrent();storeAccountIdentity(session,account,identity)
                // Its phrase commits with the account in this one transaction -
                // never an account without the words it was made from.
                if(phrase!=null) { storeAccountPhrase(session,account,phrase);fault("native-phrase-written") }
                // Native first-start policy commits with the original identity/header, never after it.
                // Nested helpers' fault points remain inside THIS outer transaction.
                if(prepareV2) {prepareFreshStart(session,account);fault("native-v2-provision-policy-written")}
                // The opening record and the five-minute auto-lock commit with it.
                if(device!=null) {
                    saveAutoLock(session,account,HistoryAutoLock.FIVE_MINUTES)
                    writeDevice(session,account,device);fault("native-device-record-written")
                }
                requireCurrent();check(session,account);fault("account-provision-before-commit")
                requireCurrent();check(session,account);session
            }
            fault("account-provision-committed");requireCurrent();check(result,account)
            // Review P3: the saved five-minute delay of an account without a PIN applies to this first session too, as every
            // later open reapplies it (the creation began under IMMEDIATE).
            if(device!=null) { lockPolicy.configure(HistoryAutoLock.FIVE_MINUTES);scheduleBackgroundLock() }
            return result
        } catch(error:Throwable) {
            try { owned?.let(::lockSession) } catch(cleanup:Throwable) {
                if(cleanup!==error)error.addSuppressed(cleanup)
            }
            throw error
        }
    }
    private fun activateWithPool(opened:OpenedSlot,attempt:Long):HistorySession {
        val session=HistorySession(this,opened,attempt)
        // Publication and late foreground cleanup share only the short policy monitor;
        // never hold it over SQLite/key work or acquire this store from a policy callback.
        synchronized(lockPolicy) { lockPolicy.discardRemoteAdmissions();active=session }
        try {
            material(session,session.account) { k -> db.tx {
                val snapshot=slots.pool.prepare(false)
                val existing=killRotation(session,k);val state=existing?.second
                try {
                    (state?.poolPair() ?: KillPoolPair.take(null,null)).use {
                        slots.pool.write(opened.slot,it,snapshot,hiddenMark(session,k))
                    }
                    if(state!=null) {
                        bindKillPublication(session,state,snapshot)
                        writeKillRotation(session,k,existing!!.first,state)
                    }
                    fault("kill-pool-open-before-commit");check(session,session.account);slots.pool.recheck(snapshot)
                } finally { state?.close() }
            } }
            fault("kill-pool-open-committed")
            check(session,session.account)
            // The account's saved delay replaces the unlock-time IMMEDIATE (never another slot's choice).
            material(session,session.account) { k -> savedAutoLock(session,k) }?.let { lockPolicy.configure(it);scheduleBackgroundLock() }
            sealBackgroundLater(session)
            return session
        } catch(e:Throwable) { lock();throw e }
    }
    /** Own opened before constructing the fresh session; never exposed as a selector API.
     * Called only by the synchronized native biometric entry. beforeStart is native metadata
     * under the Store monitor, outside the policy/receipt monitors, BEFORE publication or checks. */
    private fun activateWithPoolCaptured(opened:OpenedSlot,attempt:Long,
        beforeStart:(HistorySession)->Unit,nativeFault:(Throwable)->Unit):HistorySession {
        var owned:HistorySession?=null
        try {
            val session=HistorySession(this,opened,attempt);owned=session
            beforeStart(session)
            available();demand(!session.closed && attempt==epoch.get(),VaultError.LOCKED)
            demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
            synchronized(lockPolicy) {
                // Atomic metadata only: no callback, key/SQL work, cleanup or wait here.
                demand(!session.closed && attempt==epoch.get() && active==null,VaultError.LOCKED)
                lockPolicy.discardRemoteAdmissions();active=session
            }
            material(session,session.account) { k -> db.tx {
                val snapshot=slots.pool.prepare(false)
                val existing=killRotation(session,k);val state=existing?.second
                try {
                    (state?.poolPair() ?: KillPoolPair.take(null,null)).use {
                        slots.pool.write(opened.slot,it,snapshot,hiddenMark(session,k))
                    }
                    if(state!=null) {
                        bindKillPublication(session,state,snapshot)
                        writeKillRotation(session,k,existing!!.first,state)
                    }
                    fault("kill-pool-open-before-commit");check(session,session.account);slots.pool.recheck(snapshot)
                } finally { state?.close() }
            } }
            fault("kill-pool-open-committed")
            check(session,session.account)
            material(session,session.account) { k -> savedAutoLock(session,k) }?.let { lockPolicy.configure(it);scheduleBackgroundLock() }
            check(session,session.account)
            sealBackgroundLater(session)
            return session
        } catch(original:Throwable) {
            val session=owned
            if(session!=null) {
                nativeHistoryProviderCompensate(original,nativeFault) { invalidateAccess(session) }
                nativeHistoryProviderCompensate(original,nativeFault) {
                    synchronized(lockPolicy) { if(active===session)active=null }
                }
                // Independent exact cleanup: a restored-account callback fault cannot skip revocation/wiping.
                nativeHistoryProviderCompensate(original,nativeFault) { session.lockRestoredAccount() }
                nativeHistoryProviderCompensate(original,nativeFault) { session.revoke() }
                nativeHistoryProviderCompensate(original,nativeFault) { dropSecretsCache() }
            }
            nativeHistoryProviderCompensate(original,nativeFault) { opened.wrapped.fill(0) }
            throw original
        }
    }
    /** The hidden accounts - each said so in its own sealed pool cell at its last
     * opening - are crypto-erased with everything they hold, their wallets too (their keys first, then noise headers, the
     * vault's own resumable erase); the account that set the code opens as after its own code. Visible accounts, the decoy and
     * cells that cannot be read stay. Any refusal answers like a wrong code (the caller maps it). */
    private fun duressOpen(position:SlotPosition,h:DuressHeader):OpenedSlot {
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        dropBackgroundOpener() // No background intake survives a duress code (the decoy seals its own).
        val decoy=slots.position(h.decoyIndex)
        demand(decoy.state==VaultSlots.READY && VaultFormat.equal(decoy.generation,h.decoyGeneration),VaultError.LOCKED)
        db.tx { slots.pool.configured(h.descriptor) } // The header's pool is the vault's current one.
        val targets=slots.positions().filter { it.index!=h.decoyIndex && it.index!=position.index && it.state==VaultSlots.READY &&
            slots.pool.erasesOnDuress(it,h.descriptor,h.poolSecret) }
        // Their deletion requests are read from their cells before the cells go with them (sent once the decoy is open).
        val deletions=targets.mapNotNull { slots.pool.redemption(it,h.descriptor,h.poolSecret) }
        try {
            for(target in targets) {
                val generation=VaultFormat.hex(target.generation)
                slots.erase(target)
                forgetNotificationsOf(target.index,generation)
            }
            if(targets.isNotEmpty())dropTempMedia()
            return slots.openDecoySlot(h.decoyIndex,h.decoyGeneration,h.encryptedDecoyCapsule)
        } finally { KillTokenRedemption.send(deletions) }
    }
    /** The failure wipe - [FAILURE_WIPE] holds its phone key's alias, the decoy's position, the
     * configured pool descriptor and the pool key wrapped by that phone key. */
    private val FAILURE_WIPE="failure-wipe"
    private val FAILURE_WIPE_AT=5
    private fun failureAad(alias:String,descriptor:ByteArray)=VaultFormat.context("failure-wipe-v1",slots.install,VaultFormat.utf8(alias),descriptor)
    private class FailureWipe(val alias:String,val decoy:Int,val descriptor:ByteArray,val wrapped:ByteArray)
    private fun failureWipeRecord():FailureWipe? {
        val raw=db.meta(FAILURE_WIPE) ?: return null
        return try { val d=VaultFormat.Decoder(raw)
            FailureWipe(d.text(64),d.int(),d.bytes(64),d.bytes(512)).also { d.end();VaultFormat.id(it.alias) } } catch(_:Exception) { null } finally { raw.fill(0) }
    }
    /** Its phone key and record go (turned off, the duress code off, or a pool that is no longer the configured one). */
    private fun dropFailureWipe() {
        val record=failureWipeRecord()
        db.tx { db.sql.delete("meta","name=?",arrayOf(FAILURE_WIPE)) }
        record?.let { runCatching { if(slots.keys.contains(it.alias))slots.keys.delete(it.alias) } }
    }
    /** Called on every wrong code (the counter already holds it): the 5th in a row erases the hidden accounts, when on. */
    private fun afterWrongCode() {
        try {
            if(attempts().failures()<FAILURE_WIPE_AT)return
            val record=failureWipeRecord() ?: return
            demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
            if(runCatching { db.tx { slots.pool.configured(record.descriptor) } }.isFailure) { dropFailureWipe();return }
            val secret=try { slots.keys.unwrap(record.alias,record.wrapped,failureAad(record.alias,record.descriptor)) } catch(_:Exception) { return }
            try {
                val targets=slots.positions().filter { it.index!=record.decoy && it.state==VaultSlots.READY &&
                    slots.pool.erasesOnDuress(it,record.descriptor,secret) }
                val deletions=targets.mapNotNull { slots.pool.redemption(it,record.descriptor,secret) }
                try { for(target in targets) { val generation=VaultFormat.hex(target.generation);slots.erase(target);forgetNotificationsOf(target.index,generation) }
                    if(targets.isNotEmpty())dropTempMedia() }
                finally { KillTokenRedemption.send(deletions) }
            } finally { secret.fill(0) }
        } catch(_:Throwable) { } // The refusal itself always stands: a wrong code answers LOCKED.
    }
    /** Turning the failure wipe on or off - only the account that set the duress code, by that
     * code (checked like any duress code: counted). */
    @Synchronized fun setFailureWipe(s:HistorySession,a:HistoryAccount,code:CharArray,on:Boolean) = material(s,a) { k ->
        val encoded=VaultFormat.code(code)
        try {
            attempts().probe()
            val record=db.tx { duressCandidate(encoded).second.use { h ->
                validateDuress(s,a,k,h)
                if(!on)null else {
                    val alias=crypto.randomId()
                    slots.keys.create(alias,VaultKeyRole.READ,slots.mode)
                    val wrapped=slots.keys.wrap(alias,h.poolSecret,failureAad(alias,h.descriptor))
                    try { VaultFormat.pack { text(alias);int(h.decoyIndex);bytes(h.descriptor);bytes(wrapped) } } finally { wrapped.fill(0) }
                }
            } }
            dropFailureWipe()
            if(record!=null) try { db.tx { db.meta(FAILURE_WIPE,record) } } finally { record.fill(0) }
        } finally { encoded.fill(0) }
    }
    /** Offered during «Скрыть аккаунт», in the hidden account's own session - the 5th
     * wrong code in a row erases the hidden accounts. No duress code: the pool is configured here and its key is kept only
     * wrapped by a new phone key in [FAILURE_WIPE] (no account position is spared; only cells marked hidden match). Already
     * on: this account's cell is written again under the configured pool. */
    @Synchronized fun enableHiddenWipe(s:HistorySession,a:HistoryAccount) = material(s,a) { k ->
        demand(hiddenMark(s,k),VaultError.CONFLICT)
        db.tx {
            check(s,a)
            if(failureWipeRecord()==null) {
                slots.pool.configureInitial { prepared,secret ->
                    val alias=crypto.randomId()
                    slots.keys.create(alias,VaultKeyRole.READ,slots.mode)
                    val wrapped=slots.keys.wrap(alias,secret,failureAad(alias,prepared.descriptor))
                    val record=try { VaultFormat.pack { text(alias);int(VaultFormat.SLOTS);bytes(prepared.descriptor);bytes(wrapped) } } finally { wrapped.fill(0) }
                    try { db.meta(FAILURE_WIPE,record) } finally { record.fill(0) }
                }
            }
            rewriteOwnPoolCell(s,k)
            check(s,a)
        }
    }
    /** Whether the failure wipe is on (phone-wide; shown only beside the duress code of its own account). */
    @Synchronized fun failureWipeOn(s:HistorySession,a:HistoryAccount):Boolean { check(s,a);return failureWipeRecord()!=null }
    /** Whether this open account is hidden (its marker row), for its own pool cell. */
    private fun hiddenMark(s:HistorySession,k:SlotSecrets):Boolean =
        read(s,k,token(k,ACCOUNT_SETTINGS,HIDDEN_MARKER))?.let { it.second.wipe();true } ?: false
    /** Its own pool cell written again now (the hidden mark changed), exactly as an opening writes it. */
    private fun rewriteOwnPoolCell(s:HistorySession,k:SlotSecrets) {
        val snapshot=slots.pool.prepare(false)
        val existing=killRotation(s,k);val state=existing?.second
        try {
            (state?.poolPair() ?: KillPoolPair.take(null,null)).use { slots.pool.write(s.opened.slot,it,snapshot,hiddenMark(s,k)) }
            if(state!=null) { bindKillPublication(s,state,snapshot);writeKillRotation(s,k,existing!!.first,state) }
            check(s,s.account);slots.pool.recheck(snapshot)
        } finally { state?.close() }
    }
    /** verify/change only: an ordinary header (only the kind CONFLICT of slots.duress) answers like an absent code. */
    private fun duressHeader(position:SlotPosition,wrapped:ByteArray):DuressHeader =
        try { slots.duress(position,wrapped) } catch(e:VaultException) { throw if(e.code==VaultError.CONFLICT)VaultException(VaultError.LOCKED) else e }
    private fun duressCandidate(code:ByteArray):Pair<SlotPosition,DuressHeader> {
        val matches=slots.candidates(code)
        try {
            demand(matches.size==1,VaultError.LOCKED)
            val (position,wrapped)=matches.single()
            return position to duressHeader(position,wrapped)
        } finally { matches.forEach { it.second.fill(0) } }
    }
    /** All three gates: authenticated decoy session, still-live generation/roots, configured pool. */
    private fun validateDuress(s:HistorySession,a:HistoryAccount,k:SlotSecrets,h:DuressHeader):VaultPoolController.Snapshot {
        check(s,a)
        // Another position's duress code answers like a wrong code; only this position's old generation is STALE.
        demand(h.decoyIndex==s.opened.slot.index,VaultError.LOCKED)
        demand(VaultFormat.equal(h.decoyGeneration,s.opened.slot.generation),VaultError.STALE)
        val decoy=slots.position(h.decoyIndex)
        demand(decoy.state==VaultSlots.READY && VaultFormat.equal(decoy.generation,h.decoyGeneration),VaultError.STALE)
        slots.openDecoy(decoy,h.encryptedDecoyCapsule).use { saved ->
            demand(saved.kind==1 && saved.account==a,VaultError.WRONG_SCOPE)
            demand(listOf(saved.root to k.root,saved.history to k.history,saved.index to k.index,
                saved.inboxPublic to k.inboxPublic,saved.inboxSecret to k.inboxSecret).all { VaultFormat.equal(it.first,it.second) },VaultError.STALE)
        }
        val snapshot=slots.pool.configured(h.descriptor)
        val pk=h.descriptor.copyOfRange(32,64);val sample=crypto.random(32)
        try {
            val opened=crypto.open(crypto.seal(sample,pk),pk,h.poolSecret)
            try { demand(VaultFormat.equal(sample,opened)) } finally { opened.fill(0) }
        } finally { pk.fill(0);sample.fill(0) }
        check(s,a);slots.pool.recheck(snapshot);return snapshot
    }
    /** Native-only setup. No JS method or execution dispatcher; all deletion/readiness flags remain false. */
    @Synchronized fun configureDuress(s:HistorySession,a:HistoryAccount,code:CharArray) = material(s,a) { k ->
        // The duress code exists only with an opening PIN. Refused before
        // anything is counted, derived or written while the phone opens its one account without a code.
        demand(db.meta(DEVICE)==null,VaultError.CONFLICT)
        val encoded=VaultFormat.code(code)
        try {
            attempts().probe() // Its answer tells whether the code opens some header: counted, before the transaction.
            db.tx {
                val matches=slots.candidates(encoded)
                try {
                    if(matches.isNotEmpty()) {
                        val (position,wrapped)=matches.single()
                        slots.duress(position,wrapped).use {
                            // Same CONFLICT as an occupied ordinary code or any new code once the pool is configured.
                            demand(it.decoyIndex==s.opened.slot.index,VaultError.CONFLICT)
                            validateDuress(s,a,k,it)
                        }
                    } else {
                        val snapshot=slots.pool.configureInitial { prepared,secret ->
                            val capsule=slots.wrapDecoy(s.opened.slot,k)
                            try {
                                DuressHeader.create(s.opened.slot.index,s.opened.slot.generation,prepared.descriptor,secret,capsule).use {
                                    slots.occupyDuress(encoded,it)
                                }
                            } finally { capsule.fill(0) }
                            fault("duress-header-written")
                            val existing=killRotation(s,k);val state=existing?.second
                            try {
                                (state?.poolPair() ?: KillPoolPair.take(null,null)).use { slots.pool.write(s.opened.slot,it,prepared) }
                                if(state!=null) { bindKillPublication(s,state,prepared);writeKillRotation(s,k,existing!!.first,state) }
                            } finally { state?.close() }
                            fault("duress-pool-written");check(s,a)
                        }
                        slots.pool.recheck(snapshot)
                    }
                } finally { matches.forEach { it.second.fill(0) } }
                fault("duress-setup-before-commit");check(s,a)
            }
            fault("duress-setup-committed")
        } finally { encoded.fill(0) }
    }
    /** Settings verification only; never a grant to erase or a special result of ordinary unlock. */
    @Synchronized fun verifyDuressConfiguration(s:HistorySession,a:HistoryAccount,code:CharArray) = material(s,a) { k ->
        val encoded=VaultFormat.code(code)
        try { attempts().probe();db.tx { duressCandidate(encoded).second.use { validateDuress(s,a,k,it) };Unit } }
        finally { encoded.fill(0) }
    }
    @Synchronized fun changeDuressCode(s:HistorySession,a:HistoryAccount,oldCode:CharArray,newCode:CharArray) = material(s,a) { k ->
        val old=VaultFormat.code(oldCode);val new=try { VaultFormat.code(newCode) } catch(e:Throwable) { old.fill(0);throw e }
        try {
            attempts().probe(2) // Both codes are checked against every header: counted, before the transaction.
            db.tx {
                // Only a clean "no header opens with old" may confirm a lost-return change; any old match decides alone.
                val matches=slots.candidates(old)
                try {
                    if(matches.isEmpty()) {
                        duressCandidate(new).second.use {
                            val snapshot=validateDuress(s,a,k,it) // Already-reached state: no write, no rewrap.
                            fault("duress-code-before-commit");check(s,a);slots.pool.recheck(snapshot)
                        }
                    } else {
                        val (position,wrapped)=matches.single()
                        duressHeader(position,wrapped).use {
                            val snapshot=validateDuress(s,a,k,it)
                            if(!VaultFormat.equal(old,new))slots.rewrapDuress(position,new,it)
                            fault("duress-code-before-commit");check(s,a);slots.pool.recheck(snapshot)
                        }
                    }
                } finally { matches.forEach { it.second.fill(0) } }
            }
            fault("duress-code-committed")
        } finally { old.fill(0);new.fill(0) }
    }
    /** Native-only. Erases only the duress header and resets the pool to dummies; decoy, neighbours, records and
     *  server-registered hashes are untouched. A hook failure after commit is recovered by reopening the store. */
    @Synchronized fun disableDuress(s:HistorySession,a:HistoryAccount,code:CharArray):Unit = material(s,a) { k ->
        val encoded=VaultFormat.code(code)
        try {
            attempts().probe() // Counted before the transaction, like every other check of a code.
            val staged=db.tx {
                // Only a clean "no header opens" may confirm a lost-return disable; any match decides alone.
                val matches=slots.candidates(encoded)
                try {
                    if(matches.isEmpty()) {
                        val snapshot=slots.pool.unconfigured() // Already disabled: no write, no erase.
                        check(s,a);slots.pool.recheck(snapshot);null
                    } else {
                        val (position,wrapped)=matches.single()
                        duressHeader(position,wrapped).use {
                            val snapshot=validateDuress(s,a,k,it)
                            slots.stageErase(position)
                            val next=slots.pool.disable(snapshot)
                            fault("duress-disable-before-commit");slots.pool.recheck(next);check(s,a)
                            position.index
                        }
                    }
                } finally { matches.forEach { it.second.fill(0) } }
            }
            if(staged!=null) {
                fault("duress-disable-committed")
                slots.finishErase(staged)
                fault("duress-disable-finished")
                dropFailureWipe() // No duress code, no failure wipe.
            }
        } finally { encoded.fill(0) }
    }
    /** Native control owner recheck; no key, snapshot, account choice or new store opening. */
    @Synchronized internal fun requireControlAccess(s:HistorySession,a:HistoryAccount) { check(s,a) }
    /** Called only through a captured NativeAccountSlot while a local window is STARTED.
     * The policy callback is atomic-only: never acquire SQLite or identity monitors in it. */
    /** [capped]: false only for the wallet's own window (HistoryLockPolicy.Remote). */
    @Synchronized internal fun beginRemoteAdmission(s:HistorySession,a:HistoryAccount,capped:Boolean=true):HistoryRemoteAdmission {
        check(s,a)
        val admission=HistoryRemoteAdmission(this,s)
        try {
            if(!lockPolicy.beginRemote(admission.marker,capped) { remoteAlive(admission) }) {
                // No marker was registered: failed issuance must not synthesize an end event
                // or start/expire history's background deadline as a side effect.
                admission.ended.set(true);throw VaultException(VaultError.LOCKED)
            }
            requireRemoteAdmission(admission);scheduleBackgroundLock();return admission
        } catch(error:Throwable) { admission.close();throw error }
    }
    private fun remoteAlive(admission:HistoryRemoteAdmission):Boolean =
        !admission.ended.get() && !closed && admission.store===this && active===admission.session &&
        !admission.session.closed && admission.session.epoch==epoch.get()
    @Synchronized internal fun requireRemoteAdmission(admission:HistoryRemoteAdmission) {
        demand(remoteAlive(admission),VaultError.LOCKED)
        check(admission.session,admission.session.account)
        demand(lockPolicy.remoteCurrent(admission.marker) && remoteAlive(admission),VaultError.LOCKED)
    }
    /** The visit's window held across main's own PIN check for it (HistoryLockPolicy.holdRemote). */
    @Synchronized internal fun holdRemoteAdmission(admission:HistoryRemoteAdmission,ms:Long) {
        try {
            requireRemoteAdmission(admission)
            demand(lockPolicy.holdRemote(admission.marker,ms),VaultError.LOCKED)
            requireRemoteAdmission(admission)
        } catch(error:Throwable) { admission.close();throw error }
        finally { scheduleBackgroundLock() }
    }
    @Synchronized internal fun pulseRemoteAdmission(admission:HistoryRemoteAdmission) {
        try {
            requireRemoteAdmission(admission)
            demand(lockPolicy.pulseRemote(admission.marker),VaultError.LOCKED)
            requireRemoteAdmission(admission)
        } catch(error:Throwable) { admission.close();throw error }
        finally { scheduleBackgroundLock() }
    }
    /** Safe on UI and from a late owner: fence already set, cleanup of an obsolete marker
     * must never change the background deadline of a replacement session. */
    internal fun endRemoteAdmission(admission:HistoryRemoteAdmission) {
        lifecycleHandler.post {
            lockPolicy.endRemoteIf(admission.marker) {
                !closed && admission.store===this && active===admission.session &&
                    admission.session.epoch==epoch.get()
            }
            scheduleBackgroundLock()
        }
    }

    /** Biometric convenience unlock for ONE chosen ordinary slot (DURESS-LOCK-AND-VAULTS-SPEC §4). The enrollment
     * is plaintext meta `biometric-unlock` = pack(1, alias, iv + AES-GCM): it shows only that a fingerprint
     * unlock exists (the lock screen shows that anyway); which slot it opens is inside the biometric ciphertext.
     * The chosen slot also keeps the alias in its own encrypted settings, so only that account sees it as on.
     * Choosing it in another account replaces the previous choice without revealing whose it was. */
    internal var biometricKeys:VaultBiometricKeys=VaultBiometricKeys.System()
    class BiometricEnrollment internal constructor(internal val alias:String,val cipher:Cipher,internal val session:HistorySession)
    private class Biometric(val alias:String,val sealed:ByteArray)
    private fun biometric():Biometric? {
        val raw=db.meta(BIOMETRIC) ?: return null
        val d=VaultFormat.Decoder(raw);demand(d.int()==1)
        val alias=d.text(64);val sealed=d.bytes(8192);d.end()
        VaultFormat.id(alias);demand(sealed.size>12+16);return Biometric(alias,sealed)
    }
    private fun biometricAad(alias:String)=VaultFormat.context("biometric-unlock-v1",slots.install,alias.toByteArray(Charsets.UTF_8))
    private fun biometricMarker(s:HistorySession,k:SlotSecrets):Pair<String,String>? {
        val saved=read(s,k,token(k,ACCOUNT_SETTINGS,BIOMETRIC_MARKER)) ?: return null
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat==ACCOUNT_SETTINGS && r.logical==BIOMETRIC_MARKER && r.revision==0L && r.sequence==0L &&
                r.timestamp==0L && r.envelope.isEmpty())
            val alias=String(r.body,Charsets.UTF_8);VaultFormat.id(alias);return saved.first to alias
        } finally { saved.second.wipe() }
    }
    /** Drop an enrollment whose key is gone or invalidated (a new fingerprint), never another, newer one. */
    private fun dropBiometric(alias:String) {
        db.tx { if(biometric()?.alias==alias)db.sql.delete("meta","name=?",arrayOf(BIOMETRIC)) }
        try { if(biometricKeys.contains(alias))biometricKeys.delete(alias) } catch(_:Exception) { }
    }
    /** Step 1 in the open account: a fresh biometric key and its encryption cipher for the system prompt. */
    @Synchronized fun beginBiometricEnrollment(s:HistorySession,a:HistoryAccount):BiometricEnrollment {
        check(s,a);demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val alias=crypto.randomId();biometricKeys.create(alias)
        try { return BiometricEnrollment(alias,biometricKeys.encryptCipher(alias),s) }
        catch(e:Throwable) { try { biometricKeys.delete(alias) } catch(_:Exception) { };throw e }
    }

    /** Fixed captured Slot child only. Retention hooks are bounded native
     * metadata under this Store monitor, never visitors, waits or JS options.
     * Each hook must keep its exact argument locally BEFORE fallible receipt
     * metadata. The reserved SAME child first-close is the sole fresh-alias
     * closer, including create() throwing after a key has actually been made. */
    @Synchronized internal fun beginBiometricEnrollmentCaptured(s:HistorySession,a:HistoryAccount,
        retainAlias:(String)->Unit,retainCipher:(javax.crypto.Cipher)->Unit,
        retainEnrollment:(BiometricEnrollment)->Unit,failedBeforeReturn:(Throwable)->Unit):BiometricEnrollment {
        try {
            check(s,a);demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
            val alias=crypto.randomId()
            // Collision/refusal BEFORE ownership handoff preserves the foreign key.
            demand(!biometricKeys.contains(alias),VaultError.CONFLICT)
            retainAlias(alias) // Exact local alias precedes create and fallible metadata.
            fault("native-biometric-enrollment-alias");check(s,a)
            biometricKeys.create(alias) // Original real STRONG-biometric provider policy.
            val cipher=biometricKeys.encryptCipher(alias)
            retainCipher(cipher) // Returned exact Cipher precedes enrollment allocation.
            fault("native-biometric-enrollment-cipher");check(s,a)
            val enrollment=BiometricEnrollment(alias,cipher,s)
            retainEnrollment(enrollment) // Exact local e precedes all publication checks.
            fault("native-biometric-enrollment-captured");check(s,a)
            fault("native-biometric-enrollment-before-return");check(s,a)
            return enrollment
        } catch(original:Throwable) {
            // Exactly one delivery, including partial metadata handoff. The native
            // caller records the original and closes its SAME captured child; this
            // provider never starts a second raw alias closer or retries cleanup.
            // Terminal delivery: no key/Cipher/enrollment acquisitions follow it.
            nativeHistoryProviderCompensate(original,{}) {failedBeforeReturn(original)}
            throw original
        }
    }

    /** Same selected marker/global choice/authenticated seal as the original.
     * Fresh-alias failure/cancel cleanup belongs to the SAME child first-close.
     * txReturned observes only this actual SQL return for exact prior-key cleanup;
     * it grants no SDK/account terminal authority or commit guess after a throw. */
    @Synchronized internal fun finishBiometricEnrollmentCaptured(s:HistorySession,a:HistoryAccount,
        e:BiometricEnrollment,authorized:javax.crypto.Cipher,nativeFault:(Throwable)->Unit) {
        var sealed:ByteArray?=null
        var previous:String?=null
        var txReturned=false
        var failure:Throwable?=null
        fun report(error:Throwable) {
            // A native metadata failure cannot replace the same provider original.
            nativeHistoryProviderCompensate(error,{}) {nativeFault(error)}
        }
        try {
            check(s,a);demand(e.session===s && authorized===e.cipher,VaultError.INVALID)
            val inner=slots.biometricInner(s.opened)
            val plain=try {
                val bound=slots.binding(s.opened.slot,"biometric")
                try {VaultFormat.pack {bytes(bound);int(s.opened.slot.index)
                    bytes(s.opened.slot.generation);bytes(inner)}} finally {bound.fill(0)}
            } finally {inner.fill(0)}
            val payload=try {
                var iv:ByteArray?=null
                var encrypted:ByteArray?=null
                try {
                    val aad=biometricAad(e.alias)
                    try {authorized.updateAAD(aad)} finally {aad.fill(0)}
                    val nativeIv=authorized.iv;iv=nativeIv
                    val nativeEncrypted=authorized.doFinal(plain);encrypted=nativeEncrypted
                    val joined=nativeIv+nativeEncrypted;sealed=joined
                    joined // Owned before any following cleanup/metadata/SQL operation.
                } catch(_:java.security.GeneralSecurityException) {
                    throw VaultException(VaultError.LOCKED) // Original system-cipher outcome.
                } finally {iv?.fill(0);encrypted?.fill(0)}
            } finally {plain.fill(0)}
            val oldChoice=biometric()
            try {previous=oldChoice?.alias} finally {oldChoice?.sealed?.fill(0)}
            material(s,a) { k ->
                db.tx {
                    check(s,a)
                    val markerBody=e.alias.toByteArray(Charsets.UTF_8)
                    try {
                        val marker=Row(10,ACCOUNT_SETTINGS,BIOMETRIC_MARKER,0,0,0,markerBody,byteArrayOf())
                        val existing=biometricMarker(s,k)
                        if(existing==null)write(s,k,marker,listOf(token(k,ACCOUNT_SETTINGS,BIOMETRIC_MARKER)))
                        else db.replace(existing.first,box(s,k,existing.first,marker))
                    } finally {markerBody.fill(0)}
                    val metadata=VaultFormat.pack {int(1);text(e.alias);bytes(payload)}
                    try {db.meta(BIOMETRIC,metadata)} finally {metadata.fill(0)}
                    fault("native-biometric-finish-before-commit");check(s,a)
                }
                txReturned=true // AFTER actual FULL tx return, before material postcheck.
            }
            fault("native-biometric-finish-committed");check(s,a)
        } catch(original:Throwable) {
            failure=original;report(original);throw original
        } finally {
            sealed?.fill(0)
            val retired=previous
            if(txReturned && retired!=null && retired!=e.alias) {
                val original=failure
                // Exactly one prior committed alias retirement, even when the
                // committed marker/material postcheck reports a distinct failure.
                if(original!=null)nativeHistoryProviderCompensate(original,::report) {biometricKeys.delete(retired)}
                else try {biometricKeys.delete(retired)} catch(error:Throwable) {report(error);throw error}
            }
            // Never delete e.alias here. The child's final close reads committed
            // choice, preserves it, and independently reports unknown/read faults.
        }
    }

    /** Exact fresh local alias intent, not a current-owner lookup or retry.
     * A stale session is acceptable for cleanup of this child's own alias.
     * Closed Store/corrupt or failed choice reads refuse BEFORE any deletion. */
    @Synchronized internal fun abandonBiometricEnrollmentCaptured(alias:String,enrollment:BiometricEnrollment?) {
        available();VaultFormat.id(alias)
        if(enrollment!=null)demand(enrollment.alias==alias && enrollment.session.owner===this,VaultError.WRONG_SCOPE)
        val choice=biometric()
        try {
            if(choice?.alias!=alias)biometricKeys.delete(alias) // ONE exact provider attempt; no contains/retry/swallow.
        } finally {choice?.sealed?.fill(0)}
    }

    /** Same selected marker/current global choice transaction. Another account's
     * newer choice/key is preserved. Exact key-retirement refusal stays native. */
    @Synchronized internal fun disableBiometricUnlockCaptured(s:HistorySession,a:HistoryAccount,
        nativeFault:(Throwable)->Unit) {
        var retired:String?=null
        var txReturned=false
        var failure:Throwable?=null
        fun report(error:Throwable) {nativeHistoryProviderCompensate(error,{}) {nativeFault(error)}}
        try {
            val mine=material(s,a) {k->biometricMarker(s,k)} ?: return
            val choice=biometric()
            val current=try {choice?.alias==mine.second} finally {choice?.sealed?.fill(0)}
            if(current)retired=mine.second
            material(s,a) {k->
                db.tx {
                    check(s,a);db.remove(mine.first)
                    if(current)db.sql.delete("meta","name=?",arrayOf(BIOMETRIC))
                    check(s,a)
                }
                txReturned=true // Actual SQL return precedes material's epoch postcheck.
                fault("native-biometric-disable-committed")
            }
        } catch(original:Throwable) {
            failure=original;report(original)
            throw original
        } finally {
            val alias=retired
            if(txReturned && alias!=null) {
                val original=failure
                if(original!=null)nativeHistoryProviderCompensate(original,::report) {biometricKeys.delete(alias)}
                else try {biometricKeys.delete(alias)} catch(error:Throwable) {report(error);throw error}
            }
        }
    }

    /** Step 2 with the cipher the biometric prompt authorized: seal, record, and retire the previous key. */
    @Synchronized fun finishBiometricEnrollment(s:HistorySession,a:HistoryAccount,e:BiometricEnrollment,authorized:Cipher) {
        var committed=false
        try {
            check(s,a);demand(e.session===s && authorized===e.cipher,VaultError.INVALID)
            val inner=slots.biometricInner(s.opened)
            val plain=try { VaultFormat.pack { bytes(slots.binding(s.opened.slot,"biometric"));int(s.opened.slot.index)
                bytes(s.opened.slot.generation);bytes(inner) } } finally { inner.fill(0) }
            val sealed=try { authorized.updateAAD(biometricAad(e.alias));authorized.iv+authorized.doFinal(plain) }
                catch(_:java.security.GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
                finally { plain.fill(0) }
            val previous=biometric()?.alias
            material(s,a) { k -> db.tx {
                check(s,a)
                val marker=Row(10,ACCOUNT_SETTINGS,BIOMETRIC_MARKER,0,0,0,e.alias.toByteArray(Charsets.UTF_8),byteArrayOf())
                val existing=biometricMarker(s,k)
                if(existing==null) write(s,k,marker,listOf(token(k,ACCOUNT_SETTINGS,BIOMETRIC_MARKER)))
                else db.replace(existing.first,box(s,k,existing.first,marker))
                db.meta(BIOMETRIC,VaultFormat.pack { int(1);text(e.alias);bytes(sealed) })
                check(s,a)
            } }
            committed=true
            if(previous!=null && previous!=e.alias) try { biometricKeys.delete(previous) } catch(_:Exception) { }
        } finally { if(!committed) try { biometricKeys.delete(e.alias) } catch(_:Exception) { } }
    }
    /** A cancelled prompt: the fresh key goes unless it became the recorded choice meanwhile. */
    @Synchronized fun abandonBiometricEnrollment(e:BiometricEnrollment) {
        if(biometric()?.alias!=e.alias) try { biometricKeys.delete(e.alias) } catch(_:Exception) { }
    }
    /** Whether THIS account is the one the fingerprint opens (another account's choice reads as off). */
    @Synchronized fun biometricUnlockEnabled(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        val mine=biometricMarker(s,k)?.second
        mine!=null && mine==biometric()?.alias && biometricKeys.contains(mine)
    }
    /** Whether the open account opens only with its PIN (no record of the opening without a code).
     * A wallet is never opened or created without one. */
    @Synchronized fun walletPinEnabled(s:HistorySession,a:HistoryAccount):Boolean { check(s,a);return !pinless(s) }
    /** The open account's wallet opens with that account's PIN. The PIN must open exactly this slot;
     * every check counts as an unlock attempt before any derivation (the same pauses after wrong ones), a wrong one answers
     * LOCKED, no PIN at all CONFLICT. Nothing about the session changes. */
    @Synchronized fun verifyWalletCode(s:HistorySession,a:HistoryAccount,pin:CharArray) {
        check(s,a);demand(!pinless(s),VaultError.CONFLICT)
        val entered=VaultFormat.code(pin)
        try {
            val attempts=attempts();attempts.begin()
            val matches=slots.candidates(entered)
            try { demand(matches.size==1 && matches.single().first.index==s.opened.slot.index,VaultError.LOCKED) }
            finally { matches.forEach { it.second.fill(0) } }
            attempts.succeeded()
        } finally { entered.fill(0) }
        check(s,a)
    }
    /** The decryption cipher of THIS account's own fingerprint record, for the wallet's prompt; only
     * while that account's fingerprint unlock is on (UNAVAILABLE otherwise: the wallet then asks the PIN). */
    @Synchronized fun beginWalletBiometric(s:HistorySession,a:HistoryAccount):Cipher {
        check(s,a);demand(!pinless(s),VaultError.CONFLICT)
        demand(biometricUnlockEnabled(s,a),VaultError.UNAVAILABLE)
        return beginBiometricUnlock()
    }
    /** The prompt's authorized cipher must open exactly this account's slot (the record is read in full, as an unlock does); the
     * opened copy is wiped at once and the session is left as it is. */
    @Synchronized fun finishWalletBiometric(s:HistorySession,a:HistoryAccount,authorized:Cipher) {
        check(s,a);demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val b=biometric() ?: throw VaultException(VaultError.UNAVAILABLE)
        val plain=try { authorized.updateAAD(biometricAad(b.alias));authorized.doFinal(b.sealed,12,b.sealed.size-12) }
            catch(_:javax.crypto.AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch(_:java.security.GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
            catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
        try {
            val d=VaultFormat.Decoder(plain)
            val bound=d.bytes(1024);val index=d.int();val generation=d.bytes(32);val inner=d.bytes(8192);d.end()
            demand(index==s.opened.slot.index && VaultFormat.equal(generation,s.opened.slot.generation),VaultError.LOCKED)
            val opened=try { slots.openBiometric(index,generation,bound,inner) } finally { inner.fill(0) }
            try { demand(opened.slot.index==s.opened.slot.index,VaultError.LOCKED) } finally { opened.wrapped.fill(0) }
        } finally { plain.fill(0) }
        check(s,a)
    }
    /** Turns it off for this account only: another account's newer choice is left alone. */
    /** This account becomes hidden - its mark inside the vault (so its card is never written
     * again) and its fingerprint unlock off (a fingerprint must not open a hidden account). Only an account with a code:
     * its code is then changed to the hidden password by the ordinary code change. */
    @Synchronized internal fun markHidden(s:HistorySession,a:HistoryAccount) {
        check(s,a);demand(!pinless(s),VaultError.CONFLICT)
        disableBiometricUnlock(s,a)
        material(s,a) { k -> db.tx {
            check(s,a)
            if(read(s,k,token(k,ACCOUNT_SETTINGS,HIDDEN_MARKER))?.also { it.second.wipe() }==null)
                write(s,k,Row(10,ACCOUNT_SETTINGS,HIDDEN_MARKER,0,0,0,byteArrayOf(1),byteArrayOf()),listOf(token(k,ACCOUNT_SETTINGS,HIDDEN_MARKER)))
            rewriteOwnPoolCell(s,k) // The duress code now finds it (stage 3).
            check(s,a)
        } }
    }
    /** The hidden account back in the list (its card is written at its next open). */
    @Synchronized internal fun unmarkHidden(s:HistorySession,a:HistoryAccount) = material(s,a) { k -> db.tx {
        check(s,a);read(s,k,token(k,ACCOUNT_SETTINGS,HIDDEN_MARKER))?.let { it.second.wipe();db.remove(it.first) }
        rewriteOwnPoolCell(s,k);check(s,a)
    } }
    @Synchronized internal fun accountHidden(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        read(s,k,token(k,ACCOUNT_SETTINGS,HIDDEN_MARKER))?.let { it.second.wipe();true } ?: false
    }
    @Synchronized fun disableBiometricUnlock(s:HistorySession,a:HistoryAccount) {
        val mine=material(s,a) { k -> biometricMarker(s,k) } ?: return
        val current=biometric()?.alias==mine.second
        var walletFinger:String?=null
        material(s,a) { k -> db.tx {
            check(s,a);db.remove(mine.first)
            if(current)db.sql.delete("meta","name=?",arrayOf(BIOMETRIC))
            // The wallet's own fingerprint wrap goes with it (2026-10-18): turning it on again asks the PIN once more.
            walletFingerRow(s,k)?.let { old -> old.third.fill(0);db.remove(old.first);walletFinger=old.second }
            check(s,a)
        } }
        if(current) try { biometricKeys.delete(mine.second) } catch(_:Exception) { }
        walletFinger?.let { com.skammessenger.wallet.WalletFingerKey.delete(it) }
    }
    /** Whether the lock screen may offer the fingerprint at all; says nothing about which account it opens. */
    @Synchronized fun biometricUnlockOffered():Boolean { available();return biometric()?.let { biometricKeys.contains(it.alias) }==true }
    /** The decryption cipher for the biometric prompt on the lock screen. An invalidated key drops the choice. */
    @Synchronized fun beginBiometricUnlock():Cipher {
        available();demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val b=biometric() ?: throw VaultException(VaultError.UNAVAILABLE)
        return try { biometricKeys.decryptCipher(b.alias,b.sealed.copyOfRange(0,12)) }
        catch(e:VaultException) { if(e.code==VaultError.STALE || e.code==VaultError.UNAVAILABLE)dropBiometric(b.alias);throw e }
    }
    /** Opens the chosen slot with the cipher the biometric prompt authorized. Code attempts are neither counted
     * nor reset: the counter measures code guessing only. */
    @Synchronized fun unlockWithBiometric(authorized:Cipher):HistorySession {
        available();lock();revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE)
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val b=biometric() ?: throw VaultException(VaultError.UNAVAILABLE)
        val attempt=epoch.get()
        val plain=try { authorized.updateAAD(biometricAad(b.alias));authorized.doFinal(b.sealed,12,b.sealed.size-12) }
            catch(_:javax.crypto.AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch(_:java.security.GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
            catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
        val opened=try {
            val d=VaultFormat.Decoder(plain)
            val bound=d.bytes(1024);val index=d.int();val generation=d.bytes(32);val inner=d.bytes(8192);d.end()
            try { slots.openBiometric(index,generation,bound,inner) } finally { inner.fill(0) }
        } catch(e:VaultException) { if(e.code==VaultError.STALE)dropBiometric(b.alias);throw e } finally { plain.fill(0) }
        if(attempt!=epoch.get() || !slots.keys.deviceUnlocked()) { opened.wrapped.fill(0);throw VaultException(VaultError.LOCKED) }
        return activateWithPool(opened,attempt)
    }
    /** Exact native biometric producer; original unlock/counter/device policy retained.
     * beforeStart retains a fresh session, never an account/slot hint or auth fallback. */
    @Synchronized internal fun unlockWithBiometricCaptured(authorized:Cipher,
        beforeStart:(HistorySession)->Unit,nativeFault:(Throwable)->Unit):HistorySession {
        available();lock();revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE)
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val b=biometric() ?: throw VaultException(VaultError.UNAVAILABLE)
        val attempt=epoch.get()
        val plain=try { authorized.updateAAD(biometricAad(b.alias));authorized.doFinal(b.sealed,12,b.sealed.size-12) }
            catch(_:javax.crypto.AEADBadTagException) { throw VaultException(VaultError.CORRUPT) }
            catch(_:java.security.GeneralSecurityException) { throw VaultException(VaultError.LOCKED) }
            catch(_:IllegalStateException) { throw VaultException(VaultError.LOCKED) }
        var ownedOpened:OpenedSlot?=null
        try {
            val opened=try {
                val d=VaultFormat.Decoder(plain)
                val bound=d.bytes(1024);val index=d.int();val generation=d.bytes(32);val inner=d.bytes(8192)
                try {
                    d.end()
                    val fresh=slots.openBiometric(index,generation,bound,inner)
                    ownedOpened=fresh // Local compensation ownership BEFORE plaintext cleanup/handoff.
                    fresh
                } finally { inner.fill(0) }
            } catch(original:VaultException) {
                if(original.code==VaultError.STALE)nativeHistoryProviderCompensate(original,nativeFault) { dropBiometric(b.alias) }
                throw original
            } finally { plain.fill(0) }
            // Exact private callee takes opened ownership, including a session constructor failure.
            ownedOpened=null
            return activateWithPoolCaptured(opened,attempt,beforeStart,nativeFault)
        } catch(original:Throwable) {
            val opened=ownedOpened
            if(opened!=null)nativeHistoryProviderCompensate(original,nativeFault) { opened.wrapped.fill(0) }
            throw original
        }
    }

    /** Opening without a code. The plaintext meta
     * `device-unlock` = VaultDeviceRecord: pack(1, tier, alias, iv + AES-GCM of [binding(s, "device"), index, generation,
     * inner]) under a Keystore key without user authentication (VaultDeviceKeys), AAD context("device-unlock-v1", install,
     * alias) - the fingerprint record's shape. The slot header stays a normal code header under a code derived from the
     * account's own identity seed (VaultDeviceRecord.headerCode), never stored. Without a PIN the phone has exactly one
     * account, so the record's existence showing this mode is accepted; duress setup and a second account are refused while
     * it exists, and enabling a PIN deletes it and its key. Opens neither count nor reset the code attempts. */
    internal var deviceKeys:VaultDeviceKeys=VaultDeviceKeys.System(context)
    private class DeviceKey(val alias:String,val tier:Int)
    private fun device():VaultDeviceRecord? {
        val raw=db.meta(DEVICE) ?: return null
        return try { VaultDeviceRecord.decode(raw) } finally { raw.fill(0) }
    }
    private fun deviceAlias():String?=device()?.let { it.sealed.fill(0);it.alias }
    /** The alias of the device record now - the kept look is shown
     * only under the same record (a PIN, a retire or a repair changes it). Read only. */
    @Synchronized internal fun deviceRecordAlias():String? { available();return try { deviceAlias() } catch(_:Exception) { null } }
    private fun deviceAad(alias:String)=VaultDeviceRecord.aad(slots.install,alias)
    /** The header code of [identity]'s account without a PIN; the caller wipes it. */
    private fun deviceCode(identity:NativeAccountIdentity):CharArray=identity.useKeys { _,sk ->
        val seed=sk.copyOfRange(0,32)
        try { VaultDeviceRecord.headerCode(seed,slots.install) } finally { seed.fill(0) }
    }
    /** A fresh key, BOUND when the phone qualifies now (API 35+, a secure lock screen). */
    private fun newDeviceKey(bound:Boolean=deviceKeys.boundAvailable()):DeviceKey {
        demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        val alias=crypto.randomId();demand(!deviceKeys.contains(alias),VaultError.CONFLICT)
        try { deviceKeys.create(alias,bound) }
        catch(e:Throwable) { try { if(deviceKeys.contains(alias))deviceKeys.delete(alias) } catch(_:Exception) { };throw e }
        return DeviceKey(alias,if(bound)VaultDeviceRecord.BOUND else VaultDeviceRecord.UNBOUND)
    }
    /** The open slot's seal under the key [alias]: the fingerprint's plaintext shape with the "device" domain. */
    private fun sealDevice(opened:OpenedSlot,alias:String):ByteArray {
        val inner=slots.sealedInner(opened,"device")
        val plain=try {
            val bound=slots.binding(opened.slot,"device")
            try { VaultDeviceRecord.body(bound,opened.slot.index,opened.slot.generation,inner) } finally { bound.fill(0) }
        } finally { inner.fill(0) }
        return try {
            val aad=deviceAad(alias)
            try { deviceKeys.wrap(alias,plain,aad) } finally { aad.fill(0) }
        } finally { plain.fill(0) }
    }
    /** Inside the caller's FULL transaction: the record that opens [s]'s slot without a code, sealed under [key]. */
    private fun writeDevice(s:HistorySession,a:HistoryAccount,key:DeviceKey) {
        demand(db.sql.inTransaction(),VaultError.INVALID);check(s,a)
        val sealed=sealDevice(s.opened,key.alias)
        try { writeDeviceRecord(key,sealed) } finally { sealed.fill(0) }
    }
    private fun writeDeviceRecord(key:DeviceKey,sealed:ByteArray) {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        val record=VaultDeviceRecord.encode(key.tier,key.alias,sealed)
        try { db.meta(DEVICE,record) } finally { record.fill(0) }
    }
    /** The record's plaintext. A key failure or a locked phone keeps the record (UNAVAILABLE / LOCKED), a tampered seal is
     * CORRUPT: it is the account's only opener, so only a definite STALE slot ever drops it. */
    private fun deviceSealOpen(record:VaultDeviceRecord):ByteArray {
        val aad=deviceAad(record.alias)
        return try { deviceKeys.unwrap(record.alias,record.sealed,aad) }
            catch(_:java.security.GeneralSecurityException) { throw VaultException(if(slots.keys.deviceUnlocked())VaultError.UNAVAILABLE else VaultError.LOCKED) }
            catch(_:java.security.ProviderException) { throw VaultException(if(slots.keys.deviceUnlocked())VaultError.UNAVAILABLE else VaultError.LOCKED) }
            finally { aad.fill(0) }
    }
    /** Drop a record whose slot is gone (STALE, an erase) or that a PIN replaced, never another, newer one; then its key. */
    private fun dropDevice(alias:String) {
        db.tx {
            if(deviceAlias()==alias)db.sql.delete("meta","name=?",arrayOf(DEVICE))
            if(deviceAlias()!=alias)retireDevice(alias)
        }
        sweepDevice()
    }
    /** Inside the caller's transaction, with the change that stops [alias]'s record being the live one: its Keystore key
     * must go even if the delete after the commit fails or the process dies first. An old record (free pages, the WAL, a
     * copied database) plus a surviving key would open the slot without the PIN that replaced it (review P2-1). */
    private fun retireDevice(alias:String) {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        val list=retiredDevice()
        if(alias !in list)writeRetired(list+alias)
    }
    private fun retiredDevice():List<String> {
        val raw=db.meta(DEVICE_RETIRED) ?: return emptyList()
        return try { String(raw,Charsets.US_ASCII).split('\n').filter { it.isNotEmpty() } } finally { raw.fill(0) }
    }
    private fun writeRetired(list:List<String>) {
        if(list.isEmpty()) { db.sql.delete("meta","name=?",arrayOf(DEVICE_RETIRED));return }
        val raw=list.joinToString("\n").toByteArray(Charsets.US_ASCII)
        try { db.meta(DEVICE_RETIRED,raw) } finally { raw.fill(0) }
    }
    /** Deletes every retired key except the live record's (never deleted; only unlisted); a delete that fails stays listed
     * for the next commit or open. Best effort: it never fails the caller. */
    private fun sweepDevice() {
        try {
            val list=retiredDevice()
            if(list.isEmpty())return
            val live=deviceAlias()
            val done=list.filter { alias -> alias==live || try { if(deviceKeys.contains(alias))deviceKeys.delete(alias);true } catch(_:Exception) { false } }
            if(done.isNotEmpty()) db.tx { writeRetired(retiredDevice().filter { it !in done }) }
        } catch(_:Exception) { }
    }
    // ---- The background opener. ----
    // Every ordinary opening seals its slot's header under a NEW Keystore key valid for BACKGROUND_WINDOW_MS; the record
    // `background-unlock` lets a push open that account for intake only (unlockWithBackground) until then, also with the
    // phone locked. It goes on expiry, reboot (VaultBackgroundExpiry), a duress code, any erased account, the switch off.
    internal var backgroundKeys:VaultBackgroundKeys=VaultBackgroundKeys.System()
    /** Wall clock of the window (tests move it). */
    internal var backgroundClock:()->Long={ System.currentTimeMillis() }
    /** Told the end of each sealed window (VaultBackgroundExpiry schedules the wipe); tests leave it empty. */
    internal var backgroundSealed:(Long)->Unit={ until -> runCatching { VaultBackgroundExpiry.schedule(context,until) } }
    private val backgroundSealer=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-vault-background").apply { isDaemon=true } }
    private fun backgroundAad(alias:String,part:String="record")=VaultBackgroundRecord.aad(slots.install,alias,part)
    private fun backgroundRecord():VaultBackgroundRecord? {
        val raw=db.meta(BACKGROUND) ?: return null
        return try { VaultBackgroundRecord.decode(raw) } finally { raw.fill(0) }
    }
    /** The switch «Быстрый приём (24 ч)» (owner: on by default). */
    @Synchronized fun backgroundIntakeOn():Boolean { available();return db.meta(BACKGROUND_OFF)==null }
    /** The switch, from the open account's security settings: off drops the opener at once; on seals one now. */
    @Synchronized fun setBackgroundIntake(s:HistorySession,a:HistoryAccount,on:Boolean) {
        check(s,a);demand(!s.background,VaultError.WRONG_SCOPE)
        db.tx { check(s,a);if(on)db.sql.delete("meta","name=?",arrayOf(BACKGROUND_OFF)) else db.meta(BACKGROUND_OFF,byteArrayOf(1)) }
        if(on)sealBackgroundLater(s) else dropBackgroundOpener()
    }
    /** Whether a background opener exists and its window has not ended (no key use). Read only. */
    @Synchronized fun backgroundOpenerUntil():Long? {
        available()
        val record=try { backgroundRecord() } catch(_:Exception) { null } ?: return null
        record.sealed.fill(0)
        return record.until.takeIf { it>backgroundClock() && db.meta(BACKGROUND_OFF)==null }
    }
    /** After an ordinary activation, off this store's monitor: the Keystore key is made first (StrongBox may take a while). */
    private fun sealBackgroundLater(s:HistorySession) {
        if(s.background || s.owner!==this)return
        runCatching { backgroundSealer.execute {
            runCatching { sealBackground(s) }.onFailure { e ->
                android.util.Log.w("SKAM","background opener not sealed: "+e.javaClass.simpleName+" "+(e as? VaultException)?.code)
                // Review 2026-11-22: an older window may name another account than the one opened now - it goes too.
                runCatching { dropBackgroundOpener() }
            }
        } }
    }
    /** The intake key of the newest sealed window, until the open account's sign-in registers it with the server
     * (takeIntakeRegistration). Public part only. */
    internal class IntakeRegistration(val alias:String,val account:String,val publicKey:String,val until:Long)
    @Volatile private var intakeRegistration:IntakeRegistration?=null
    /** Told when a window is sealed (the plugin registers its intake key at once when the account is signed in). */
    @Volatile internal var intakeSealed:(()->Unit)?=null
    private fun sealBackground(s:HistorySession) {
        if(closed || s.closed || active!==s)return
        if(!backgroundIntakeOn()) { dropBackgroundOpener();return }
        val alias=crypto.randomId();val until=backgroundClock()+BACKGROUND_WINDOW_MS
        // Review 2026-11-22: listed as retired before it exists - a process killed before the record is written leaves no key
        // behind (the sweep deletes it); the record's commit takes it off the list.
        synchronized(this) { db.tx { retireBackground(alias) } }
        backgroundKeys.create(alias,until)
        var written=false
        val seed=crypto.random(32)
        val boot=VaultBackgroundRecord.bootCount(context);val sealedAt=android.os.SystemClock.elapsedRealtime()
        try {
            synchronized(this) {
                demand(!s.background && active===s,VaultError.LOCKED)
                // Only what intake needs: never the slot root.
                val bundle=material(s,s.account) { k ->
                    val status=freshStart(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                    demand(status.namespaceId!=null,VaultError.UNAVAILABLE)
                    val n=namespaceAnchor(s,k,status)
                    val contexts=NAMESPACE_ROLES.map { namespaceContext(s,n,it) }+listOf(pickleContext(s),GROUP_KEY_CONTEXT,MEDIA_CONTEXT)
                    val derived=contexts.map { it to k.derive(it) }
                    try { VaultBackgroundBundle.encode(k,derived,seed) } finally { derived.forEach { it.second.fill(0) } }
                }
                val body=try {
                    val bound=slots.binding(s.opened.slot,"background")
                    try { VaultBackgroundRecord.body(bound,s.opened.slot.index,s.opened.slot.generation,bundle) } finally { bound.fill(0) }
                } finally { bundle.fill(0) }
                val sealed=try { val aad=backgroundAad(alias);try { backgroundKeys.wrap(alias,body,aad) } finally { aad.fill(0) } }
                    finally { body.fill(0) }
                try {
                    db.tx {
                        check(s,s.account);demand(db.meta(BACKGROUND_OFF)==null,VaultError.LOCKED)
                        backgroundRecord()?.let { old -> old.sealed.fill(0);if(old.alias!=alias)retireBackground(old.alias) }
                        writeRetiredBackground(retiredBackground().filter { it!=alias })
                        val record=VaultBackgroundRecord.encode(alias,until,sealed,boot,sealedAt)
                        try { db.meta(BACKGROUND,record) } finally { record.fill(0) }
                    }
                    written=true
                } finally { sealed.fill(0) }
                intakeRegistration=IntakeRegistration(alias,s.account.account,intakePublic(seed),until)
            }
        } finally {
            seed.fill(0)
            if(!written) runCatching { if(backgroundKeys.contains(alias))backgroundKeys.delete(alias) }
        }
        synchronized(this) { sweepBackground() }
        backgroundSealed(until)
        runCatching { intakeSealed?.invoke() }
    }
    /** The intake key still to register for the live window (public part). */
    internal fun takeIntakeRegistration():IntakeRegistration? {
        val pending=intakeRegistration ?: return null
        val live=try { synchronized(this) { backgroundRecord()?.also { it.sealed.fill(0) }?.alias } } catch(_:Exception) { null }
        if(live!=pending.alias) { intakeRegistration=null;return null }
        return pending
    }
    internal fun intakeRegistered(r:IntakeRegistration) { if(intakeRegistration===r)intakeRegistration=null }
    private fun intakePublic(seed:ByteArray):String {
        val pk=ByteArray(32);val sk=ByteArray(64)
        try {
            demand(com.skammessenger.SodiumRuntime.instance.cryptoSignSeedKeypair(pk,sk,seed),VaultError.UNAVAILABLE)
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(pk)
        } finally { pk.fill(0);sk.fill(0) }
    }
    /** The background session's intake key seed (its sign-in signs with it); the caller wipes it. */
    @Synchronized internal fun backgroundIntakeSeed(session:HistorySession):ByteArray {
        demand(session.background && session.owner===this,VaultError.WRONG_SCOPE)
        check(session,session.account)
        val reader=session.reader ?: throw VaultException(VaultError.LOCKED)
        val plain=run { val aad=backgroundAad(reader,"session");try { backgroundKeys.unwrap(reader,session.opened.wrapped,aad) } finally { aad.fill(0) } }
        return try { VaultBackgroundBundle.decode(plain).use { it.intakeSeed.copyOf() } } finally { plain.fill(0) }
    }
    /** The record goes and its key is retired in the same commit (deleted at once, or by the next sweep). Any thread. */
    @Synchronized fun dropBackgroundOpener() {
        if(closed)return
        active?.takeIf { it.background }?.let { endBackground(it) }
        val record=try { backgroundRecord() } catch(_:Exception) { null }
        db.tx {
            db.sql.delete("meta","name=?",arrayOf(BACKGROUND))
            record?.let { it.sealed.fill(0);retireBackground(it.alias) }
        }
        sweepBackground()
    }
    /** Drops the opener when its window has ended (the expiry alarm, a reboot sweep); true when none is left. */
    @Synchronized fun dropExpiredBackground(force:Boolean=false):Boolean {
        if(closed)return true
        val record=try { backgroundRecord() } catch(_:Exception) { null }
        if(record==null) { sweepBackground();return true }
        record.sealed.fill(0)
        if(force || record.until<=backgroundClock() || db.meta(BACKGROUND_OFF)!=null) { dropBackgroundOpener();return true }
        return false
    }
    private fun retireBackground(alias:String) {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        val list=retiredBackground()
        if(alias !in list)writeRetiredBackground(list+alias)
    }
    private fun retiredBackground():List<String> {
        val raw=db.meta(BACKGROUND_RETIRED) ?: return emptyList()
        return try { String(raw,Charsets.US_ASCII).split('\n').filter { it.isNotEmpty() } } finally { raw.fill(0) }
    }
    private fun writeRetiredBackground(list:List<String>) {
        if(list.isEmpty()) { db.sql.delete("meta","name=?",arrayOf(BACKGROUND_RETIRED));return }
        val raw=list.joinToString("\n").toByteArray(Charsets.US_ASCII)
        try { db.meta(BACKGROUND_RETIRED,raw) } finally { raw.fill(0) }
    }
    /** Deletes every retired background key except the live record's; a delete that fails stays listed. Never throws. */
    private fun sweepBackground() {
        try {
            val list=retiredBackground()
            if(list.isEmpty())return
            val live=try { backgroundRecord()?.also { it.sealed.fill(0) }?.alias } catch(_:Exception) { null }
            val done=list.filter { alias -> alias==live || try { if(backgroundKeys.contains(alias))backgroundKeys.delete(alias);true } catch(_:Exception) { false } }
            if(done.isNotEmpty()) db.tx { writeRetiredBackground(retiredBackground().filter { it !in done }) }
        } catch(_:Exception) { }
    }
    /** Opens the account the background record names, for intake only: no code attempt, no pool write, no auto-lock, and
     * the phone may be locked. Never replaces an open account (CONFLICT): the person's own session receives by itself. An
     * ended window, the switch off, a dead key, a damaged or stale record drop the record (UNAVAILABLE / STALE / CORRUPT). */
    @Synchronized internal fun unlockWithBackground():HistorySession {
        available();sweepBackground()
        // The person's own session receives by itself while the phone is unlocked; with the phone locked it cannot (checkOwned)
        // and waits, parked, until this run ends. Another background run is CONFLICT.
        val current=active
        if(current!=null) demand(!current.background && !current.closed && !slots.keys.deviceUnlocked(),VaultError.CONFLICT)
        val record=backgroundRecord() ?: throw VaultException(VaultError.UNAVAILABLE)
        try {
            val sinceSeal=android.os.SystemClock.elapsedRealtime()-record.sealedAt
            if(record.until<=backgroundClock() || db.meta(BACKGROUND_OFF)!=null || record.boot!=VaultBackgroundRecord.bootCount(context) ||
                sinceSeal !in 0 until BACKGROUND_WINDOW_MS) {
                dropBackgroundOpener();throw VaultException(VaultError.UNAVAILABLE)
            }
            // Review 2026-11-22: never while SKAM's window is in front (its own opening and erase flows need the store free).
            demand(!com.skammessenger.MainActivity.isInForeground(),VaultError.CONFLICT)
            val plain=try { val aad=backgroundAad(record.alias);try { backgroundKeys.unwrap(record.alias,record.sealed,aad) } finally { aad.fill(0) } }
                catch(e:VaultException) { dropBackgroundOpener();throw e }
            try {
                val body=try { VaultBackgroundRecord.decodeBody(plain) } catch(e:Throwable) { dropBackgroundOpener();throw e }
                try {
                    val position=try { slots.backgroundPosition(body.index,body.generation,body.bound) }
                        catch(e:VaultException) { if(e.code==VaultError.STALE || e.code==VaultError.CORRUPT)dropBackgroundOpener();throw e }
                    val account=try { VaultBackgroundBundle.decode(body.bundle).use { it.secrets.account } }
                        catch(e:Throwable) { dropBackgroundOpener();throw e }
                    val wrapped=run { val aad=backgroundAad(record.alias,"session");try { backgroundKeys.wrap(record.alias,body.bundle,aad) } finally { aad.fill(0) } }
                    val attempt=epoch.get()
                    val session=HistorySession(this,OpenedSlot(position,wrapped,account),attempt,background=true,reader=record.alias)
                    synchronized(lockPolicy) {
                        if(active!==current || attempt!=epoch.get()) { wrapped.fill(0);throw VaultException(VaultError.CONFLICT) }
                        parked=current;active=session
                    }
                    dropSecretsCache()
                    return session
                } finally { body.wipe() }
            } finally { plain.fill(0) }
        } finally { record.sealed.fill(0) }
    }
    private fun backgroundSecrets(session:HistorySession):SlotSecrets {
        val reader=session.reader ?: throw VaultException(VaultError.LOCKED)
        val plain=run { val aad=backgroundAad(reader,"session");try { backgroundKeys.unwrap(reader,session.opened.wrapped,aad) } finally { aad.fill(0) } }
        return try {
            val decoded=VaultBackgroundBundle.decode(plain)
            decoded.intakeSeed.fill(0)
            if(decoded.secrets.account!=session.account) { decoded.secrets.close();throw VaultException(VaultError.WRONG_SCOPE) }
            decoded.secrets
        } finally { plain.fill(0) }
    }
    /** Whether the record opens position [index], read with its key; any failure answers false and keeps it. */
    private fun deviceOpens(index:Int):Boolean {
        return try {
            val record=device() ?: return false
            val plain=try { deviceSealOpen(record) } finally { record.sealed.fill(0) }
            try { VaultDeviceRecord.decodeBody(plain).let { body -> try { body.index==index } finally { body.wipe() } } }
            finally { plain.fill(0) }
        } catch(_:Exception) { false }
    }
    /** Whether the device record can be opened right now - the phone
     * unlocked, a record, its key unwraps it to a well-formed body. Read only: no session, epoch, lock or attempt. A page
     * open asks this before it takes its loan, so a dead key refuses before anything is held and the next open (the
     * recovery phrase, a PIN) is not refused for an unreturned predecessor. */
    @Synchronized internal fun deviceOpenReady():Boolean {
        available()
        // Diagnostics (source245, the kind only): why the opening without a code is not ready.
        if(!slots.keys.deviceUnlocked()) { android.util.Log.w("SKAM","device open not ready: phone locked");return false }
        val record=try { device() } catch(error:Exception) { android.util.Log.w("SKAM","device open not ready: record unreadable "+error.javaClass.simpleName);return false }
            ?: run { android.util.Log.w("SKAM","device open not ready: no record");return false }
        return try {
            val plain=deviceSealOpen(record)
            try { VaultDeviceRecord.decodeBody(plain).wipe();true } finally { plain.fill(0) }
        } catch(error:Exception) { android.util.Log.w("SKAM","device open not ready: record does not open "+error.javaClass.simpleName+" "+(error as? VaultException)?.code);false } finally { record.sealed.fill(0) }
    }
    /** Whether this phone opens its one account without a code. A damaged record still says so (its open answers CORRUPT);
     * nothing here says which slot. */
    @Synchronized fun deviceUnlockOffered():Boolean { available();return db.meta(DEVICE)!=null }
    /** Opens the one account of a phone without an opening PIN with its record's Keystore key, as the fingerprint opens its
     * chosen slot: code attempts are neither counted nor reset. A slot erased or re-occupied since is STALE and drops the
     * record; a key failure or a locked phone keeps it (LOCKED / UNAVAILABLE). SKAM shows no prompt of its own: a locked
     * phone already asked on Android's lock screen, the BOUND key refuses in hardware while it is locked, and the vault's
     * deviceUnlocked() gate refuses below API 35. After the open an UNBOUND key is upgraded when the phone qualifies. */
    @Synchronized internal fun unlockWithDeviceCaptured(beforeStart:(HistorySession)->Unit,nativeFault:(Throwable)->Unit,
        deviceRefused:((Throwable,Long)->Unit)?=null,expectedEpoch:Long?=null):HistorySession {
        available();sweepDevice()
        // A captured page open advances exactly its own expected epoch, as the code's does (lockCapturedCode).
        val attempt=if(deviceRefused!=null)lockCapturedCode(expectedEpoch ?: throw VaultException(VaultError.INVALID))
            else {lock();epoch.get()}
        revokePermit();lockPolicy.configure(HistoryAutoLock.IMMEDIATE)
        var ownedOpened:OpenedSlot?=null
        // The record's own refusal before any secret is opened (a locked phone, no record, a dead key, a damaged or stale
        // record) is a clean negative answer like a wrong code: nothing was acquired, so the page's loan returns cleanly and
        // the next open (a retry, a PIN, the recovery phrase) is not refused for an unreturned predecessor.
        var refusal:Throwable?=null
        var recordAlias="";var recordTier=0
        try {
            val opened=try {
                demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
                val record=device() ?: throw VaultException(VaultError.UNAVAILABLE)
                recordAlias=record.alias;recordTier=record.tier
                val plain=try { deviceSealOpen(record) } finally { record.sealed.fill(0) }
                try {
                    val body=VaultDeviceRecord.decodeBody(plain)
                    try {
                        val fresh=slots.openSealed("device",body.index,body.generation,body.bound,body.inner)
                        ownedOpened=fresh // Local compensation ownership BEFORE plaintext cleanup/handoff.
                        fresh
                    } finally { body.wipe() }
                } catch(original:VaultException) {
                    if(original.code==VaultError.STALE)nativeHistoryProviderCompensate(original,nativeFault) { dropDevice(record.alias) }
                    throw original
                } finally { plain.fill(0) }
            } catch(refused:VaultException) { if(ownedOpened==null)refusal=refused;throw refused }
            // Exact private callee takes opened ownership, including a session constructor failure.
            ownedOpened=null
            val session=activateWithPoolCaptured(opened,attempt,beforeStart,nativeFault)
            runCatching { upgradeDevice(session,recordAlias,recordTier) } // Never ends the open: the old record stays.
            return session
        } catch(original:Throwable) {
            val opened=ownedOpened
            if(opened!=null)nativeHistoryProviderCompensate(original,nativeFault) { opened.wrapped.fill(0) }
            if(deviceRefused!=null && original===refusal && opened==null && original.suppressed.isEmpty())
                nativeHistoryProviderCompensate(original,nativeFault) {
                    available();demand(active==null && epoch.get()==attempt,VaultError.LOCKED)
                    deviceRefused(original,attempt)
                }
            throw original
        }
    }
    /** The same open without a native capture (device tests). */
    @Synchronized fun unlockWithDevice():HistorySession=unlockWithDeviceCaptured({},{})
    /** After an open: an UNBOUND key is replaced by a BOUND one once the phone qualifies - a new key, the same slot sealed
     * again, one commit, then the old key goes. Best effort: a failure keeps the old record and key, and the open stands. */
    private fun upgradeDevice(s:HistorySession,old:String,tier:Int) {
        if(tier!=VaultDeviceRecord.UNBOUND || !deviceKeys.boundAvailable())return
        val key=newDeviceKey(true)
        var committed=false
        try {
            val sealed=sealDevice(s.opened,key.alias)
            try {
                db.tx {
                    check(s,s.account);demand(deviceAlias()==old,VaultError.STALE)
                    writeDeviceRecord(key,sealed);retireDevice(old);fault("device-upgrade-before-commit")
                }
                committed=true
            } finally { sealed.fill(0) }
        } finally {
            if(committed) sweepDevice()
            else try { if(deviceAlias()!=key.alias)deviceKeys.delete(key.alias) } catch(_:Exception) { }
        }
    }
    /** The open account without a PIN gets one. Its own header is re-wrapped under [pin] (the same secrets; the PIN must open
     * no other slot - a probe, counted outside the transaction like a new code) and the record goes in the same transaction,
     * then its Keystore key is deleted, so no copy of the old database can use the record, and the session ends: the next
     * open asks the PIN. */
    @Synchronized fun enablePin(s:HistorySession,a:HistoryAccount,pin:CharArray) {
        check(s,a)
        val alias=deviceAlias() ?: throw VaultException(VaultError.CONFLICT)
        val code=VaultFormat.code(pin)
        try {
            attempts().probe()
            db.tx {
                check(s,a);demand(deviceAlias()==alias,VaultError.STALE) // rewrapAccount also refuses STALE if the header changed.
                slots.rewrapAccount(s.opened.slot,s.opened.wrapped,code)
                // Verified by decryption BEFORE the commit, as changeCode: exactly this slot opens with the PIN.
                fault("enable-pin-verify")
                val opened=slots.candidates(code)
                try { demand(opened.size==1 && opened.single().first.index==s.opened.slot.index,VaultError.CORRUPT) }
                finally { opened.forEach { it.second.fill(0) } }
                db.sql.delete("meta","name=?",arrayOf(DEVICE));retireDevice(alias)
                fault("enable-pin-before-commit")
            }
        } finally { code.fill(0) }
        sweepDevice() // The live record is gone with the commit; a key that refuses its delete now goes on a later open.
        lock() // Committed: the old session is over; the page opens again with the PIN.
    }
    /** The open account drops its PIN. The PIN must open exactly this slot (a wrong one counts and answers LOCKED). Only the
     * phone's sole account may: no duress header (an unconfigured pool) and every other position vacant, else CONFLICT. The
     * header is re-wrapped under the code derived from the account's identity, the record of a fresh key and the five-minute
     * auto-lock commit with it, this account's fingerprint choice goes (nothing is left for it to replace), and the session
     * ends: the page reopens without a code. A key made for a change that did not commit is deleted. */
    @Synchronized fun disablePin(s:HistorySession,a:HistoryAccount,pin:CharArray) {
        check(s,a);demand(db.meta(DEVICE)==null,VaultError.CONFLICT)
        val entered=VaultFormat.code(pin)
        try {
            val attempts=attempts();attempts.begin() // Counted before any derivation, like every unlock.
            val matches=slots.candidates(entered)
            try { demand(matches.size==1 && matches.single().first.index==s.opened.slot.index,VaultError.LOCKED) }
            finally { matches.forEach { it.second.fill(0) } }
            attempts.succeeded() // The PIN was right: it is not a guess.
        } finally { entered.fill(0) }
        // The pool check reads in a transaction (VaultPoolController.writable); outside one it refused INVALID (device run 235).
        try { db.tx { slots.pool.unconfigured() } } catch(e:VaultException) { throw if(e.code==VaultError.LOCKED)VaultException(VaultError.CONFLICT) else e }
        demand(slots.onlyOccupied(s.opened.slot.index),VaultError.CONFLICT)
        check(s,a)
        // The derived header code as the vault's code bytes (the same encoding as every typed code); both copies are wiped.
        val derived=withAccountIdentity(s,a) { identity -> val chars=deviceCode(identity);try { VaultFormat.code(chars) } finally { chars.fill('\u0000') } }
        var key:DeviceKey?=null
        var committed=false
        var fingerprint:String?=null
        try {
            val fresh=newDeviceKey();key=fresh
            val sealed=sealDevice(s.opened,fresh.alias)
            try {
                val mine=material(s,a) { k -> biometricMarker(s,k)?.second }
                val chosen=biometric()?.let { it.sealed.fill(0);it.alias }
                val retired=if(mine!=null && chosen==mine)mine else null
                db.tx {
                    check(s,a)
                    saveAutoLock(s,a,HistoryAutoLock.FIVE_MINUTES) // Before the re-wrap: the session's header still matches.
                    slots.rewrapAccount(s.opened.slot,s.opened.wrapped,derived)
                    fault("disable-pin-verify")
                    val opened=slots.candidates(derived)
                    try { demand(opened.size==1 && opened.single().first.index==s.opened.slot.index,VaultError.CORRUPT) }
                    finally { opened.forEach { it.second.fill(0) } }
                    writeDeviceRecord(fresh,sealed)
                    if(retired!=null)db.sql.delete("meta","name=?",arrayOf(BIOMETRIC))
                    fault("disable-pin-before-commit")
                }
                committed=true;fingerprint=retired
            } finally { sealed.fill(0) }
        } finally {
            derived.fill(0)
            val made=key
            if(!committed && made!=null) try { if(deviceAlias()!=made.alias)deviceKeys.delete(made.alias) } catch(_:Exception) { }
        }
        fingerprint?.let { try { biometricKeys.delete(it) } catch(_:Exception) { } }
        lock() // Committed: the PIN session is over; the page reopens without a code.
    }
    /** The account's chosen background-lock delay, saved inside its own slot and reapplied after each
     * unlock (each account, the decoy included, keeps its own; never visible to another slot). */
    @Synchronized fun setBackgroundLockDelay(s:HistorySession,a:HistoryAccount,value:HistoryAutoLock) {
        saveAutoLock(s,a,value)
        lockPolicy.configure(value);scheduleBackgroundLock()
    }
    /** The saved delay only (also inside a first start or a PIN change without a code). */
    private fun saveAutoLock(s:HistorySession,a:HistoryAccount,value:HistoryAutoLock) {
        material(s,a) { k -> db.tx {
            check(s,a)
            val lookup=token(k,ACCOUNT_SETTINGS,AUTO_LOCK)
            val seconds=(value.milliseconds/1000).toInt() // Stored as explicit seconds, never an enum position.
            val row=Row(10,ACCOUNT_SETTINGS,AUTO_LOCK,0,0,0,byteArrayOf((seconds ushr 8).toByte(),seconds.toByte()),byteArrayOf())
            val existing=read(s,k,lookup)
            if(existing==null) write(s,k,row,listOf(lookup))
            else try { db.replace(existing.first,box(s,k,existing.first,row)) } finally { existing.second.wipe() }
            check(s,a)
        } }
    }
    /** This device's own times per chat, kept in the vault and never sent: "seen up to" (the newest message time shown
     * there; a read marker tells the peer, only with receipts on — the chat list counts unread messages after it),
     * "cleared before" (the person cleared or deleted the chat here; older messages stay hidden, a newer one brings the
     * chat back, as in v1) — both only move forward — and "muted until" (0 not muted, -1 for good, else a time; set
     * freely, the v1 per-chat mute that a v2 account may not keep in device storage) and the screenshot choice (0 as in
     * the app, 1 allowed, 2 refused; set freely, the v1 per-chat setting likewise). A prepared history namespace
     * keeps its own marks beside its own messages: the base slot's marks never apply to it, nor its marks to the base. */
    enum class ChatMark(internal val domain:String,internal val forwardOnly:Boolean=true) {
        SEEN("chat-seen-v1"), CLEARED("chat-cleared-v1"), MUTED("chat-muted-v1",false), CAPTURE("chat-capture-v1",false),
        /** How this phone sends to the contact - chats.LinkMode's code
         * (0 auto, 1 the internet only, 2 Bluetooth only, 3 Wi-Fi only); set freely, a direct chat's only. */
        LINK("chat-link-v1",false),
        /** The server no longer has this account (1) - kept so a start shows «Удалённый аккаунт» at once,
         * never its old name and photo for the moment the lookup takes; 0 once it is found again. A direct chat's only. */
        GONE("chat-gone-v1",false),
        /** The time of the chat's newest call, kept with the call's own record (recordChatMessage); the screen reads
         * only the chats that have one. A direct chat's only. */
        CALLS("chat-calls-v1")
    }
    private fun ChatMark.range()=when(this) {
        ChatMark.MUTED -> -1L..9007199254740991L
        ChatMark.CAPTURE -> 0L..2L
        ChatMark.LINK -> 0L..3L
        ChatMark.GONE -> 0L..1L
        else -> 0L..9007199254740991L
    }
    @Synchronized fun chatMarks(s:HistorySession,a:HistoryAccount,mark:ChatMark,peers:List<String>):Map<String,Long> =
        material(s,a) { k -> readMarks(s,k,mark,peers) }
    @Synchronized internal fun namespaceChatMarks(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,mark:ChatMark,peers:List<String>):Map<String,Long> =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { readMarks(s,it,mark,peers) } }
    private fun readMarks(s:HistorySession,k:SlotSecrets,mark:ChatMark,peers:List<String>):Map<String,Long> {
        demand(peers.size<=100,VaultError.INVALID)
        val marks=LinkedHashMap<String,Long>()
        for(peer in peers.distinct()) { markPeer(peer);marks[peer]=savedMark(s,k,mark,peer) ?: 0L }
        return java.util.Collections.unmodifiableMap(marks)
    }
    @Synchronized fun setChatMark(s:HistorySession,a:HistoryAccount,mark:ChatMark,peer:String,at:Long) {
        markPeer(peer);demand(at in mark.range(),VaultError.INVALID)
        material(s,a) { k -> writeMark(s,a,k,mark,peer,at) }
    }
    @Synchronized internal fun setNamespaceChatMark(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,mark:ChatMark,peer:String,at:Long) {
        markPeer(peer);demand(at in mark.range(),VaultError.INVALID)
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { writeMark(s,a,it,mark,peer,at) } }
    }
    private fun writeMark(s:HistorySession,a:HistoryAccount,k:SlotSecrets,mark:ChatMark,peer:String,at:Long) = db.tx {
        check(s,a)
        ChatTouches.touch("dm:$peer")
        val lookup=token(k,mark.domain,peer)
        val row=Row(10,mark.domain,peer,0,0,0,java.nio.ByteBuffer.allocate(8).putLong(at).array(),byteArrayOf())
        val existing=read(s,k,lookup)
        if(existing==null) { if(mark==ChatMark.CALLS)write(s,k,row,listOf(lookup,callsAll(k)),shared=true) else write(s,k,row,listOf(lookup)) }
        else try {
            if(!mark.forwardOnly || markValue(existing.second,mark,peer)<at)db.replace(existing.first,box(s,k,existing.first,row))
            if(mark==ChatMark.CALLS)db.link(callsAll(k),existing.first) // a mark kept before the collection joins it (a no-op after)
        } finally { existing.second.wipe() }
        check(s,a)
    }
    /** The one collection all [ChatMark.CALLS] marks are in, so the calls' chats are listed without the chat list. */
    private fun callsAll(k:SlotSecrets)=token(k,"chat-calls-all-v1")
    /** Every chat's newest call time ([ChatMark.CALLS]): peer -> time, at most [limit] of them. */
    @Synchronized fun callMarks(s:HistorySession,a:HistoryAccount,limit:Int):Map<String,Long> = material(s,a) { k -> listCallMarks(s,k,limit) }
    @Synchronized internal fun namespaceCallMarks(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,limit:Int):Map<String,Long> =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { listCallMarks(s,it,limit) } }
    private fun listCallMarks(s:HistorySession,k:SlotSecrets,limit:Int):Map<String,Long> = db.tx {
        demand(limit in 1..2000,VaultError.INVALID)
        val out=LinkedHashMap<String,Long>()
        db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? LIMIT ?",
            arrayOf(callsAll(k),limit.toString())).use { c ->
            while(c.moveToNext()) {
                val id=c.getString(0);val packed=db.recordBox(id,c.getInt(1))
                val row=try {
                    val padded=crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT)
                    val raw=try { crypto.unpad(padded,VaultFormat.MAX_RECORD) } finally { padded.fill(0) }
                    try { decode(s,k,raw) } finally { raw.fill(0) }
                } finally { packed.fill(0) }
                try {
                    demand(row.kind==10 && row.chat==ChatMark.CALLS.domain,VaultError.CORRUPT)
                    out[row.logical]=markValue(row,ChatMark.CALLS,row.logical)
                } finally { row.wipe() }
            }
        }
        java.util.Collections.unmodifiableMap(out)
    }
    fun chatSeen(s:HistorySession,a:HistoryAccount,peers:List<String>)=chatMarks(s,a,ChatMark.SEEN,peers)
    fun setChatSeen(s:HistorySession,a:HistoryAccount,peer:String,upTo:Long)=setChatMark(s,a,ChatMark.SEEN,peer,upTo)
    private fun markPeer(peer:String) {
        try { com.skammessenger.ratchet.DmProtocolPolicy.requirePeer(peer) } catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
    }
    private fun savedMark(s:HistorySession,k:SlotSecrets,mark:ChatMark,peer:String):Long? {
        val saved=read(s,k,token(k,mark.domain,peer)) ?: return null
        try { return markValue(saved.second,mark,peer) } finally { saved.second.wipe() }
    }
    private fun markValue(r:Row,mark:ChatMark,peer:String):Long {
        demand(r.kind==10 && r.chat==mark.domain && r.logical==peer && r.revision==0L && r.sequence==0L && r.timestamp==0L &&
            r.envelope.isEmpty() && r.body.size==8)
        val value=java.nio.ByteBuffer.wrap(r.body).long
        demand(value in mark.range());return value
    }
    @Synchronized fun backgroundLockDelay(s:HistorySession,a:HistoryAccount):HistoryAutoLock =
        material(s,a) { k -> savedAutoLock(s,k) ?: HistoryAutoLock.IMMEDIATE }
    /** The account's
     * password-sealed key copy - the SKAM-BACKUP-1 fields as JSON, made where the password was typed (registration,
     * restore) and kept in the account's own slot like its settings. Written once at its first start; a later copy replaces
     * it. Nothing here can open it: the password is checked by CryptoPlugin.sealedOpens against this account's key. */
    @Synchronized internal fun storeAccountBackup(s:HistorySession,a:HistoryAccount,sealed:ByteArray) {
        demand(sealed.isNotEmpty() && sealed.size<=MAX_BACKUP_COPY,VaultError.INVALID)
        material(s,a) { k -> db.tx {
            check(s,a)
            val lookup=token(k,ACCOUNT_SETTINGS,BACKUP_COPY)
            val row=Row(10,ACCOUNT_SETTINGS,BACKUP_COPY,0,0,0,sealed.copyOf(),byteArrayOf())
            try {
                val existing=read(s,k,lookup)
                if(existing==null) write(s,k,row,listOf(lookup))
                else try { db.replace(existing.first,box(s,k,existing.first,row)) } finally { existing.second.wipe() }
            } finally { row.wipe() }
            check(s,a)
        } }
    }
    /** This phone asked the server to delete the account, after the person confirmed it
     * on the native delete screen and before the request left. Only with this mark is an account the server later refuses as
     * deleted erased by itself: a server's word alone never erases anything. Kept in the account's own slot. */
    @Synchronized internal fun markDeletionRequested(s:HistorySession,a:HistoryAccount) {
        material(s,a) { k -> db.tx {
            check(s,a)
            val lookup=token(k,ACCOUNT_SETTINGS,DELETION_REQUESTED)
            val row=Row(10,ACCOUNT_SETTINGS,DELETION_REQUESTED,0,0,0,byteArrayOf(1),byteArrayOf())
            if(read(s,k,lookup)?.also {it.second.wipe()}==null)write(s,k,row,listOf(lookup))
            check(s,a)
        } }
    }
    /** Review 2026-10-15 (F2): the server refused the deletion this phone asked for - the mark goes, so a later «deleted»
     * from the server alone (another device, a lying server) never erases this account here. */
    @Synchronized internal fun clearDeletionRequested(s:HistorySession,a:HistoryAccount) {
        material(s,a) { k -> db.tx {
            check(s,a)
            read(s,k,token(k,ACCOUNT_SETTINGS,DELETION_REQUESTED))?.let { (id,row) -> row.wipe();db.remove(id) }
            check(s,a)
        } }
    }
    /** Whether [markDeletionRequested] was written for this account. */
    @Synchronized internal fun deletionRequested(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        check(s,a)
        val saved=read(s,k,token(k,ACCOUNT_SETTINGS,DELETION_REQUESTED)) ?: return@material false
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat==ACCOUNT_SETTINGS && r.logical==DELETION_REQUESTED && r.body.contentEquals(byteArrayOf(1)),VaultError.CORRUPT)
            true
        } finally { saved.second.wipe() }
    }
    /** Review P2-1 of 6ecdacb6: a key password guess is a vault attempt like a code - counted durably before its KDF (one
     * vault-wide counter that survives restarts; BACKOFF while paused), reset only by a right password. The KDF itself runs
     * outside the store monitor, between these two calls. */
    @Synchronized internal fun beginKeyPasswordAttempt(s:HistorySession,a:HistoryAccount) { check(s,a);attempts().begin() }
    @Synchronized internal fun keyPasswordSucceeded(s:HistorySession,a:HistoryAccount) { check(s,a);attempts().succeeded() }
    /** The copy [storeAccountBackup] kept, or null (an account made before 2026-10-12's custody, or none was typed). */
    @Synchronized internal fun accountBackup(s:HistorySession,a:HistoryAccount):ByteArray? = material(s,a) { k ->
        check(s,a)
        val saved=read(s,k,token(k,ACCOUNT_SETTINGS,BACKUP_COPY)) ?: return@material null
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat==ACCOUNT_SETTINGS && r.logical==BACKUP_COPY && r.revision==0L && r.sequence==0L &&
                r.timestamp==0L && r.envelope.isEmpty() && r.body.isNotEmpty() && r.body.size<=MAX_BACKUP_COPY)
            r.body.copyOf()
        } finally { saved.second.wipe() }
    }
    private fun savedAutoLock(s:HistorySession,k:SlotSecrets):HistoryAutoLock? {
        val saved=read(s,k,token(k,ACCOUNT_SETTINGS,AUTO_LOCK)) ?: return null
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat==ACCOUNT_SETTINGS && r.logical==AUTO_LOCK && r.revision==0L && r.sequence==0L &&
                r.timestamp==0L && r.envelope.isEmpty() && r.body.size==2)
            val seconds=((r.body[0].toInt() and 0xff) shl 8) or (r.body[1].toInt() and 0xff)
            return HistoryAutoLock.entries.firstOrNull { it.milliseconds==seconds*1000L } ?: throw VaultException(VaultError.CORRUPT)
        } finally { saved.second.wipe() }
    }
    /** Captured authorization, not erasure or a close/return receipt. All mutable
     * selected header/generation bytes are copied while the exact admission is OPEN.
     * No keys/plaintext/SDK documents are exported or retained by this ticket. */
    /** [preSession]: The erase of a phone removed from its account, whose open never
     * got a session: its commit accepts exactly the ports such an open never makes (the release's own absent set). */
    @Synchronized internal fun captureOwnedErasure(slot:NativeAccountSlot,loan:EntryBorrow,preSession:Boolean=false):OwnedErasure =
        OwnedErasure.capture(this,slot,loan,preSession)
    /** Exact old runtime MUST return before intent. SDK stop/capture-back belongs
     * to the ORIGINAL StoreLease ordering while Session is OPEN, followed by its
     * independent closes/seal/full-scope observation. No missing-domain exemptions.
     * The original source handle stays held until this synchronous commit returns. */
    internal class OwnedErasure private constructor(private val store:NativeHistoryStore,
        private val loan:EntryBorrow,private val session:HistorySession,private val target:SlotPosition,
        private val fingerprint:String?,private val opener:String?,private val notifications:Pair<Int,String>,
        private val preSession:Boolean=false,private val rest:Boolean=false):Closeable {
        companion object {
            internal fun capture(store:NativeHistoryStore,slot:NativeAccountSlot,loan:EntryBorrow,preSession:Boolean=false):OwnedErasure {
                check(Thread.holdsLock(store)) {"Exact selected Store monitor required"}
                demand(slot.history===store && slot.capturedBy(loan.capture,loan.drain),VaultError.WRONG_SCOPE)
                loan.requireOwnedEraseCapture(slot);slot.requireWalletOwner();store.check(slot.session,slot.account)
                val session=slot.session
                demand(session.epoch<Long.MAX_VALUE,VaultError.UNAVAILABLE)
                val fingerprint=store.material(session,slot.account) {k->store.biometricMarker(session,k)?.second}
                // Review 2026-10-27: the rest goes only with a visible account's own deletion - never with a hidden one's,
                // never with a removed phone's local erase (preSession: the account itself was not deleted). 
                // whatever cards are left (an earlier card kept it from going, and a hidden account outlived the deletion).
                val hidden=store.material(session,slot.account) {k->store.hiddenMark(session,k)}
                val rest=!hidden && !preSession
                val source=session.opened.slot
                val opener=if(store.deviceOpens(source.index))store.deviceAlias() else null
                val target=source.copy(generation=source.generation.copyOf(),aliases=source.aliases.toList(),
                    header=source.header.copyOf(),allocation=source.allocation.copyOf(),replacement=source.replacement.copyOf())
                val exact=OwnedErasure(store,loan,session,target,fingerprint,opener,target.index to session.generation,preSession,rest)
                try {loan.requireOwnedEraseCapture(slot);slot.requireWalletOwner();store.check(session,slot.account);return exact}
                catch(original:Throwable) {exact.close();throw original}
            }
        }
        private val consumed=AtomicBoolean(false)
        /** Identity only: a different Lease cannot adopt this captured target. */
        internal fun belongsTo(exact:EntryBorrow):Boolean=loan===exact
        /** [absent]: the ports the release found legitimately never made - only a pre-session ticket may name any (review
         * 2026-10-15: without them a removed phone's erase was refused every time, no WRITER/RECEIVER exists before a session). */
        internal fun commitAfterScopeReturns(absent:Set<NativeAccountEntryScopeDrain.Kind> = emptySet()) {
            demand(!consumed.get(),VaultError.LOCKED)
            demand(absent.isEmpty() || preSession,VaultError.INVALID)
            val actual=loan.awaitScopeReturns(0,absent) // Exact issuer, outside ALL actors/Store/SDK/source monitors.
            demand(actual.state==NativeAccountEntryScopeDrain.State.COMPLETE && actual.successful &&
                actual.allReturned && actual.failures.isEmpty(),VaultError.UNAVAILABLE)
            loan.requireOwnedEraseSourceAfterReturns()
            demand(consumed.compareAndSet(false,true),VaultError.LOCKED)
            try {store.commitOwnedErasure(loan,session,target,fingerprint,opener,notifications,rest)}
            finally {wipeTarget()}
        }
        override fun close() {if(consumed.compareAndSet(false,true))wipeTarget()}
        private fun wipeTarget() {
            target.generation.fill(0);target.header.fill(0);target.allocation.fill(0);target.replacement.fill(0)
        }
    }
    /** No current-account lookup, closed Slot reuse, SDK reset or shared-row wipe.
     * Original authorization is retained by the ticket; closing the Session must
     * have made EXACTLY its one epoch transition, with no replacement admission.
     * Durable target generation/header/aliases are rechecked by original stageErase.
     * A post-intent fault preserves the original resumable erase, never a new retry grant. */
    @Synchronized private fun commitOwnedErasure(loan:EntryBorrow,session:HistorySession,target:SlotPosition,
        fingerprint:String?,opener:String?,notifications:Pair<Int,String>,rest:Boolean=false) {
        fun current() {
            loan.requireOwnedEraseSourceAfterReturns();available()
            demand(session.owner===this && session.closed && active==null &&
                session.epoch<Long.MAX_VALUE && epoch.get()==session.epoch+1,VaultError.LOCKED)
            demand(slots.keys.deviceUnlocked(),VaultError.LOCKED)
        }
        current()
        db.tx {
            current();slots.pool.prepare(false)
            fault("native-owned-erase-before-intent")
            current();slots.stageErase(target)
            // The rest's erase is part of the same durable intent: a crash or a refusal later resumes it (finishTheRest).
            // Review 2026-10-27: it names the positions of now (index and generation) - an account made after a cut-off
            // erase is never taken by its resumption.
            if(rest) {
                val others=slots.positions().filter { it.index!=target.index && it.state==VaultSlots.READY }
                val record=VaultFormat.pack { int(others.size);others.forEach { int(it.index);bytes(it.generation) } }
                try { db.meta(ERASE_REST,record) } finally { record.fill(0) }
            }
            // Do not re-query READY after original durable intent has become ERASING.
            current()
        }
        try { NativeAccountEntryCloseCapture.closeAll(listOf(
            {fault("native-owned-erase-intent-committed");slots.finishErase(target.index)},
            {if(fingerprint!=null && biometric()?.alias==fingerprint)dropBiometric(fingerprint)},
            {if(opener!=null)dropDevice(opener)},
            {forgetNotificationsOf(notifications.first,notifications.second)},
            {dropTempMedia()})) }
        // After closeAll, whatever it threw: a failure here never makes the visible account's own erase look failed, and a
        // cut-off one resumes at the store's next open (NativeHistoryStore.open).
        finally { if(rest)runCatching { finishTheRest() } }
    }
    private val ERASE_REST="erase-rest"
    /** The rest's erase recorded with a visible account's deletion: every other READY position, then the pool as a new
     * phone's (no duress code, no failure wipe), then the record goes. Resumed at the store's next start when cut off. */
    @Synchronized internal fun finishTheRest() {
        val raw=db.meta(ERASE_REST) ?: return
        val named=try { val d=VaultFormat.Decoder(raw);val n=d.int();demand(n in 0..VaultFormat.SLOTS,VaultError.CORRUPT)
            List(n) { d.int() to d.bytes(64) }.also { d.end() } } catch(_:Exception) { emptyList() } finally { raw.fill(0) }
        // Only the named positions still holding the same account (READY, the same generation).
        eraseTheRest(slots.positions().filter { p -> p.state==VaultSlots.READY && named.any { it.first==p.index && VaultFormat.equal(it.second,p.generation) } })
        db.tx {
            if(slots.positions().none { it.state==VaultSlots.READY })slots.pool.resetEmpty()
            db.sql.delete("meta","name=?",arrayOf(ERASE_REST))
        }
    }
    /** A visible
     * account's own erase takes every other account of this phone with it (at most the hidden one), with
     * their wallets - every position still READY, so no pool key is needed and nothing tells whether one was there. The phone
     * is a new one after it: the failure wipe and the phone-wide traces of its codes go too. A hidden account's own erase
     * leaves the visible one. The hidden account's server copy goes too when this phone keeps the pool key (the failure wipe
     * set up at «Скрыть аккаунт»): its deletion request, read from its pool cell first, is sent as the 5th wrong code sends it. */
    private fun eraseTheRest(rest:List<SlotPosition>) {
        val deletions=runCatching { failureWipeRecord()?.let { record ->
            db.tx { slots.pool.configured(record.descriptor) }
            val secret=slots.keys.unwrap(record.alias,record.wrapped,failureAad(record.alias,record.descriptor))
            try { rest.filter { slots.pool.erasesOnDuress(it,record.descriptor,secret) }.mapNotNull { slots.pool.redemption(it,record.descriptor,secret) } }
            finally { secret.fill(0) }
        } }.getOrNull() ?: emptyList()
        try {
            for(other in rest) { val generation=VaultFormat.hex(other.generation);slots.erase(other);forgetNotificationsOf(other.index,generation) }
            if(rest.isNotEmpty())dropTempMedia()
            // Review 2026-10-27: the cards go only once every named account has gone (a cut-off erase keeps them).
            runCatching { NativeSignedOut.clear(context) } // No account is left: no card on the start page.
        } finally {
            runCatching { KillTokenRedemption.send(deletions) }
            runCatching { dropFailureWipe() }
            runCatching { NativeCodePad.forgetLengths(context) }
            runCatching { NativePhraseReminder.clear(context) }
        }
    }
    /** Point 34 (audit 2026-10-20): the files shared from the app (cacheDir/shared-media, plain, kept up to an hour) and the
     * camera's avatar shots (cacheDir/avatar-*.jpg) may be the erased account's: an erase takes them too. A lock does not -
     * another app may still be reading a shared file. Best effort. */
    private fun dropTempMedia() {
        runCatching { java.io.File(context.cacheDir,"shared-media").listFiles()?.forEach { if(it.isFile)it.delete() } }
        runCatching { context.cacheDir.listFiles()?.forEach { if(it.isFile && it.name.startsWith("avatar-") && it.name.endsWith(".jpg"))it.delete() } }
    }

    /** Point 39 (2026-10-12): after an erase, the phone's notification names and the "open SKAM" notice of that account go
     * too, if it was the account holding the phone's notifications (another account's choice is never touched). */
    private fun forgetNotificationsOf(index:Int,generation:String) {
        // An erased account's background opener goes with it (any erase, duress, failure wipe, the rest).
        runCatching { dropBackgroundOpener() }
        if(!NativePushSlot.holds(context,index,generation))return
        NativePushSlot.release(context);com.skammessenger.NativePushNames.forget(context)
        try {com.skammessenger.NativePushWake.cancel(context)} catch(_:Throwable) {} // The notice is display only.
    }
    /** Point 39: this phone was removed from the account by another of its devices (the enrolment
     * record says revoked). The server dropped its notification route on that epoch change; the names and the route kept
     * outside the vault for the closed app's notifications go too, if this account held them (another account's are never
     * touched). The account itself stays: the person decides what happens to it. */
    internal fun forgetNotificationsOfRevoked(session:HistorySession)=forgetNotificationsOf(session.opened.slot.index,session.generation)
    @Synchronized fun protect(session:HistorySession,account:HistoryAccount):ProtectedHistorySlot {
        check(session,account)
        return ProtectedHistorySlot(this,session.opened.slot.index,session.opened.slot.generation.copyOf(),account)
    }
    @Synchronized fun eraseSlot(session:HistorySession,account:HistoryAccount,survivor:ProtectedHistorySlot) {
        check(session,account)
        demand(survivor.owner===this,VaultError.PROTECTED)
        val safe=slots.position(survivor.position)
        demand(safe.state==VaultSlots.READY && VaultFormat.equal(safe.generation,survivor.generation),VaultError.PROTECTED)
        demand(session.opened.slot.index!=survivor.position && account!=survivor.account,VaultError.PROTECTED)
        val target=session.opened.slot
        val fingerprint=material(session,account) { k -> biometricMarker(session,k)?.second }
        // The erased account's own wallet fingerprint key leaves the Keystore with it (2026-10-18).
        val walletFinger=material(session,account) { k -> walletFingerRow(session,k)?.let { it.third.fill(0);it.second } }
        val opener=if(deviceOpens(target.index))deviceAlias() else null // No code by default.
        val notifications=target.index to session.generation
        lock();revokePermit()
        slots.erase(target)
        forgetNotificationsOf(notifications.first,notifications.second)
        // The erased slot's own fingerprint choice goes with it (never another account's newer one).
        if(fingerprint!=null && biometric()?.alias==fingerprint)dropBiometric(fingerprint)
        if(opener!=null)dropDevice(opener) // Its opening without a code too.
        walletFinger?.let { com.skammessenger.wallet.WalletFingerKey.delete(it) }
        // No shared-row deletion: closed survivor ownership cannot be inferred without their keys.
    }
    private fun revokePermit() { permit?.let { it.publicKey.fill(0);it.descriptor.fill(0);it.mac.fill(0) };permit=null }
    private fun rowAad(id:String)=VaultFormat.context("row",slots.install,VaultFormat.utf8(id))
    private fun token(k:SlotSecrets,purpose:String,vararg fields:String)=IntakeClock.spot("token") {
        // The open session's tokens made before come from its memo (each field length-prefixed: no two lists share a key).
        val memo=k.tokens
        val key=if(memo==null)null else StringBuilder(purpose.length+8+fields.sumOf { it.length+6 }).also { b ->
            b.append(purpose.length).append(':').append(purpose);for(f in fields)b.append('|').append(f.length).append(':').append(f) }.toString()
        key?.let { memo!!.get(it) } ?: VaultFormat.hex(VaultFormat.hmac(k.index,
            VaultFormat.context("index:$purpose",*fields.map(VaultFormat::utf8).toTypedArray()))).also { t -> if(key!=null)memo!!.put(key,t) }
    }
    private data class Row(val kind:Int,val chat:String,val logical:String,val revision:Long,val sequence:Long,
        val timestamp:Long,val body:ByteArray,val envelope:ByteArray) {
        fun wipe() { body.fill(0);envelope.fill(0) }
    }
    /** A record's plaintext as VaultFormat.pack laid it out (bytes = length and bytes, text = its UTF-8 so, int, long big-endian):
     * the binding, server, account, kind, chat, logical id, revision, sequence, time, body and envelope - written straight into
     * the padded buffer. [decode] reads it back. */
    private fun encodeInto(s:HistorySession,k:SlotSecrets,r:Row,use:(length:Int,write:(java.nio.ByteBuffer)->Unit)->ByteArray):ByteArray {
        val binding=slots.binding(s.opened.slot,"record")
        val texts=ArrayList<ByteArray>(4)
        try {
            val server=VaultFormat.utf8(k.account.server).also(texts::add);val account=VaultFormat.utf8(k.account.account).also(texts::add)
            val chat=VaultFormat.utf8(r.chat).also(texts::add);val logical=VaultFormat.utf8(r.logical).also(texts::add)
            val length=4+binding.size+4+server.size+4+account.size+4+4+chat.size+4+logical.size+8+8+8+4+r.body.size+4+r.envelope.size
            return use(length) { b ->
                b.putInt(binding.size).put(binding).putInt(server.size).put(server).putInt(account.size).put(account)
                b.putInt(r.kind).putInt(chat.size).put(chat).putInt(logical.size).put(logical)
                b.putLong(r.revision).putLong(r.sequence).putLong(r.timestamp)
                b.putInt(r.body.size).put(r.body).putInt(r.envelope.size).put(r.envelope)
            }
        } finally { texts.forEach { it.fill(0) } }
    }
    private fun decode(s:HistorySession,k:SlotSecrets,raw:ByteArray):Row {
        val d=VaultFormat.Decoder(raw)
        demand(VaultFormat.equal(d.bytes(1024),slots.binding(s.opened.slot,"record")))
        demand(d.text(256)==k.account.server && d.text(43)==k.account.account,VaultError.WRONG_SCOPE)
        val kind=d.int();val chat=d.text(256);val logical=d.text(128);val revision=d.long();val sequence=d.long();val timestamp=d.long()
        demand((kind in 1..14) && revision>=0 && sequence>=0 && timestamp>=0)
        demand(raw.size<=VaultFormat.recordMaximum(kind)-44)
        val body=d.bytes(if(kind==11 || kind==12) VaultFormat.MAX_DM_RECORD-2048 else VaultFormat.MAX_ENVELOPE);var envelope:ByteArray?=null
        try {
            envelope=d.bytes(if(kind==8) VaultFormat.MAX_RETAINED_INBOX_BOX else VaultFormat.MAX_ENVELOPE);d.end()
            return Row(kind,chat,logical,revision,sequence,timestamp,body,envelope)
        } catch(e:Throwable) { body.fill(0);envelope?.fill(0);throw e }
    }
    private fun box(s:HistorySession,k:SlotSecrets,id:String,r:Row):ByteArray=encodeInto(s,k,r) { length,write ->
        val padded=crypto.paddedScratch(length,VaultFormat.recordBoxBytes(r.kind,length)-40,write)
        try { crypto.encryptScratch(padded,rowAad(id),k.history) } finally { SealScratch.wipe(padded) }
    }
    private fun read(s:HistorySession,k:SlotSecrets,lookup:String):Pair<String,Row>? {
        // Outside a transaction one is opened, so a large box is read from the same snapshot as its id and size (review
        // 2026-11-23: recordBox refuses to run outside one).
        if(!db.sql.inTransaction())return db.tx { read(s,k,lookup) }
        val cache=db.scratch(RowCache::class.java) { RowCache() }
        val t0=System.nanoTime()
        // Inside a transaction: a record read before (or written by this store) comes from memory with no query at all - every
        // record write of the transaction reaches the cache first (VaultDatabase.tell: a replaced or removed record, a new
        // lookup, a savepoint rolled back), so what it keeps is what is on disk.
        cache?.hit(lookup)?.let { IntakeClock.spot("hit",t0);return it }
        // Anything else in one read (the box with its id, up to PROBE_NONCE_MAX), a larger box in its pieces.
        val fetched=IntakeClock.spot("probe") { db.tokenFetch(lookup) } ?: return null
        val box=fetched.box ?: IntakeClock.spot("box") { db.recordBox(fetched.id,fetched.size) }
        val row=try {
            val padded=crypto.decrypt(box,rowAad(fetched.id),k.history) ?: throw VaultException(VaultError.CORRUPT)
            val raw=try { crypto.unpad(padded,VaultFormat.MAX_DM_RECORD) } finally { padded.fill(0) }
            try { decode(s,k,raw) } finally { raw.fill(0) }
        } finally { box.fill(0) }
        if(cache!=null) { cache.keep(lookup,fetched.id,row);IntakeClock.spot("miss",t0) }
        return fetched.id to row
    }
    /** A receive read the same records again and again -
     * the Olm account (up to 4 MiB) twice per session step, the source, the ack journal, the sender's pinned identity - each a
     * full read and decrypt, so a message took ~100 ms on the S23. This keeps what one transaction read or wrote, keyed by lookup
     * token. Since 2026-11-23 a kept record is used with no query: every record write goes through VaultDatabase (insert,
     * replace, remove, link), which tells this cache first, and a rolled-back savepoint or a failed write wipes it - a raw SQL
     * write to records or lookups anywhere else would break that. Copies in and out (callers wipe what they get); wiped when
     * the outermost transaction ends. Bounded: past [LIMIT] bytes nothing more is kept. */
    /** The routing fields of a stored chat body that parsed (checkTextHistory), by its digest and row fields; 512 kept. */
    private data class StoredFields(val server:String,val from:String,val to:String,val logicalId:String,val revision:Long,val createdAt:Long)
    private val storedFields=object:LinkedHashMap<String,StoredFields>(64,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,StoredFields>?)=size>512
    }
    private class RowCache:VaultDatabase.TxScratch {
        private class Entry(val id:String,val row:Row)
        private val rows=HashMap<String,Entry>()
        /** The token each kept record is kept under (one each), for a write that names the record by its id. */
        private val tokenOf=HashMap<String,String>()
        private var bytes=0L
        private fun Row.deepCopy()=Row(kind,chat,logical,revision,sequence,timestamp,body.copyOf(),envelope.copyOf())
        fun hit(token:String):Pair<String,Row>? { val e=rows[token] ?: return null;return e.id to e.row.deepCopy() }
        fun keep(token:String,id:String,row:Row) {
            drop(token);tokenOf[id]?.let { drop(it) }
            if(row.body.size+row.envelope.size>VaultDatabase.PROBE_NONCE_MAX)return // a large record is read again each time
            val size=row.body.size.toLong()+row.envelope.size
            if(bytes+size>LIMIT)return
            rows[token]=Entry(id,row.deepCopy());tokenOf[id]=token;bytes+=size
        }
        fun drop(token:String) { rows.remove(token)?.let { tokenOf.remove(it.id);bytes-=it.row.body.size+it.row.envelope.size;it.row.wipe() } }
        override fun recordChanged(id:String) { tokenOf[id]?.let { drop(it) } }
        override fun tokensAdded(tokens:Collection<String>) { tokens.forEach { drop(it) } }
        override fun wipe() { rows.values.forEach { it.row.wipe() };rows.clear();tokenOf.clear();bytes=0 }
        companion object { const val LIMIT=48L*1024*1024 }
    }
    /** [r] boxed under its existing [id] and kept for the rest of the transaction under [token] (see [RowCache]). */
    private fun replaceRow(s:HistorySession,k:SlotSecrets,token:String,id:String,r:Row) {
        val box=IntakeClock.spot("seal") { box(s,k,id,r) }
        try { IntakeClock.spot("replace") { db.replace(id,box) };db.scratch(RowCache::class.java) { RowCache() }?.keep(token,id,r) } finally { box.fill(0) }
    }
    private fun book(s:HistorySession,k:SlotSecrets,chat:String):Pair<String,Row>? {
        val existing=read(s,k,token(k,"book",chat)) ?: return null
        demand(existing.second.kind==3 && existing.second.chat==chat && existing.second.logical.isEmpty());return existing
    }
    private fun write(s:HistorySession,k:SlotSecrets,r:Row,tokens:List<String>,shared:Boolean=false):String {
        val id=crypto.randomId();val box=IntakeClock.spot("seal") { box(s,k,id,r) }
        try {
            IntakeClock.spot("insert") { db.insert(id,box,tokens,shared) }
            // The unique lookup (the first token; the others name a collection) is kept for this transaction's later reads.
            if(tokens.isNotEmpty() && !shared)db.scratch(RowCache::class.java) { RowCache() }?.keep(tokens[0],id,r)
        } finally { box.fill(0) }
        return id
    }
    private fun message(r:Row)=HistoryMessage(r.chat,r.logical,r.revision,r.timestamp,r.body.copyOf(),r.envelope.copyOf())
    private fun append(s:HistorySession,k:SlotSecrets,m:HistoryMessage,outgoing:Boolean,checkPreparation:Boolean=true):LocalCommit {
        if(checkPreparation)demand(freshStart(s,k)==null,VaultError.UNAVAILABLE)
        val identity=token(k,"message",m.chat,m.logicalId,m.revision.toString())
        val existing=read(s,k,identity)
        if(existing!=null) try {
            val r=existing.second
            demand(r.kind==(if(outgoing)2 else 1) && r.chat==m.chat && r.logical==m.logicalId && r.revision==m.revision &&
                r.timestamp==m.timestamp && VaultFormat.equal(r.body,m.body) && VaultFormat.equal(r.envelope,m.envelope),VaultError.CONFLICT)
            return LocalCommit(existing.first,true)
        } finally { existing.second.wipe() }
        val oldBook=book(s,k,m.chat);val sequence=oldBook?.second?.sequence ?: 0L
        demand(sequence<Long.MAX_VALUE,VaultError.FULL)
        val row=Row(if(outgoing)2 else 1,m.chat,m.logicalId,m.revision,sequence,m.timestamp,m.body,m.envelope)
        val id=write(s,k,row,listOf(identity,token(k,"sequence",m.chat,sequence.toString())))
        // An authenticated local commit record, explicitly NOT a protocol-2 network ACK.
        val digest=VaultFormat.digest(m.envelope)
        try { write(s,k,Row(4,m.chat,m.logicalId,m.revision,sequence,m.timestamp,digest,byteArrayOf()),
            listOf(token(k,"receipt",m.chat,m.logicalId,m.revision.toString()))) } finally { digest.fill(0) }
        if(outgoing) write(s,k,Row(5,m.chat,m.logicalId,m.revision,sequence,m.timestamp,byteArrayOf(),m.envelope),
            listOf(token(k,"outbox",m.chat,m.logicalId,m.revision.toString())))
        val next=Row(3,m.chat,"",0,sequence+1,0,byteArrayOf(),byteArrayOf())
        if(oldBook==null) write(s,k,next,listOf(token(k,"book",m.chat)))
        else { db.replace(oldBook.first,box(s,k,oldBook.first,next));oldBook.second.wipe() }
        return LocalCommit(id,false)
    }
    /** Canonical logical DM history, independent of per-device transport envelopes. Native-only;
     * the crypto coordinator owns authentication and per-envelope receipts in the SAME outer tx.
     * This primitive does not create legacy receipt/outbox rows or make a deletion claim.
     */
    private fun recordChatText(s:HistorySession,k:SlotSecrets,value:DmChatText,checkPreparation:Boolean):LocalCommit =
        recordChatMessage(s,k,DmChatMessage(value.server,value.from,value.to,value.logicalId,value.revision,value.createdAt,
            DmChatBody.Text(value.text),1),checkPreparation)
    /** Inner format 1 or 2. Rows are keyed by (chat, author, logicalId, revision) as before. Only a new message (a text
     * or media message at revision 0) moves the chat list; an edit, a tombstone or a reaction never reorders or counts. */
    private fun recordChatMessage(s:HistorySession,k:SlotSecrets,value:DmChatMessage,checkPreparation:Boolean,received:Boolean=false):LocalCommit {
        val body=DmChatContent.messageBytes(value)
        val commit=try { recordChatRow(s,k,DmChatContent.header(value),body,listed(value),checkPreparation,received) }
        finally { body.fill(0) }
        if(value.revision==0L && value.body is DmChatBody.Call)
            callMark(s,k,if(value.from==s.account.account)value.to else value.from,value.createdAt)
        return commit
    }
    /** The chat's newest call time ([ChatMark.CALLS]) moved up to [at], in the running transaction - the call's own. A mark
     * that cannot be read is written anew: never a reason for the call itself not to be kept. */
    private fun callMark(s:HistorySession,k:SlotSecrets,peer:String,at:Long) {
        val mark=ChatMark.CALLS
        if(runCatching { markPeer(peer) }.isFailure || at !in mark.range())return
        val lookup=token(k,mark.domain,peer)
        val row=Row(10,mark.domain,peer,0,0,0,java.nio.ByteBuffer.allocate(8).putLong(at).array(),byteArrayOf())
        val existing=read(s,k,lookup)
        if(existing==null) { write(s,k,row,listOf(lookup,callsAll(k)),shared=true);return }
        try {
            if((runCatching { markValue(existing.second,mark,peer) }.getOrNull() ?: -1L)<at)db.replace(existing.first,box(s,k,existing.first,row))
            db.link(callsAll(k),existing.first)
        } finally { existing.second.wipe() }
    }
    private fun listed(value:DmChatMessage)=value.revision==0L &&
        (value.body is DmChatBody.Text || value.body is DmChatBody.Media || value.body is DmChatBody.Call || value.body is DmChatBody.Gift)
    /** Verified content this version cannot read, exactly as received: a later format under its own header, or a
     * foreign unreadable wrapper under the envelope's identity. Never readable text; a body that parses belongs to
     * [recordChatMessage]. */
    private fun recordChatOpaque(s:HistorySession,k:SlotSecrets,header:DmChatHeader,body:ByteArray,listed:Boolean,checkPreparation:Boolean,
                                 received:Boolean=false):LocalCommit {
        demand(runCatching { DmChatContent.parseMessage(body) }.isFailure,VaultError.INVALID)
        if(DmChatContent.isUnreadable(body)) demand(header.from!=s.account.account && header.revision==0L && listed,VaultError.INVALID)
        else if(DmChatContent.isInvitation(body)) {
            // An invitation card: a group-invite control from this header's author to this account, on this server.
            demand(header.from!=s.account.account && header.revision==0L && listed,VaultError.INVALID)
            val control=DmChatContent.invitationControl(body)!!
            try {
                val invite=try { GroupRosterV2Wire.parseInviteControl(control) } catch(_:DeviceIdentityException) { throw VaultException(VaultError.INVALID) }
                demand(invite.server==header.server && invite.from.account==header.from && invite.toAccount==s.account.account,VaultError.INVALID)
            } finally { control.fill(0) }
        }
        else demand(DmChatContent.peek(body)==header && listed==(header.revision==0L),VaultError.INVALID)
        return recordChatRow(s,k,header,body,listed,checkPreparation,received)
    }
    /** Where a variant lives: another body under the same (chat, author, logicalId, revision), keyed by its digest and
     * time. The time matters for an unreadable wrapper, whose header time is the local receipt time and not part of its
     * body: the same plaintext from two more devices under one envelope id must not collide (it once blocked
     * receiving for good). A readable body carries its time already. */
    private fun variantIdentity(k:SlotSecrets,chat:String,from:String,logicalId:String,revision:Long,digest:String,timestamp:Long) =
        token(k,"dm-chat-variant-v1",chat,from,logicalId,revision.toString(),digest,timestamp.toString())
    /** received: authenticated network content. Another body under an existing identity is then appended as a variant
     * (never listed or counted) instead of a conflict: two of the author's devices revising at once, or a reused
     * logicalId, must not stop receiving for good; the chat folds variants the same way on every device. Locally
     * prepared content keeps the conflict (an exact retry is the only repeat). */
    private fun recordChatRow(s:HistorySession,k:SlotSecrets,value:DmChatHeader,body:ByteArray,listed:Boolean,checkPreparation:Boolean,
                              received:Boolean=false):LocalCommit {
        if(checkPreparation)demand(freshStart(s,k)==null,VaultError.UNAVAILABLE)
        demand(value.server==s.account.server,VaultError.WRONG_SCOPE)
        val outgoing=value.from==s.account.account
        demand(outgoing || value.to==s.account.account,VaultError.WRONG_SCOPE)
        run {
            val chat="dm:${if(outgoing)value.to else value.from}"
            val logical="${value.from}:${value.logicalId}"
            var identity=token(k,"dm-chat-message-v1",chat,value.from,value.logicalId,value.revision.toString())
            var variant=false
            fun same(row:Row)=row.timestamp==value.createdAt && VaultFormat.equal(row.body,body)
            fun owned(row:Row)=row.kind==(if(outgoing)2 else 1) && row.chat==chat && row.logical==logical &&
                row.revision==value.revision && row.envelope.isEmpty()
            val existing=read(s,k,identity)
            if(existing!=null)try {
                val row=existing.second
                demand(owned(row) && (same(row) || received),VaultError.CONFLICT)
                if(same(row)) {
                    if(listed)updateChatDirectory(s,k,chat,logical,value.createdAt,true)
                    return LocalCommit(existing.first,true)
                }
                identity=variantIdentity(k,chat,value.from,value.logicalId,value.revision,DeviceIdentity.sha256Hex(body),value.createdAt);variant=true
                read(s,k,identity)?.let { kept ->
                    try { demand(owned(kept.second) && same(kept.second),VaultError.CONFLICT);return LocalCommit(kept.first,true) }
                    finally { kept.second.wipe() }
                }
            } finally { existing.second.wipe() }
            val previous=book(s,k,chat)
            try {
                val sequence=previous?.second?.sequence ?: 0L
                demand(sequence<Long.MAX_VALUE,VaultError.FULL)
                val row=Row(if(outgoing)2 else 1,chat,logical,value.revision,sequence,value.createdAt,body,byteArrayOf())
                val id=write(s,k,row,listOf(identity,token(k,"sequence",chat,sequence.toString())))
                val next=Row(3,chat,"",0,sequence+1,0,byteArrayOf(),byteArrayOf())
                if(previous==null)write(s,k,next,listOf(token(k,"book",chat)))
                else db.replace(previous.first,box(s,k,previous.first,next))
                if(listed && !variant)updateChatDirectory(s,k,chat,logical,value.createdAt,false)
                return LocalCommit(id,false,variant)
            } finally { previous?.second?.wipe() }
        }
    }
    /** Canonical-only metadata; generic/prototype sequence books cannot affect this count/latest row. */
    private fun updateChatDirectory(s:HistorySession,k:SlotSecrets,chat:String,logical:String,timestamp:Long,duplicate:Boolean) {
        ChatTouches.touch(chat)
        val lookup=token(k,"dm-chat-summary-v1",chat)
        val previous=read(s,k,lookup)
        try {
            val old=previous?.second
            if(duplicate) {
                demand(old!=null,VaultError.UNAVAILABLE) // Old unindexed history is never an empty/new directory.
                demand(old!!.chat==chat);validateChatSummary(s,k,old)
                db.link(token(k,"dm-chat-directory-v1"),previous.first);return
            }
            if(old!=null) { demand(old.chat==chat);validateChatSummary(s,k,old) }
            val count=old?.sequence ?: 0L;demand(count<9007199254740991L,VaultError.FULL)
            val row=Row(3,chat,logical,0,count+1,timestamp,byteArrayOf(),byteArrayOf())
            val id=if(previous==null)write(s,k,row,listOf(lookup))else {
                db.replace(previous.first,box(s,k,previous.first,row));previous.first
            }
            db.link(token(k,"dm-chat-directory-v1"),id)
        } finally { previous?.second?.wipe() }
    }
    /** Validate before READ or UPDATE. A damaged lookup must never turn a generic book into a summary. */
    private fun validateChatSummary(s:HistorySession,k:SlotSecrets,row:Row):HistoryChat {
        demand(row.kind==3 && row.chat.startsWith("dm:") && row.revision==0L &&
            row.sequence in 1..9007199254740991L && row.body.isEmpty() && row.envelope.isEmpty())
        val peer=row.chat.removePrefix("dm:")
        try { com.skammessenger.ratchet.DmProtocolPolicy.requirePeer(peer) }
        catch(_:IllegalArgumentException) { throw VaultException(VaultError.CORRUPT) }
        val parts=row.logical.split(':');demand(parts.size==2)
        val latest=read(s,k,token(k,"dm-chat-message-v1",row.chat,parts[0],parts[1],"0")) ?: throw VaultException(VaultError.CORRUPT)
        try {
            val last=latest.second
            demand(last.kind in 1..2 && last.chat==row.chat && last.envelope.isEmpty())
            val (value,message)=try { DmChatContent.stored(last.body,last.logical,last.revision,last.timestamp,s.account.server,s.account.account) }
                catch(_:com.skammessenger.ratchet.DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
            // The list points only at revision 0 rows. Any readable kind is accepted here, not only the kinds this
            // version lists: an earlier version listed content it could not read (a read marker, a call notice, any
            // later kind), and refusing it after an upgrade would turn the chat list and every later receive into
            // CORRUPT for good.
            demand(value.revision==0L,VaultError.CORRUPT)
            val outgoing=value.from==s.account.account
            demand(last.kind==(if(outgoing)2 else 1) && last.logical==row.logical && last.logical=="${value.from}:${value.logicalId}" &&
                last.revision==value.revision && last.timestamp==row.timestamp && last.timestamp==value.createdAt && value.server==s.account.server &&
                ((outgoing && value.to==peer) || (value.from==peer && value.to==s.account.account)),VaultError.CORRUPT)
            return HistoryChat(peer,row.sequence,value.createdAt)
        } finally { latest.second.wipe() }
    }
    // ---------- Group history (2026-10-07) ----------
    // The DM history rules for chat "group:<id>": rows of kind 1 (received) and 2 (mine, also from my other devices)
    // keyed by (group, author, logicalId, revision) under their own tokens, the generic sequence book for paging, and a
    // group list of its own (validateChatSummary stays DM-only). Kept apart from the DM functions on purpose.
    private fun recordGroupMessage(s:HistorySession,k:SlotSecrets,value:GroupChatMessage,checkPreparation:Boolean,received:Boolean=false):LocalCommit {
        val body=DmChatContent.groupMessageBytes(value)
        try { return recordGroupRow(s,k,DmChatContent.groupHeader(value),body,groupListed(value),checkPreparation,received) }
        finally { body.fill(0) }
    }
    private fun groupListed(value:GroupChatMessage)=value.revision==0L && (value.body is DmChatBody.Text || value.body is DmChatBody.Media || value.body is DmChatBody.Pot)
    private fun recordGroupOpaque(s:HistorySession,k:SlotSecrets,header:GroupChatHeader,body:ByteArray,listed:Boolean,checkPreparation:Boolean,
                                  received:Boolean=false):LocalCommit {
        demand(runCatching { DmChatContent.parseGroupMessage(body) }.isFailure,VaultError.INVALID)
        if(DmChatContent.isUnreadable(body)) demand(header.from!=s.account.account && header.revision==0L && listed,VaultError.INVALID)
        else demand(DmChatContent.peekGroup(body)==header && listed==(header.revision==0L),VaultError.INVALID)
        return recordGroupRow(s,k,header,body,listed,checkPreparation,received)
    }
    private fun recordGroupRow(s:HistorySession,k:SlotSecrets,value:GroupChatHeader,body:ByteArray,listed:Boolean,checkPreparation:Boolean,
                               received:Boolean):LocalCommit {
        if(checkPreparation)demand(freshStart(s,k)==null,VaultError.UNAVAILABLE)
        demand(value.server==s.account.server && value.group in 1..9007199254740991L,VaultError.WRONG_SCOPE)
        val outgoing=value.from==s.account.account
        val chat="group:${value.group}"
        val logical="${value.from}:${value.logicalId}"
        var identity=token(k,"group-chat-message-v1",chat,value.from,value.logicalId,value.revision.toString())
        var variant=false
        fun same(row:Row)=row.timestamp==value.createdAt && VaultFormat.equal(row.body,body)
        fun owned(row:Row)=row.kind==(if(outgoing)2 else 1) && row.chat==chat && row.logical==logical &&
            row.revision==value.revision && row.envelope.isEmpty()
        val existing=read(s,k,identity)
        if(existing!=null)try {
            val row=existing.second
            demand(owned(row) && (same(row) || received),VaultError.CONFLICT)
            if(same(row)) {
                if(listed)updateGroupDirectory(s,k,chat,logical,value.createdAt,true)
                return LocalCommit(existing.first,true)
            }
            identity=token(k,"group-chat-variant-v1",chat,value.from,value.logicalId,value.revision.toString(),
                DeviceIdentity.sha256Hex(body),value.createdAt.toString());variant=true
            read(s,k,identity)?.let { kept ->
                try { demand(owned(kept.second) && same(kept.second),VaultError.CONFLICT);return LocalCommit(kept.first,true) }
                finally { kept.second.wipe() }
            }
        } finally { existing.second.wipe() }
        val previous=book(s,k,chat)
        try {
            val sequence=previous?.second?.sequence ?: 0L
            demand(sequence<Long.MAX_VALUE,VaultError.FULL)
            val row=Row(if(outgoing)2 else 1,chat,logical,value.revision,sequence,value.createdAt,body,byteArrayOf())
            val id=write(s,k,row,listOf(identity,token(k,"sequence",chat,sequence.toString())))
            val next=Row(3,chat,"",0,sequence+1,0,byteArrayOf(),byteArrayOf())
            if(previous==null)write(s,k,next,listOf(token(k,"book",chat)))
            else db.replace(previous.first,box(s,k,previous.first,next))
            if(listed && !variant)updateGroupDirectory(s,k,chat,logical,value.createdAt,false)
            return LocalCommit(id,false,variant)
        } finally { previous?.second?.wipe() }
    }
    private fun updateGroupDirectory(s:HistorySession,k:SlotSecrets,chat:String,logical:String,timestamp:Long,duplicate:Boolean) {
        ChatTouches.touch(chat)
        val lookup=token(k,"group-chat-summary-v1",chat)
        val previous=read(s,k,lookup)
        try {
            val old=previous?.second
            // Group history has no unindexed past: a listed repeat always finds the summary its first write made.
            if(duplicate) {
                demand(old!=null && old.chat==chat);validateGroupSummary(s,k,old!!)
                db.link(token(k,"group-chat-directory-v1"),previous!!.first);return
            }
            if(old!=null) { demand(old.chat==chat);validateGroupSummary(s,k,old) }
            val count=old?.sequence ?: 0L;demand(count<9007199254740991L,VaultError.FULL)
            val row=Row(3,chat,logical,0,count+1,timestamp,byteArrayOf(),byteArrayOf())
            val id=if(previous==null)write(s,k,row,listOf(lookup))else {
                db.replace(previous.first,box(s,k,previous.first,row));previous.first
            }
            db.link(token(k,"group-chat-directory-v1"),id)
        } finally { previous?.second?.wipe() }
    }
    private fun validateGroupSummary(s:HistorySession,k:SlotSecrets,row:Row):HistoryGroupChat {
        demand(row.kind==3 && row.chat.startsWith("group:") && row.revision==0L &&
            row.sequence in 1..9007199254740991L && row.body.isEmpty() && row.envelope.isEmpty())
        val group=row.chat.removePrefix("group:").toLongOrNull()
        demand(group!=null && group in 1..9007199254740991L && row.chat=="group:$group")
        val parts=row.logical.split(':');demand(parts.size==2)
        val latest=read(s,k,token(k,"group-chat-message-v1",row.chat,parts[0],parts[1],"0")) ?: throw VaultException(VaultError.CORRUPT)
        try {
            val last=latest.second
            demand(last.kind in 1..2 && last.chat==row.chat && last.envelope.isEmpty())
            val value=try { DmChatContent.storedGroup(last.body,last.logical,last.revision,last.timestamp,s.account.server,s.account.account,group!!).first }
                catch(_:com.skammessenger.ratchet.DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
            val outgoing=value.from==s.account.account
            demand(value.revision==0L && last.kind==(if(outgoing)2 else 1) && last.logical==row.logical &&
                last.logical=="${value.from}:${value.logicalId}" && last.revision==value.revision && last.timestamp==row.timestamp &&
                last.timestamp==value.createdAt && value.server==s.account.server && value.group==group,VaultError.CORRUPT)
            return HistoryGroupChat(group!!,row.sequence,value.createdAt)
        } finally { latest.second.wipe() }
    }
    /** Native DM adapter only: no generic writer bridge and no implicit legacy-account migration. */
    @Synchronized internal fun dmState(s:HistorySession,a:HistoryAccount):NativeDmStateStore {
        check(s,a);return NativeDmStateStore(this,s,a)
    }
    /** [block]'s DM transactions of this session in one
     * commit (VaultDatabase.batch): each is a savepoint, undone alone when it throws. Null when this Android cannot (before 9). */
    @Synchronized internal fun <T> dmBatch(s:HistorySession,a:HistoryAccount,block:()->T):T? {
        if(!VaultDatabase.BATCHES)return null
        check(s,a)
        return db.batch { val result=block();check(s,a);result }
    }
    @Synchronized internal fun <T> dmTransaction(s:HistorySession,a:HistoryAccount,namespace:HistoryNamespace?=null,block:(DmStateRecords)->T):T = material(s,a) { k ->
        if(namespace==null) {
            demand(freshStart(s,k)==null,VaultError.UNAVAILABLE)
            runDmTransaction(s,a,k,true,{ throw VaultException(VaultError.WRONG_SCOPE) },block=block)
        } else {
            // The namespace is checked inside the transaction itself - its three reads
            // were three read-only transactions of their own before each one (4 commits a DM transaction); the keys come from
            // the anchor the namespace holds, which the check inside demands is still the stored one.
            demand(namespace.owner===this && namespace.session===s,VaultError.STALE)
            namespaceSecrets(s,k,namespace.anchor).use {
                runDmTransaction(s,a,it,false,{ item -> consumeDmInbox(s,a,k,namespace,item) },first={ requireNamespace(s,k,namespace) },block=block) }
        }
    }
    private fun <T> runDmTransaction(s:HistorySession,a:HistoryAccount,k:SlotSecrets,checkPreparation:Boolean,
        consumeInboxRow:(NativeDmInboxItem)->Unit,first:()->Unit={},block:(DmStateRecords)->T):T {
        // No nested commits; use the caller's explicit tx. Inside a [dmBatch] each one is a savepoint of the batch's commit.
        demand(!db.sql.inTransaction() || db.inBatch(),VaultError.INVALID)
        var live=true
        fun guard() { demand(live && db.sql.inTransaction(),VaultError.STALE);check(s,a) }
        fun lookup(key:DmStateKey)=token(k,"dm-state-item-v1",key.family.tag.toString(),*key.fields.toTypedArray())
        fun validateRow(r:Row,f:DmStateFamily) { demand(r.kind==f.kind && r.chat==f.rowName && r.logical.isEmpty() &&
            r.revision==0L && r.sequence==0L && r.timestamp==0L && r.envelope.isEmpty()) }
        val records=object:DmStateRecords {
            override fun has(key:DmStateKey):Boolean { guard();return db.tokenProbe(lookup(key))!=null }
            override fun get(key:DmStateKey):ByteArray? {
                guard();val existing=read(s,k,lookup(key)) ?: return null
                return try { validateRow(existing.second,key.family);DmStateCodec.payload(existing.second.body,key) }
                finally { existing.second.wipe() }
            }
            override fun put(key:DmStateKey,payload:ByteArray,collection:List<String>?) {
                guard()
                if(collection!=null) demand(key.fields.dropLast(1)==collection &&
                    ((key.family==DmStateFamily.SESSION && collection.size==3) ||
                     (key.family==DmStateFamily.GROUP_OUTBOUND && collection.size==2) ||
                     (key.family==DmStateFamily.CONTACT && collection.isEmpty() && key.fields.size==1)),VaultError.INVALID)
                val raw=DmStateCodec.record(key,payload)
                try {
                    val existing=read(s,k,lookup(key))
                    val r=Row(key.family.kind,key.family.rowName,"",0,0,0,raw,byteArrayOf())
                    if(existing==null) {
                        val tokens=mutableListOf(lookup(key))
                        if(collection!=null)tokens.add(token(k,"dm-state-collection-v1",key.family.tag.toString(),*collection.toTypedArray()))
                        write(s,k,r,tokens,shared=collection!=null)
                    } else try { validateRow(existing.second,key.family);val old=DmStateCodec.payload(existing.second.body,key);old.fill(0);replaceRow(s,k,lookup(key),existing.first,r) }
                        finally { existing.second.wipe() }
                } finally { raw.fill(0) }
            }
            override fun delete(key:DmStateKey) {
                guard();val existing=read(s,k,lookup(key)) ?: return
                try { validateRow(existing.second,key.family);val payload=DmStateCodec.payload(existing.second.body,key);payload.fill(0);db.remove(existing.first) }
                finally { existing.second.wipe() }
            }
            override fun contacts(afterRecordId:String?,limit:Int):NativeContactRows {
                guard();demand(limit in 1..100,VaultError.INVALID);afterRecordId?.let(VaultFormat::id)
                val output=mutableListOf<Pair<String,ByteArray>>()
                val lookup=token(k,"dm-state-collection-v1",DmStateFamily.CONTACT.tag.toString())
                var next:String?=null
                try {
                    db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? AND r.id>? ORDER BY r.id LIMIT ?",
                        arrayOf(lookup,afterRecordId ?: "",(limit+1).toString())).use { c ->
                        while(c.moveToNext()) {
                            if(output.size==limit)break
                            val id=c.getString(0);val packed=db.recordBox(id,c.getInt(1))
                            val padded=crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT)
                            val raw=try { crypto.unpad(padded,VaultFormat.MAX_RECORD) } finally { padded.fill(0) }
                            val row=try { decode(s,k,raw) } finally { raw.fill(0) }
                            try {
                                validateRow(row,DmStateFamily.CONTACT)
                                val fields=DmStateCodec.collectionFields(row.body,DmStateFamily.CONTACT,emptyList())
                                output.add(fields.single() to DmStateCodec.payload(row.body,DmStateKey(DmStateFamily.CONTACT,fields)))
                                next=id
                            } finally { row.wipe() }
                        }
                        // A continuation is the last returned row, never the first unread row.
                        if(output.size<limit || c.isAfterLast)next=null
                    }
                    guard();return NativeContactRows(output,next)
                } catch(e:Throwable) { output.forEach { it.second.fill(0) };throw e }
            }
            override fun sessions(collection:List<String>):List<Pair<String,ByteArray>> {
                guard();demand(collection.size==3,VaultError.INVALID);collection.forEach { VaultFormat.textBound(it,256) }
                val output=mutableListOf<Pair<String,ByteArray>>()
                val lookup=token(k,"dm-state-collection-v1",DmStateFamily.SESSION.tag.toString(),*collection.toTypedArray())
                try {
                    db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? LIMIT 33",arrayOf(lookup)).use { c ->
                        while(c.moveToNext()) {
                            demand(output.size<32,VaultError.FULL)
                            val id=c.getString(0);val packed=db.recordBox(id,c.getInt(1));val padded=crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT)
                            val raw=try { crypto.unpad(padded,VaultFormat.MAX_DM_RECORD) } finally { padded.fill(0) }
                            val row=try { decode(s,k,raw) } finally { raw.fill(0) }
                            try { validateRow(row,DmStateFamily.SESSION)
                                val fields=DmStateCodec.collectionFields(row.body,DmStateFamily.SESSION,collection)
                                val key=DmStateKey(DmStateFamily.SESSION,fields)
                                output.add(fields.last() to DmStateCodec.payload(row.body,key))
                            } finally { row.wipe() }
                        }
                    };return output
                } catch(e:Throwable) { output.forEach { it.second.fill(0) };throw e }
            }
            override fun groupOutboundRows(collection:List<String>):List<Pair<String,ByteArray>> {
                guard();demand(collection.size==2,VaultError.INVALID);collection.forEach { VaultFormat.textBound(it,256) }
                val output=mutableListOf<Pair<String,ByteArray>>()
                val lookup=token(k,"dm-state-collection-v1",DmStateFamily.GROUP_OUTBOUND.tag.toString(),*collection.toTypedArray())
                try {
                    db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? LIMIT 65",arrayOf(lookup)).use { c ->
                        while(c.moveToNext()) {
                            demand(output.size<64,VaultError.FULL)
                            val id=c.getString(0);val packed=db.recordBox(id,c.getInt(1));val padded=crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT)
                            val raw=try { crypto.unpad(padded,VaultFormat.MAX_RECORD) } finally { padded.fill(0) }
                            val row=try { decode(s,k,raw) } finally { raw.fill(0) }
                            try { validateRow(row,DmStateFamily.GROUP_OUTBOUND)
                                val fields=DmStateCodec.collectionFields(row.body,DmStateFamily.GROUP_OUTBOUND,collection)
                                val key=DmStateKey(DmStateFamily.GROUP_OUTBOUND,fields)
                                output.add(fields.last() to DmStateCodec.payload(row.body,key))
                            } finally { row.wipe() }
                        }
                    };return output
                } catch(e:Throwable) { output.forEach { it.second.fill(0) };throw e }
            }
            override fun consumeInbox(item:NativeDmInboxItem) { guard();consumeInboxRow(item);guard() }
            override fun randomId():String { guard();return crypto.randomId() }
            override fun <R> withPickleKey(block:(ByteArray)->R):R {
                guard();val key=k.derive(pickleContext(s))
                try { val result=block(key);try { guard();return result } catch(e:Throwable) { if(result is ByteArray)result.fill(0);throw e } }
                finally { key.fill(0) }
            }
            override fun append(message:HistoryMessage,outgoing:Boolean):LocalCommit { guard();return this@NativeHistoryStore.append(s,k,message,outgoing,checkPreparation) }
            override fun recordChatText(content:DmChatText):LocalCommit { guard();return this@NativeHistoryStore.recordChatText(s,k,content,checkPreparation) }
            override fun recordChatMessage(message:DmChatMessage):LocalCommit { guard();return this@NativeHistoryStore.recordChatMessage(s,k,message,checkPreparation) }
            override fun recordChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit {
                guard();return this@NativeHistoryStore.recordChatOpaque(s,k,header,body,listed,checkPreparation)
            }
            override fun receiveChatMessage(message:DmChatMessage):LocalCommit {
                guard();return this@NativeHistoryStore.recordChatMessage(s,k,message,checkPreparation,received=true)
            }
            override fun receiveChatOpaque(header:DmChatHeader,body:ByteArray,listed:Boolean):LocalCommit {
                guard();return this@NativeHistoryStore.recordChatOpaque(s,k,header,body,listed,checkPreparation,received=true)
            }
            override fun hasChatMessage(peer:String,author:String,logicalId:String,revision:Long):Boolean {
                guard()
                return chatRow(peer,author,logicalId,revision) { true } ?: false
            }
            override fun chatBody(peer:String,author:String,logicalId:String,revision:Long):ByteArray? {
                guard()
                return chatRow(peer,author,logicalId,revision) { it.body.copyOf() }
            }
            private fun <T> chatRow(peer:String,author:String,logicalId:String,revision:Long,use:(Row)->T):T? {
                val chat="dm:$peer"
                val saved=read(s,k,token(k,"dm-chat-message-v1",chat,author,logicalId,revision.toString())) ?: return null
                try {
                    val row=saved.second
                    demand(row.kind==(if(author==a.account)2 else 1) && row.chat==chat && row.logical=="$author:$logicalId" &&
                        row.revision==revision && row.envelope.isEmpty(),VaultError.CORRUPT)
                    return use(row)
                } finally { saved.second.wipe() }
            }
            override fun checkTextHistory(binding:DmTextAcceptance) {
                guard();DmTextAcceptanceCodec.validate(binding)
                val own=binding.author==a.account
                demand(binding.outgoing==own && (own || binding.peer==binding.author),VaultError.WRONG_SCOPE)
                val chat="dm:${binding.peer}"
                val identity=token(k,"dm-chat-message-v1",chat,binding.author,binding.logicalId,binding.revision.toString())
                var saved=read(s,k,identity) ?: throw VaultException(VaultError.CORRUPT)
                if(saved.first!=binding.historyRecordId) { // A received variant beside the first body.
                    saved.second.wipe()
                    saved=read(s,k,variantIdentity(k,chat,binding.author,binding.logicalId,binding.revision,binding.bodyDigest,binding.createdAt))
                        ?: throw VaultException(VaultError.CORRUPT)
                }
                try {
                    val row=saved.second
                    val digest=DeviceIdentity.sha256Hex(row.body)
                    demand(saved.first==binding.historyRecordId && row.kind==(if(own)2 else 1) && row.chat==chat &&
                        row.logical=="${binding.author}:${binding.logicalId}" && row.revision==binding.revision &&
                        row.timestamp==binding.createdAt && row.envelope.isEmpty() &&
                        digest==binding.bodyDigest,VaultError.CORRUPT)
                    // The same stored body read the same way gives the same fields - the parse
                    // is remembered by the body's digest and its row fields (it ran twice per received message, ~1 ms each).
                    val memo=listOf(digest,row.logical,row.revision.toString(),row.timestamp.toString(),a.server,a.account).joinToString("|")
                    val value=synchronized(storedFields) { storedFields[memo] } ?: try {
                        DmChatContent.stored(row.body,row.logical,row.revision,row.timestamp,a.server,a.account).first
                            .let { m -> StoredFields(m.server,m.from,m.to,m.logicalId,m.revision,m.createdAt) }
                            .also { f -> synchronized(storedFields) { storedFields[memo]=f } }
                    } catch(_:com.skammessenger.ratchet.DmChatContentException) { throw VaultException(VaultError.CORRUPT) }
                    demand(value.server==a.server && value.from==binding.author && value.logicalId==binding.logicalId &&
                        value.revision==binding.revision && value.createdAt==binding.createdAt &&
                        (if(own)value.to==binding.peer else value.to==a.account),VaultError.CORRUPT)
                } finally { saved.second.wipe() }
            }
            override fun recordGroupMessage(message:GroupChatMessage):LocalCommit {
                guard();return this@NativeHistoryStore.recordGroupMessage(s,k,message,checkPreparation)
            }
            override fun receiveGroupMessage(message:GroupChatMessage):LocalCommit {
                guard();return this@NativeHistoryStore.recordGroupMessage(s,k,message,checkPreparation,received=true)
            }
            override fun receiveGroupOpaque(header:GroupChatHeader,body:ByteArray,listed:Boolean):LocalCommit {
                guard();return this@NativeHistoryStore.recordGroupOpaque(s,k,header,body,listed,checkPreparation,received=true)
            }
            override fun hasGroupMessage(group:Long,author:String,logicalId:String,revision:Long):Boolean {
                guard();return groupRow(group,author,logicalId,revision) { true } ?: false
            }
            override fun groupBody(group:Long,author:String,logicalId:String,revision:Long):ByteArray? {
                guard();return groupRow(group,author,logicalId,revision) { it.body.copyOf() }
            }
            private fun <T> groupRow(group:Long,author:String,logicalId:String,revision:Long,use:(Row)->T):T? {
                demand(group in 1..9007199254740991L,VaultError.INVALID)
                val chat="group:$group"
                val saved=read(s,k,token(k,"group-chat-message-v1",chat,author,logicalId,revision.toString())) ?: return null
                try {
                    val row=saved.second
                    demand(row.kind==(if(author==a.account)2 else 1) && row.chat==chat && row.logical=="$author:$logicalId" &&
                        row.revision==revision && row.envelope.isEmpty(),VaultError.CORRUPT)
                    return use(row)
                } finally { saved.second.wipe() }
            }
        }
        try { val result=db.tx { first();val result=block(records);fault("dm-state-before-commit");check(s,a);result }
            fault("dm-state-committed");return result }
        finally { live=false }
    }
    @Synchronized fun appendIncoming(s:HistorySession,a:HistoryAccount,m:HistoryMessage):LocalCommit = save(s,a,m,false)
    @Synchronized fun prepareOutgoing(s:HistorySession,a:HistoryAccount,m:HistoryMessage):LocalCommit = save(s,a,m,true)
    private fun save(s:HistorySession,a:HistoryAccount,m:HistoryMessage,outgoing:Boolean):LocalCommit = material(s,a) { k ->
        val result=db.tx { val result=append(s,k,m,outgoing);fault("message-before-commit");check(s,a);result }
        fault("message-committed");result
    }
    @Synchronized fun queryPage(s:HistorySession,a:HistoryAccount,chat:String,afterSequence:Long=0,limit:Int=50):HistoryPage =
        material(s,a) { k -> queryMessages(s,a,k,chat,afterSequence,limit) }
    @Synchronized internal fun queryNamespacePage(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,chat:String,afterSequence:Long=0,limit:Int=50):HistoryPage =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { queryMessages(s,a,it,chat,afterSequence,limit) } }
    /** The last [limit] rows of a chat, oldest first, in one snapshot: what a chat list needs for its preview and
     * unread count without reading the whole history. */
    @Synchronized fun queryTail(s:HistorySession,a:HistoryAccount,chat:String,limit:Int):HistoryPage =
        material(s,a) { k -> queryMessages(s,a,k,chat,null,limit) }
    @Synchronized internal fun queryNamespaceTail(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,chat:String,limit:Int):HistoryPage =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { queryMessages(s,a,it,chat,null,limit) } }
    /** The tails of up to 16 distinct chats in one store admission, in the order asked. */
    @Synchronized fun queryTails(s:HistorySession,a:HistoryAccount,chats:List<String>,limit:Int):List<HistoryPage> =
        material(s,a) { k -> collectTails(chats) { queryMessages(s,a,k,it,null,limit) } }
    @Synchronized internal fun queryNamespaceTails(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,chats:List<String>,limit:Int):List<HistoryPage> =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { secrets -> collectTails(chats) { queryMessages(s,a,secrets,it,null,limit) } } }
    private fun collectTails(chats:List<String>,read:(String)->HistoryPage):List<HistoryPage> {
        demand(chats.size in 1..16 && chats.toSet().size==chats.size,VaultError.INVALID)
        val pages=ArrayList<HistoryPage>(chats.size)
        try { for(chat in chats)pages.add(read(chat));return pages }
        catch(e:Throwable) { pages.forEach { page -> page.messages.forEach { it.wipe() } };throw e }
    }
    /** afterSequence null: the tail of the chat (its last [limit] rows). */
    private fun queryMessages(s:HistorySession,a:HistoryAccount,k:SlotSecrets,chat:String,afterSequence:Long?,limit:Int):HistoryPage {
        VaultFormat.textBound(chat,256);demand((afterSequence==null || afterSequence>=0) && limit in 1..100,VaultError.INVALID)
        val output=mutableListOf<HistoryMessage>()
        return try { db.tx {
            val b=book(s,k,chat)
            val count=b?.second?.sequence ?: 0L;b?.second?.wipe()
            val after=afterSequence ?: maxOf(0L,count-limit)
            demand(after<=count,VaultError.INVALID)
            val end=after+minOf(limit.toLong(),count-after)
            for(n in after until end) {
                val r=read(s,k,token(k,"sequence",chat,n.toString()))?.second ?: throw VaultException(VaultError.CORRUPT)
                try { demand(r.kind in 1..2 && r.chat==chat && r.sequence==n);output.add(message(r)) } finally { r.wipe() }
            }
            check(s,a);HistoryPage(output,if(end<count)end else null)
        } } catch(e:Throwable) { output.forEach { it.wipe() };throw e }
    }
    /** Only canonical DM commits enter this collection, atomically with their logical history.
     * Keyset pagination uses random record IDs; it never scans/decrypts unrelated slots or all messages.
     * Concurrent additions before a cursor are picked up by the next refresh from the beginning.
     */
    @Synchronized internal fun queryChatDirectory(s:HistorySession,a:HistoryAccount,afterRecordId:String?=null,limit:Int=50):HistoryChatPage =
        material(s,a) { k -> demand(db.chatDirectoryReady(),VaultError.UNAVAILABLE);queryChats(s,a,k,afterRecordId,limit) }
    @Synchronized internal fun queryNamespaceChatDirectory(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,afterRecordId:String?=null,limit:Int=50):HistoryChatPage =
        material(s,a) { k ->
            val anchor=requireNamespace(s,k,n);demand(anchor.directoryVersion==1,VaultError.UNAVAILABLE)
            namespaceSecrets(s,k,anchor).use { queryChats(s,a,it,afterRecordId,limit) }
        }
    private fun queryChats(s:HistorySession,a:HistoryAccount,k:SlotSecrets,afterRecordId:String?,limit:Int):HistoryChatPage {
        demand(limit in 1..100,VaultError.INVALID);afterRecordId?.let(VaultFormat::id)
        return db.tx {
            val collection=token(k,"dm-chat-directory-v1")
            if(afterRecordId!=null)db.sql.rawQuery("SELECT 1 FROM lookups WHERE token=? AND record_id=?",arrayOf(collection,afterRecordId)).use {
                demand(it.moveToFirst() && !it.moveToNext(),VaultError.INVALID)
            }
            val ids=ArrayList<Pair<String,Int>>()
            db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? AND r.id>? ORDER BY r.id LIMIT ?",
                arrayOf(collection,afterRecordId ?: "",(limit+1).toString())).use { c ->
                while(c.moveToNext())ids.add(c.getString(0) to c.getInt(1))
            }
            val rows=ArrayList<HistoryChat>()
            for((id,size) in ids.take(limit)) {
                check(s,a)
                val packed=db.recordBox(id,size)
                val padded=try { crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT) } finally { packed.fill(0) }
                val raw=try { crypto.unpad(padded,VaultFormat.MAX_DM_RECORD) } finally { padded.fill(0) }
                val row=try { decode(s,k,raw) } finally { raw.fill(0) }
                try {
                    val summary=validateChatSummary(s,k,row)
                    val indexed=read(s,k,token(k,"dm-chat-summary-v1",row.chat)) ?: throw VaultException(VaultError.CORRUPT)
                    try { demand(indexed.first==id && indexed.second.logical==row.logical && indexed.second.sequence==row.sequence && indexed.second.timestamp==row.timestamp) }
                    finally { indexed.second.wipe() }
                    rows.add(summary)
                } finally { row.wipe() }
            }
            fault("dm-chat-page-before-return");check(s,a)
            HistoryChatPage(rows,if(ids.size>limit)ids[limit-1].first else null)
        }
    }
    /** The directory's entries of [peers] only, as [queryChatDirectory]
     * lists them (a chat without listed history: none) - the chat list reads again only the chats written to since its last
     * whole read (ChatTouches). */
    @Synchronized internal fun queryChatHeads(s:HistorySession,a:HistoryAccount,peers:List<String>):List<HistoryChat> =
        material(s,a) { k -> demand(db.chatDirectoryReady(),VaultError.UNAVAILABLE);chatHeads(s,a,k,peers) }
    @Synchronized internal fun queryNamespaceChatHeads(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,peers:List<String>):List<HistoryChat> =
        material(s,a) { k ->
            val anchor=requireNamespace(s,k,n);demand(anchor.directoryVersion==1,VaultError.UNAVAILABLE)
            namespaceSecrets(s,k,anchor).use { chatHeads(s,a,it,peers) }
        }
    private fun chatHeads(s:HistorySession,a:HistoryAccount,k:SlotSecrets,peers:List<String>):List<HistoryChat> {
        demand(peers.size in 1..100 && peers.toSet().size==peers.size,VaultError.INVALID)
        for(peer in peers) try { com.skammessenger.ratchet.DmProtocolPolicy.requirePeer(peer) }
            catch(_:IllegalArgumentException) { throw VaultException(VaultError.INVALID) }
        return db.tx {
            val collection=token(k,"dm-chat-directory-v1")
            val rows=ArrayList<HistoryChat>()
            for(peer in peers) {
                check(s,a)
                val indexed=read(s,k,token(k,"dm-chat-summary-v1","dm:$peer")) ?: continue
                try {
                    if(!listed(collection,indexed.first))continue
                    val summary=validateChatSummary(s,k,indexed.second);demand(summary.peer==peer)
                    rows.add(summary)
                } finally { indexed.second.wipe() }
            }
            check(s,a);rows
        }
    }
    /** Whether record [id] is in [collection] (a directory lists only what entered it). */
    private fun listed(collection:String,id:String):Boolean =
        db.sql.rawQuery("SELECT 1 FROM lookups WHERE token=? AND record_id=? LIMIT 1",arrayOf(collection,id)).use { it.moveToFirst() }
    /** The group list's entries of [groups] only, like [queryChatHeads]. */
    @Synchronized internal fun queryGroupHeads(s:HistorySession,a:HistoryAccount,groups:List<Long>):List<HistoryGroupChat> =
        material(s,a) { k -> groupHeads(s,a,k,groups) }
    @Synchronized internal fun queryNamespaceGroupHeads(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,groups:List<Long>):List<HistoryGroupChat> =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { groupHeads(s,a,it,groups) } }
    private fun groupHeads(s:HistorySession,a:HistoryAccount,k:SlotSecrets,groups:List<Long>):List<HistoryGroupChat> {
        demand(groups.size in 1..100 && groups.toSet().size==groups.size && groups.all { it in 1..9007199254740991L },VaultError.INVALID)
        return db.tx {
            val collection=token(k,"group-chat-directory-v1")
            val rows=ArrayList<HistoryGroupChat>()
            for(group in groups) {
                check(s,a)
                val indexed=read(s,k,token(k,"group-chat-summary-v1","group:$group")) ?: continue
                try {
                    if(!listed(collection,indexed.first))continue
                    val summary=validateGroupSummary(s,k,indexed.second);demand(summary.group==group)
                    rows.add(summary)
                } finally { indexed.second.wipe() }
            }
            check(s,a);rows
        }
    }
    /** The group list, like [queryChatDirectory]: only listed group history enters it, atomically with its rows. */
    @Synchronized internal fun queryGroupDirectory(s:HistorySession,a:HistoryAccount,afterRecordId:String?=null,limit:Int=50):HistoryGroupChatPage =
        material(s,a) { k -> queryGroups(s,a,k,afterRecordId,limit) }
    @Synchronized internal fun queryNamespaceGroupDirectory(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,afterRecordId:String?=null,limit:Int=50):HistoryGroupChatPage =
        material(s,a) { k -> namespaceSecrets(s,k,requireNamespace(s,k,n)).use { queryGroups(s,a,it,afterRecordId,limit) } }
    private fun queryGroups(s:HistorySession,a:HistoryAccount,k:SlotSecrets,afterRecordId:String?,limit:Int):HistoryGroupChatPage {
        demand(limit in 1..100,VaultError.INVALID);afterRecordId?.let(VaultFormat::id)
        return db.tx {
            val collection=token(k,"group-chat-directory-v1")
            if(afterRecordId!=null)db.sql.rawQuery("SELECT 1 FROM lookups WHERE token=? AND record_id=?",arrayOf(collection,afterRecordId)).use {
                demand(it.moveToFirst() && !it.moveToNext(),VaultError.INVALID)
            }
            val ids=ArrayList<Pair<String,Int>>()
            db.sql.rawQuery("SELECT r.id,length(r.box) FROM lookups l JOIN records r ON r.id=l.record_id WHERE l.token=? AND r.id>? ORDER BY r.id LIMIT ?",
                arrayOf(collection,afterRecordId ?: "",(limit+1).toString())).use { c ->
                while(c.moveToNext())ids.add(c.getString(0) to c.getInt(1))
            }
            val rows=ArrayList<HistoryGroupChat>()
            for((id,size) in ids.take(limit)) {
                check(s,a)
                val packed=db.recordBox(id,size)
                val padded=try { crypto.decrypt(packed,rowAad(id),k.history) ?: throw VaultException(VaultError.CORRUPT) } finally { packed.fill(0) }
                val raw=try { crypto.unpad(padded,VaultFormat.MAX_DM_RECORD) } finally { padded.fill(0) }
                val row=try { decode(s,k,raw) } finally { raw.fill(0) }
                try {
                    val summary=validateGroupSummary(s,k,row)
                    val indexed=read(s,k,token(k,"group-chat-summary-v1",row.chat)) ?: throw VaultException(VaultError.CORRUPT)
                    try { demand(indexed.first==id && indexed.second.logical==row.logical && indexed.second.sequence==row.sequence && indexed.second.timestamp==row.timestamp) }
                    finally { indexed.second.wipe() }
                    rows.add(summary)
                } finally { row.wipe() }
            }
            check(s,a)
            HistoryGroupChatPage(rows,if(ids.size>limit)ids[limit-1].first else null)
        }
    }
    @Synchronized fun outgoingEnvelope(s:HistorySession,a:HistoryAccount,chat:String,id:String,revision:Long):ByteArray? = material(s,a) { k ->
        val r=read(s,k,token(k,"outbox",chat,id,revision.toString()))?.second ?: return@material null
        try { demand(r.kind==5 && r.chat==chat && r.logical==id && r.revision==revision);r.envelope.copyOf() } finally { r.wipe() }
    }
    private fun groupKeyRow(s:HistorySession,k:SlotSecrets,group:String,version:Long,key:ByteArray,requireExisting:Boolean=false) {
        VaultFormat.textBound(group,128);demand(version>0 && key.size==32,VaultError.INVALID)
        val t=token(k,"group-key",group,version.toString())
        val wrap=k.derive(GROUP_KEY_CONTEXT)
        try {
            val existing=read(s,k,t)
            if(existing!=null) {
                try {
                    val r=existing.second;demand(r.kind==6 && r.chat==group && r.revision==version &&
                        r.logical.isEmpty() && r.sequence==0L && r.timestamp==0L && r.envelope.isEmpty())
                    val old=crypto.decrypt(r.body,VaultFormat.context("group-key",VaultFormat.utf8(group),VaultFormat.utf8(version.toString())),wrap)
                        ?: throw VaultException(VaultError.CORRUPT)
                    try { demand(VaultFormat.equal(old,key),VaultError.CONFLICT) } finally { old.fill(0) }
                } finally { existing.second.wipe() }
            } else {
                demand(!requireExisting,VaultError.CORRUPT)
                val boxed=crypto.encrypt(key,VaultFormat.context("group-key",VaultFormat.utf8(group),VaultFormat.utf8(version.toString())),wrap)
                try { write(s,k,Row(6,group,"",version,0,0,boxed,byteArrayOf()),listOf(t)) } finally { boxed.fill(0) }
            }
        } finally { wrap.fill(0) }
    }
    @Synchronized fun storeGroupKey(s:HistorySession,a:HistoryAccount,group:String,version:Long,key:ByteArray) = material(s,a) { k ->
        db.tx { groupKeyRow(s,k,group,version,key);check(s,a) }
    }
    @Synchronized fun appendIncomingPage(s:HistorySession,a:HistoryAccount,messages:List<HistoryMessage>):List<LocalCommit> = material(s,a) { k ->
        demand(messages.size in 1..100,VaultError.INVALID)
        db.tx {
            val results=messages.map { append(s,k,it,false) }
            fault("page-before-commit");check(s,a);results
        }
    }
    @Synchronized fun <T> withGroupKey(s:HistorySession,a:HistoryAccount,group:String,version:Long,use:(ByteArray)->T):T = material(s,a) { k ->
        val r=read(s,k,token(k,"group-key",group,version.toString()))?.second ?: throw VaultException(VaultError.UNAVAILABLE)
        val wrap=k.derive(GROUP_KEY_CONTEXT)
        try {
            demand(r.kind==6 && r.chat==group && r.revision==version)
            val plain=crypto.decrypt(r.body,VaultFormat.context("group-key",VaultFormat.utf8(group),VaultFormat.utf8(version.toString())),wrap)
                ?: throw VaultException(VaultError.CORRUPT)
            try { check(s,a);use(plain) } finally { plain.fill(0) }
        } finally { wrap.fill(0);r.wipe() }
    }
    private fun mediaKey(k:SlotSecrets)=k.derive(MEDIA_CONTEXT)
    // The derivations a background session may make, each named once.
    private fun pickleContext(s:HistorySession)=VaultFormat.context("dm-v2-pickle-key",slots.install,s.opened.slot.generation)
    private val GROUP_KEY_CONTEXT get()=VaultFormat.context("group-key-domain")
    private val MEDIA_CONTEXT get()=VaultFormat.context("media-domain")
    private fun namespaceContext(s:HistorySession,n:HistoryNamespaceAnchor,role:String)=VaultFormat.context("history-namespace-$role-v1",
        slots.install,s.opened.slot.generation,VaultFormat.utf8(n.intent),VaultFormat.utf8(n.id))
    private val NAMESPACE_ROLES=listOf("root","records","indexes")
    private fun mediaAad(id:String)=VaultFormat.context("media",slots.install,VaultFormat.utf8(id))
    private fun mediaFile(id:String):java.io.File {
        VaultFormat.id(id)
        return java.io.File(db.media,id).also { demand(it.canonicalFile.parentFile==db.media.canonicalFile) }
    }
    private fun syncMediaDirectory() {
        val fd=android.system.Os.open(db.media.path,android.system.OsConstants.O_RDONLY,0)
        try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
    }
    @Synchronized fun storeMedia(s:HistorySession,a:HistoryAccount,logicalId:String,mime:String,bytes:ByteArray):String = material(s,a) { k ->
        VaultFormat.textBound(logicalId,128);VaultFormat.textBound(mime,96)
        demand(bytes.size in 1..(VaultFormat.MAX_MEDIA-44),VaultError.INVALID)
        val lookup=token(k,"media",logicalId)
        val digest=VaultFormat.digest(bytes)
        val existing=read(s,k,lookup)
        if(existing!=null) try {
            val r=existing.second;demand(r.kind==7 && r.logical==logicalId)
            val d=VaultFormat.Decoder(r.body);val id=d.text(64);val size=d.int();val oldMime=d.text(96);val hash=d.bytes(32);d.end()
            demand(size==bytes.size && oldMime==mime && VaultFormat.equal(hash,digest),VaultError.CONFLICT)
            demand(mediaFile(id).isFile,VaultError.UNAVAILABLE)
            return@material id
        } finally { existing.second.wipe();digest.fill(0) }
        val id=crypto.randomId();val file=mediaFile(id)
        demand(file.createNewFile(),VaultError.CONFLICT)
        var committed=false
        val key=mediaKey(k)
        try {
            val padded=crypto.padded(bytes,VaultFormat.bucket(bytes.size+44,VaultFormat.MAX_MEDIA)-40)
            val boxed=try { crypto.encrypt(padded,mediaAad(id),key) } finally { padded.fill(0) }
            try { java.io.FileOutputStream(file).use { it.write(boxed);it.fd.sync() };syncMediaDirectory() } finally { boxed.fill(0) }
            fault("media-file-synced")
            val body=VaultFormat.pack { text(id);int(bytes.size);text(mime);bytes(digest) }
            try { db.tx { check(s,a);write(s,k,Row(7,"",logicalId,0,0,0,body,byteArrayOf()),listOf(lookup));fault("media-before-commit");check(s,a) } }
            finally { body.fill(0) }
            committed=true;fault("media-committed");id
        } finally {
            key.fill(0);digest.fill(0)
            if(!committed) { file.delete();syncMediaDirectory() }
        }
    }
    /** Removes the media kept under [logicalId]: its row first, then its file (a crash between leaves only an unnamed padded
     * file, never a row without its file). False when none was kept. */
    @Synchronized fun deleteMedia(s:HistorySession,a:HistoryAccount,logicalId:String):Boolean = material(s,a) { k ->
        VaultFormat.textBound(logicalId,128)
        val existing=read(s,k,token(k,"media",logicalId)) ?: return@material false
        val id=try { val r=existing.second;demand(r.kind==7 && r.logical==logicalId);VaultFormat.Decoder(r.body).text(64) } finally { existing.second.wipe() }
        db.tx { check(s,a);db.remove(existing.first);check(s,a) }
        mediaFile(id).delete();syncMediaDirectory()
        true
    }
    @Synchronized fun readMedia(s:HistorySession,a:HistoryAccount,logicalId:String):ByteArray = material(s,a) { k ->
        val r=read(s,k,token(k,"media",logicalId))?.second ?: throw VaultException(VaultError.UNAVAILABLE)
        val key=mediaKey(k)
        try {
            demand(r.kind==7 && r.logical==logicalId)
            val d=VaultFormat.Decoder(r.body);val id=d.text(64);val size=d.int();d.text(96);val digest=d.bytes(32);d.end()
            val file=mediaFile(id);demand(file.isFile,VaultError.UNAVAILABLE)
            demand(file.length() in 512..VaultFormat.MAX_MEDIA.toLong())
            val padded=crypto.decrypt(file.readBytes(),mediaAad(id),key) ?: throw VaultException(VaultError.CORRUPT)
            val plain=try { crypto.unpad(padded,VaultFormat.MAX_MEDIA) } finally { padded.fill(0) }
            try { demand(plain.size==size && VaultFormat.equal(VaultFormat.digest(plain),digest));check(s,a);plain }
            catch(e:Throwable) { plain.fill(0);throw e }
        } finally { key.fill(0);r.wipe() }
    }
    /** Mint only while open; at most one notification slot. No persisted account mapping. */
    @Synchronized fun receivePermit(s:HistorySession,a:HistoryAccount):InboxPermit = material(s,a) { k ->
        issueInboxPermit(s,a,k,token(k,"inbox"))
    }
    @Synchronized internal fun receiveDmPermit(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):InboxPermit = material(s,a) { k ->
        requireNamespace(s,k,n)
        issueInboxPermit(s,a,k,token(k,"dm-text-inbox-v1"))
    }
    @Synchronized internal fun revokeReceivePermit(p:InboxPermit) {
        // Closing an obsolete handle must not revoke a newly selected slot's write capability.
        if(permit===p)revokePermit()
    }
    private fun issueInboxPermit(s:HistorySession,a:HistoryAccount,k:SlotSecrets,t:String):InboxPermit {
        revokePermit()
        val descriptor=VaultFormat.pack { bytes(slots.binding(s.opened.slot,"inbox-descriptor"));text(a.server);text(a.account);bytes(k.inboxPublic);text(t) }
        val mac=slots.keys.mac(s.opened.slot.alias(VaultKeyRole.WRITER),descriptor)
        return InboxPermit(this,s.opened.slot,a,k.inboxPublic.copyOf(),t,descriptor,mac).also { permit=it }
    }
    private fun checkPermit(p:InboxPermit) {
        available();demand(p.owner===this && permit===p,VaultError.STALE)
        val current=slots.position(p.slot.index)
        demand(current.state==VaultSlots.READY && VaultFormat.equal(current.generation,p.slot.generation) &&
            VaultFormat.equal(current.header,p.slot.header) && current.aliases==p.slot.aliases,VaultError.STALE)
        val canonical=VaultFormat.pack { bytes(slots.binding(p.slot,"inbox-descriptor"));text(p.account.server);text(p.account.account);bytes(p.publicKey);text(p.token) }
        val expected=slots.keys.mac(p.slot.alias(VaultKeyRole.WRITER),canonical)
        try { demand(VaultFormat.equal(canonical,p.descriptor) && VaultFormat.equal(expected,p.mac)) } finally { expected.fill(0);canonical.fill(0) }
    }
    /** Encrypted, UNVERIFIED delivery only. Does not assert sender authenticity or authorize deletion. */
    @Synchronized fun queueLocked(p:InboxPermit,envelope:ByteArray):InboxQueued {
        checkPermit(p);demand(envelope.size in 1..VaultFormat.MAX_ENVELOPE,VaultError.INVALID)
        val id=crypto.randomId()
        val body=VaultFormat.pack { bytes(slots.binding(p.slot,"inbox-row"));text(p.account.server);text(p.account.account);text(id);bytes(envelope) }
        val mac=slots.keys.mac(p.slot.alias(VaultKeyRole.WRITER),body)
        val signed=VaultFormat.pack { bytes(body);bytes(mac) };body.fill(0);mac.fill(0)
        val padded=try { crypto.padded(signed,VaultFormat.bucket(signed.size+52)-48) } finally { signed.fill(0) }
        val box=try { crypto.seal(padded,p.publicKey) } finally { padded.fill(0) }
        return db.tx {
            checkPermit(p)
            // Equality links this bounded inbox only. Tokens have the same shape as ordinary indexes.
            val usage=db.sql.rawQuery("SELECT count(*),coalesce(sum(length(records.box)),0) FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",arrayOf(p.token)).use {
                it.moveToFirst();it.getInt(0) to it.getLong(1)
            }
            demand(usage.first<VaultFormat.INBOX_ROWS && usage.second+box.size<=VaultFormat.INBOX_BYTES,VaultError.FULL)
            db.insert(id,box,listOf(p.token),shared=true);fault("inbox-before-commit");checkPermit(p);InboxQueued(id)
        }
    }
    private data class InboxSource(val id:String,val box:ByteArray,val bytes:Long)
    private fun indexedRows(index:String,limit:Int,maxBox:Int=VaultFormat.MAX_RECORD):List<InboxSource> =
        db.sql.rawQuery("SELECT records.id,CASE WHEN length(records.box)<=? THEN records.box ELSE zeroblob(0) END,length(records.box) FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=? ORDER BY records.rowid LIMIT ?",
            arrayOf(maxBox.toString(),index,limit.toString())).use { c -> buildList {
                while(c.moveToNext())add(InboxSource(c.getString(0),c.getBlob(1),c.getLong(2)))
            } }
    private fun unsealInbox(s:HistorySession,k:SlotSecrets,id:String,boxed:ByteArray):ByteArray {
        val padded=crypto.open(boxed,k.inboxPublic,k.inboxSecret)
        val signed=try { crypto.unpad(padded) } finally { padded.fill(0) }
        var body:ByteArray?=null;var mac:ByteArray?=null;var envelope:ByteArray?=null
        try {
            val d=VaultFormat.Decoder(signed);body=d.bytes(VaultFormat.MAX_RECORD);mac=d.bytes(32);d.end()
            val expected=slots.keys.mac(s.opened.slot.alias(VaultKeyRole.WRITER),body)
            try { demand(VaultFormat.equal(expected,mac)) } finally { expected.fill(0) }
            val b=VaultFormat.Decoder(body);demand(VaultFormat.equal(b.bytes(1024),slots.binding(s.opened.slot,"inbox-row")))
            demand(b.text(256)==k.account.server && b.text(43)==k.account.account && b.text(64)==id)
            envelope=b.bytes(VaultFormat.MAX_ENVELOPE);b.end()
            return envelope.also { envelope=null }
        } finally { signed.fill(0);body?.fill(0);mac?.fill(0);envelope?.fill(0) }
    }
    /** Short, key-scoped preparation only. Sender discovery/network waits happen after leaving this monitor.
     * Bad sealed/binary rows move to bounded encrypted quarantine; lock/key/SQLite failures propagate.
     */
    @Synchronized internal fun dmInboxPage(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,
        device:String,deviceEpoch:Long,limit:Int):List<NativeDmInboxItem> = material(s,a) { k ->
        requireNamespace(s,k,n);demand(limit in 1..32,VaultError.INVALID)
        val output=ArrayList<NativeDmInboxItem>()
        val rows=indexedRows(token(k,"dm-text-inbox-v1"),limit,VaultFormat.MAX_RETAINED_INBOX_BOX)
        try {
            for(source in rows) {
                check(s,a)
                var payload:ByteArray?=null
                var reason=InboxIssueReason.CORRUPT_PAYLOAD
                try {
                    try {
                        payload=unsealInbox(s,k,source.id,source.box)
                        reason=InboxIssueReason.INVALID_ENVELOPE
                        val decoded=DmLockedEnvelopeCodec.decode(payload)
                        demand(decoded.namespace==n.id && decoded.device==device && decoded.epoch==deviceEpoch,VaultError.WRONG_SCOPE)
                        val exact=VaultFormat.utf8(decoded.incoming.envelopeText)
                        try {
                            val hint=DeviceIdentity.parseEnvelope(exact)
                            demand(hint.server==a.server && hint.toAccount==a.account && hint.toDevice==device,VaultError.WRONG_SCOPE)
                        } finally { exact.fill(0) }
                    } catch(e:VaultException) {
                        if(!quarantinable(e))throw e
                        check(s,a)
                        db.tx { check(s,a);db.remove(source.id);quarantine(s,k,source,reason,1)
                            fault("dm-inbox-quarantine-before-commit");check(s,a) }
                        continue
                    } catch(_:com.skammessenger.ratchet.DeviceIdentityException) {
                        check(s,a)
                        db.tx { check(s,a);db.remove(source.id);quarantine(s,k,source,reason,1)
                            fault("dm-inbox-quarantine-before-commit");check(s,a) }
                        continue
                    }
                    output.add(NativeDmInboxItem(this,s,n,source.id,payload!!,VaultFormat.digest(source.box)))
                    payload=null
                } finally { payload?.fill(0) }
            }
            check(s,a);output
        } catch(e:Throwable) { output.forEach { it.close() };throw e }
        finally { rows.forEach { it.box.fill(0) } }
    }
    private fun checkDmInboxItem(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,item:NativeDmInboxItem) {
        check(s,a);demand(item.owner===this && item.session===s && !item.closed,VaultError.STALE)
        demand(item.namespace.id==n.id && item.namespace.intent==n.intent,VaultError.WRONG_SCOPE)
    }
    /** A missing row can only be consumed after canonical receive has independently proved the exact
     * committed duplicate. This supports two concurrent receivers without accepting any new payload.
     */
    private fun consumeDmInbox(s:HistorySession,a:HistoryAccount,k:SlotSecrets,n:HistoryNamespace,item:NativeDmInboxItem) {
        checkDmInboxItem(s,a,n,item);demand(db.sql.inTransaction(),VaultError.INVALID)
        val current=db.sql.rawQuery("SELECT CASE WHEN length(records.box)<=262144 THEN records.box ELSE zeroblob(0) END FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=? AND records.id=?",
            arrayOf(token(k,"dm-text-inbox-v1"),item.id)).use { if(it.moveToFirst())it.getBlob(0) else null } ?: return
        try {
            val digest=VaultFormat.digest(current)
            try { demand(VaultFormat.equal(digest,item.boxDigest),VaultError.CONFLICT) } finally { digest.fill(0) }
            val payload=unsealInbox(s,k,item.id,current)
            try { demand(VaultFormat.equal(payload,item.payload),VaultError.CONFLICT) } finally { payload.fill(0) }
            fault("dm-inbox-before-remove");db.remove(item.id);check(s,a)
        } finally { current.fill(0) }
    }
    @Synchronized internal fun rejectDmInbox(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,item:NativeDmInboxItem) = material(s,a) { k ->
        requireNamespace(s,k,n);checkDmInboxItem(s,a,n,item)
        db.tx {
            val boxed=db.sql.rawQuery("SELECT CASE WHEN length(records.box)<=262144 THEN records.box ELSE zeroblob(0) END FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=? AND records.id=?",
                arrayOf(token(k,"dm-text-inbox-v1"),item.id)).use { if(it.moveToFirst())it.getBlob(0) else null }
            if(boxed!=null)try {
                val digest=VaultFormat.digest(boxed)
                try { demand(VaultFormat.equal(digest,item.boxDigest),VaultError.CONFLICT) } finally { digest.fill(0) }
                db.remove(item.id);quarantine(s,k,InboxSource(item.id,boxed,boxed.size.toLong()),InboxIssueReason.INVALID_ENVELOPE,1)
                fault("dm-inbox-quarantine-before-commit")
            } finally { boxed.fill(0) }
            check(s,a)
        }
    }
    @Synchronized internal fun dmInboxQueued(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):Int = material(s,a) { k ->
        requireNamespace(s,k,n)
        db.sql.rawQuery("SELECT count(*) FROM lookups WHERE token=?",arrayOf(token(k,"dm-text-inbox-v1"))).use { it.moveToFirst();it.getInt(0) }
    }
    private fun quarantinable(e:VaultException):Boolean = e.code in setOf(
        VaultError.CORRUPT,VaultError.INVALID,VaultError.WRONG_SCOPE,VaultError.CONFLICT)
    private fun discarded(s:HistorySession,k:SlotSecrets):Long {
        val row=read(s,k,token(k,"inbox-discarded"))?.second ?: return 0
        return try { demand(row.kind==9);row.sequence } finally { row.wipe() }
    }
    private fun addDiscarded(s:HistorySession,k:SlotSecrets,amount:Int) {
        if(amount==0)return
        val lookup=token(k,"inbox-discarded");val old=read(s,k,lookup)
        val count=old?.second?.let { demand(it.kind==9);it.sequence } ?: 0
        val updated=Row(9,"","",0,minOf(Long.MAX_VALUE-amount,count)+amount,0,byteArrayOf(),byteArrayOf())
        if(old==null)write(s,k,updated,listOf(lookup))
        else try { db.replace(old.first,box(s,k,old.first,updated)) } finally { old.second.wipe() }
    }
    /** Call only inside the transaction that removes the original row. Metadata is slot-encrypted too. */
    private fun quarantine(s:HistorySession,k:SlotSecrets,source:InboxSource,reason:InboxIssueReason,attempts:Int) {
        val keep=source.box.size in 48..VaultFormat.MAX_RETAINED_INBOX_BOX
        val body=VaultFormat.pack { int(reason.ordinal);int(attempts);long(source.bytes) }
        val record=Row(8,"",source.id,0,0,0,body,if(keep)source.box else byteArrayOf())
        val id=crypto.randomId();val encrypted=try { box(s,k,id,record) } finally { body.fill(0) }
        val index=token(k,"inbox-unrecognized")
        val sizes=db.sql.rawQuery("SELECT records.id,length(records.box) FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=? ORDER BY records.rowid",
            arrayOf(index)).use { c -> buildList { while(c.moveToNext())add(c.getString(0) to c.getLong(1)) } }
        var bytes=sizes.sumOf { it.second };var count=sizes.size;var removed=0
        for((oldId,size) in sizes) {
            if(count<VaultFormat.UNRECOGNIZED_ROWS && bytes+encrypted.size<=VaultFormat.UNRECOGNIZED_BYTES)break
            db.remove(oldId);bytes-=size;count--;removed++
        }
        demand(count<VaultFormat.UNRECOGNIZED_ROWS && bytes+encrypted.size<=VaultFormat.UNRECOGNIZED_BYTES,VaultError.FULL)
        db.insert(id,encrypted,listOf(index),shared=true)
        addDiscarded(s,k,removed+if(keep)0 else 1)
    }
    private fun processInbox(s:HistorySession,k:SlotSecrets,source:InboxSource,removeId:String,attempts:Int,
        validate:(ByteArray)->HistoryMessage?):Boolean {
        check(s,k.account)
        var result:HistoryMessage?=null;var envelope:ByteArray?=null
        var reason=InboxIssueReason.CORRUPT_PAYLOAD
        try {
            // Only row/validation failures are quarantined. Keystore, lock, SQLite and injected failures propagate.
            try {
                envelope=unsealInbox(s,k,source.id,source.box)
                val input=envelope.copyOf()
                reason=InboxIssueReason.INVALID_ENVELOPE
                result=try { validate(input) } finally { input.fill(0) }
                if(result==null)reason=InboxIssueReason.UNRECOGNIZED_ENVELOPE
                else demand(VaultFormat.equal(result.envelope,envelope),VaultError.CONFLICT)
            } catch(e:VaultException) {
                if(!quarantinable(e))throw e
                if(e.code==VaultError.CONFLICT)reason=InboxIssueReason.CONFLICTING_MESSAGE
                result?.wipe();result=null
            } catch(e:IllegalArgumentException) {
                result?.wipe();result=null // A native parser can reject an unsupported envelope format.
            }
            if(result!=null) {
                try {
                    db.tx { check(s,k.account);append(s,k,result!!,false);fault("drain-before-remove");db.remove(removeId);check(s,k.account) }
                    return true
                } catch(e:VaultException) {
                    if(e.code!=VaultError.CONFLICT)throw e
                    reason=InboxIssueReason.CONFLICTING_MESSAGE
                }
            }
            db.tx {
                check(s,k.account);db.remove(removeId)
                quarantine(s,k,source,reason,attempts);fault("inbox-quarantine-before-commit");check(s,k.account)
            }
            return false
        } finally { result?.wipe();envelope?.fill(0) }
    }
    /** Native validation only; null is deferred into bounded encrypted quarantine, never an ACK. */
    @Synchronized fun drainInbox(s:HistorySession,a:HistoryAccount,validate:(ByteArray)->HistoryMessage?,limit:Int=32):Int = material(s,a) { k ->
        demand(limit in 1..64,VaultError.INVALID)
        var count=0
        for(source in indexedRows(token(k,"inbox"),limit,VaultFormat.MAX_RETAINED_INBOX_BOX)) {
            if(processInbox(s,k,source,source.id,1,validate))count++
        }
        count
    }
    private fun issue(s:HistorySession,k:SlotSecrets,source:InboxSource):Pair<Row,InboxIssue> {
        val padded=crypto.decrypt(source.box,rowAad(source.id),k.history) ?: throw VaultException(VaultError.CORRUPT)
        val raw=try { crypto.unpad(padded) } finally { padded.fill(0) }
        val r=try { decode(s,k,raw) } finally { raw.fill(0) }
        return try {
            demand(r.kind==8);val d=VaultFormat.Decoder(r.body);val reason=d.int();val attempts=d.int();d.long();d.end()
            demand(reason in InboxIssueReason.values().indices && attempts>0)
            r to InboxIssue(source.id,InboxIssueReason.values()[reason],attempts,r.envelope.isNotEmpty())
        } catch(e:Throwable) { r.wipe();throw e }
    }
    @Synchronized fun inboxIssues(s:HistorySession,a:HistoryAccount):List<InboxIssue> = material(s,a) { k ->
        indexedRows(token(k,"inbox-unrecognized"),VaultFormat.UNRECOGNIZED_ROWS).map { source ->
            val (row,summary)=issue(s,k,source);row.wipe();summary
        }
    }
    @Synchronized fun inboxStatus(s:HistorySession,a:HistoryAccount):InboxStatus = material(s,a) { k ->
        fun count(purpose:String)=db.sql.rawQuery("SELECT count(*) FROM lookups WHERE token=?",arrayOf(token(k,purpose))).use {
            it.moveToFirst();it.getInt(0)
        }
        InboxStatus(count("inbox"),count("inbox-unrecognized"),discarded(s,k))
    }
    /** Explicit bounded retry after new keys/decoder become available; ordinary drain never retries poison rows. */
    @Synchronized fun retryUnrecognized(s:HistorySession,a:HistoryAccount,validate:(ByteArray)->HistoryMessage?,limit:Int=8):Int = material(s,a) { k ->
        demand(limit in 1..64,VaultError.INVALID);var count=0
        for(source in indexedRows(token(k,"inbox-unrecognized"),limit)) {
            check(s,a);val (r,summary)=issue(s,k,source)
            try {
                if(summary.canRetry && processInbox(s,k,InboxSource(r.logical,r.envelope,r.envelope.size.toLong()),source.id,
                    minOf(Int.MAX_VALUE-1,summary.attempts)+1,validate))count++
            } finally { r.wipe() }
        }
        count
    }

    // Kind 14 is local-only kill-token staging; 11..13 remain reserved for Olm state.
    private fun killRotation(s:HistorySession,k:SlotSecrets):Pair<String,KillTokenRotation>? {
        val (id,row)=read(s,k,token(k,"kill-token-rotation-v1")) ?: return null
        try {
            demand(row.kind==14 && row.chat=="kill-token-rotation" && row.logical=="" &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            return id to KillTokenRotation.decode(row.body,k.account)
        } finally { row.wipe() }
    }
    private fun writeKillRotation(s:HistorySession,k:SlotSecrets,id:String?,state:KillTokenRotation) {
        val raw=state.encode()
        try {
            val row=Row(14,"kill-token-rotation","",0,0,0,raw,byteArrayOf())
            if(id==null)write(s,k,row,listOf(token(k,"kill-token-rotation-v1")))
            else db.replace(id,box(s,k,id,row))
        } finally { raw.fill(0) }
    }
    /** Offline staging: journal and sealed pair share one commit. No signatures, network or readiness. */
    @Synchronized fun stageKillTokenRotation(s:HistorySession,a:HistoryAccount,remote:KillTokenServerState):KillTokenProgress =
        material(s,a) { k ->
            demand(remote.scope==a,VaultError.WRONG_SCOPE)
            val result=db.tx {
                val old=killRotation(s,k)
                (old?.second ?: KillTokenRotation.fresh(remote)).use { state ->
                    val previous=state.progress().phase
                    val progress=state.prepare(remote,crypto::random)
                    val snapshot=slots.pool.prepare(previous!=KillTokenPhase.PREPARED && progress.phase==KillTokenPhase.PREPARED)
                    state.poolPair().use { slots.pool.write(s.opened.slot,it,snapshot,hiddenMark(s,k)) }
                    bindKillPublication(s,state,snapshot)
                    writeKillRotation(s,k,old?.first,state);fault("kill-token-journal-written")
                    fault("kill-token-stage-before-commit");check(s,a);slots.pool.recheck(snapshot);progress
                }
            }
            fault("kill-token-stage-committed");result
        }
    /** A conflict is committed as DISPLACED; the caller cannot keep retrying to overwrite another installation. */
    @Synchronized fun observeKillTokenRegistration(s:HistorySession,a:HistoryAccount,remote:KillTokenServerState):KillTokenProgress =
        material(s,a) { k ->
            demand(remote.scope==a,VaultError.WRONG_SCOPE)
            val result=db.tx {
                val (id,state)=killRotation(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                state.use {
                    val progress=it.observe(remote)
                    val snapshot=slots.pool.prepare(false)
                    it.poolPair().use { pair -> slots.pool.write(s.opened.slot,pair,snapshot,hiddenMark(s,k)) }
                    bindKillPublication(s,it,snapshot)
                    writeKillRotation(s,k,id,it);fault("kill-token-journal-written")
                    fault("kill-token-observe-before-commit");check(s,a);slots.pool.recheck(snapshot);progress
                }
            }
            fault("kill-token-observe-committed");result
        }
    @Synchronized fun killTokenProgress(s:HistorySession,a:HistoryAccount):KillTokenProgress? = material(s,a) { k ->
        killRotation(s,k)?.second?.use { it.progress() }
    }

    private fun bindKillPublication(s:HistorySession,state:KillTokenRotation,snapshot:VaultPoolController.Snapshot) {
        val marker=if(state.progress().phase==KillTokenPhase.PREPARED)
            slots.pool.publication(s.opened.slot,state.signingRequest().registrationBytes(),snapshot) else null
        state.bindPublication(marker)
    }
    /** Synchronous native signer only; no network or bridge callback is permitted inside this transaction. */
    @Synchronized fun signPendingKillTokenRegistration(s:HistorySession,a:HistoryAccount,
        sign:(KillTokenSigningRequest)->ByteArray):KillTokenProgress = material(s,a) { k ->
        demand(!db.sql.inTransaction(),VaultError.INVALID)
        val result=db.tx {
            val (id,state)=killRotation(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
            state.use {
                val snapshot=slots.pool.prepare(false);val request=it.signingRequest()
                val marker=slots.pool.publication(s.opened.slot,request.registrationBytes(),snapshot)
                it.requirePublication(marker)
                val before=it.encode()
                var ownedSignature:ByteArray?=null
                try {
                    val signature=it.signature(marker) ?: sign(request)
                    ownedSignature=signature
                    fault("kill-token-sign-produced");check(s,a);slots.pool.recheck(snapshot)
                    demand(VaultFormat.equal(marker,slots.pool.publication(s.opened.slot,request.registrationBytes(),snapshot)),VaultError.STALE)
                    // Even a reentrant native callback cannot overwrite a changed journal.
                    val current=killRotation(s,k) ?: throw VaultException(VaultError.STALE)
                    current.second.use { now ->
                        val raw=now.encode()
                        try { demand(current.first==id && VaultFormat.equal(raw,before),VaultError.STALE) }
                        finally { raw.fill(0) }
                    }
                    demand(crypto.verifyRegistration(request,signature),VaultError.INVALID)
                    it.rememberSignature(marker,signature);writeKillRotation(s,k,id,it)
                    fault("kill-token-sign-before-commit");check(s,a);slots.pool.recheck(snapshot)
                    it.progress()
                } finally { ownedSignature?.fill(0);before.fill(0) }
            }
        }
        fault("kill-token-sign-committed");result
    }
    /** Reads committed bytes only; this is not an authorization to send or a JavaScript export. */
    @Synchronized fun signedKillTokenRegistration(s:HistorySession,a:HistoryAccount):SignedKillTokenRegistration = material(s,a) { k ->
        demand(!db.sql.inTransaction(),VaultError.INVALID)
        db.tx {
            val (_,state)=killRotation(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
            state.use {
                val snapshot=slots.pool.prepare(false);val request=it.signingRequest()
                val marker=slots.pool.publication(s.opened.slot,request.registrationBytes(),snapshot)
                val result=it.signedRegistration(marker)
                demand(crypto.verifyRegistration(request,result.signatureBytes()))
                check(s,a);slots.pool.recheck(snapshot);result
            }
        }
    }

    private fun walletContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context("wallet-custody-v1",
        slots.binding(s.opened.slot,"wallet"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun walletKey(s:HistorySession,k:SlotSecrets)=k.derive(walletContext(s,k.account))
    private fun walletCiphertext(s:HistorySession,k:SlotSecrets):NativeWalletCiphertext? {
        val saved=read(s,k,token(k,"wallet-custody-v1")) ?: return null
        try {
            val row=saved.second
            demand(row.kind==10 && row.chat=="wallet-custody-v1" && row.logical.isEmpty() &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=walletKey(s,k)
            val raw=try { crypto.decrypt(row.body,walletContext(s,k.account),key) ?: throw VaultException(VaultError.CORRUPT) }
                finally { key.fill(0) }
            return try { NativeWalletCustodyCodec.decode(raw) { check(s,s.account) } } finally { raw.fill(0) }
        } finally { saved.second.wipe() }
    }
    private fun persistWalletCiphertext(s:HistorySession,k:SlotSecrets,value:NativeWalletCiphertext) {
        val old=walletCiphertext(s,k)
        if(old!=null)old.use { demand(it.same(value),VaultError.CONFLICT) }
        else {
            val raw=NativeWalletCustodyCodec.encode(value);val key=walletKey(s,k)
            val wrapped=try { crypto.encrypt(raw,walletContext(s,k.account),key) } finally { raw.fill(0);key.fill(0) }
            try { write(s,k,Row(10,"wallet-custody-v1","",0,0,0,wrapped,byteArrayOf()),listOf(token(k,"wallet-custody-v1"))) }
            finally { wrapped.fill(0) }
        }
    }
    /** Explicit native adoption of an already authenticated ciphertext. Immutable, slot/root
     * scoped control, NOT chat history, a wallet creation operation or a source-retirement receipt.
     * Never consults the global wallet or generates a missing wallet/key. Same bytes retry exactly. */
    @Synchronized internal fun storeWalletCiphertext(s:HistorySession,a:HistoryAccount,value:NativeWalletCiphertext,
                                                    acceptCommit:()->Unit={}) = material(s,a) { k ->
        db.tx {
            persistWalletCiphertext(s,k,value)
            fault("wallet-custody-before-commit");check(s,a)
            // A native authenticated source capture must still be valid at durable
            // acceptance. Only atomic acceptance + bounded native guards here;
            // never invoke a UI/system prompt or source-retirement operation.
            acceptCommit();check(s,a)
        }
        fault("wallet-custody-committed")
    }
    /** Borrowed ciphertext stays native; the inner cipher still requires its own system prompt.
     * Lock/account/generation checks surround the loan; absence never falls back to WalletVault. */
    @Synchronized internal fun <T> withWalletCiphertext(s:HistorySession,a:HistoryAccount,use:(NativeWalletCiphertext)->T):T = material(s,a) { k ->
        val value=walletCiphertext(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
        value.use { check(s,a);val result=use(it);check(s,a);result }
    }

    // A v2 account with a SKAM PIN creates its own wallet (there is no v1 wallet to link), sealed
    // by this slot: its custody envelope is AES-GCM under a random seal key kept in this slot (kind 10, "wallet-seal-v1"),
    // never the phone's screen-lock key. The seal key leaves the store only after a fresh check of this account's SKAM PIN
    // (counted like an unlock) or its own SKAM fingerprint record. A custody without this row is a linked v1 wallet (the
    // phone's own confirmation, unchanged).
    private fun walletSealContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context("wallet-seal-v1",
        slots.binding(s.opened.slot,"wallet"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun walletSealRowKey(s:HistorySession,k:SlotSecrets)=k.derive(walletSealContext(s,k.account))
    private fun walletSeal(s:HistorySession,k:SlotSecrets):ByteArray? {
        val saved=read(s,k,token(k,"wallet-seal-v1")) ?: return null
        try {
            val row=saved.second
            demand(row.kind==10 && row.chat=="wallet-seal-v1" && row.logical.isEmpty() &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=walletSealRowKey(s,k)
            val raw=try { crypto.decrypt(row.body,walletSealContext(s,k.account),key) ?: throw VaultException(VaultError.CORRUPT) }
                finally { key.fill(0) }
            if(raw.size!=WALLET_SEAL_BYTES){raw.fill(0);throw VaultException(VaultError.CORRUPT)}
            return raw
        } finally { saved.second.wipe() }
    }
    private fun persistWalletSeal(s:HistorySession,k:SlotSecrets,seal:ByteArray) {
        demand(db.sql.inTransaction() && seal.size==WALLET_SEAL_BYTES,VaultError.INVALID)
        walletSeal(s,k)?.let { it.fill(0);throw VaultException(VaultError.CONFLICT) }
        val key=walletSealRowKey(s,k)
        val wrapped=try { crypto.encrypt(seal,walletSealContext(s,k.account),key) } finally { key.fill(0) }
        try { write(s,k,Row(10,"wallet-seal-v1","",0,0,0,wrapped,byteArrayOf()),listOf(token(k,"wallet-seal-v1"))) }
        finally { wrapped.fill(0) }
        val back=walletSeal(s,k) ?: throw VaultException(VaultError.CORRUPT)
        try { demand(VaultFormat.equal(back,seal)) } finally { back.fill(0) }
    }
    // A linked v1 wallet's sealed copy (2026-10-18): the same recovery under the seal key, kept beside the
    // custody (which stays as linked, with every fingerprint bound to it), kind 10 "wallet-sealed-copy-v1".
    private fun walletSealedCopyContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context("wallet-sealed-copy-v1",
        slots.binding(s.opened.slot,"wallet"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun walletSealedCopyKey(s:HistorySession,k:SlotSecrets)=k.derive(walletSealedCopyContext(s,k.account))
    private fun walletSealedCopy(s:HistorySession,k:SlotSecrets):NativeWalletCiphertext? {
        val saved=read(s,k,token(k,"wallet-sealed-copy-v1")) ?: return null
        try {
            val row=saved.second
            demand(row.kind==10 && row.chat=="wallet-sealed-copy-v1" && row.logical.isEmpty() &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=walletSealedCopyKey(s,k)
            val raw=try { crypto.decrypt(row.body,walletSealedCopyContext(s,k.account),key) ?: throw VaultException(VaultError.CORRUPT) }
                finally { key.fill(0) }
            return try { NativeWalletCiphertext.systemAuthV1(raw) } catch(_:VaultException) { throw VaultException(VaultError.CORRUPT) } finally { raw.fill(0) }
        } finally { saved.second.wipe() }
    }
    /** The linked wallet [expected] (its custody's digest) moves to the SKAM confirmation: its seal key and the sealed copy
     * the wallet process made at a phone-confirmed operation, in one transaction. Only with a SKAM PIN, only over that exact
     * custody, never twice (CONFLICT). The custody, its controls and SDK documents are not touched. */
    @Synchronized internal fun storeWalletReseal(s:HistorySession,a:HistoryAccount,expected:ByteArray,copy:ByteArray,seal:ByteArray) = material(s,a) { k ->
        demand(!pinless(s),VaultError.CONFLICT)
        demand(seal.size==WALLET_SEAL_BYTES,VaultError.INVALID)
        val custody=walletCiphertext(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
        custody.use { it.loan { packed ->
            val digest=VaultFormat.digest(packed)
            try { demand(VaultFormat.equal(digest,expected),VaultError.CONFLICT) } finally { digest.fill(0) }
        } }
        NativeWalletCiphertext.systemAuthV1(copy).use { sealed ->
            db.tx {
                walletSealedCopy(s,k)?.let { it.close();throw VaultException(VaultError.CONFLICT) }
                persistWalletSeal(s,k,seal)
                val key=walletSealedCopyKey(s,k)
                val wrapped=sealed.loan { bytes -> try { crypto.encrypt(bytes,walletSealedCopyContext(s,k.account),key) } finally { key.fill(0) } }
                try { write(s,k,Row(10,"wallet-sealed-copy-v1","",0,0,0,wrapped,byteArrayOf()),listOf(token(k,"wallet-sealed-copy-v1"))) }
                finally { wrapped.fill(0) }
                val back=walletSealedCopy(s,k) ?: throw VaultException(VaultError.CORRUPT)
                back.use { demand(it.same(sealed)) }
                check(s,a)
            }
        }
    }
    /** A sealed wallet's envelope for UNSEAL: the sealed copy of a linked wallet, else the custody of the account's own one. */
    @Synchronized internal fun <T> withWalletSealedEnvelope(s:HistorySession,a:HistoryAccount,use:(NativeWalletCiphertext)->T):T = material(s,a) { k ->
        val value=walletSealedCopy(s,k) ?: walletCiphertext(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
        value.use { check(s,a);val result=use(it);check(s,a);result }
    }
    /** Whether this account's wallet is the SKAM-sealed kind (false: a linked v1 wallet, or none). */
    @Synchronized internal fun walletSealed(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        walletSeal(s,k)?.let { it.fill(0);true } ?: false
    }
    /** Whether this account keeps a wallet at all (its custody ciphertext). */
    @Synchronized internal fun walletPresent(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        walletCiphertext(s,k)?.let { it.close();true } ?: false
    }
    /** A NEW wallet of this account in one transaction: custody, controls with its public
     * addresses and the seal key. Only with a SKAM PIN and never over an existing wallet (or its remnants). The wallet
     * process made the envelope; the store never sees the recovery. External wallets' records went 2026-11-28. */
    @Synchronized internal fun storeSealedWalletCandidate(s:HistorySession,a:HistoryAccount,wallet:NativeWalletCiphertext,
        controls:NativeWalletControlCandidate,seal:ByteArray) = material(s,a) { k ->
        demand(!pinless(s),VaultError.CONFLICT)
        demand(seal.size==WALLET_SEAL_BYTES,VaultError.INVALID)
        walletCiphertext(s,k)?.let { it.close();throw VaultException(VaultError.CONFLICT) }
        walletControlManifest(s,k)?.let { it.close();throw VaultException(VaultError.CONFLICT) }
        walletSeal(s,k)?.let { it.fill(0);throw VaultException(VaultError.CONFLICT) }
        controls.requireScope(a)
        val controlCore=controls.manifestCore()
        try {
            val controlRaw=NativeWalletControlsCodec.manifest(controlCore)
            val controlManifest=try { NativeWalletControlsCodec.parseManifest(controlRaw) } finally { controlRaw.fill(0) }
            controlManifest.use { c ->
                demand(c.account==a,VaultError.WRONG_SCOPE)
                fun current() {
                    check(s,a);controls.requireScope(a)
                    wallet.loan { bytes ->
                        val digest=VaultFormat.digest(bytes)
                        try { demand(VaultFormat.equal(digest,c.fingerprint),VaultError.CONFLICT) }
                        finally { digest.fill(0) }
                    }
                    check(s,a)
                }
                current()
                db.tx {
                    persistWalletControls(s,k,wallet,controls,controlCore,c)
                    fault("wallet-association-before-commit");current()
                    persistWalletSeal(s,k,seal);current()
                }
                fault("wallet-association-committed")
            }
        } finally { controlCore.fill(0) }
    }
    /** The seal key after this account's SKAM PIN (the same check and pauses as the wallet's opening). Caller wipes it. */
    @Synchronized internal fun unsealWalletWithCode(s:HistorySession,a:HistoryAccount,pin:CharArray):ByteArray {
        verifyWalletCode(s,a,pin)
        return material(s,a) { k -> walletSeal(s,k) ?: throw VaultException(VaultError.UNAVAILABLE) }
    }
    /** The seal again without a PIN, only for the broker's PRESENT unseal -
     * which it allows within 60 s of this account's PIN or fingerprint (WalletOpenGate.freshPresence). The PIN above is a
     * presence check, not a key: the seal is read from the open slot the same way. */
    @Synchronized internal fun unsealWalletPresent(s:HistorySession,a:HistoryAccount):ByteArray {
        check(s,a);demand(!pinless(s),VaultError.CONFLICT)
        return material(s,a) { k -> walletSeal(s,k) ?: throw VaultException(VaultError.UNAVAILABLE) }
    }
    // The wallet's own fingerprint wrap (independent review 2026-10-18): kind 10 "wallet-seal-finger-v1" = (alias of a
    // per-use strong-biometric Keystore RSA key, the seal key wrapped by its public half). Only the wrapped seal key reaches
    // the wallet process, never this account's slot-opening record.
    private fun walletFingerContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context("wallet-seal-finger-v1",
        slots.binding(s.opened.slot,"wallet"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun walletFingerRowKey(s:HistorySession,k:SlotSecrets)=k.derive(walletFingerContext(s,k.account))
    /** (record id, alias, wrapped seal key) or null; [bound] gets the fingerprint record's alias the wrap was made under
     * (null for a wrap of QA 2.0.63, which recorded none: it counts as made under another record). */
    private fun walletFingerRow(s:HistorySession,k:SlotSecrets,bound:((String?)->Unit)?=null):Triple<String,String,ByteArray>? {
        val saved=read(s,k,token(k,"wallet-seal-finger-v1")) ?: return null
        try {
            val row=saved.second
            demand(row.kind==10 && row.chat=="wallet-seal-finger-v1" && row.logical.isEmpty() &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=walletFingerRowKey(s,k)
            val raw=try { crypto.decrypt(row.body,walletFingerContext(s,k.account),key) ?: throw VaultException(VaultError.CORRUPT) }
                finally { key.fill(0) }
            try {
                val d=VaultFormat.Decoder(raw);val alias=d.text(64);val wrapped=d.bytes(1024)
                val under=try { d.text(64).also { d.end() } } catch(_:VaultException) {
                    // The two-field form of QA 2.0.63 only.
                    val old=VaultFormat.Decoder(raw);old.text(64);old.bytes(1024).fill(0);old.end();null
                }
                bound?.invoke(under)
                return Triple(saved.first,alias,wrapped)
            } finally { raw.fill(0) }
        } finally { saved.second.wipe() }
    }
    /** The wrap for the wallet process's prompt: (alias, wrapped seal key); UNAVAILABLE unless this account's SKAM fingerprint
     * is on, its wallet is sealed and a wrap with a still valid key exists (otherwise the PIN is asked, and makes one). */
    @Synchronized internal fun walletFingerWrap(s:HistorySession,a:HistoryAccount):Pair<String,ByteArray> = material(s,a) { k ->
        demand(!pinless(s),VaultError.CONFLICT)
        demand(biometricUnlockEnabled(s,a) && slots.keys.deviceUnlocked(),VaultError.UNAVAILABLE)
        walletSeal(s,k)?.fill(0) ?: throw VaultException(VaultError.UNAVAILABLE)
        var under:String?=null
        val row=walletFingerRow(s,k) { under=it } ?: throw VaultException(VaultError.UNAVAILABLE)
        // Made under this account's current fingerprint record, with a still valid key; else the PIN, which makes a new one.
        if(under==null || under!=biometric()?.alias || !com.skammessenger.wallet.WalletFingerKey.usable(row.second)) {
            row.third.fill(0);throw VaultException(VaultError.UNAVAILABLE)
        }
        row.second to row.third
    }
    /** Whether a PIN unseal should (re)make the fingerprint wrap: the fingerprint is on and no usable wrap exists. */
    @Synchronized internal fun walletFingerWrapNeeded(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        if(pinless(s) || !biometricUnlockEnabled(s,a))return@material false
        var under:String?=null
        val row=walletFingerRow(s,k) { under=it } ?: return@material true
        row.third.fill(0);under==null || under!=biometric()?.alias || !com.skammessenger.wallet.WalletFingerKey.usable(row.second)
    }
    /** Stores a new wrap (replacing an old one, whose key is then deleted). [wrapped] must be the seal key under [alias]'s
     * public half; the caller made it right after this account's PIN unseal. Returns the replaced alias, if any. */
    @Synchronized internal fun storeWalletFingerWrap(s:HistorySession,a:HistoryAccount,alias:String,wrapped:ByteArray):String? = material(s,a) { k ->
        demand(!pinless(s) && biometricUnlockEnabled(s,a),VaultError.CONFLICT)
        demand(alias.length in 20..64 && wrapped.size in 1..1024,VaultError.INVALID)
        walletSeal(s,k)?.fill(0) ?: throw VaultException(VaultError.UNAVAILABLE)
        var replaced:String?=null
        db.tx {
            walletFingerRow(s,k)?.let { old -> old.third.fill(0);db.remove(old.first);replaced=old.second }
            val current=biometric()?.alias ?: throw VaultException(VaultError.CONFLICT)
            val raw=VaultFormat.pack { text(alias);bytes(wrapped);text(current) }
            val key=walletFingerRowKey(s,k)
            val sealed=try { crypto.encrypt(raw,walletFingerContext(s,k.account),key) } finally { raw.fill(0);key.fill(0) }
            try { write(s,k,Row(10,"wallet-seal-finger-v1","",0,0,0,sealed,byteArrayOf()),listOf(token(k,"wallet-seal-finger-v1"))) }
            finally { sealed.fill(0) }
            val back=walletFingerRow(s,k) ?: throw VaultException(VaultError.CORRUPT)
            try { demand(back.second==alias && VaultFormat.equal(back.third,wrapped)) } finally { back.third.fill(0) }
            check(s,a)
        }
        replaced
    }
    /** The seal key after the wallet process's prompt unwrapped it with this account's own fingerprint key: [proof] must be
     * that seal key (code attempts are neither counted nor reset). [proof] is wiped by the caller. */
    @Synchronized internal fun unsealWalletWithFinger(s:HistorySession,a:HistoryAccount,proof:ByteArray):ByteArray {
        check(s,a);demand(!pinless(s),VaultError.CONFLICT)
        demand(biometricUnlockEnabled(s,a) && slots.keys.deviceUnlocked(),VaultError.LOCKED)
        return material(s,a) { k ->
            val seal=walletSeal(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
            if(!VaultFormat.equal(seal,proof)){seal.fill(0);throw VaultException(VaultError.LOCKED)}
            seal
        }
    }

    private fun walletControlsContext(s:HistorySession,a:HistoryAccount,logical:String)=VaultFormat.context(
        "wallet-controls-v1",slots.binding(s.opened.slot,"wallet"),VaultFormat.utf8(a.server),
        VaultFormat.utf8(a.account),VaultFormat.utf8(logical))
    private fun walletControlsKey(s:HistorySession,k:SlotSecrets,logical:String)=
        k.derive(walletControlsContext(s,k.account,logical))
    private fun walletControlRow(s:HistorySession,k:SlotSecrets,logical:String):ByteArray? {
        val saved=read(s,k,token(k,"wallet-controls-v1",logical)) ?: return null
        try {
            val row=saved.second
            demand(row.kind==10 && row.chat=="wallet-controls-v1" && row.logical==logical &&
                row.revision==0L && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=walletControlsKey(s,k,logical)
            return try { crypto.decrypt(row.body,walletControlsContext(s,k.account,logical),key)
                ?: throw VaultException(VaultError.CORRUPT) } finally { key.fill(0) }
        } finally { saved.second.wipe() }
    }
    private fun writeWalletControlRow(s:HistorySession,k:SlotSecrets,logical:String,raw:ByteArray) {
        val key=walletControlsKey(s,k,logical)
        val wrapped=try { crypto.encrypt(raw,walletControlsContext(s,k.account,logical),key) }
            finally { key.fill(0) }
        try {
            val id=write(s,k,Row(10,"wallet-controls-v1",logical,0,0,0,wrapped,byteArrayOf()),
                listOf(token(k,"wallet-controls-v1",logical)))
            db.link(token(k,"wallet-controls-collection-v1"),id)
        } finally { wrapped.fill(0) }
    }
    private fun walletControlManifest(s:HistorySession,k:SlotSecrets):NativeWalletControlsCodec.Manifest? {
        val raw=walletControlRow(s,k,"manifest") ?: run {
            // Surviving parts without their manifest are damage, never a new/empty snapshot.
            val remnants=db.sql.rawQuery("SELECT 1 FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=? LIMIT 1",
                arrayOf(token(k,"wallet-controls-collection-v1"))).use { it.moveToFirst() }
            demand(!remnants);return null
        }
        try {
            val manifest=NativeWalletControlsCodec.parseManifest(raw)
            try { demand(manifest.account==k.account,VaultError.WRONG_SCOPE);return manifest }
            catch(e:Throwable){manifest.close();throw e}
        } finally { raw.fill(0) }
    }
    private fun requireWalletFingerprint(s:HistorySession,k:SlotSecrets,expected:ByteArray) {
        val wallet=walletCiphertext(s,k) ?: throw VaultException(VaultError.CORRUPT)
        wallet.use { it.loan { packed ->
            val digest=VaultFormat.digest(packed)
            try { demand(VaultFormat.equal(digest,expected)) } finally { digest.fill(0) }
        } }
    }
    private fun walletControlFamily(s:HistorySession,k:SlotSecrets,manifest:NativeWalletControlsCodec.Manifest,
                                    family:WalletControlFamily):ByteArray {
        val descriptor=manifest.descriptor(family);val bytes=ByteArray(descriptor.length)
        try {
            var offset=0
            for(index in 0 until descriptor.parts) {
                check(s,k.account)
                val raw=walletControlRow(s,k,"${family.code}/$index") ?: throw VaultException(VaultError.CORRUPT)
                val part=try { NativeWalletControlsCodec.parsePart(raw,family,index,
                    minOf(NativeWalletControlsCodec.CHUNK_BYTES,bytes.size-offset)) } finally { raw.fill(0) }
                try { part.copyInto(bytes,offset);offset+=part.size } finally { part.fill(0) }
            }
            demand(offset==bytes.size)
            val digest=VaultFormat.digest(bytes)
            try { demand(VaultFormat.equal(digest,descriptor.digest)) } finally { digest.fill(0) }
            check(s,k.account);return bytes
        } catch(e:Throwable){bytes.fill(0);throw e}
    }
    private fun persistWalletControls(s:HistorySession,k:SlotSecrets,wallet:NativeWalletCiphertext,
        candidate:NativeWalletControlCandidate,core:ByteArray,supplied:NativeWalletControlsCodec.Manifest) {
        demand(db.sql.inTransaction(),VaultError.INVALID)
        val a=k.account
        val old=walletControlManifest(s,k)
        if(old!=null)old.use {
            demand(it.same(core),VaultError.CONFLICT)
            requireWalletFingerprint(s,k,it.fingerprint)
            // Verify EVERY previously committed family; a retry is not a blind receipt.
            for(f in WalletControlFamily.entries)walletControlFamily(s,k,it,f).fill(0)
            persistWalletCiphertext(s,k,wallet)
        } else {
            persistWalletCiphertext(s,k,wallet);fault("wallet-control-wallet-written");check(s,a)
            for(f in WalletControlFamily.entries)candidate.withFamily(f) { bytes ->
                val descriptor=supplied.descriptor(f)
                demand(bytes.size==descriptor.length,VaultError.CONFLICT)
                val digest=VaultFormat.digest(bytes)
                try { demand(VaultFormat.equal(digest,descriptor.digest),VaultError.CONFLICT) }
                finally { digest.fill(0) }
                var offset=0;var index=0
                while(offset<bytes.size) {
                    check(s,a);val n=minOf(NativeWalletControlsCodec.CHUNK_BYTES,bytes.size-offset)
                    val part=bytes.copyOfRange(offset,offset+n)
                    val raw=try { NativeWalletControlsCodec.part(f,index,part) } finally { part.fill(0) }
                    try { writeWalletControlRow(s,k,"${f.code}/$index",raw) } finally { raw.fill(0) }
                    fault("wallet-control-part-written");check(s,a);offset+=n;index++
                }
            }
            val raw=NativeWalletControlsCodec.manifest(core)
            try { writeWalletControlRow(s,k,"manifest",raw) } finally { raw.fill(0) }
            fault("wallet-control-manifest-written");check(s,a)
        }
    }
    /** Immutable native candidate only. Caller must hold its source lease BEFORE entering here
     * when its guards touch legacy files. Does not collect/retire sources, issue a protocol ACK,
     * attest to validation/source ownership, mark cutover or enable ordinary wallet/message use. */
    @Synchronized internal fun storeWalletControlCandidate(s:HistorySession,a:HistoryAccount,
        wallet:NativeWalletCiphertext,candidate:NativeWalletControlCandidate,acceptCommit:()->Unit={}) = material(s,a) { k ->
        candidate.requireScope(a)
        val core=candidate.manifestCore()
        try {
            val encoded=NativeWalletControlsCodec.manifest(core)
            val parsed=try { NativeWalletControlsCodec.parseManifest(encoded) } finally { encoded.fill(0) }
            parsed.use { supplied ->
                wallet.loan { packed ->
                    val digest=VaultFormat.digest(packed)
                    try { demand(VaultFormat.equal(digest,supplied.fingerprint),VaultError.CONFLICT) }
                    finally { digest.fill(0) }
                }
                db.tx {
                    persistWalletControls(s,k,wallet,candidate,core,supplied)
                    fault("wallet-control-before-commit");check(s,a)
                    candidate.requireScope(a);acceptCommit();check(s,a);candidate.requireScope(a)
                }
                fault("wallet-control-committed")
            }
        } finally { core.fill(0) }
    }
    /** Borrowed exact native family, checked and wiped. Missing/corrupt controls never fall
     * back to legacy files. Retained copies/Strings made by the trusted callback cannot be unread. */
    @Synchronized internal fun <T> withWalletControlFamily(s:HistorySession,a:HistoryAccount,
        family:WalletControlFamily,use:(ByteArray)->T):T = material(s,a) { k ->
        val manifest=walletControlManifest(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
        manifest.use {
            requireWalletFingerprint(s,k,it.fingerprint)
            val bytes=walletControlFamily(s,k,it,family)
            try { check(s,a);val result=use(bytes);check(s,a);result } finally { bytes.fill(0) }
        }
    }

    /** Presence of the original encrypted controls only. False is a successful read of
     * absent manifest AND no surviving control rows; it is not absence of a wallet/SDK,
     * a signing grant, an empty journal, repair, or account-disposal evidence. */
    @Synchronized internal fun walletControlsConfigured(s:HistorySession,a:HistoryAccount,
        nativeFault:(Throwable)->Unit):Boolean {
        try {
            return material(s,a) {k ->
                val manifest=walletControlManifest(s,k)
                if(manifest==null)false else manifest.use {
                    requireWalletFingerprint(s,k,it.fingerprint);true
                }
            }
        } catch(original:Throwable) {nativeFault(original);throw original}
    }

    /** Same selected native transaction used by Pot and the four signed outboxes.
     * Only the selected family and manifest change; no collection, repair or source fallback. */
    internal fun <T> useWalletPotJournal(s:HistorySession,a:HistoryAccount,write:Boolean,nativeFault:(Throwable)->Unit,
        use:(ByteArray)->Pair<ByteArray?,T>):T = useWalletControlNative(s,a,WalletControlFamily.POT_JOURNAL,
            write,nativeFault,com.skammessenger.wallet.PotJournal::validateNativeFrame,"wallet-pot",use)

    /** Catalogue only; same complete manifest, fingerprint, transaction, readback and
     * root fault path as the original signed outboxes. No legacy collection/repair. */
    internal fun <T> useWalletCatalog(s:HistorySession,a:HistoryAccount,write:Boolean,
        nativeFault:(Throwable)->Unit,use:(ByteArray)->Pair<ByteArray?,T>):T =
        useWalletControlNative(s,a,WalletControlFamily.CATALOG,write,nativeFault,
            com.skammessenger.wallet.WalletCatalog::validateNativeFrame,"wallet-catalog",use)

    internal fun <T> useWalletSignedOutbox(s:HistorySession,a:HistoryAccount,family:WalletControlFamily,
        write:Boolean,nativeFault:(Throwable)->Unit,validate:(ByteArray)->Unit,use:(ByteArray)->Pair<ByteArray?,T>):T {
        demand(family in setOf(WalletControlFamily.EVM_MAIN_OUTBOX,WalletControlFamily.EVM_TEST_OUTBOX,
            WalletControlFamily.BITCOIN_OUTBOX,WalletControlFamily.TRON_OUTBOX),VaultError.INVALID)
        return useWalletControlNative(s,a,family,write,nativeFault,validate,"wallet-outbox",use)
    }

    /** Native selected-slot pot loan/update only. Requires the existing wallet ciphertext and
     * complete controls; never collects, creates or repairs custody. The callback runs ONCE in
     * this Store's transaction and must be a bounded native codec operation, not reenter Store.
     * Its input is borrowed. A returned replacement is owned here immediately and wiped even
     * on read-only refusal, validation failure, rollback or post-commit failure. Retained copies
     * or Strings made by the callback cannot be unread. This is not SDK/account-drain proof. */
    @Synchronized private fun <T> useWalletControlNative(s:HistorySession,a:HistoryAccount,family:WalletControlFamily,
        write:Boolean,nativeFault:(Throwable)->Unit,validate:(ByteArray)->Unit,faultPrefix:String,
        use:(ByteArray)->Pair<ByteArray?,T>):T {
        var manifest:NativeWalletControlsCodec.Manifest?=null
        var borrowed:ByteArray?=null
        var replacement:ByteArray?=null
        var digest:ByteArray?=null
        var core:ByteArray?=null
        var encoded:ByteArray?=null
        var original:Throwable?=null
        fun remember(e:Throwable) {
            val first=original
            if(first==null) {original=e;nativeFault(e)}
            else nativeHistoryProviderCompensate(first,nativeFault) {throw e}
        }
        try {
            return material(s,a) { k ->
                val result=db.tx {
                    // Keep the first body fault even if the inherited tx's endTransaction throws.
                    try {
                        check(s,a)
                        val current=walletControlManifest(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                        manifest=current
                        requireWalletFingerprint(s,k,current.fingerprint)
                        val collection=token(k,"wallet-controls-collection-v1")
                        fun ownedId(logical:String):String {
                            val lookup=token(k,"wallet-controls-v1",logical)
                            val id=db.sql.rawQuery(
                                "SELECT records.id FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",
                                arrayOf(lookup)).use {
                                demand(it.moveToFirst());val value=it.getString(0);demand(!it.moveToNext());value
                            }
                            try { VaultFormat.id(id) }
                            catch(_:VaultException) { throw VaultException(VaultError.CORRUPT) }
                            // remove(id) cascades ALL links: never grant disposal of a shared row.
                            db.sql.rawQuery("SELECT token FROM lookups WHERE record_id=?",arrayOf(id)).use {
                                var logicalSeen=false;var collectionSeen=false
                                while(it.moveToNext())when(it.getString(0)) {
                                    lookup -> { demand(!logicalSeen);logicalSeen=true }
                                    collection -> { demand(!collectionSeen);collectionSeen=true }
                                    else -> throw VaultException(VaultError.CORRUPT)
                                }
                                demand(logicalSeen && collectionSeen)
                            }
                            return id
                        }
                        fun members(value:NativeWalletControlsCodec.Manifest):Map<String,String> {
                            val ids=linkedMapOf<String,String>();val expected=mutableSetOf<String>()
                            fun add(logical:String) {
                                val id=ownedId(logical);demand(expected.add(id));ids[logical]=id
                            }
                            add("manifest")
                            for(d in value.descriptors)for(index in 0 until d.parts)add("${d.family.code}/$index")
                            val actual=mutableSetOf<String>()
                            db.sql.rawQuery(
                                "SELECT records.id FROM lookups JOIN records ON records.id=lookups.record_id WHERE token=?",
                                arrayOf(collection)).use {
                                while(it.moveToNext()) { demand(actual.size<expected.size);demand(actual.add(it.getString(0))) }
                            }
                            demand(actual==expected);return ids
                        }
                        val priorIds=members(current)
                        // Damage in any existing family is refusal, not a chance to replace it.
                        for(f in WalletControlFamily.entries)if(f!=family)walletControlFamily(s,k,current,f).fill(0)
                        val old=walletControlFamily(s,k,current,family);borrowed=old
                        validate(old)
                        check(s,a)
                        val decision=use(old)
                        val next=decision.first;replacement=next // Retain ownership BEFORE any guard/validation.
                        check(s,a)
                        demand(write || next==null,VaultError.INVALID)
                        if(next!=null) {
                            demand(next.size<=NativeWalletControlCandidate.FAMILY_BYTES,VaultError.FULL)
                            val total=current.descriptors.filter { it.family!=family }.sumOf { it.length.toLong() }+next.size.toLong()
                            demand(total<=NativeWalletControlCandidate.TOTAL_BYTES,VaultError.FULL)
                            validate(next)
                            check(s,a)
                            val nextDigest=VaultFormat.digest(next);digest=nextDigest
                            val nextCore=VaultFormat.pack {
                                int(1);text(current.account.server);text(current.account.account);bytes(current.fingerprint)
                                int(WalletControlFamily.entries.size)
                                for(f in WalletControlFamily.entries) {
                                    val d=current.descriptor(f)
                                    int(f.code);int(if(f==family)next.size else d.length)
                                    bytes(if(f==family)nextDigest else d.digest)
                                }
                            };core=nextCore
                            val nextManifest=NativeWalletControlsCodec.manifest(nextCore);encoded=nextManifest
                            // Recheck disposal authority after the callback; no current-owner lookup.
                            demand(members(current)==priorIds,VaultError.CONFLICT)
                            val unchanged=walletControlManifest(s,k) ?: throw VaultException(VaultError.CORRUPT)
                            unchanged.use {
                                demand(it.account==current.account && VaultFormat.equal(it.fingerprint,current.fingerprint),VaultError.CONFLICT)
                                for(f in WalletControlFamily.entries) {
                                    val before=current.descriptor(f);val after=it.descriptor(f)
                                    demand(before.length==after.length && VaultFormat.equal(before.digest,after.digest),VaultError.CONFLICT)
                                }
                            }
                            for(index in 0 until current.descriptor(family).parts) {
                                check(s,a);db.remove(priorIds.getValue("${family.code}/$index"))
                            }
                            check(s,a);db.remove(priorIds.getValue("manifest"))
                            var offset=0;var index=0
                            while(offset<next.size) {
                                check(s,a);val count=minOf(NativeWalletControlsCodec.CHUNK_BYTES,next.size-offset)
                                val part=next.copyOfRange(offset,offset+count)
                                val raw=try { NativeWalletControlsCodec.part(family,index,part) } finally { part.fill(0) }
                                try { writeWalletControlRow(s,k,"${family.code}/$index",raw) } finally { raw.fill(0) }
                                fault("$faultPrefix-part-written");check(s,a);offset+=count;index++
                            }
                            writeWalletControlRow(s,k,"manifest",nextManifest)
                            val saved=walletControlManifest(s,k) ?: throw VaultException(VaultError.CORRUPT)
                            saved.use {
                                demand(it.same(nextCore));requireWalletFingerprint(s,k,it.fingerprint)
                                val afterIds=members(it)
                                for((logical,id) in priorIds)if(logical!="manifest" && !logical.startsWith("${family.code}/"))
                                    demand(afterIds[logical]==id)
                                val readback=walletControlFamily(s,k,it,family)
                                try { demand(VaultFormat.equal(readback,next)) } finally { readback.fill(0) }
                            }
                        }
                        if(write)fault("$faultPrefix-before-commit")
                        check(s,a);decision.second
                    } catch(e:Throwable) { remember(e);throw e }
                }
                if(write)fault("$faultPrefix-committed")
                check(s,a);result
            }
        } catch(e:Throwable) {
            remember(e);throw original!!
        } finally {
            val bodyFailed=original!=null
            fun clean(action:()->Unit) { try { action() } catch(e:Throwable) { remember(e) } }
            clean { borrowed?.fill(0) }
            clean { replacement?.fill(0) }
            clean { digest?.fill(0) }
            clean { core?.fill(0) }
            clean { encoded?.fill(0) }
            clean { fault("$faultPrefix-cleanup") }
            clean { manifest?.close() }
            if(!bodyFailed)original?.let { throw it }
        }
    }


    private val ACCOUNT_SETTINGS="account-settings-v1"
    private val AUTO_LOCK="auto-lock"
    private val DELETION_REQUESTED="deletion-requested" // markDeletionRequested.
    private val BACKUP_COPY="backup-copy" // The password-sealed key copy.
    private val MAX_BACKUP_COPY=4096
    private val BIOMETRIC_MARKER="biometric"
    private val HIDDEN_MARKER="hidden" // A hidden account (no card, never listed, its own password).
    private val BIOMETRIC="biometric-unlock"
    private val DEVICE="device-unlock" // The opening without a code.
    private val DEVICE_RETIRED="device-unlock-retired" // Keys of replaced device records still to delete (review P2-1).
    private val BACKGROUND="background-unlock" // The background opener.
    private val BACKGROUND_RETIRED="background-unlock-retired" // Keys of replaced background records still to delete.
    private val BACKGROUND_OFF="background-intake-off" // The switch turned off (installation-wide; absent = on).

    private fun identityContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context("account-custody-v1",
        slots.binding(s.opened.slot,"identity"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun identityKey(s:HistorySession,k:SlotSecrets)=k.derive(identityContext(s,k.account))
    private fun accountIdentity(s:HistorySession,k:SlotSecrets):NativeAccountIdentity? {
        val pair=read(s,k,token(k,"account-custody-v1")) ?: return null
        try {
            val row=pair.second
            demand(row.kind==10 && row.chat=="account-custody-v1" && row.logical.isEmpty() && row.revision==0L &&
                row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            val key=identityKey(s,k)
            val raw=try { crypto.decrypt(row.body,identityContext(s,k.account),key) ?: throw VaultException(VaultError.CORRUPT) }
                finally { key.fill(0) }
            try {
                val identity=NativeAccountIdentityCodec.decode(raw)
                try { identity.requireAccount(k.account.account);return identity }
                catch(e:Throwable) { identity.close();throw e }
            } finally { raw.fill(0) }
        } finally { pair.second.wipe() }
    }
    /** A 12-word account's phrase - its 16 bytes of entropy - in
     * a row of its own beside the identity's custody, under its own derived key. Read only by [storeAccountPhrase] and the
     * verified readers ([backupAccountRecoveryVerified], [backupDeviceRecoveryVerified]), never by an opening; a background
     * session's restricted secrets cannot derive its key. Gone with every erasure of the slot, as the identity's row. */
    private fun phraseContext(s:HistorySession,a:HistoryAccount)=VaultFormat.context(PHRASE,
        slots.binding(s.opened.slot,"phrase"),VaultFormat.utf8(a.server),VaultFormat.utf8(a.account))
    private fun accountPhrase(s:HistorySession,k:SlotSecrets):NativeAccountPhrase? {
        val pair=read(s,k,token(k,PHRASE)) ?: return null
        try {
            val row=pair.second
            demand(row.kind==10 && row.chat==PHRASE && row.logical.isEmpty() && row.revision==0L &&
                row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            fault("account-phrase-opened")
            val context=phraseContext(s,k.account);val key=k.derive(context)
            val raw=try { crypto.decrypt(row.body,context,key) ?: throw VaultException(VaultError.CORRUPT) } finally { key.fill(0) }
            try { return NativeAccountPhraseCodec.decode(raw) } finally { raw.fill(0) }
        } finally { pair.second.wipe() }
    }
    private fun freshStart(s:HistorySession,k:SlotSecrets):HistoryFreshStart? {
        val saved=read(s,k,token(k,"fresh-start-v1"))
        if(saved==null) {
            rejectOrphanNamespace(s,k);return null
        }
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat=="fresh-start-v1" && r.logical.isEmpty() && r.revision==0L &&
                r.sequence==0L && r.timestamp==0L && r.envelope.isEmpty())
            val status=FreshStartCodec.decode(r.body)
            if(status.namespaceId!=null)namespaceAnchor(s,k,status)else rejectOrphanNamespace(s,k)
            return status
        } finally { saved.second.wipe() }
    }
    @Synchronized internal fun freshStartStatus(s:HistorySession,a:HistoryAccount):HistoryFreshStart? = material(s,a) { k ->
        val status=freshStart(s,k);check(s,a);status
    }
    /** Captured identity required. Preparation erases NOTHING and does not prove the slot is empty. */
    @Synchronized internal fun prepareFreshStart(s:HistorySession,a:HistoryAccount):HistoryFreshStart = material(s,a) { k ->
        val result=db.tx {
            val identity=accountIdentity(s,k) ?: throw VaultException(VaultError.CORRUPT)
            identity.use { it.requireAccount(a.account) }
            freshStart(s,k)?.let { check(s,a);return@tx it }
            demand(migrationState(s,k)==null,VaultError.CONFLICT)
            for(family in listOf(DmStateFamily.ACCOUNT,DmStateFamily.ENROLLMENT,DmStateFamily.ANCHOR)) {
                val state=read(s,k,token(k,"dm-state-item-v1",family.tag.toString()))
                if(state!=null) { state.second.wipe();throw VaultException(VaultError.CONFLICT) }
            }
            val status=HistoryFreshStart(crypto.randomId(),System.currentTimeMillis())
            val body=FreshStartCodec.encode(status)
            try { write(s,k,Row(10,"fresh-start-v1","",0,0,0,body,byteArrayOf()),listOf(token(k,"fresh-start-v1"))) }
            finally { body.fill(0) }
            fault("fresh-start-before-commit");check(s,a);status
        }
        fault("fresh-start-committed");result
    }

    private fun rejectOrphanNamespace(s:HistorySession,k:SlotSecrets) {
        val orphan=read(s,k,token(k,"history-namespace-v1")) ?: return
        orphan.second.wipe();throw VaultException(VaultError.CORRUPT)
    }
    private fun namespaceAnchor(s:HistorySession,k:SlotSecrets,status:HistoryFreshStart):HistoryNamespaceAnchor {
        val saved=read(s,k,token(k,"history-namespace-v1")) ?: throw VaultException(VaultError.CORRUPT)
        try {
            val r=saved.second
            demand(r.kind==10 && r.chat=="history-namespace-v1" && r.logical.isEmpty() && r.revision==0L &&
                r.sequence==0L && r.timestamp==0L && r.envelope.isEmpty())
            val anchor=HistoryNamespaceCodec.decode(r.body)
            demand(anchor.intent==status.intent && anchor.id==status.namespaceId,VaultError.WRONG_SCOPE)
            return anchor
        } finally { saved.second.wipe() }
    }
    private fun requireNamespace(s:HistorySession,k:SlotSecrets,n:HistoryNamespace):HistoryNamespaceAnchor {
        demand(n.owner===this && n.session===s,VaultError.STALE)
        val status=freshStart(s,k) ?: throw VaultException(VaultError.CORRUPT)
        demand(status.namespaceId!=null,VaultError.CORRUPT)
        val anchor=namespaceAnchor(s,k,status);demand(anchor==n.anchor,VaultError.STALE);return anchor
    }
    /** Owns derived message-only keys. Never use these for slot headers/custody/inbox/control records. */
    private fun namespaceSecrets(s:HistorySession,k:SlotSecrets,n:HistoryNamespaceAnchor):SlotSecrets {
        fun key(role:String)=k.derive(namespaceContext(s,n,role))
        val derived=ArrayList<ByteArray>(3)
        try {
            NAMESPACE_ROLES.forEach { derived.add(key(it)) }
            return SlotSecrets(k.kind,k.account,derived[0],derived[1],derived[2],byteArrayOf(),byteArrayOf(),
                tokens=k.tokens?.child(n.intent.length.toString()+":"+n.intent+"|"+n.id))
        } catch(failure:Throwable) { derived.forEach { it.fill(0) };throw failure }
    }
    @Synchronized internal fun prepareHistoryNamespace(s:HistorySession,a:HistoryAccount):HistoryNamespace = material(s,a) { k ->
        val anchor=db.tx {
            val status=freshStart(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
            if(status.namespaceId!=null)return@tx namespaceAnchor(s,k,status)
            val orphan=read(s,k,token(k,"history-namespace-v1"))
            if(orphan!=null) { orphan.second.wipe();throw VaultException(VaultError.CORRUPT) }
            val n=HistoryNamespaceAnchor(status.intent,crypto.randomId(),System.currentTimeMillis())
            val raw=HistoryNamespaceCodec.encode(n)
            try { write(s,k,Row(10,"history-namespace-v1","",0,0,0,raw,byteArrayOf()),listOf(token(k,"history-namespace-v1"))) }
            finally { raw.fill(0) }
            val saved=read(s,k,token(k,"fresh-start-v1")) ?: throw VaultException(VaultError.CORRUPT)
            val updated=FreshStartCodec.encode(status.copy(namespaceId=n.id))
            try { db.replace(saved.first,box(s,k,saved.first,Row(10,"fresh-start-v1","",0,0,0,updated,byteArrayOf()))) }
            finally { saved.second.wipe();updated.fill(0) }
            fault("namespace-before-commit");check(s,a);n
        }
        fault("namespace-committed");check(s,a);HistoryNamespace(this,s,anchor)
    }
    @Synchronized internal fun openHistoryNamespace(s:HistorySession,a:HistoryAccount):HistoryNamespace = material(s,a) { k ->
        val status=freshStart(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(status.namespaceId!=null,VaultError.UNAVAILABLE)
        HistoryNamespace(this,s,namespaceAnchor(s,k,status))
    }
    /** Read the original signed publication record in the selected namespace. No ACK is inferred
     * from local preparation. A later pinned revocation/burn still wins over the saved publication.
     * [revoked] (2026-11-03, point 25 at a later open): the record must say this phone was removed by another device instead;
     * every other check holds, except that the pinned list may no longer name it active - that is what removed means. */
    private fun requireCutoverEnrollment(records:DmStateRecords,a:HistoryAccount,revoked:Boolean=false) {
        val raw=records.get(DmStateKey(DmStateFamily.ENROLLMENT)) ?: throw VaultException(VaultError.UNAVAILABLE)
        val enrolled=try { DmStateCodec.enrollment(raw,a) } finally { raw.fill(0) }
        try {
            demand(if(revoked)enrolled.stage==DeviceEnrollment.STAGE_REVOKED
                else enrolled.stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED && enrolled.error==null,VaultError.UNAVAILABLE)
            val cert=DeviceIdentity.parseCertificate(enrolled.certBytes)
            demand(cert.expires.isAfter(java.time.Instant.now()),VaultError.LOCKED)
            records.get(DmStateKey(DmStateFamily.BURN,listOf(a.account,enrolled.deviceId,enrolled.epoch.toString())))?.let { burn ->
                try { demand(burn.contentEquals(byteArrayOf(1)),VaultError.CORRUPT);throw VaultException(VaultError.LOCKED) }
                finally { burn.fill(0) }
            }
            records.get(DmStateKey(DmStateFamily.LIST,listOf(a.account)))?.let { signed ->
                try {
                    val (bytes,sig)=DmStateCodec.signed(signed,DeviceIdentity.MAX_LIST_BYTES)
                    try {
                        demand(DeviceIdentity.verify(DmV2Wire.DEVICE_LIST_DOMAIN,bytes,sig,a.account),VaultError.CORRUPT)
                        val pinned=DeviceIdentity.parseDeviceList(bytes)
                        demand(pinned.server==a.server && pinned.account==a.account,VaultError.WRONG_SCOPE)
                        if(pinned.revision==enrolled.listRevision)demand(bytes.contentEquals(enrolled.listBytes),VaultError.CONFLICT)
                        if(pinned.revision>=enrolled.listRevision && !revoked) {
                            try { DeviceIdentity.authorizeDevice(cert,pinned) }
                            catch(_:DeviceIdentityException) { throw VaultException(VaultError.LOCKED) }
                        }
                    } finally { bytes.fill(0) }
                } finally { signed.fill(0) }
            }
        } finally {
            enrolled.deviceSigningSecret.fill(0);enrolled.certBytes.fill(0);enrolled.listBytes.fill(0)
        }
    }
    /** Slot has already proved exact source retirement outside this monitor. The original namespace
     * transaction atomically binds that policy to its existing signed keys-published enrollment. */
    @Synchronized internal fun completeV2Cutover(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):HistoryFreshStart = material(s,a) { k ->
        val anchor=requireNamespace(s,k,n)
        val result=namespaceSecrets(s,k,anchor).use { nativeKeys ->
            runDmTransaction(s,a,nativeKeys,false,{ throw VaultException(VaultError.WRONG_SCOPE) }) { records ->
                requireNamespace(s,k,n)
                val identity=accountIdentity(s,k) ?: throw VaultException(VaultError.CORRUPT)
                identity.use { it.requireAccount(a.account) }
                requireCutoverEnrollment(records,a)
                val status=freshStart(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                demand(status.intent==n.intent && status.namespaceId==n.id,VaultError.STALE)
                val retired=status.retiredAt?.let { status }
                    ?: status.copy(retiredAt=maxOf(status.createdAt,System.currentTimeMillis()))
                if(status.retiredAt==null) {
                    val saved=read(s,k,token(k,"fresh-start-v1")) ?: throw VaultException(VaultError.CORRUPT)
                    try {
                        val updated=FreshStartCodec.encode(retired)
                        try { db.replace(saved.first,box(s,k,saved.first,Row(10,"fresh-start-v1","",0,0,0,updated,byteArrayOf()))) }
                        finally { updated.fill(0) }
                    } finally { saved.second.wipe() }
                }
                fault("v2-cutover-before-commit")
                check(s,a);requireNamespace(s,k,n);requireCutoverEnrollment(records,a)
                demand(freshStart(s,k)==retired,VaultError.CORRUPT)
                retired
            }
        }
        // A failure here cannot roll back a committed fence or re-enable legacy on reopening.
        fault("v2-cutover-committed");check(s,a);result
    }
    @Synchronized internal fun requireV2Cutover(s:HistorySession,a:HistoryAccount,n:HistoryNamespace,
                                                revoked:Boolean=false):HistoryFreshStart = material(s,a) { k ->
        val anchor=requireNamespace(s,k,n)
        namespaceSecrets(s,k,anchor).use { nativeKeys ->
            runDmTransaction(s,a,nativeKeys,false,{ throw VaultException(VaultError.WRONG_SCOPE) }) { records ->
                requireNamespace(s,k,n)
                val status=freshStart(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                demand(status.retiredAt!=null && status.intent==n.intent && status.namespaceId==n.id,VaultError.UNAVAILABLE)
                requireCutoverEnrollment(records,a,revoked);check(s,a);status
            }
        }
    }
    @Synchronized internal fun namespaceDmState(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):NativeDmStateStore = material(s,a) { k ->
        requireNamespace(s,k,n);NativeDmStateStore(this,s,a,n)
    }

    /** Contact metadata belongs only to the prepared native namespace, never the legacy cache. */
    @Synchronized internal fun namespaceContacts(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):NativeContactStore = material(s,a) { k ->
        requireNamespace(s,k,n);NativeContactStore(this,s,a,n)
    }

    /** Notification registration custody uses the same exact slot/server/generation/namespace checks. */
    @Synchronized internal fun namespacePushRoutes(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):NativePushRouteStore = material(s,a) { k ->
        requireNamespace(s,k,n);NativePushRouteStore(this,s,a,n)
    }

    /** Runtime variant: signed keys-published device is rechecked INSIDE every custody transaction. */
    @Synchronized internal fun namespaceEnrolledPushRoutes(s:HistorySession,a:HistoryAccount,n:HistoryNamespace):NativePushRouteStore = material(s,a) { k ->
        requireNamespace(s,k,n);NativePushRouteStore(this,s,a,n,enrolledOnly=true)
    }

    /** Explicit capture only: same identity is idempotent, never overwrites an existing conflicting row. */
    @Synchronized internal fun storeAccountIdentity(s:HistorySession,a:HistoryAccount,identity:NativeAccountIdentity) = material(s,a) { k ->
        identity.requireAccount(a.account)
        db.tx {
            val old=accountIdentity(s,k)
            if(old!=null) old.use { demand(it.same(identity),VaultError.CONFLICT) }
            else {
                // Point 50 (audit 2026-10-13): the key first, so a key failure leaves no unwiped raw identity behind.
                val key=identityKey(s,k)
                val wrapped=try {
                    val raw=NativeAccountIdentityCodec.encode(identity)
                    try { crypto.encrypt(raw,identityContext(s,a),key) } finally { raw.fill(0) }
                } finally { key.fill(0) }
                try { write(s,k,Row(10,"account-custody-v1","",0,0,0,wrapped,byteArrayOf()),listOf(token(k,"account-custody-v1"))) }
                finally { wrapped.fill(0) }
            }
            fault("account-custody-before-commit");check(s,a)
        }
        fault("account-custody-committed")
    }
    /** [phrase] kept for this account - only the phrase whose key is the account's own (INVALID otherwise);
     * the same one again changes nothing, another one is refused (CONFLICT). Nested in the creation's transaction it commits
     * with the account itself. */
    @Synchronized internal fun storeAccountPhrase(s:HistorySession,a:HistoryAccount,phrase:NativeAccountPhrase) = material(s,a) { k ->
        db.tx {
            val identity=accountIdentity(s,k) ?: throw VaultException(VaultError.CORRUPT)
            identity.use { phrase.requireIdentity(it) }
            val old=accountPhrase(s,k)
            if(old!=null) old.use { o -> o.useEntropy { kept -> phrase.useEntropy { e -> demand(java.security.MessageDigest.isEqual(kept,e),VaultError.CONFLICT) } } }
            else {
                val context=phraseContext(s,a);val key=k.derive(context)
                val wrapped=try {
                    val raw=NativeAccountPhraseCodec.encode(phrase)
                    try { crypto.encrypt(raw,context,key) } finally { raw.fill(0) }
                } finally { key.fill(0) }
                try { write(s,k,Row(10,PHRASE,"",0,0,0,wrapped,byteArrayOf()),listOf(token(k,PHRASE))) }
                finally { wrapped.fill(0) }
            }
            fault("account-phrase-before-commit");check(s,a)
        }
    }
    /** Whether this account keeps a phrase of 12 words (nothing of it is decrypted). */
    @Synchronized internal fun accountPhraseKept(s:HistorySession,a:HistoryAccount):Boolean = material(s,a) { k ->
        read(s,k,token(k,PHRASE))?.let { it.second.wipe();true } ?: false
    }
    /** The code check of the recovery readers: the same durable counter and full candidate pass as changeCode. */
    private fun verifyBackupCode(s:HistorySession,a:HistoryAccount,code:CharArray) {
        check(s,a) // Device, exact active session/epoch/header before counting or KDF.
        val counter=attempts();counter.begin() // Outside a rollback transaction, before derivation.
        val bytes=VaultFormat.code(code)
        try {
            val matches=slots.candidates(bytes)
            try {
                demand(matches.size==1 && matches.single().first.index==s.opened.slot.index,VaultError.LOCKED)
                fault("native-backup-code-verified")
                db.tx {
                    check(s,a)
                    counter.succeeded()
                    fault("native-backup-counter-before-commit")
                    check(s,a)
                }
            } finally { matches.forEach { it.second.fill(0) } }
        } finally { bytes.fill(0) }
    }
    /** What the recovery phrase screens open, after the account's code (as backupAccountIdentityVerified):
     * a 12-word account's phrase, or an older account's key (its 24 words). Never in a background session. */
    @Synchronized internal fun backupAccountRecoveryVerified(s:HistorySession,a:HistoryAccount,
        code:CharArray,nativeFault:(Throwable)->Unit):NativeAccountRecovery {
        demand(!s.background,VaultError.WRONG_SCOPE)
        verifyBackupCode(s,a,code)
        return copyRecovery(s,a,nativeFault)
    }
    /** The same for the phone's one account without an opening PIN, after the phone's screen lock (backupDeviceIdentityVerified). */
    @Synchronized internal fun backupDeviceRecoveryVerified(s:HistorySession,a:HistoryAccount,
        nativeFault:(Throwable)->Unit):NativeAccountRecovery {
        demand(!s.background,VaultError.WRONG_SCOPE)
        check(s,a);demand(deviceOpens(s.opened.slot.index),VaultError.CONFLICT);check(s,a)
        return copyRecovery(s,a,nativeFault)
    }
    private fun copyRecovery(s:HistorySession,a:HistoryAccount,nativeFault:(Throwable)->Unit):NativeAccountRecovery {
        var owned:NativeAccountRecovery?=null
        try {
            val result=material(s,a) { k ->
                val identity=accountIdentity(s,k) ?: throw VaultException(VaultError.CORRUPT)
                try {
                    identity.requireAccount(a.account)
                    val phrase=accountPhrase(s,k)
                    if(phrase==null) NativeAccountRecovery.TwentyFour(identity).also { owned=it }
                    else {
                        // A phrase beside another key is a damaged vault, never shown.
                        try { phrase.requireIdentity(identity) } catch(e:Throwable) { phrase.close();throw VaultException(VaultError.CORRUPT) }
                        identity.close()
                        NativeAccountRecovery.Twelve(phrase).also { owned=it }
                    }
                } catch(e:Throwable) { if(owned==null)identity.close();throw e }
            }
            fault("native-recovery-copied")
            check(s,a)
            return result
        } catch(original:Throwable) {
            nativeFault(original)
            nativeHistoryProviderCompensate(original,nativeFault) {owned?.close();Unit}
            throw original
        }
    }
    /** Verify a code against exactly this already-open admission, without unlocking
     * or publishing another session. Same global durable counter and full candidate
     * pass as changeCode; a different account's correct code is simply LOCKED.
     * Caller code is borrowed. Candidate wraps/encoded code always stay local.
     * This native producer owns the copy BEFORE loan cleanup and every postcheck. */
    @Synchronized internal fun backupAccountIdentityVerified(s:HistorySession,a:HistoryAccount,
        code:CharArray,nativeFault:(Throwable)->Unit):NativeAccountIdentity {
        check(s,a) // Device, exact active session/epoch/header before counting or KDF.
        // A 12-word account gives its phrase (backupAccountRecoveryVerified), never its bare key - refused
        // before anything is counted.
        demand(!accountPhraseKept(s,a),VaultError.CONFLICT)
        val counter=attempts();counter.begin() // Outside a rollback transaction, before derivation.
        val bytes=VaultFormat.code(code)
        try {
            val matches=slots.candidates(bytes)
            try {
                demand(matches.size==1 && matches.single().first.index==s.opened.slot.index,VaultError.LOCKED)
                fault("native-backup-code-verified")
                // Only the success reset is rollback-capable. The counted attempt
                // above remains durable when a revocation is observed during reset.
                db.tx {
                    check(s,a)
                    counter.succeeded()
                    fault("native-backup-counter-before-commit")
                    check(s,a)
                }
            } finally { matches.forEach { it.second.fill(0) } }
            var owned:NativeAccountIdentity?=null
            try {
                val result=withAccountIdentity(s,a) {material->
                    material.requireAccount(a.account)
                    material.useKeys {pk,sk->NativeAccountIdentity.copy(pk,sk).also {owned=it}}
                }
                fault("native-backup-copied")
                check(s,a)
                return result
            } catch(original:Throwable) {
                nativeFault(original)
                nativeHistoryProviderCompensate(original,nativeFault) {owned?.close();Unit}
                throw original
            }
        } finally { bytes.fill(0) }
    }
    /** The same copy for the phone's one account without
     * an opening PIN - there is no code to check, so the caller's native screen asked the phone's own screen lock first. Only
     * while this phone's device record opens exactly the open slot (an account with a PIN gives its words only for the PIN). */
    @Synchronized internal fun backupDeviceIdentityVerified(s:HistorySession,a:HistoryAccount,
        nativeFault:(Throwable)->Unit):NativeAccountIdentity {
        check(s,a);demand(deviceOpens(s.opened.slot.index),VaultError.CONFLICT);check(s,a)
        demand(!accountPhraseKept(s,a),VaultError.CONFLICT) // A 12-word account gives its phrase instead.
        var owned:NativeAccountIdentity?=null
        try {
            val result=withAccountIdentity(s,a) {material->
                material.requireAccount(a.account)
                material.useKeys {pk,sk->NativeAccountIdentity.copy(pk,sk).also {owned=it}}
            }
            check(s,a)
            return result
        } catch(original:Throwable) {
            nativeFault(original)
            nativeHistoryProviderCompensate(original,nativeFault) {owned?.close();Unit}
            throw original
        }
    }
    /** Review P2-3: the header code of an account without a PIN, from the seed its recovery phrase gives,
     * so the same phone opens it by the phrase when its device key no longer works. Only a code: opening with it is an
     * ordinary counted code attempt; another account's phrase is simply a wrong code. The caller wipes both. */
    @Synchronized internal fun phraseHeaderCode(seed:ByteArray):CharArray { available();return VaultDeviceRecord.headerCode(seed,slots.install) }
    /** Review P2-3: after [s] opened by its phrase's code (so its header is the derived one: an account without a PIN), a
     * device record that is missing or no longer opens it is replaced by a fresh key's record in one commit, the old key
     * retired - only for the phone's sole account with no duress header, as turning the PIN off requires. Best effort. */
    @Synchronized internal fun repairDevice(s:HistorySession,a:HistoryAccount) {
        check(s,a)
        if(deviceOpens(s.opened.slot.index))return
        db.tx { slots.pool.unconfigured() } // No duress header; the check reads in a transaction (device run 235).
        if(!slots.onlyOccupied(s.opened.slot.index))return
        val old=try { deviceAlias() } catch(_:Exception) { null }
        val key=newDeviceKey()
        var committed=false
        try {
            val sealed=sealDevice(s.opened,key.alias)
            try {
                db.tx {
                    check(s,a)
                    writeDeviceRecord(key,sealed)
                    if(old!=null && old!=key.alias)retireDevice(old)
                    fault("device-repair-before-commit")
                }
                committed=true
            } finally { sealed.fill(0) }
        } finally {
            if(committed) sweepDevice()
            else try { if(deviceAlias()!=key.alias)deviceKeys.delete(key.alias) } catch(_:Exception) { }
        }
    }
    /** Whether the open account [s] is the phone's account without an opening PIN (its record opens this slot). */
    @Synchronized internal fun deviceAccount(s:HistorySession,a:HistoryAccount):Boolean { check(s,a);return deviceOpens(s.opened.slot.index) }

    /** Only native account restoration uses the loan; absence/corruption never falls back to legacy storage. */
    @Synchronized internal fun <T> withAccountIdentity(s:HistorySession,a:HistoryAccount,use:(NativeAccountIdentity)->T):T = material(s,a) { k ->
        val identity=accountIdentity(s,k) ?: throw VaultException(VaultError.CORRUPT)
        identity.use { check(s,a);val result=use(it);fault("account-custody-restored");check(s,a);result }
    }

    // Package 2 staging never creates message/receipt/outbox rows or activates a migrated account.
    private val migrationRun=crypto.randomId()
    private fun migrationState(s:HistorySession,k:SlotSecrets):Pair<String,MigrationState>? {
        val (id,row)=read(s,k,token(k,"migration-current")) ?: return null
        try {
            demand(row.kind==10 && row.chat=="migration-state" && row.revision==0L && row.sequence==0L &&
                row.timestamp==0L && row.envelope.isEmpty())
            val state=MigrationCodec.decode(row.body);demand(row.logical==state.inventory.snapshot)
            return id to state
        } finally { row.wipe() }
    }
    private fun writeMigration(s:HistorySession,k:SlotSecrets,id:String?,state:MigrationState) {
        val raw=MigrationCodec.encode(state)
        try {
            val row=Row(10,"migration-state",state.inventory.snapshot,0,0,0,raw,byteArrayOf())
            if(id==null)write(s,k,row,listOf(token(k,"migration-current")))
            else db.replace(id,box(s,k,id,row))
        } finally { raw.fill(0) }
    }
    private fun sameSnapshot(state:MigrationState,snapshot:String) {
        VaultFormat.id(snapshot);demand(state.inventory.snapshot==snapshot,VaultError.CONFLICT)
    }
    @Synchronized fun beginLocalMigration(s:HistorySession,a:HistoryAccount,inventory:HistoryMigrationInventory):HistoryMigrationProgress =
        material(s,a) { k ->
            demand(freshStart(s,k)==null,VaultError.CONFLICT)
            val frozen=inventory.frozen()
            db.tx {
                val old=migrationState(s,k)
                if(old!=null) {
                    demand(VaultFormat.equal(MigrationCodec.inventory(old.second.inventory),MigrationCodec.inventory(frozen)),
                        VaultError.CONFLICT)
                    old.second.progress()
                } else {
                    val state=MigrationCodec.fresh(frozen,migrationRun)
                    writeMigration(s,k,null,state);fault("migration-begin-before-commit");check(s,a);state.progress()
                }
            }
        }
    @Synchronized fun localMigrationProgress(s:HistorySession,a:HistoryAccount):HistoryMigrationProgress? =
        material(s,a) { k -> migrationState(s,k)?.second?.progress() }

    private fun migrationChunk(s:HistorySession,k:SlotSecrets,snapshot:String,source:HistoryMigrationSource,index:Int):ByteArray {
        val row=read(s,k,token(k,"migration-chunk",snapshot,source.wire.toString(),index.toString()))?.second
            ?: throw VaultException(VaultError.CORRUPT)
        try {
            demand(row.kind==10 && row.logical==snapshot && row.chat=="migration-source:${source.wire}" &&
                row.revision==index.toLong() && row.sequence==0L && row.timestamp==0L && row.envelope.isEmpty())
            return MigrationCodec.decodeChunk(row.body,source,index)
        } finally { row.wipe() }
    }
    /** Contiguous immutable chunks; a lost response can only retry the same snapshot/source/index bytes. */
    @Synchronized fun stageLocalMigrationChunk(s:HistorySession,a:HistoryAccount,snapshot:String,
        source:HistoryMigrationSource,index:Int,payload:ByteArray):HistoryMigrationProgress =
        stageLocalMigrationPage(s,a,snapshot,source,index,listOf(payload))

    /** At most 32 chunks / 2 MiB per FULL commit, rather than one disk flush for each media chunk. */
    @Synchronized fun stageLocalMigrationPage(s:HistorySession,a:HistoryAccount,snapshot:String,
        source:HistoryMigrationSource,firstIndex:Int,payloads:List<ByteArray>):HistoryMigrationProgress {
        demand(payloads.size in 1..32 && payloads.all { it.size in 1..MigrationCodec.MAX_CHUNK },VaultError.INVALID)
        demand(firstIndex in 0 until MigrationCodec.MAX_CHUNKS &&
            payloads.size <= MigrationCodec.MAX_CHUNKS-firstIndex,VaultError.INVALID)
        val copies=payloads.map { it.copyOf() }
        try { return material(s,a) { k ->
            val progress=db.tx {
                val (id,initial)=migrationState(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                sameSnapshot(initial,snapshot)
                val n=source.ordinal;val target=initial.inventory.sources[n]
                demand(firstIndex+copies.size<=target.chunks,VaultError.INVALID)
                var cursor=initial.staged[n];var changed=false
                copies.forEachIndexed { offset,copy ->
                    check(s,a);val index=firstIndex+offset
                    if(index < cursor.chunks) {
                        val old=migrationChunk(s,k,snapshot,source,index)
                        try { demand(VaultFormat.equal(old,copy),VaultError.CONFLICT) } finally { old.fill(0) }
                    } else {
                        demand(initial.phase==HistoryMigrationPhase.STAGING && index==cursor.chunks,VaultError.CONFLICT)
                        val next=MigrationCursor(index+1,cursor.bytes+copy.size,MigrationCodec.advance(source,cursor.digest,index,copy))
                        demand(next.bytes<=target.bytes,VaultError.CONFLICT)
                        if(next.chunks==target.chunks)demand(next.bytes==target.bytes &&
                            VaultFormat.equal(next.digest,target.digest),VaultError.CONFLICT)
                        val raw=MigrationCodec.chunk(source,index,copy)
                        try { write(s,k,Row(10,"migration-source:${source.wire}",snapshot,index.toLong(),0,0,raw,byteArrayOf()),
                            listOf(token(k,"migration-chunk",snapshot,source.wire.toString(),index.toString()))) }
                        finally { raw.fill(0) }
                        cursor=next;changed=true
                    }
                }
                if(changed) {
                    val updated=initial.copy(writerRun=migrationRun,staged=initial.staged.toMutableList().also { it[n]=cursor })
                    writeMigration(s,k,id,updated);fault("migration-chunk-before-commit");check(s,a);updated.progress()
                } else initial.progress()
            }
            fault("migration-chunk-committed");progress
        } } finally { copies.forEach { it.fill(0) } }
    }
    /** Requires a new store instance after staging. Each bounded verification page commits atomically. */
    @Synchronized fun verifyLocalMigrationPage(s:HistorySession,a:HistoryAccount,snapshot:String,limit:Int=32):HistoryMigrationProgress =
        material(s,a) { k ->
            demand(limit in 1..100,VaultError.INVALID)
            db.tx {
                val (id,state)=migrationState(s,k) ?: throw VaultException(VaultError.UNAVAILABLE)
                sameSnapshot(state,snapshot)
                demand(state.writerRun!=migrationRun,VaultError.UNAVAILABLE)
                demand(state.staged.map { it.chunks }==state.inventory.sources.map { it.chunks },VaultError.CONFLICT)
                if(state.phase==HistoryMigrationPhase.VERIFIED)state.progress()
                else {
                    val verified=state.verified.toMutableList();var remaining=limit
                    for(n in state.inventory.sources.indices) {
                        val target=state.inventory.sources[n];var cursor=verified[n]
                        while(cursor.chunks<target.chunks && remaining>0) {
                            check(s,a)
                            val raw=migrationChunk(s,k,snapshot,target.source,cursor.chunks)
                            cursor=try { MigrationCursor(cursor.chunks+1,cursor.bytes+raw.size,
                                MigrationCodec.advance(target.source,cursor.digest,cursor.chunks,raw)) }
                                finally { raw.fill(0) }
                            demand(cursor.bytes<=target.bytes)
                            if(cursor.chunks==target.chunks)demand(cursor.bytes==target.bytes && VaultFormat.equal(cursor.digest,target.digest))
                            remaining--
                        }
                        verified[n]=cursor
                    }
                    val done=verified.map { it.chunks }==state.inventory.sources.map { it.chunks }
                    val updated=state.copy(verified=verified,phase=if(done)HistoryMigrationPhase.VERIFIED else HistoryMigrationPhase.VERIFYING)
                    writeMigration(s,k,id,updated);fault("migration-verify-before-commit");check(s,a);updated.progress()
                }
            }
        }
    /** Native adapters decode source schemas here; no return of raw legacy keys to JavaScript. */
    @Synchronized fun <T> withVerifiedMigrationChunk(s:HistorySession,a:HistoryAccount,snapshot:String,
        source:HistoryMigrationSource,index:Int,use:(ByteArray)->T):T = material(s,a) { k ->
        val state=migrationState(s,k)?.second ?: throw VaultException(VaultError.UNAVAILABLE)
        sameSnapshot(state,snapshot);demand(state.phase==HistoryMigrationPhase.VERIFIED,VaultError.UNAVAILABLE)
        demand(index in 0 until state.inventory.sources[source.ordinal].chunks,VaultError.INVALID)
        val raw=migrationChunk(s,k,snapshot,source,index)
        try { check(s,a);use(raw) } finally { raw.fill(0) }
    }

    /** Semantic adapter for ONE source only. This does not activate a migrated account or authorize retirement/ACK. */
    @Synchronized internal fun importLocalGroupKeyChunk(s:HistorySession,a:HistoryAccount,snapshot:String,index:Int):HistoryChunkImport = material(s,a) { k ->
        demand(freshStart(s,k)==null,VaultError.CONFLICT)
        val state=migrationState(s,k)?.second ?: throw VaultException(VaultError.UNAVAILABLE)
        sameSnapshot(state,snapshot);demand(state.phase==HistoryMigrationPhase.VERIFIED,VaultError.UNAVAILABLE)
        val source=HistoryMigrationSource.GROUP_KEYS
        demand(index in 0 until state.inventory.sources[source.ordinal].chunks,VaultError.INVALID)
        val raw=migrationChunk(s,k,snapshot,source,index)
        var entries:List<MigratedGroupKey> = emptyList();var digest:ByteArray?=null
        try {
            entries=GroupKeyMigrationCodec.decode(raw);val hash=VaultFormat.digest(raw);digest=hash
            val lookup=token(k,"migration-import-v1",snapshot,source.wire.toString(),index.toString())
            val result=db.tx {
                val old=read(s,k,lookup)
                if(old!=null) try {
                    val r=old.second
                    demand(r.kind==10 && r.chat=="migration-group-keys" && r.logical==snapshot && r.revision==index.toLong() &&
                        r.sequence==0L && r.timestamp==0L && r.envelope.isEmpty())
                    val d=VaultFormat.Decoder(r.body);demand(d.int()==1 && d.int()==5 && d.int()==source.wire && d.int()==index)
                    val saved=d.bytes(32)
                    try { demand(VaultFormat.equal(saved,hash) && d.int()==entries.size);d.end() } finally { saved.fill(0) }
                } finally { old.second.wipe() }
                entries.forEach { groupKeyRow(s,k,it.group.toString(),it.version.toLong(),it.key,requireExisting=old!=null) }
                if(old==null) {
                    val body=VaultFormat.pack { int(1);int(5);int(source.wire);int(index);bytes(hash);int(entries.size) }
                    try { write(s,k,Row(10,"migration-group-keys",snapshot,index.toLong(),0,0,body,byteArrayOf()),listOf(lookup)) }
                    finally { body.fill(0) }
                }
                fault("migration-group-keys-before-commit");check(s,a)
                HistoryChunkImport(source,index,entries.size,old!=null)
            }
            fault("migration-group-keys-committed");result
        } finally { entries.forEach { it.wipe() };digest?.fill(0);raw.fill(0) }
    }

    @Synchronized override fun close() {
        if(closed)return
        runCatching { backgroundSealer.shutdownNow() }
        try { lock() } finally {
            dropSecretsCache()
            revokePermit();closed=true
            lifecycleHandler.removeCallbacksAndMessages(null);lockPolicy.clear()
            context.unregisterReceiver(receiver)
            (context.applicationContext as? Application)?.unregisterActivityLifecycleCallbacks(callbacks)
            db.close()
        }
    }
}
