package com.skammessenger

import com.skammessenger.host.*

import org.json.JSONObject
import com.skammessenger.history.*
import com.skammessenger.ratchet.DmV2Wire
import com.skammessenger.calls.SocketCallNotice
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.io.Closeable
import android.os.Looper

/** Direct native text bridge. Disabled ordinary text policy does not load an identity;
 * public Crypto bootstrap separately checks this original Store's verified vacancy.
 * Origin read/recheck is on UI; keys/storage/network run off UI. No caller-supplied account,
 * server, costs, envelope, receipt, flag or slot selection. Errors never expose native exceptions.
 */
/** The pages this process has loaded, and whether an earlier page's open stayed borrowed: a later page can then never open
 * in this process, so it starts SKAM afresh ([restart], set by that later page's load; review 2026-11-01: a clean second
 * page, as the device tests make, must not restart). */
private object PageLoads {
    val count=java.util.concurrent.atomic.AtomicInteger()
    val borrowed=java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile var restart:(()->Unit)?=null
    fun keptBorrowed() { if(borrowed.compareAndSet(false,true))restart?.invoke() }
}
class NativeTextPlugin(): SkamModule() {
    private val operations=com.skammessenger.history.NativeStallWatch.singleThread("text bridge","SKAM text bridge") // a stuck task is logged
    private val cleanup=com.skammessenger.history.NativeStallWatch.singleThread("text cleanup","SKAM text bridge cleanup")
    private var vault:NativeHistoryStore?=null
    private val destroyed=AtomicBoolean(false)
    private val pageEpoch=AtomicLong()
    private val pageBound=AtomicBoolean(false)
    internal val cleanupFailed=AtomicBoolean(false)
    private var fixtureCrypto:CryptoPlugin?=null
    private var fixtureNet:NetPlugin?=null
    private var fixturePush:PushPrivacyPlugin?=null
    /** Borrowed real native providers for UUID instrumentation only. Does not
     * change the product gateway, start SDK/network or manufacture authorization. */
    internal constructor(store:NativeHistoryStore,crypto:CryptoPlugin,net:NetPlugin,push:PushPrivacyPlugin):this() {
        vault=store;fixtureCrypto=crypto;fixtureNet=net;fixturePush=push
    }
    private fun crypto()=fixtureCrypto ?: (runCatching { module(CryptoPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE))
    /** «печатает…» of a native chat (2026-10-21, moved from the page's typing()): one request on its own thread over the
     * signed-in socket; a failure (offline, a closed group) says nothing - the next keystroke tries again. */
    private fun sendTyping(me:String,payload:JSONObject) {
        Thread({ runCatching { net().requestNative(me,payload,5) } },"skam-typing").apply { isDaemon=true }.start()
    }
    private fun net()=fixtureNet ?: (runCatching { module(NetPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE))
    private fun push()=fixturePush ?: (runCatching { module(PushPrivacyPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE))
    private val gateway=NativeDmTextGateway(
        available={ !destroyed.get() && pageBound.get() && NativeDmBridgeWire.ORDINARY_AVAILABLE },
        begin={ code->NativeDmTextAdmission.open(vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it },crypto(),code) },
        finish={ it.finish(net()) },
        nonce={ DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) }) },
        beginBiometric={ authorized->NativeDmTextAdmission.openBiometric(vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it },crypto(),authorized) },
        capturedAvailable={ !destroyed.get() && pageBound.get() && entryPage!=null })
    /** Main, once the activity's modules are made (MainActivity). No page
     * starts any more - what the page's first start and load did is done here, once: the native session starts. */
    fun bindPageLifecycle() {
        check(Looper.myLooper()==Looper.getMainLooper()) { "Bind the native lifecycle on UI" }
        demand(!destroyed.get(),VaultError.UNAVAILABLE)
        if(!pageBound.compareAndSet(false,true))return
        pageStarts=1
        PageFlags.settle()
        linkMain.post {
            StartTiming.mark("activity ready",again=true)
            if(session==null && !destroyed.get())(activity as? MainActivity)?.let { a -> session=NativeSession(a,this@NativeTextPlugin).also { it.start() } }
        }
    }
    /** Main: a fresh native start once the native entry has released (what a fresh page document was before): the earlier session, flows, pads and screens go, the epochs move on, and a new native session starts. */
    internal fun freshStart() {
        if(destroyed.get())return
        session?.close();session=null
        forgetEarlyList()
        lockFlow?.close();lockFlow=null;nativeLocksEpoch=-1L // S6c: nothing of a lock goes on into the next start.
        (activity as? MainActivity)?.nativeEntryPageChanged()
        pageEpoch.incrementAndGet();dispose(gateway.cancelAll())
        // Review 2026-10-20 (2, 4): a new start holds no reference: the codes and the seed go, an open pad closes.
        com.skammessenger.history.NativeTypedCode.drop();com.skammessenger.history.NativeRestorePhrase.drop()
        unlockPad?.close();unlockPad=null
        welcomeScreen?.close();welcomeScreen=null;com.skammessenger.history.NativeSetupPassword.clear()
        noticeDialog?.let { runCatching { it.dismiss() } };noticeDialog=null
        dropEarlyPad();dropNewCodeCarry()
        linkMain.post { if(session==null && !destroyed.get())(activity as? MainActivity)?.let { a -> session=NativeSession(a,this@NativeTextPlugin).also { it.start() } } }
    }
    /** The page's private page (mount, private merged build): a typed status read borrows the store with its own page Use. */
    @Volatile private var entryPage:NativeAccountEntryPrivatePage?=null
    @Volatile private var finishTiming="" // The last first sign-in's native steps (durations only), logged by authenticate.
    /** MainActivity (Java) hands its private page here when NativeText is protected. */
    fun useNativeEntryPage(page:Any) { entryPage=page as NativeAccountEntryPrivatePage }
    private fun submitOperation(task:Runnable):Boolean=try {
        // QA builds name where a task came from, for the lane's slow-task line (NativeStallWatch).
        operations.execute(if(BuildConfig.QA_BUILD)com.skammessenger.history.NativeStallWatch.Named(task,
            com.skammessenger.history.NativeStallWatch.caller("submitOperation","onOperations")) else task);true
    } catch(_:java.util.concurrent.RejectedExecutionException) { false }
    /** The open chat's reads ahead of the queued background work (NativeStallWatch.executeFirst). */
    private fun submitFirst(task:Runnable):Boolean=try {
        com.skammessenger.history.NativeStallWatch.executeFirst(operations,if(BuildConfig.QA_BUILD)com.skammessenger.history.NativeStallWatch.Named(task,
            com.skammessenger.history.NativeStallWatch.caller("submitFirst")) else task);true
    } catch(_:java.util.concurrent.RejectedExecutionException) { false }
    private fun submitCleanup(task:Runnable):Boolean=try { cleanup.execute(task);true } catch(_:java.util.concurrent.RejectedExecutionException) { false }
    /** A tab shown or hidden
     * reads nothing of the store (its ticket's binding only), so it no longer queues behind the text lane's work (a list pass,
     * a chat's history, the intake); one thread keeps a switch's hides and show in their order. */
    private val tabCalls=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-tab-calls").apply { isDaemon=true } }
    /** What waits on the server's answers (askName's cards, refreshLinkPermits' privacy checks): one at a time, off the text
     * lane - a round trip never holds the taps' reads. */
    private val serverAsks=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-server-asks").apply { isDaemon=true } }
    private fun submitServerAsk(task:Runnable):Boolean=try { serverAsks.execute(task);true } catch(_:java.util.concurrent.RejectedExecutionException) { false }
    private fun submitTabCall(task:Runnable):Boolean=try { tabCalls.execute(task);true } catch(_:java.util.concurrent.RejectedExecutionException) { false }

    /** Metadata witness only, captured BEFORE the original Crypto Call claims its
     * already-admitted Use. MainActivity gives both plugins the SAME private page.
     * It creates no new page Call, selected account or bootstrap authorization. */
    internal class OrdinaryIdentitySource internal constructor(
        private val plugin:NativeTextPlugin,private val page:NativeAccountEntryPrivatePage,
        private val pageGeneration:Long,private val textGeneration:Long
    ) {
        internal fun belongsTo(actual:NativeTextPlugin)=plugin===actual
        internal fun requireCurrent() {
            demand(!plugin.destroyed.get() && plugin.pageBound.get() && plugin.entryPage===page,VaultError.LOCKED)
            demand(page.pageEpoch()==pageGeneration && plugin.pageEpoch.get()==textGeneration,VaultError.LOCKED)
        }
    }
    internal fun captureOrdinaryIdentitySource(caller:CryptoPlugin):OrdinaryIdentitySource {
        val actual=activity as? MainActivity ?: throw VaultException(VaultError.UNAVAILABLE)
        val page=entryPage ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(page===actual.nativeEntryPage && crypto()===caller,VaultError.WRONG_SCOPE)
        return OrdinaryIdentitySource(this,page,page.pageEpoch(),pageEpoch.get()).also {it.requireCurrent()}
    }
    /** The synchronous Crypto Call keeps its ORIGINAL Use while this queued work
     * actually returns. Interruption fences publication, but never cancels a future
     * and mistakes that cancellation for the provider's return. No timeout orphan. */
    internal fun <T> withVacantIdentityBootstrap(source:OrdinaryIdentitySource,adding:Boolean=false,publish:(()->Unit)->T):T {
        demand(Looper.myLooper()!=Looper.getMainLooper() &&
            !Thread.currentThread().name.startsWith("SKAM text bridge"),VaultError.UNAVAILABLE)
        demand(source.belongsTo(this),VaultError.WRONG_SCOPE)
        demand(!Thread.currentThread().isInterrupted,VaultError.LOCKED)
        source.requireCurrent()
        val abandoned=AtomicBoolean(false)
        val task=java.util.concurrent.FutureTask {
            val current={ demand(!abandoned.get(),VaultError.LOCKED);source.requireCurrent() }
            current()
            val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also {vault=it}
            store.withVacantIdentityBootstrap(current,adding) {policyCurrent->publish(policyCurrent)}
        }
        val accepted=try {submitOperation(task)} catch(submission:Throwable) {
            // Unknown enqueue-then-throw cannot release this Call while its task
            // might still run. Fence it and retain custody until actual return.
            abandoned.set(true)
            try {awaitOrdinaryIdentityStoreWork(task,abandoned)} catch(actual:Throwable) {
                if(actual!==submission)submission.addSuppressed(IdentityStoreWorkFault(actual))
            }
            throw submission
        }
        demand(accepted,VaultError.UNAVAILABLE) // Original executor's rejected, unaccepted submission.
        return awaitOrdinaryIdentityStoreWork(task,abandoned)
    }
    private class IdentityStoreWorkFault(val nativeError:Throwable):
        RuntimeException("Identity Store work failed",null,false,false)
    /** A typed call's detached cleanup: its Work is forked before the queue and closed only after the actual close returned. */
    private fun disposeHeld(call:NativeAccountEntryNativeTextCall,resource:Closeable?) {
        if(resource==null)return
        val held=call.requireWork().fork()
        val task=Runnable { try { resource.close() } catch(_:Throwable) { cleanupFailed.set(true) } finally { held.close() } }
        if(!submitCleanup(task)) { cleanupFailed.set(true);held.close() }
    }
    private fun dispose(resource:Closeable?) {
        if(resource==null)return
        cleanup.execute { try { resource.close() } catch(_:Throwable) { cleanupFailed.set(true) } }
    }
    private fun reject(call:ModuleCall,error:Throwable) {
        if(call is NativeAccountEntryNativeTextCall) {
            call.requireWork().reply(Result.failure(error));return
        }
        if(isDeviceRevoked(error)) { call.reject(DEVICE_REVOKED_TEXT,"DEVICE_REVOKED");return }
        if((error as? NativeAccountEntryNativeTextIngress.PublicFailure)?.outcome==NativeAccountEntryNativeTextIngress.PublicOutcome.WRONG_CODE) { call.reject("Неверный код","WRONG_CODE");return }
        if(isDeviceRevokedUnconfirmed(error)) { call.reject(DEVICE_REVOKED_UNCONFIRMED_TEXT,"DEVICE_REVOKED_UNCONFIRMED");return }
        val code=(error as? VaultException)?.code ?: VaultError.INVALID
        call.reject(when(code) {
            VaultError.LOCKED->"Откройте приложение кодом ещё раз"
            VaultError.UNAVAILABLE->"Переход на v2 пока не включён"
            VaultError.FULL->"Освободите место в хранилище"
            VaultError.BACKOFF->"Слишком много неверных попыток. Подождите и попробуйте снова"
            // A session or fingerprint choice that no longer matches the vault (e.g. a new fingerprint on the phone).
            VaultError.STALE->"Данные входа изменились. Войдите кодом"
            else->"Не удалось выполнить запрос текста"
        },code.name)
    }
    private fun trusted(call:ModuleCall,action:()->Unit) {
        if(call is NativeAccountEntryNativeTextCall) {
            NativeAccountEntryNativeTextCommon.trusted(call,{
                !destroyed.get() && pageBound.get() && appTrusted()
            },action)
            return
        }
        activity.runOnUiThread {
            if(destroyed.get() || !pageBound.get() || !appTrusted())call.reject("Недоступно","UNAVAILABLE") else action()
        }
    }
    private fun run(call:ModuleCall,action:()->Pair<String,JSONObject>)=trusted(call) { enqueue(call,action) }
    /** [run] ahead of the queued work (NativeStallWatch.executeFirst): a long list pass runs it at its next step. Only for
     * work whose order does not matter. */
    private fun runFirst(call:ModuleCall,action:()->Pair<String,JSONObject>)=trusted(call) { enqueue(call,action,first=true) }
    private fun enqueue(call:ModuleCall,work:()->Pair<String,JSONObject>,finished:()->Unit={},first:Boolean=false) {
        val expectedPage=pageEpoch.get()
        // Which bridge calls are slow, and how much of it waiting on the one text thread.
        val queued=android.os.SystemClock.elapsedRealtime()
        val action:()->Pair<String,JSONObject> = {
            val started=android.os.SystemClock.elapsedRealtime()
            val unwraps=com.skammessenger.history.VaultSlots.unwraps.get();val unwrapNanos=com.skammessenger.history.VaultSlots.unwrapNanos.get()
            try { work() } finally {
                val ended=android.os.SystemClock.elapsedRealtime()
                if(ended-queued>150)try { android.util.Log.w("SKAM","timing: slow "+(call.methodName ?: "call")+" "+(ended-queued)+" ms (waited "+(started-queued)+
                    " ms; keystore "+(com.skammessenger.history.VaultSlots.unwraps.get()-unwraps)+"x "+
                    (com.skammessenger.history.VaultSlots.unwrapNanos.get()-unwrapNanos)/1_000_000+" ms, any thread)") } catch(_:Throwable) { }
            }
        }
        if(call is NativeAccountEntryNativeTextCall) {
            NativeAccountEntryNativeTextCommon.enqueue(call,{ task ->
                try { if(first)com.skammessenger.history.NativeStallWatch.executeFirst(operations,task) else operations.execute(task);true }
                catch(_:java.util.concurrent.RejectedExecutionException) { false }
            },{ !destroyed.get() && pageEpoch.get()==expectedPage },
                { ticket -> gateway.replyCurrent(ticket) },action,finished,{ cleanupFailed.set(true) })
            return
        }
        try { operations.execute {
            try {
                demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                val (ticket,result)=action()
                activity.runOnUiThread {
                    if(!destroyed.get() && pageEpoch.get()==expectedPage && appTrusted() && gateway.replyCurrent(ticket))call.resolve(JSObject(result.toString()))
                    else call.reject("Вход изменился","LOCKED")
                }
            } catch(error:Throwable) { reject(call,error) } finally { finished() }
        } } catch(_:Exception) { finished();call.reject("Недоступно","UNAVAILABLE") }
    }
    /** Entry host only (native, never the page): this plugin's existing store, opened here if needed on its own worker, lent
     * to the host's exact reservation after the page's calls drained, through the retained-loan producer: [hand]
     * receives the fully initialized exact loan inside the producer's START, before its publication and postchecks (the
     * host's pre-retained Lease takes it there; a late or refused loan is closed by that Lease or by the producer's own
     * compensation). The store stays owned here; the loan never closes it. Waits are refused on this plugin's own queues. */
    internal fun lendStoreForEntry(owner:NativeAccountEntryBarrier.Owner,capture:NativeAccountEntryCloseCapture,
                                   hand:(NativeHistoryStore.EntryBorrow)->Unit) {
        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
        val task=java.util.concurrent.FutureTask {
            demand(!destroyed.get(),VaultError.UNAVAILABLE)
            val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
            store.borrowForNativeEntryRetained(owner,capture,{
                Looper.myLooper()!=Looper.getMainLooper() && !Thread.currentThread().name.startsWith("SKAM text bridge")
            },hand)
            Unit
        }
        demand(submitOperation(task),VaultError.UNAVAILABLE)
        try { task.get(15,java.util.concurrent.TimeUnit.SECONDS) }
        catch(error:java.util.concurrent.ExecutionException) { throw error.cause ?: error }
    }
    /** Native startup reads the ORIGINAL Store on its existing queue. A retained page Use
     * precedes enqueue/open and spans the actual result/discard. Occupancy chooses CODE UI
     * only: no account selection, identity publication, product gate or network authorization.
     * Unknown/error is never reported as vacancy. The Host subsequently takes its exact loan. */
    fun checkStoredNativeEntry(decision:java.util.function.Consumer<Boolean>,unavailable:Runnable) {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        val actual=activity as? MainActivity ?: throw VaultException(VaultError.UNAVAILABLE)
        val page=entryPage ?: throw VaultException(VaultError.UNAVAILABLE)
        demand(page===actual.nativeEntryPage,VaultError.WRONG_SCOPE)
        val source=OrdinaryIdentitySource(this,page,page.pageEpoch(),pageEpoch.get())
        source.requireCurrent()
        val use=page.begin(page.pageEpoch()) // BEFORE async work or opening the Store.
        val task=Runnable {
            try {
                use.requireCurrent();source.requireCurrent()
                val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also {vault=it}
                // The first setup of an added account (its one-shot mark) is answered as
                // vacant while there is room, so the native entry makes it beside the accounts there.
                val adding=addingFirstSetup.getAndSet(false)
                val stored=store.hasAccounts() && !(adding && store.roomForAccount()) // Original conservative occupancy, never a public-key selector.
                use.requireCurrent();source.requireCurrent()
                use.postReply({source.requireCurrent();decision.accept(stored)},{})
            } catch(_:Throwable) {
                use.postReply({source.requireCurrent();unavailable.run()},{})
            } finally {use.close()}
        }
        if(!submitOperation(task)) {use.close();throw VaultException(VaultError.UNAVAILABLE)}
    }
    /** Set by Crypto's first setup of an added account, read once by checkStoredNativeEntry. */
    internal val addingFirstSetup=AtomicBoolean(false)
    /** Public ordinary entry remains behind its existing availability gate. */
    fun nativeEntryRequired():Boolean=gateway.isAvailable() && !gateway.hasOpenBinding()
    /** Entry host's cancel request (off Main, after its reservation): the page's text entry is fenced like a reload and
     * its bindings close on this plugin's cleanup queue. */
    internal fun cancelForNativeEntry() { pageEpoch.incrementAndGet();dispose(gateway.cancelAll())
        // With no page the session's welcome relayed the call: its screen ends here (NativeSessionWelcome.entryTaken).
        linkMain.post { session?.entryTaken() } }
    /** Native wallet host only: the open v2 account's slot for the wallet account switch. */
    internal fun <T> withWalletSlot(use:(com.skammessenger.history.NativeAccountSlot)->T):T=gateway.withWalletSlot(use)
    /** Native erasure UI only; no PluginMethod or page-provided authorization. */
    internal fun captureAccountErasure(owner:String):com.skammessenger.history.NativeAccountErasure=
        gateway.captureAccountErasure(owner)
    /** SystemPickerHandoff only, Main, while [activity] is on screen: the vault learns that window (see NativeHistoryStore.noteWindowVisible). */
    internal fun noteWindowVisible(activity:android.app.Activity):Boolean = !destroyed.get() && vault?.noteWindowVisible(activity)==true
    /** SystemPickerHandoff only (never the page): the open v2 account's picker handoff; null when no v2 account is open. Worker. */
    internal fun beginSystemPickerHandoff():com.skammessenger.history.HistoryRemoteAdmission? =
        if(destroyed.get())null else gateway.beginSystemPicker()
    /** Native wallet gift flow only (WalletGiftsV2; never the page, no ticket): the record of a gift
     * from the open v2 account [owner] to [peer], kept and queued before the wallet sends the transfer. */
    /** The open v2 account's PIN state, PIN check and own
     * fingerprint check. Worker threads only (Argon2 and the vault). */
    private class HeldPayoutLine(val id:String,val name:String,val address:String,val amount:Long)
    private class HeldPayout(val owner:String,val space:String,val lines:List<HeldPayoutLine>,val expires:Long)
    private val heldPayouts=HashMap<String,HeldPayout>()
    /** «Пространства» payroll, native only (WalletPlugin.openV2Wallet): the payout [token] names - planned by preparePayout
     * for [owner]'s [space] in the last 10 minutes - taken once, as the wallet's lines [{id,name,address,amount}]; null
     * otherwise. The page only carries the token. */
    fun takePayoutLines(owner:String,space:String,token:String):String? {
        if(destroyed.get())return null
        val held=synchronized(heldPayouts) { synchronized(takenPayouts) {
            val h=heldPayouts.remove(token) ?: return null
            if(h.owner!=owner || h.space!=space || h.expires<android.os.SystemClock.elapsedRealtime())null
            else h.also { takenPayouts[token]=TakenPayout(owner,space,h.lines.associateBy { it.id }) }
        } } ?: return null // A refused one is not live any more: its lines are released at the next payout of its space.
        val a=org.json.JSONArray()
        for(l in held.lines)a.put(JSONObject().put("id",l.id).put("name",l.name).put("address",l.address).put("amount",l.amount.toString()))
        return a.toString()
    }
    /** A payout handed to a wallet visit (its token taken): its lines, and the transaction each got when the wallet kept them. */
    private class TakenPayout(val owner:String,val space:String,val lines:Map<String,HeldPayoutLine>) {
        var open=true;val kept=HashMap<String,String>();val taken=android.os.SystemClock.elapsedRealtime()
    }
    private val takenPayouts=HashMap<String,TakenPayout>()
    /**
     * Money review C1/H1 (2026-10-20): the journal follows what the wallet KEPT, here in the main process, never a screen's
     * report. Called by WalletOutboxesV2 (worker) right before it keeps a payout's batch: every line of the payout [token]
     * must be in it with the planned address and amount, the payout still open (never after it ended - a screen rebuilt
     * meanwhile keeps nothing), and every line still PLANNED; they all move to UNKNOWN with their transaction in one go.
     * Anything else throws: the batch is not kept, nothing is sent.
     */
    fun payoutKept(owner:String,token:String,items:List<PayoutKept>) {
        demand(!destroyed.get(),VaultError.UNAVAILABLE)
        val t=synchronized(takenPayouts) { takenPayouts[token] } ?: throw VaultException(VaultError.LOCKED)
        synchronized(t) {
            demand(t.open && t.owner==owner,VaultError.LOCKED)
            // A wallet visit older than 30 minutes keeps nothing (its lines are released at the next payout of the space).
            demand(android.os.SystemClock.elapsedRealtime()-t.taken<=30*60_000L,VaultError.LOCKED)
            demand(items.map { it.id }.toSet()==t.lines.keys && items.size==t.lines.size,VaultError.INVALID)
            for(i in items) { val l=t.lines.getValue(i.id);demand(l.address==i.to && l.amount==i.amount && i.hash.matches(Regex("[0-9a-f]{64}")),VaultError.INVALID) }
            gateway.withWalletOwner(owner) { it.settlePayout(t.space,items.map { Triple(it.id,com.skammessenger.spaces.PayoutJournal.State.UNKNOWN,it.hash) },
                items.mapNotNull { i -> i.expiration?.let { i.id to it } }.toMap()) }
            for(i in items)t.kept[i.id]=i.hash
        }
    }
    class PayoutKept(val id:String,val hash:String,val to:String,val amount:Long,val expiration:Long?=null)
    /**
     * The payout [token]'s visit ended (WalletPlugin.payoutResult, on a worker): it closes (a later keep is refused); a line
     * the wallet kept and reports sent with that very transaction -> SENT; a kept one otherwise stays UNKNOWN (it may have
     * gone - checked on the chain later, never paid again); a line never kept -> FAILED (nothing could have been sent: the
     * wallet sends only kept transfers), so its person can be paid. Line by line (one refusal never voids the others).
     */
    fun payoutEnded(owner:String,token:String,sent:Map<String,String>) {
        val t=synchronized(takenPayouts) { takenPayouts.remove(token) } ?: return
        synchronized(t) {
            t.open=false
            if(t.owner!=owner)return
            for(id in t.lines.keys) {
                val hash=t.kept[id]
                val move=when { hash==null -> Triple(id,com.skammessenger.spaces.PayoutJournal.State.FAILED,null)
                    sent[id]==hash -> Triple(id,com.skammessenger.spaces.PayoutJournal.State.SENT,hash)
                    else -> null } ?: continue
                runCatching { gateway.withWalletOwner(owner) { it.settlePayout(t.space,listOf(move)) } }
            }
        }
    }
    /** {ticket, space}: the payout lines that went out (SENT, UNKNOWN) checked on the Tron chain: confirmed -> CONFIRMED;
     * executed and failed -> FAILED (the USDT did not move); not seen -> stays. */
    fun checkPayouts(call:ModuleCall)=run(call) {
        spaceKeys(call.data,"ticket","space");val ticket=NativeDmBridgeWire.ticket(call.data);val space=spaceText(call.data,"space")
        val owner=gateway.scope(ticket).account
        val text=gateway.payrollBook(ticket,space)
        var checking=0
        if(text!=null) {
            val journal=try { com.skammessenger.spaces.PayrollWire.decode(text).second } catch(_:Exception) { throw VaultException(VaultError.CORRUPT) }
            // Review 2026-10-20: the newest first (a stuck old line never hides new ones), at most 20, once a minute per space.
            val lines=journal.toCheck().filter { it.tx!=null }.takeLast(20).asReversed()
            val key="$owner/$space";val now=android.os.SystemClock.elapsedRealtime()
            val start=lines.isNotEmpty() && synchronized(payoutChecks) { val last=payoutChecks[key];if(last!=null && now-last<60_000L)false else { payoutChecks[key]=now;true } }
            if(start) { checking=lines.size;payoutChecker.execute { checkOnChain(owner,space,lines) } }
        }
        ticket to JSONObject().put("ticket",ticket).put("checking",checking)
    }
    private val payoutChecks=HashMap<String,Long>()
    private val payoutChecker=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-payout-check") }
    /** The chain's word on [lines] of [owner]'s [space] (a worker, never the text thread): confirmed -> CONFIRMED; executed and
     * failed, or expired without ever landing (its expiration is kept) -> FAILED: the USDT did not move, the person can be
     * paid; not seen yet -> stays. Line by line: one refusal never voids the others. */
    private fun checkOnChain(owner:String,space:String,lines:List<com.skammessenger.spaces.PayoutJournal.Entry>) {
        // The network this build pays salaries on (a QA build: the Nile testnet).
        val client=com.skammessenger.wallet.WalletTronClient.of(com.skammessenger.wallet.WalletTronNet.payouts())
        for(l in lines) {
            if(destroyed.get())return
            val status=runCatching { client.finalStatus(l.tx!!,l.exp) }.getOrNull() ?: continue
            val to=when(status) { "confirmed" -> com.skammessenger.spaces.PayoutJournal.State.CONFIRMED
                "reverted","expired" -> com.skammessenger.spaces.PayoutJournal.State.FAILED;else -> null } ?: continue
            runCatching { gateway.withWalletOwner(owner) { it.settlePayout(space,listOf(Triple(l.id,to,null))) } }
        }
    }
    internal fun walletPinEnabled(owner:String):Boolean = !destroyed.get() && gateway.withWalletOwner(owner) { it.walletPinEnabled() }
    internal fun verifyWalletCode(owner:String,code:CharArray) { demand(!destroyed.get(),VaultError.UNAVAILABLE);gateway.withWalletOwner(owner) { it.verifyWalletCode(code) } }
    internal fun beginWalletBiometric(owner:String):javax.crypto.Cipher { demand(!destroyed.get(),VaultError.UNAVAILABLE);return gateway.withWalletOwner(owner) { it.beginWalletBiometric() } }
    internal fun finishWalletBiometric(owner:String,authorized:javax.crypto.Cipher) { demand(!destroyed.get(),VaultError.UNAVAILABLE);gateway.withWalletOwner(owner) { it.finishWalletBiometric(authorized) } }
    /** Native wallet review only (never the page): the open v2 account's own name for [peer], or null. */
    internal fun walletContactName(owner:String,peer:String):String? =
        if(destroyed.get())null else try { gateway.walletContactName(owner,peer) } catch(_:Throwable) { null }
    internal fun prepareGift(owner:String,peer:String,gift:com.skammessenger.ratchet.DmChatBody.Gift,logicalId:String,createdAt:Long) {
        demand(!destroyed.get(),VaultError.UNAVAILABLE)
        gateway.prepareGift(owner,peer,gift,logicalId,createdAt)
    }
    /** The page's sign-in timing line in the device log, which a QA build's page console
     * does not reach. Durations only: letters, digits, spaces and [],.:- are kept, at most 300 characters. */
    /** «Постоянное соединение» - {on:true|false} turns the phone's own wake channel on or off (KeepAlive);
     * {} only answers {on}. Installation-wide, no account or key involved. */
    fun keepAlive(call:ModuleCall)=trusted(call) {
        val result=try {
            val on=call.data.opt("on")
            if(on is Boolean)KeepAlive.set(context,on) else if(on!=null)throw VaultException(VaultError.INVALID)
            Result.success(JSObject().put("on",KeepAlive.enabled(context)))
        } catch(error:Throwable) { Result.failure(error) }
        if(call is NativeAccountEntryNativeTextCall)call.requireWork().reply(result)
        else result.fold({ call.resolve(it) },{ call.reject(it.message ?: "keep-alive") })
    }
    /** A language chosen for SKAM in Android's own settings («Языки приложений») draws
     * the screens anew in it, as the in-app choice does - the open ones stayed in the old language until a restart. */
    private var shownLanguage:String?=null
    private var languagePickedAt=0L
    override fun handleOnConfigurationChanged(config:android.content.res.Configuration) {
        super.handleOnConfigurationChanged(config)
        val now=runCatching { config.locales[0].toLanguageTag() }.getOrNull() ?: return
        val was=shownLanguage;shownLanguage=now
        if(was==null || was==now || session==null)return
        if(android.os.SystemClock.elapsedRealtime()-languagePickedAt<3000)return // the in-app choice redraws by itself
        val ticket=settingsTicket ?: return
        linkMain.post { if(settingsTicket==ticket)relanguage { settingsTicket==ticket } }
    }
    override fun load() { super.load()
        shownLanguage=runCatching { activity.resources.configuration.locales[0].toLanguageTag() }.getOrNull()
        // Back with nothing left to close takes SKAM behind as Home does, never
        // closing its window - closing it closed the open account (vault?.close below) and the PIN was asked at once, inside
        // the auto-lock time. Added first, so it is called last: every screen's own Back comes before it. The account then
        // locks as after Home: at the auto-lock time or the screen going off.
        if(activity is MainActivity)runCatching { (activity as? androidx.activity.ComponentActivity)?.let { owner ->
            owner.onBackPressedDispatcher.addCallback(owner,object:androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { runCatching { owner.moveTaskToBack(true) } } }) } }
        // Emulator check 2026-11-23: a screen with a typed-in field (Найти пользователя) closing left Android to hand the
        // focus to the window's first field - the chats' search - and every return to SKAM then opened the keyboard by itself.
        // The window's content holder takes such left-over focus instead: no field, no keyboard (a tap still focuses a field).
        if(activity is MainActivity)runCatching { activity.findViewById<android.view.ViewGroup>(android.R.id.content)?.apply {
            isFocusable=true;isFocusableInTouchMode=true;importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if(android.os.Build.VERSION.SDK_INT>=26)defaultFocusHighlightEnabled=false } }
        // The eco mode follows the battery from the start (EcoMode); at its threshold SKAM in front offers it.
        runCatching { com.skammessenger.chats.EcoMode.watch(activity)
            com.skammessenger.chats.EcoMode.onBattery { ecoOfferIfDue() }
            (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.addObserver(androidx.lifecycle.LifecycleEventObserver { _,event ->
                if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME)linkMain.postDelayed({ ecoOfferIfDue() },800) }) }
        // SKAM's own notices instead of Android's toasts follow the screen in front.
        runCatching { com.skammessenger.chats.AppNotice.watch(activity.application) }
        // The message and news channels with SKAM's sound exist from the first start
        // after an update (the old channels' choices carried over), not only from the first notice (MessageSound).
        runCatching { context.getSystemService(android.app.NotificationManager::class.java)?.let { MessageSound.messages(context,it);MessageSound.news(context,it) } }
        // Nothing of SKAM's window
        // is offered to a password manager - the page's hidden forms in the WebView included (the native entry screens and the
        // recovery phrase window already said no for themselves).
        if(android.os.Build.VERSION.SDK_INT>=26) runCatching {
            activity.window?.decorView?.importantForAutofill=android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        // Android builds SKAM's screen again in the same process when the wallpaper's colours, the
        // navigation mode or the SIM change. When the earlier page's open stayed borrowed, the new page said «Не удалось открыть
        // вход» for good (its «Повторить» reloaded into the same refusal): that page starts SKAM afresh instead - now if the
        // earlier one is already known to have kept it, or the moment it reports so.
        // MainActivity's pages only: a test fixture's own Bridge never restarts the process (review 2026-11-01).
        if(activity is MainActivity && PageLoads.count.incrementAndGet()>1) {
            val fired=AtomicBoolean(false)
            val again={ if(fired.compareAndSet(false,true)) { android.util.Log.w("SKAM","an earlier page kept its open: SKAM starts afresh")
                activity?.runOnUiThread { if(!destroyed.get())runCatching { restartApp() } } };Unit }
            // Armed before the check: a report landing in between still restarts (once).
            PageLoads.restart=again
            if(PageLoads.borrowed.get()) { again();return }
        }
        runCatching { KeepAlive.retire(context) };runCatching { SocketCallNotice.hide(context) } // a line left by a killed SKAM
        com.skammessenger.history.DeviceRevokedSignal.listener={ activity?.runOnUiThread { deviceRevoked() };Unit }
        applyTheme();showStartLook();captureLink(activity?.intent) } // The phone's own channel is gone.
    /** Main: another device of the account removed this phone.
     * The open account closes now. On screen SKAM starts again, where the open is refused before any session - «Этот телефон
     * отключён» with the erase offer; out of sight SKAM just ends (never brought up over another app), and its next open meets
     * the same refusal. */
    private fun deviceRevoked() {
        if(destroyed.get() || ending)return
        android.util.Log.w("SKAM","this phone was removed by another device: the account closes")
        runCatching { vault?.lock() }
        val host=activity ?: return
        if(host.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { restartApp();return }
        try { host.finishAndRemoveTask() } catch(_:Throwable) { };android.os.Process.killProcess(android.os.Process.myPid())
    }
    /** Before the page loads (plugins load first) - the page's start
     * screen gets the theme's start colours, Android 13+ the next start's splash, and the native screens' switches, sliders,
     * cursor and selection the theme's accent (BridgeActivity has set its own theme by now; MainActivity is a pinned file). */
    private fun applyTheme() {
        val host=activity ?: return
        runCatching { com.skammessenger.chats.SkamTheme.launchCookie(host) }
        runCatching { com.skammessenger.chats.SkamTheme.splash(host,com.skammessenger.chats.SkamTheme.chosen(host)) }
        runCatching { host.theme.applyStyle(com.skammessenger.chats.SkamTheme.controls(host),true) }
    }
    init {
        // QA builds: the notification previews' format checked on this phone's own libsodium at each start (crypto only).
        // QA builds are not debuggable (BuildConfig.DEBUG false), so QA_BUILD alone: with DEBUG too it never ran (S23 2026-10-25).
        if(BuildConfig.QA_BUILD)Thread({ android.util.Log.w("SKAM","preview self-test: "+com.skammessenger.ratchet.PushPreviewSelfTest.run()) },
            "skam-preview-selftest").apply { isDaemon=true }.start()
    }
    // ---- V2 app links (the inventory 2026-10-21: deeplink.js ran for v1 only) ----
    /** A group invite link the phone opened the app with, kept (in memory only) until an account is open to ask about it. */
    @Volatile private var pendingLink:String?=null
    /** The account open now for links (armGroupLinks): a link arriving while it is open is asked about at once. */
    @Volatile private var linkContext:Triple<String,String,()->Boolean>?=null
    override fun handleOnNewIntent(intent:android.content.Intent) { super.handleOnNewIntent(intent);callPressed(intent);captureLink(intent);offerPendingLink() }
    private fun captureLink(intent:android.content.Intent?) {
        val uri=intent?.takeIf { it.action==android.content.Intent.ACTION_VIEW && it.flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY==0 }?.data ?: return
        if(uri.scheme!="https" || uri.host!="app.skammessenger.com")return
        val path=uri.path?.trimEnd('/')
        // A profile link /u/#nikson (deeplink.js, v1 only until now): the nickname, @ or not, any case - or a short SKAM ID
        // (/u/#K7M2QX), which the find screen looks up as a code first.
        if(path=="/u") { val h=(uri.fragment ?: return).trim().removePrefix("@").lowercase()
            if(!Regex("^[a-z0-9_]{5,32}$").matches(h))return
            pendingLink="u:$h";runCatching { intent.data=null };return }
        if(path!="/g")return
        pendingLink=uri.toString().take(256)
        runCatching { intent.data=null } // taken: a recreated activity does not ask again
    }
    /** Main: a tapped message notice's chat (MainActivity.takePendingChat: only chats this phone posted a notice for) opens
     * once the account is open - the page took it before. */
    private fun openPendingChat() {
        val (ticket,me,current)=linkContext ?: return
        if(!current() || destroyed.get())return
        val chat=MainActivity.takePendingChat() ?: return
        when {
            chat.startsWith("dm:") -> mountNativeChat(ticket,me,current,peer=chat.removePrefix("dm:"))
            // Review 2026-11-13: only a group of this account's own directory (push.js asked S.groups.has(N)); read off Main.
            chat.startsWith("group:") -> chat.removePrefix("group:").toLongOrNull()?.let { g ->
                Thread({
                    val member=runCatching { gateway.groupList(ticket).any { it.group==g } }.getOrDefault(false)
                    linkMain.post { if(member && current() && !destroyed.get())mountNativeChat(ticket,me,current,group=g) }
                },"skam-pending-chat").apply { isDaemon=true }.start()
            }
        }
    }
    private fun offerPendingLink() {
        openPendingChat()
        val (ticket,me,current)=linkContext ?: return
        val link=pendingLink ?: return
        linkMain.post {
            if(!current() || pendingLink!==link)return@post
            pendingLink=null
            if(link.startsWith("u:")) { showFindUser(ticket,me,current);findUser?.prefill(link.removePrefix("u:"));return@post }
            if(!openGroupLink(ticket,me,current,link))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.join_unavailable),long=true)
        }
    }
    /** The kept list drawn at once (StartSnapshot), off
     * Main for the read; never with the phone's lock screen up or for a signed-out account. */
    private fun showStartLook() {
        val power=context.getSystemService(android.os.PowerManager::class.java)
        val keyguard=context.getSystemService(android.app.KeyguardManager::class.java)
        if(power?.isInteractive!=true || keyguard?.isKeyguardLocked==true)return
        activity.runOnUiThread { if(!destroyed.get() && !activity.isFinishing)com.skammessenger.chats.StartSnapshot.newActivity(activity) }
        // The splash's S goes on at once - before the page paints its own start
        // screen (it lost that race on a cold start: a black screen, «Запускаем SKAM», black again) - until the first screen.
        activity.runOnUiThread { if(!destroyed.get() && !activity.isFinishing)com.skammessenger.chats.StartSnapshot.showBrand(activity) }
        // On the vault's own thread (the opening without a code reads the same store right after): shown only while the
        // device record it was kept under is still the vault's and ready (review 2026-10-21: never before a PIN).
        submitOperation(Runnable {
            val kept=com.skammessenger.chats.StartSnapshot.read(context)
            if(kept==null) {
                val early=runCatching { earlyPadWanted() }.getOrDefault(false)
                activity.runOnUiThread { if(!destroyed.get() && !activity.isFinishing) { if(early)showEarlyPad() else com.skammessenger.chats.StartSnapshot.showBrand(activity) } }
                return@Runnable
            }
            val tag=com.skammessenger.history.NativeSignedOut.tag(kept.first)
            if(com.skammessenger.history.NativeSignedOut.cards(context).any { it.tag==tag && it.signedOut })return@Runnable
            val ok=runCatching { val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
                store.deviceRecordAlias()==kept.second && store.deviceOpenReady() }.getOrDefault(false)
            activity.runOnUiThread {
                if(destroyed.get() || activity.isFinishing)return@runOnUiThread
                if(ok)com.skammessenger.chats.StartSnapshot.show(activity,kept.third) else com.skammessenger.chats.StartSnapshot.showBrand(activity)
            }
        })
    }
    // The code pad at once, before the page; what is typed waits here (wiped
    // after 30 s) for the page's own openPad, which then opens with it at once - or takes over the pad still open.
    private var earlyPad:com.skammessenger.history.NativeUnlockPad?=null
    private var earlyCode:CharArray?=null
    private var earlyHandoff:((CharArray?)->Unit)?=null
    /** The PIN just made - turned on or changed, which ends the entry - opens
     * the session that starts again right after, once, at its first pad: no third typing of a PIN typed twice a moment ago.
     * Main only; never the page; wiped when used, after 15 s, at a fresh start and when SKAM closes. */
    private var newCodeCarry:CharArray?=null
    private fun carryNewCode(code:CharArray) {
        newCodeCarry?.fill(' ');newCodeCarry=code
        activity.window.decorView.postDelayed({ if(newCodeCarry===code) { code.fill(' ');newCodeCarry=null } },15_000)
    }
    private fun dropNewCodeCarry() { newCodeCarry?.fill(' ');newCodeCarry=null }
    private var pageStarts=0
    /** Operations thread: one visible account opened by its PIN, nothing else first (no fingerprint, no pause, no sign-out). */
    private fun earlyPadWanted():Boolean {
        val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
        if(!store.hasAccounts() || store.deviceUnlockOffered() || store.biometricUnlockOffered() || store.unlockWait()>0)return false
        if(com.skammessenger.history.NativeSignedOut.cards(context).any { it.signedOut })return false
        // Exactly one visible card (review 2026-10-26): none is a new phone's welcome (variant А), never a pad first.
        return accountCards(true).length()==1
    }
    /** Main thread. */
    private fun showEarlyPad() {
        if(earlyPad!=null || unlockPad!=null || destroyed.get())return
        val pad=com.skammessenger.history.NativeUnlockPad(activity,false);earlyPad=pad
        com.skammessenger.chats.StartSnapshot.showBrand(activity);com.skammessenger.chats.StartSnapshot.holdBrand()
        pad.show(null,{ code ->
            if(earlyPad===pad)earlyPad=null
            val handoff=earlyHandoff;earlyHandoff=null
            if(handoff!=null) handoff(code)
            else {
                earlyCode?.fill('\u0000');earlyCode=code
                activity.window.decorView.postDelayed({ if(earlyCode===code) { code.fill('\u0000');earlyCode=null } },30_000)
                com.skammessenger.chats.StartSnapshot.showBrand(activity) // Opening: the stroke, not the page's card.
            }
        },{ if(earlyPad===pad)earlyPad=null;val handoff=earlyHandoff;earlyHandoff=null
            if(handoff==null)com.skammessenger.chats.StartSnapshot.dropBrand();handoff?.invoke(null) },screen=true,cancelable=false,stay=true)
    }
    /** Main thread: the start went elsewhere (no code asked): the early pad and any typed code go. */
    private fun dropEarlyPad() {
        // A pad the page took over answers its call as cancelled first (review 2026-10-21: never left without one).
        if(earlyHandoff!=null) unlockPad?.let { p -> unlockPad=null;p.close() }
        earlyHandoff=null;earlyPad?.let { p -> earlyPad=null;p.close() }
        earlyCode?.fill('\u0000');earlyCode=null
    }
    /** {request?} - this app's notification permission,
     * "granted" or "denied". With request: Android's own question; after a refusal Android no longer asks about, the app's
     * notification settings open instead (the person allows it there). The V2 page had no way to ask: its push module is a
     * legacy (v1) path and a stub in QA builds. */
    fun notifications(call:ModuleCall)=trusted(call) {
        fun state()=if(androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (android.os.Build.VERSION.SDK_INT<33 || androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)==
                android.content.pm.PackageManager.PERMISSION_GRANTED))"granted" else "denied"
        if(call !is NativeAccountEntryNativeTextCall) { call.resolve(JSObject().put("state",state()));return@trusted }
        val held=call.requireWork().fork()
        val answered=AtomicBoolean(false)
        val answer={ s:String ->
            if(answered.compareAndSet(false,true)) try {
                held.postMain({ child -> call.inWork(child) { call.requireWork().reply(Result.success(JSObject().put("state",s))) } },{ })
            } catch(_:Throwable) { } finally { held.close() }
        }
        if(state()=="granted" || call.data.opt("request")!=true) { answer(state());return@trusted }
        val owner=activity as? androidx.activity.ComponentActivity ?: run { answer(state());return@trusted }
        val settings={ runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,activity.packageName).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        activity.runOnUiThread {
            // Below Android 13 there is no question to ask: notifications turned off are turned on in the settings.
            if(android.os.Build.VERSION.SDK_INT<33) { settings();answer(state());return@runOnUiThread }
            SystemPickerHandoff.begin(this,owner) { ending ->
                var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
                launcher=owner.activityResultRegistry.register("skam-notifications-"+(++chatPhotoPicks),
                    androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
                    ending.end();launcher?.unregister()
                    if(!ok && !owner.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS))settings()
                    answer(state())
                }
                try { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch(_:Throwable) { ending.end();launcher.unregister();answer(state()) }
            }
        }
    }
    fun timing(call:ModuleCall)=trusted(call) {
        val line=call.data.optString("line","").take(300).filter { it.isLetterOrDigit() || it in " ()[],.:-" }
        try { android.util.Log.w("SKAM","timing: page "+line) } catch(_:Throwable) { }
        if(call is NativeAccountEntryNativeTextCall)call.requireWork().reply(Result.success(JSObject())) else call.resolve()
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the trust check and the typed method, the
     * call's Work as before; no request to read. */
    internal fun capabilitiesDirect(call:NativeAccountEntryNativeTextCall)=capabilities(call)
    internal fun unlockStatusDirect(call:NativeAccountEntryNativeTextCall)=unlockStatus(call)
    fun capabilities(call:ModuleCall)=trusted(call) {
        try {
            NativeDmBridgeWire.exact(call.data)
            if(call is NativeAccountEntryNativeTextCall) {
                val expectedPage=pageEpoch.get()
                val state=NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
                    demand(!destroyed.get() && pageEpoch.get()==expectedPage && gateway.isCapturedAvailable(),VaultError.UNAVAILABLE)
                    val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also {vault=it}
                    val stored=store.hasAccounts() // Metadata route hint ONLY. Unknown/error is not false.
                    val result=JSObject().put("protocol",2).put("available",gateway.isAvailable()).put("captured",stored)
                    NativeAccountEntryNativeTextDispatch.main(call) {
                        demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                        call.requireWork().reply(Result.success(result))
                    }
                },failed={cleanupFailed.set(true)})
                if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
            }else call.resolve(JSObject().put("protocol",2).put("available",gateway.isAvailable()))
        }
        catch(error:Throwable) { reject(call,error) }
    }
    fun open(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) {try {typedOpenCode(call)} catch(error:Throwable) {reject(call,error)};return@trusted}
        var code:CharArray?=null
        try {
            val input=NativeDmBridgeWire.code(call.data);code=input
            val reserved=gateway.reserveOpen(NativeDmBridgeWire.requestId(call.data))
            if(call is NativeAccountEntryNativeTextCall)disposeHeld(call,reserved.detached) else dispose(reserved.detached)
            enqueue(call,{
                val result=gateway.openReserved(input,reserved)
                result.ticket to NativeDmBridgeWire.opened(result)
            },{ input.fill('\u0000') })
        } catch(error:Throwable) { code?.fill('\u0000');reject(call,error) }
    }
    /** One native page operation stays borrowed through the exact captured scope,
     * not merely through the open reply. The existing Lease owns all producers;
     * this holder supplies routing/cancellation only. No JS account selector. */
    private inner class PageOpen(private val reservation:NativeDmTextGateway.Opening,
        private val use:NativeAccountEntryPrivatePage.Use):NativeDmTextGateway.CapturedEntry {
        private val capture=NativeAccountEntryCloseCapture()
        private val lease=NativeAccountEntryStoreLease(capture,{_,_,_->throw VaultException(VaultError.UNAVAILABLE)})
        private val stopped=AtomicBoolean(false)
        // [work]: declared before init (its cancellation callback may close this open during construction).
        private val workLock=Any()
        private var working=0 // workLock
        private var releaseDeferred=false // workLock
        @Volatile private var started=false
        // The queued Store producer, and whether it got past its own
        // current check into the borrow. Before that it creates no scope record, so a stop there is an open that never began.
        @Volatile private var producer:java.util.concurrent.FutureTask<*>?=null
        @Volatile private var producerEntered=false
        @Volatile override var returned=false;private set
        @Volatile private var slot:NativeAccountSlot?=null
        @Volatile private var admission:NativeDmTextAdmission?=null
        @Volatile private var connection:NetPlugin.NativeConnectionLease?=null
        /** This open found what only the native entry finishes (an
         * unfinished v2 cutover, old wallet data); its failure then mounts the native entry. Set by native checks only. */
        @Volatile var needsNativeEntry=false;private set
        // A lost socket reconnects on this entry's line without the code. The open owner
        // (set once it exists), the attempt now dialing (its close fences it), one attempt at a time, a bounded attempt count.
        @Volatile private var openOwner:NativeDmTextAccountSession?=null
        @Volatile private var inflight:NetPlugin.NativeConnectionLease?=null
        // This entry's line, made at its first connect
        // and owned here rather than by that connect's lease, so an entry whose first connect met no network still has it: the
        // session opens on it empty and a later reconnect puts the first socket on it. Closed with this open.
        @Volatile private var line:NativeDmLine?=null
        // Set once this open's code (PIN, fingerprint, recovery phrase) admitted it; an
        // open by the device record alone stays false and never opens without a network.
        @Volatile private var codeChecked=false
        // An account opens without a network however it was
        // opened - by its code or by the device record alone.
        override fun offlineAllowed()=true
        // Set when finishWith refused this open because another device of the account
        // removed this phone. Such an open never gets a session; it may only erase the account here (eraseRevokedAccount).
        @Volatile private var revokedRefused=false
        override fun revokedErasable()=revokedRefused && openOwner==null && slot!=null && active()
        override fun prepareLocal(net:NetPlugin):Boolean {
            current()
            if(openOwner!=null)return false
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
            // Not for a device whose enrolment needs the server (Review F1) nor one another device removed (its proof needs
            // the network): their ordinary first connect says why.
            if(!NativeAccountPreparation.selectedSlotEnrolled(exact) || NativeAccountPreparation.selectedSlotRevoked(exact))return false
            if(line!=null)return true
            exact.useNativeReconnect(capture,loan.drain) {
                val made=net.newNativeLine(exact,capture,loan.drain);line=made
                if(stopped.get())made.close() // A close that ran before [line] was set still ends it.
            }
            current();return true
        }
        /** The erase of a removed phone's account: the Slot opened by its code, before any session - the same release a
         * cancelled open takes, with the erase committed after the scope returned (lease.releaseForErasure). */
        override fun captureRevokedErasure():com.skammessenger.history.NativeAccountErasure {
            current();demand(revokedErasable(),VaultError.CONFLICT)
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            return object:com.skammessenger.history.NativeAccountErasure {
                private val used=AtomicBoolean(false)
                override fun close() {used.set(true)}
                override fun erase(done:(Boolean)->Unit) {
                    if(!used.compareAndSet(false,true)) {done(false);return}
                    val ticket=try {
                        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
                        current();demand(revokedErasable(),VaultError.CONFLICT)
                        val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
                        exact.captureOwnedErasure(loan,preSession=true).also {held->
                            try {current();demand(revokedErasable(),VaultError.CONFLICT)} catch(original:Throwable) {held.close();throw original}
                        }
                    } catch(_:Throwable) {done(false);return}
                    closeCaptured(ticket,withoutSession=true) {clean,erased->done(clean && erased)}
                }
            }
        }
        override fun deletionRequested():Boolean {
            val exact=slot ?: return false
            return exact.history.deletionRequested(exact.session,exact.account)
        }
        /** The delete the person confirmed on the native screen: prepare_account_deletion,
         * then the vault mark (so an app closed before the erase finishes it at the next open), then delete_account on this
         * entry's line, as the page sent them before; a refusal of delete_account removes the mark again. A refusal or no network throws; nothing is erased then. A
         * delete_account sent whose reply never came throws NativeDeletionOutcomeUnknown: the server may have deleted it. */
        override fun deleteOnServer(net:NetPlugin) {
            current();demand(openOwner!=null,VaultError.LOCKED)
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            val entryLine=line ?: throw com.skammessenger.ratchet.DmV2TransportFailure("нет соединения")
            val connection=entryLine.current() ?: throw com.skammessenger.ratchet.DmV2TransportFailure("нет соединения")
            fun ask(payload:JSONObject,outlivesClose:Boolean=false)=net.requestNative(exact.account.account,payload,
                expectedIdentity=exact.identity,expectedOrigin=exact.account.server,expectedConnection=connection,
                replyOutlivesClose=outlivesClose)
            val prepared=ask(JSONObject().put("t","prepare_account_deletion"))
            val token=prepared.optString("token")
            demand(Regex("[A-Za-z0-9_-]{43}").matches(token),VaultError.INVALID)
            current()
            // Review 2026-10-15 (F2): the mark is written only right before the request that deletes - nothing asked the
            // server to delete before it - and removed again when the server refuses that request.
            exact.history.markDeletionRequested(exact.session,exact.account)
            // Field report 2026-10-15: the server answers account_deleted and closes the account's sockets right after; that
            // reply is the answer even when the close lands first here.
            val done=try { ask(JSONObject().put("t","delete_account").put("token",token).put("confirm","DELETE"),true) }
                catch(refused:com.skammessenger.ratchet.DmV2Refusal) {
                    try { exact.history.clearDeletionRequested(exact.session,exact.account) } catch(cleanup:Throwable) { refused.addSuppressed(cleanup) }
                    throw refused
                }
                catch(lost:com.skammessenger.ratchet.DmV2TransportFailure) { throw NativeDeletionOutcomeUnknown(lost) }
            demand(done.optString("t")=="account_deleted",VaultError.INVALID)
        }
        private val reconnecting=AtomicBoolean(false)
        private val reconnects=java.util.concurrent.atomic.AtomicInteger()
        private val retry=AtomicReference<CodeRetry?>(null)
        inner class CodeRetry(private val proof:NativeHistoryStore.EntryBorrow.CodeRefusal) {
            private val replyChecked=AtomicBoolean(false)
            fun matches(error:Throwable)=proof.error===error
            fun valid():Boolean=retry.get()===this && slot==null && admission==null && connection==null && active() && proof.valid()
            fun replyCurrent():Boolean {
                if(!valid())return false
                replyChecked.set(true) // Reply eligibility only; never emitted/transport completion proof.
                return valid()
            }
            fun consume():Boolean=replyChecked.get() && valid() && retry.compareAndSet(this,null)
            fun reply():JSObject {
                demand(valid(),VaultError.LOCKED)
                val (failures,waitMs)=proof.status()
                demand(valid(),VaultError.LOCKED)
                return JSObject().put("protocol",2).put("phase","retry").put("requestId",reservation.id)
                    .put("failures",failures).put("waitMs",waitMs)
            }
        }
        override fun codeRetryCurrent(error:Throwable)=retry.get()?.let {it.matches(error) && it.valid()}==true
        override fun consumeCodeRetry()=retry.get()?.consume()==true
        fun codeRetry(error:Throwable)=retry.get()?.takeIf {it.matches(error) && it.valid()}
        private var cancellation:Closeable?=null
        init {cancellation=use.onCancel {gateway.cancelCapturedOpening(reservation,this);close()}}
        private fun current() {
            demand(!stopped.get() && !destroyed.get(),VaultError.LOCKED)
            use.requireCurrent();gateway.requireCapturedOpening(reservation)
        }
        private fun active():Boolean=runCatching {current()}.isSuccess
        fun currentForPrompt():Boolean=active() && runCatching {
            (lease.loan() ?: throw VaultException(VaultError.LOCKED)).requireCurrentOnMain()
        }.isSuccess
        fun currentForWorker():Boolean=active()
        /** A page lock closed this open from another thread while
         * its worker was still inside [initialize] (the store borrow, the wallet SDK quiescence snapshot, the push retirement) or
         * [admit]. The release then closed the loan under that work, a reservation made just before was abandoned without its
         * description, the scope read UNKNOWN and the page open stayed borrowed - every later open refused until a restart. The
         * release of a closed open now waits until its worker has left that work: nothing waits for the worker (the cleanup lane
         * stays free, cohort source280); the worker's exit hands the release on, and after the stop no new work starts. */
        private fun <T> work(body:()->T):T {
            synchronized(workLock) { if(stopped.get())throw VaultException(VaultError.LOCKED);working++ }
            try { return body() } finally {
                val release=synchronized(workLock) { working--;(working==0 && releaseDeferred).also { if(it)releaseDeferred=false } }
                if(release)submitRelease()
            }
        }
        private fun initialize():NativeHistoryStore.EntryBorrow=work { initializeWork() }
        private fun initializeWork():NativeHistoryStore.EntryBorrow {
            current();gateway.requirePreviousCapturedReturns(reservation)
            if(started) {
                val exact=lease.loan() ?: throw VaultException(VaultError.LOCKED)
                exact.requireCurrentOnWorker();current();return exact
            }
            val task=java.util.concurrent.FutureTask {
                current()
                val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also {vault=it} // The plugin's, not this open's.
                current() // A stop during a cold store open still created nothing for this open.
                producerEntered=true // From here the borrow may create scope records.
                store.borrowForNativeEntryRetained(use,capture,{
                    Looper.myLooper()!=Looper.getMainLooper() && !Thread.currentThread().name.startsWith("SKAM text bridge")
                },lease::acceptLoan)
            }
            producer=task // Before started, so a close that sees started always sees its producer.
            started=true // BEFORE queueing the existing Store producer.
            // A refused submission never runs: cancelled, it is done without having entered the borrow.
            if(!submitOperation(task)) {task.cancel(false);throw VaultException(VaultError.UNAVAILABLE)}
            try {task.get(15,java.util.concurrent.TimeUnit.SECONDS)}
            catch(error:java.util.concurrent.ExecutionException) {throw error.cause ?: error}
            val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
            current()
            push().retireOperationsForNative(capture,loan.drain,lease::acquired)
            current();return loan
        }
        fun openCode(code:CharArray):NativeDmTextAdmission {
            demand(retry.get()==null,VaultError.CONFLICT)
            val loan=initialize()
            return try {admit {loan.openCode(crypto(),code)}.also {codeChecked=true}} catch(error:Throwable) {
                val proof=loan.codeRefusal(error)
                if(proof!=null) {
                    val exact=CodeRetry(proof)
                    demand(retry.compareAndSet(null,exact),VaultError.CONFLICT)
                    if(!exact.valid())retry.compareAndSet(exact,null)
                }
                throw error
            }
        }
        /** Review P2-3: the account without a PIN by its recovery phrase on the same phone - the seed's
         * derived header code goes through [openCode] (a counted attempt, the same retry), then a missing or dead device
         * record is made again so the next start opens without a code. The caller wipes the seed. */
        fun openPhrase(seed:ByteArray):NativeDmTextAdmission {
            val code=try { initialize().phraseCode(seed) }
                catch(error:Throwable) { android.util.Log.w("SKAM","recovery phrase open not started: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code);throw error }
            val admitted=try { openCode(code) }
                catch(error:Throwable) { android.util.Log.w("SKAM","recovery phrase code open refused: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code);throw error }
                finally { code.fill('\u0000') }
            // Never ends the open: without it the phrase opens again next time. The failure's kind only is logged.
            runCatching { checkNotNull(slot).repairDeviceAfterPhrase() }.onFailure { error ->
                android.util.Log.w("SKAM","device record repair failed: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code+" "+error.stackTrace.take(3).joinToString(" < "))
            }
            return admitted
        }
        fun cipher():javax.crypto.Cipher=initialize().beginBiometricUnlock()
        fun openBiometric(authorized:javax.crypto.Cipher):NativeDmTextAdmission=admit {
            (lease.loan() ?: throw VaultException(VaultError.LOCKED)).openBiometric(crypto(),authorized)
        }.also {codeChecked=true}
        /** The opening without a code on this exact page
         * loan - the store's device record selects the slot; nothing comes from the page and no retry is kept. */
        fun openDevice():NativeDmTextAdmission {
            demand(retry.get()==null,VaultError.CONFLICT)
            // Each stage of the opening without a code is timed.
            val t0=android.os.SystemClock.elapsedRealtime()
            // The record is tried before the loan (and its wallet SDK fence) is taken: a refusal here leaves nothing borrowed,
            // so this page open returns at once and the next one (the recovery phrase, a PIN) is not refused for it.
            if(!started) {
                current()
                val check=java.util.concurrent.FutureTask { (vault ?: com.skammessenger.history.VaultProcess.acquire(context).also {vault=it}).deviceOpenReady() }
                demand(submitOperation(check),VaultError.UNAVAILABLE)
                val ready=try {check.get(15,java.util.concurrent.TimeUnit.SECONDS)}
                    catch(error:java.util.concurrent.ExecutionException) {throw error.cause ?: error}
                demand(ready,VaultError.UNAVAILABLE)
            }
            val t1=android.os.SystemClock.elapsedRealtime()
            val loan=initialize()
            val t2=android.os.SystemClock.elapsedRealtime()
            var t3=0L
            return admit { loan.openDevice(crypto()).also { t3=android.os.SystemClock.elapsedRealtime() } }.also {
                val t4=android.os.SystemClock.elapsedRealtime()
                android.util.Log.w("SKAM","timing: open without a code ${t4-t0} ms (record ${t1-t0}, store ${t2-t1}, device key ${t3-t2}, admission ${t4-t3})")
            }
        }
        private fun admit(open:()->NativeAccountSlot):NativeDmTextAdmission=work { admitWork(open) }
        private fun admitWork(open:()->NativeAccountSlot):NativeDmTextAdmission {
            current()
            val exact=open();slot=exact // The fixed loan's proven owning result, before caller metadata.
            try {
                lease.acquired(exact)
                current();exact.prepareHistoryNamespace()
                try { exact.requireV2Cutover() } // Original selected encrypted policy BEFORE admission/publication/network.
                catch(refused:VaultException) {
                    // 2026-11-03 (point 25 at a later open): a phone another device removed holds a revoked enrolment, never a
                    // cut-over one. Refused here as an unfinished entry, it was a lifecycle fault - «Не удалось вернуться в
                    // приложение» at every start. The same policy for a revoked record admits it, so that finishWith refuses it
                    // before any transfer as DEVICE_REVOKED, with the erase.
                    if(refused.code!=VaultError.UNAVAILABLE || !NativeAccountPreparation.selectedSlotRevoked(exact)) {
                        if(refused.code==VaultError.UNAVAILABLE)needsNativeEntry=true;throw refused
                    }
                    exact.requireV2Cutover(revoked=true)
                }
                current()
                val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
                val ticket=NativeDmTextAdmission.takePreparedForEnrollmentCaptured(exact,capture,loan.drain)
                admission=ticket;lease.acquired(ticket)
                current();return ticket
            } catch(original:Throwable) {
                val loan=lease.loan()
                // An open stopped while it admits - a lock ended this page open - is a
                // cancellation, not a fault. Its admission and slot are still closed here (their cleanup failures are still
                // recorded); recording the stop itself kept the page loan borrowed and refused every later open until a restart.
                val cancelled=original is VaultException && original.code==VaultError.LOCKED && original.suppressed.isEmpty() && !active()
                // S23 2026-11-13 (a QR transfer stopped at its registration): an entry whose v2 cut-over is unfinished is refused
                // here BEFORE any admission, publication or network, and the native entry is mounted to finish it. Recorded as a
                // fault it kept the store borrowed for good, so that very entry waited on a black cover at every start; it is an
                // expected refusal (as a revoked enrolment is above), so this open's slot closes cleanly and the store returns.
                val unfinished=needsNativeEntry && original is VaultException && original.code==VaultError.UNAVAILABLE && original.suppressed.isEmpty()
                if(loan!=null)exact.compensateNativePreparation(capture,loan.drain,original,
                    listOf({admission?.close()},{exact.close()}),faultOriginal=!cancelled && !unfinished)
                throw original
            }
        }
        override fun connect(net:NetPlugin,name:String?):JSObject {
            current()
            if(openOwner!=null)return reconnect(net)
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
            // A first connect that meets no network or a refused sign-in still ends this
            // entry (the gateway cancels it), but is no root fault: that made the next unlock end BLOCKED until a restart. Any
            // other failure and every cleanup failure are recorded as before.
            return exact.useNativeReconnect(capture,loan.drain) {
                var local:NetPlugin.NativeConnectionLease?=null
                try {
                    val entryLine=line ?: net.newNativeLine(exact,capture,loan.drain).also {line=it}
                    if(stopped.get())entryLine.close() // A close that ran before [line] was set still ends it.
                    current()
                    // The first sign-in's attempt is
                    // [inflight] as a reconnect's is, so a lock while it dials ends it at once (close fences it); before, it
                    // waited out its own deadline and the page's reopening failed after 35 s instead of opening again.
                    // A first sign-in that meets no network no longer ends the entry, so it waits no
                    // longer than a reconnect does (15 s, was 30 s): a network that hangs instead of failing opens the vault after
                    // that and the reconnect loop dials on.
                    val native=net.connectForNative(exact,capture,loan.drain,::active,timeoutMillis=15_000,name=name,line=entryLine,created={inflight=it});local=native
                    connection=native;lease.acquired(native)
                    current();native.authenticationReply()
                } catch(original:Throwable) {
                    exact.compensateNativePreparation(capture,loan.drain,original,listOf({local?.close()}),
                        faultOriginal=!isOrdinaryNetOutcome(original,!active()));throw original
                } finally {inflight=null}
            }
        }
        /** The open entry's socket was lost (network, server restart). A new socket is
         * signed in natively with this Slot's identity and joins the SAME line, so the runtime, workers and hints carry on;
         * no code is asked. Refused once the entry ends: its owner not OPEN, this holder stopped, the loan releasing, the line
         * closed or the capture sealed. One attempt at a time; a live line answers its current sign-in reply. */
        private fun reconnect(net:NetPlugin):JSObject {
            current()
            val owner=openOwner ?: throw VaultException(VaultError.LOCKED)
            demand(owner.status==NativeDmTextAccountSession.State.OPEN,VaultError.LOCKED)
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
            // An entry opened offline has its line but no lease yet; its first socket comes here.
            val previous=connection
            val line=this.line ?: previous?.line ?: throw VaultException(VaultError.LOCKED)
            demand(!line.closed,VaultError.LOCKED)
            demand(reconnecting.compareAndSet(false,true),VaultError.CONFLICT)
            try {
                if(line.current()!=null)return (previous ?: throw VaultException(VaultError.LOCKED)).authenticationReply() // Already back: a second page call.
                demand(reconnects.incrementAndGet()<=2000,VaultError.UNAVAILABLE) // Each attempt keeps a capture record.
                // Eager: the dead socket's lease ends now (its late callbacks are fenced); release closes it again as a no-op.
                if(previous!=null)runCatching {previous.close()}
                val next=exact.useNativeReconnect(capture,loan.drain) {
                    // Review F6 (2026-10-15): an entry opened offline that never signed in keeps the old first sign-in deadline
                    // (30 s), so a network slower than 15 s still signs it in; a lost socket of a signed-in entry keeps 15 s.
                    net.connectForNative(exact,capture,loan.drain,::active,timeoutMillis=if(previous==null)30_000 else 15_000,line=line,created={inflight=it})
                }
                connection=next;lease.acquired(next) // A release that began meanwhile closes it at once.
                current();demand(owner.status==NativeDmTextAccountSession.State.OPEN,VaultError.LOCKED)
                owner.reconnected();return next.authenticationReply()
            } finally {inflight=null;reconnecting.set(false)}
        }
        override fun captureAccountErasure(owner:NativeDmTextAccountSession):com.skammessenger.history.NativeAccountErasure {
            current();demand(owner===openOwner,VaultError.WRONG_SCOPE)
            return object:com.skammessenger.history.NativeAccountErasure {
                private val used=AtomicBoolean(false)
                override fun close() {used.set(true)}
                override fun erase(done:(Boolean)->Unit) {
                    if(!used.compareAndSet(false,true)) {done(false);return}
                    val ticket=try {
                        demand(Looper.myLooper()!=Looper.getMainLooper(),VaultError.UNAVAILABLE)
                        current();demand(owner===openOwner,VaultError.WRONG_SCOPE)
                        lease.captureErasure(owner).also {exact->
                            try {current()} catch(original:Throwable) {exact.close();throw original}
                        }
                    } catch(_:Throwable) {done(false);return}
                    closeCaptured(ticket) {clean,erased->done(clean && erased)}
                }
            }
        }
        override fun finish(admission:NativeDmTextAdmission):NativeDmTextAccountSession=finishWith(admission,net(),false)
        override fun finishNetFixture(admission:NativeDmTextAdmission,net:NetPlugin):NativeDmTextAccountSession=finishWith(admission,net,true)
        private fun finishWith(ticket:NativeDmTextAdmission,net:NetPlugin,fixture:Boolean):NativeDmTextAccountSession {
            val finishStarted=android.os.SystemClock.elapsedRealtime()
            current();demand(ticket===admission,VaultError.WRONG_SCOPE)
            val exact=slot ?: throw VaultException(VaultError.LOCKED)
            val loan=lease.loan() ?: throw VaultException(VaultError.LOCKED)
            var owner:NativeDmTextAccountSession?=null
            try {
                // Checklist point 25: this phone was removed by another device of the account. Refused
                // before the transfer as the definitive answer it is (DEVICE_REVOKED to the page), never a lifecycle fault:
                // inside the transfer it was recorded as one and the next lock ended BLOCKED until a restart.
                if(!fixture && NativeAccountPreparation.selectedSlotRevoked(exact)) {
                    try { exact.history.forgetNotificationsOfRevoked(exact.session) } catch(_:Throwable) { } // Point 39; best effort.
                    // Review M2: the erase is offered only for a removal the account's signed list proves.
                    com.skammessenger.chats.StartSnapshot.clear(context)
                    if(!NativeAccountPreparation.selectedSlotRevocationProven(exact,net))
                        throw com.skammessenger.ratchet.EnrollmentException(REVOKED_UNCONFIRMED,"removal not proven")
                    revokedRefused=true
                    com.skammessenger.chats.StartSnapshot.clear(context)
                    throw com.skammessenger.ratchet.EnrollmentException("revoked","this device was removed by another device")
                }
                // Review F1 (2026-10-15): on the empty line of an offline open, a device whose enrolment is not complete would
                // reach the server inside the admission's transfer, whose compensation records the failure as a lifecycle fault
                // (the next release kept borrowed). It is refused before the transfer, as the network outcome it is.
                if(!fixture && line?.current()==null && line!=null && !NativeAccountPreparation.selectedSlotEnrolled(exact))
                    throw com.skammessenger.ratchet.DmV2TransportFailure("нет соединения")
                val checked=android.os.SystemClock.elapsedRealtime()
                val result=if(fixture)ticket.finishNetFixtureCaptured(net,capture,loan.drain) else ticket.finishCaptured(net,capture,loan.drain,line)
                val transferred=android.os.SystemClock.elapsedRealtime()
                owner=result;result.requireCapturedOwner(exact,capture,loan.drain)
                lease.acquiredSession(result);current()
                finishTiming="checks "+(checked-finishStarted)+" ms, transfer "+(transferred-checked)+" ms, session "+
                    (android.os.SystemClock.elapsedRealtime()-transferred)+" ms"
                openOwner=result // From now on connect is a reconnect on the same line.
                return result
            } catch(original:Throwable) {
                // The revoked refusal above keeps this open as it is - its Slot
                // opened by the code, its admission pending, nothing started - for the one thing left to do here: erase it.
                if(revokedRefused && isDeviceRevoked(original) && owner==null)throw original
                // An entry finishing on its empty line (its first connect met no network) that
                // still needs the server - a device never enrolled - ends as no fault: a fault made the next lock end BLOCKED.
                val offline=!fixture && line?.current()==null && line!=null && isOrdinaryNetOutcome(original,!active())
                exact.compensateNativePreparation(capture,loan.drain,original,listOf({owner?.close()},{ticket.close()}),
                    faultOriginal=!offline && !isDeviceRevoked(original) && !isDeviceRevokedUnconfirmed(original))
                // A revocation first met inside the transfer came from a server refusal: not proven, so no erase is offered.
                if(isDeviceRevoked(original))throw com.skammessenger.ratchet.EnrollmentException(REVOKED_UNCONFIRMED,"removal not proven")
                throw original
            }
        }
        /** Whether this open's Store producer ended - or was
         * refused before it ran - without entering the borrow: then no loan exists and nothing was captured, and the open ends as
         * one that never started instead of staying reserved for good (a lock between queueing and the borrow left every later
         * open refused until a restart). A producer still running is never waited for - the typed opens share this cleanup lane,
         * and such a wait stalled the next open (cohort source280) - so it keeps the Lease's own release, as does one that entered
         * the borrow or any captured record. */
        private fun producedNothing():Boolean {
            val task=producer ?: return false
            if(lease.loan()!=null || !task.isDone)return false
            return !producerEntered && lease.loan()==null &&
                capture.nativeRecords().isEmpty() && capture.descriptions().isEmpty() && capture.references().isEmpty()
        }
        /** Cancellation is fence/post only, including source and identity callbacks.
         * The old Use is released only after the SAME Lease's clean COMPLETE result. */
        override fun close() {
            if(!stopped.compareAndSet(false,true))return
            try {connection?.fenceAdmission()} finally {
                // An attempt now dialing ends at once and the line takes no later
                // socket (both atomic). The runtime on that line refuses from here on, as it did on a closed socket.
                runCatching {inflight?.fenceAdmission()};runCatching {line?.close()};runCatching {connection?.line?.close()}
                gateway.cancelCapturedOpening(reservation,this)
                // A worker still inside initialize()/admit() hands the release on when it leaves ([work]).
                val deferred=synchronized(workLock) { if(working>0) {releaseDeferred=true;true} else false }
                if(!deferred)submitRelease()
            }
        }
        private fun submitRelease() {
            if(!NativeAccountEntryHost.submitScopeCleanup(Runnable {
                if(!started || producedNothing()) {cancellation?.close();use.close();returned=true;return@Runnable}
                lease.release {clean->
                    if(clean) {cancellation?.close();use.close();returned=true}
                    else { cleanupFailed.set(true);android.util.Log.w("SKAM","page open release not clean: kept borrowed");PageLoads.keptBorrowed() } // Keep the source Call borrowed on UNKNOWN/fault/timeout.
                }
            }))cleanupFailed.set(true)
        }
        /** Confirmed erasure keeps its distinct result; ordinary close above stays unchanged. */
        private fun closeCaptured(erasure:NativeHistoryStore.OwnedErasure?,withoutSession:Boolean=false,done:(Boolean,Boolean)->Unit) {
            if(!stopped.compareAndSet(false,true)) {erasure?.close();done(false,false);return}
            val delivered=AtomicBoolean(false)
            fun finish(clean:Boolean,erased:Boolean) {
                if(!delivered.compareAndSet(false,true))return
                var returnedClean=clean
                if(clean) {
                    try {cancellation?.close();use.close();returned=true}
                    catch(_:Throwable) {returnedClean=false;cleanupFailed.set(true)}
                } else {cleanupFailed.set(true);android.util.Log.w("SKAM","page open release not clean: kept borrowed");PageLoads.keptBorrowed()}
                // Callback errors cannot repeat cleanup or reinterpret a committed erase.
                runCatching {done(returnedClean,erased)}
            }
            var fenced=true
            listOf<()->Unit>({connection?.fenceAdmission()},{inflight?.fenceAdmission()},
                {line?.close()},{connection?.line?.close()},{gateway.cancelCapturedOpening(reservation,this)}).forEach {action->
                try {action()} catch(_:Throwable) {fenced=false}
            }
            val eraseAllowed=fenced
            val queued=try {NativeAccountEntryHost.submitScopeCleanup(Runnable {
                if(!started) {erasure?.close();finish(true,false);return@Runnable}
                if(erasure!=null && eraseAllowed)lease.releaseForErasure(erasure,withoutSession,::finish)
                else {erasure?.close();lease.release {clean->finish(clean,false)}}
            })} catch(_:Throwable) {false}
            if(!queued) {erasure?.close();finish(false,false)}
        }
    }
    private fun reservePageOpen(reserved:NativeDmTextGateway.Opening):PageOpen {
        val page=entryPage ?: throw VaultException(VaultError.UNAVAILABLE)
        val use=page.begin(page.pageEpoch()) // Main, before the first worker/provider.
        var scope:PageOpen?=null
        try {
            val exact=PageOpen(reserved,use);scope=exact
            gateway.retainCapturedOpening(reserved,exact);return exact
        } catch(original:Throwable) {if(scope==null)use.close() else scope.close();throw original}
    }
    /** After a page open that native found unfinished (see
     * PageOpen.needsNativeEntry), the native entry is mounted to finish it. Never on the page's word. */
    private fun mountNativeEntryIfNeeded(exact:PageOpen) {
        if(!exact.needsNativeEntry || destroyed.get())return
        activity.runOnUiThread { if(!destroyed.get()) (activity as? MainActivity)?.requestNativeEntry() }
    }
    private fun typedOpenCode(call:NativeAccountEntryNativeTextCall) {
        val code=NativeDmBridgeWire.code(call.data)
        val requestId=try { NativeDmBridgeWire.requestId(call.data) } catch(original:Throwable) { code.fill('\u0000');throw original }
        openWithCodeRetry(call,requestId,{ exact -> exact.openCode(code) },{ code.fill('\u0000') })
    }
    /** typedOpenCode's reservation, reply and kept retry for any code-like open: [open] runs on the worker with the exact
     * page open; [wipe] runs once its secret is no longer needed (also on every refusal before submission). */
    private fun openWithCodeRetry(call:NativeAccountEntryNativeTextCall,requestId:String,
        open:(PageOpen)->NativeDmTextAdmission,wipe:()->Unit,
        /** Review 2026-10-21: how it ended, for the start mark (StartSnapshot): refused, or opened. */
        refused:()->Unit={},openedNow:()->Unit={}) {
        var scope:PageOpen?=null
        try {
            val resumed=gateway.resumeCapturedCode(requestId)
            val reserved=resumed ?: gateway.reserveCapturedOpen(requestId)
            val exact=if(resumed!=null)reserved.captured.get() as? PageOpen ?: throw VaultException(VaultError.WRONG_SCOPE)
                else {
                    try {gateway.closeCapturedPrevious(reserved)} catch(original:Throwable) {disposeHeld(call,reserved.detached);throw original}
                    reservePageOpen(reserved)
                }
            scope=exact
            val expectedPage=pageEpoch.get()
            val retryReply=AtomicReference<PageOpen.CodeRetry?>(null)
            val state=NativeAccountEntryNativeTextCommon.enqueue(call,NativeAccountEntryHost::submitScopeCleanup,
                {!destroyed.get() && pageEpoch.get()==expectedPage},{ticket->
                    val negative=retryReply.get()
                    if(negative==null)gateway.replyCurrent(ticket) else ticket=="code-refusal" && negative.replyCurrent()
                },{
                    try {
                        val opened=gateway.openCapturedReserved(reserved,exact) {open(exact)}
                        runCatching { openedNow() }
                        // The account's kept list at once - next on this thread, before the page's calls.
                        val openedTicket=opened.ticket
                        startEntry=openedTicket to expectedPage
                        submitOperation(Runnable { showPinLook(openedTicket,expectedPage) })
                        opened.ticket to NativeDmBridgeWire.opened(opened)
                    }catch(original:Throwable) {
                        runCatching { refused() }
                        val negative=exact.codeRetry(original)
                        if(negative==null) {exact.close();mountNativeEntryIfNeeded(exact);throw original}
                        try {
                            val reply=negative.reply();retryReply.set(negative)
                            "code-refusal" to reply // Private discriminator, NEVER an auth ticket/requestId.
                        }catch(metadata:Throwable) {exact.close();throw metadata}
                    }
                },wipe,{cleanupFailed.set(true)})
            if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED) { exact.close();runCatching { refused() } }
        } catch(original:Throwable) {wipe();scope?.close();throw original}
    }
    /** Secrets review 2026-10-20 (point 50, finding 3): {requestId, pattern?, message?} - the lock screen's code typed on the
     * app's own pad in a secure window (NativeUnlockPad), never on the page; it opens through openWithCodeRetry exactly as a
     * code from the page would (counted, the same retry and pause). [message] is the last refusal the page shows above the
     * pad. Closing the pad answers CANCELLED. The pad outlives this method, so a fork of the call's Work is held. */
    private var unlockPad:com.skammessenger.history.NativeUnlockPad?=null
    /** What a code pad is asked to be (docs/json-wire-plan-2026-11-24.md: openPad's request in Kotlin). [stay]: no way to
     * close it; [noFinger] (2026-11-19, «Войти по коду» picks its account by the code): no fingerprint key, no «turn it on
     * later» note; [early] (review 2026-10-21): only the start's first automatic pad takes what was typed at the app's start;
     * [actions]: the other ways in on the pad's own screen - «biometric», «phrase»,
     * «device» (an account without a code opens without one from the pad itself). */
    internal class PadAsk(val requestId:String,val pattern:Boolean=false,val message:String?=null,val actions:List<String> = emptyList(),
                          val early:Boolean=false,val waitMs:Long=0L,val stay:Boolean=false,val noFinger:Boolean=false) {
        /** Held to the same rules as a request: the id's form, at most 200 characters said, a day's wait, three known ways. */
        fun checked()=PadAsk(NativeDmBridgeWire.requestIdOf(requestId),pattern,message?.take(200)?.takeIf { it.isNotBlank() },
            actions.take(3).filter { it=="biometric" || it=="phrase" || it=="device" }.distinct(),early,waitMs.coerceIn(0L,86_400_000L),stay,noFinger)
    }
    private fun typedOpenPad(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,*listOfNotNull("requestId","pattern".takeIf { call.data.has("pattern") },"message".takeIf { call.data.has("message") },
            "actions".takeIf { call.data.has("actions") },"early".takeIf { call.data.has("early") },"waitMs".takeIf { call.data.has("waitMs") },
            "stay".takeIf { call.data.has("stay") },"noFinger".takeIf { call.data.has("noFinger") }).toTypedArray())
        val actions=(call.data.opt("actions") as? org.json.JSONArray)?.let { a -> (0 until minOf(a.length(),3)).mapNotNull { a.opt(it) as? String } }.orEmpty()
        openPadTyped(call,PadAsk(NativeDmBridgeWire.requestId(call.data),call.data.opt("pattern")==true,call.data.opt("message") as? String,actions,
            call.data.opt("early")==true,(call.data.opt("waitMs") as? Number)?.toLong() ?: 0L,call.data.opt("stay")==true,call.data.opt("noFinger")==true).checked())
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the pad asked in Kotlin, held to the request's
     * rules; the trust check and the pad's body (its reservation, the call's Work) as before. */
    internal fun openPadDirect(call:NativeAccountEntryNativeTextCall,ask:PadAsk)=trusted(call) {
        try { openPadTyped(call,ask.checked()) } catch(error:Throwable) { reject(call,error) } }
    private fun openPadTyped(call:NativeAccountEntryNativeTextCall,ask:PadAsk) {
        val stayOpen=ask.stay;val waitMs=ask.waitMs;val early=ask.early
        val requestId=ask.requestId;val pattern=ask.pattern;val message=ask.message;val actions=ask.actions
        val held=call.requireWork().fork()
        val expectedPage=pageEpoch.get()
        // S5a: the native start's own pad - its fingerprint key is told to the flow, never to a page that is not listening.
        // S6c: or the native lock's.
        val flow:PadOwner?=lockFlow?.takeIf { it.epoch==expectedPage && it.owns(requestId) }
            ?: session?.pad?.takeIf { it.owns(requestId) } // the no-page session's own pad (an account with a code)
        if(flow!=null)startPadRequest=requestId
        try {
            com.skammessenger.chats.StartSnapshot.hide() // A code pad at the start: the kept list goes.
            com.skammessenger.chats.StartSnapshot.holdBrand() // ...the mark stays under the pad (no «С возвращением»).
            unlockPad?.close();unlockPad=null // One pad at a time (its close answers its own call).
            val typedEarly=if(!pattern && early)(earlyCode ?: newCodeCarry) else null
            if(typedEarly!=null) { if(typedEarly===earlyCode)earlyCode=null else newCodeCarry=null }
            val adopted=if(!pattern && early && typedEarly==null)earlyPad else null
            if(pattern || !early)dropEarlyPad()
            val pad=adopted ?: com.skammessenger.history.NativeUnlockPad(activity,pattern);unlockPad=pad
            if(flow!=null)startPad=pad
            // Review 2026-10-20 (4): a cancelled Work (a page drain) closes the pad, which answers.
            val cancelled=held.onCancel { activity.runOnUiThread { if(unlockPad===pad) { unlockPad=null;pad.close() } } }
            fun answer(code:CharArray?) {
                if(unlockPad===pad)unlockPad=null
                if(startPad===pad) { startPad=null;startPadRequest=null }
                if(code==null)activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.dropBrand() }
                // The PIN that opens teaches its length (4..16) - the pads then answer by themselves at it.
                val typedLength=if(code!=null && !pattern && code.all { it in '0'..'9' })code.size else 0
                runCatching { cancelled.close() }
                val wipe={ code?.fill('\u0000');Unit }
                val drop={ activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.dropBrand() } }
                if(destroyed.get() || pageEpoch.get()!=expectedPage) { wipe();held.close();return }
                // ...and one animation after the code: the mark goes up at once, over the page's lock card (dropped if refused).
                if(code!=null && !pattern)activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.showBrand(activity,force=true);com.skammessenger.chats.StartSnapshot.holdBrand(8_000) }
                try {
                    val posted=held.postMain({ child -> call.inWork(child) {
                        try {
                            if(code==null) call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED)))
                            else openWithCodeRetry(call,requestId,{ exact -> exact.openCode(code) },wipe,
                                refused={ drop() },
                                openedNow={ com.skammessenger.history.NativeCodePad.rememberLength(context,typedLength)
                                    activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.holdBrand(8_000) } })
                        } catch(error:Throwable) {
                            wipe();drop();android.util.Log.w("SKAM","unlock pad open refused before submission: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code)
                            call.requireWork().reply(Result.failure(error))
                        }
                    } },{ wipe();drop() })
                    if(!posted) { wipe();drop() }
                } catch(error:Throwable) { wipe();drop() } finally { held.close() }
            }
            if(typedEarly!=null) { answer(typedEarly);return }
            if(adopted!=null) { earlyPad=null;earlyHandoff={ code -> answer(code) }
                // The fingerprint key only for a sign-in that has one.
                if("biometric" in actions && flow!=null)adopted.addSideKey(activity.getString(R.string.unlock_pad_biometric),false) {
                    flow.padAction("biometric");answer(null) }
                return }
            val labels=mapOf("biometric" to R.string.unlock_pad_biometric,"phrase" to R.string.unlock_pad_phrase,"device" to R.string.unlock_pad_device)
            fun link(kind:String):()->Unit = link@{
                // S5b: the start flow's pad - its fingerprint button brings the flow's prompt, never the page's link.
                if(flow!=null) { flow.padAction(kind);answer(null);return@link }
                answer(null) // No page's link any more: only the start flow's own actions.
            }
            // The fingerprint left of 0, in the backspace's old place. Only while the fingerprint opens this sign-in.
            val fingerOn="biometric" in actions
            val finger=if(fingerOn)activity.getString(labels.getValue("biometric")) to link("biometric") else null
            pad.show(message,{ code -> answer(code) },{ com.skammessenger.chats.StartSnapshot.dropBrand();answer(null) },screen=true,sideKey=finger,stay=!fingerOn,pauseMs=waitMs,cancelable=!stayOpen,
                actions=actions.filter { it!="biometric" }.map { kind -> activity.getString(labels.getValue(kind)) to act@{
                // S6b: the start flow's pad - «Открыть без кода» and the phrase are the flow's, never the page's link.
                if(flow!=null) { flow.padAction(kind);answer(null);return@act }
                answer(null) // No page's link any more.
            } })
        } catch(error:Throwable) { held.close();throw error }
    }
    /** Secrets review 2026-10-20 (point 50): {pattern?, message?} - a SKAM code on the native pad for a check in another call
     * (the wallet gate): it waits natively (NativeTypedCode), the page gets only {handle}. Closing the pad: CANCELLED. */
    fun collectCode(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedCollectCode(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** What a pad collecting a code is asked to be (docs/json-wire-plan-2026-11-24.md: collectCode's request in Kotlin): its
     * words (title, note, message, the repeat's title, the mismatch's, a too short and a same code's), the code it must differ
     * from, the digits it needs at least, the spare references kept of it (0-2), whether it matches this phone's PIN length, a pattern, the unlock pad's look and a wait. */
    internal class CodeAsk(val title:String?=null,val note:String?=null,val message:String?=null,val repeat:String?=null,
                           val mismatch:String?=null,val short:String?=null,val same:String?=null,val differentFrom:String?=null,
                           val minDigits:Int=4,val spare:Int=0,val matchLength:Boolean=false,val pattern:Boolean=false,
                           val unlockLook:Boolean=false,val waitMs:Long=0L) {
        /** Held to the same rules as a request: at most 200 characters a word (blank: none), 4-16 digits, 0-2 spares, a day's wait. */
        fun checked():CodeAsk { fun w(t:String?)=t?.take(200)?.takeIf { it.isNotBlank() }
            return CodeAsk(w(title),w(note),w(message),w(repeat),w(mismatch),w(short),w(same),differentFrom,minDigits.coerceIn(4,16),
                spare.coerceIn(0,2),matchLength,pattern,unlockLook,waitMs.coerceIn(0L,86_400_000L)) }
    }
    private fun typedCollectCode(call:NativeAccountEntryNativeTextCall) {
        val allowed=setOf("pattern","message","title","note","repeat","mismatch","minDigits","short","differentFrom","same","spare","matchLength","unlockLook","waitMs")
        demand(call.data.keys().asSequence().all { it in allowed },VaultError.INVALID)
        val d=call.data
        collectCodeTyped(call,CodeAsk(d.opt("title") as? String,d.opt("note") as? String,d.opt("message") as? String,d.opt("repeat") as? String,
            d.opt("mismatch") as? String,d.opt("short") as? String,d.opt("same") as? String,d.opt("differentFrom") as? String,
            (d.opt("minDigits") as? Number)?.toInt() ?: 4,when(val v=d.opt("spare")) { true -> 1;is Number -> v.toInt();else -> 0 },
            d.opt("matchLength")==true,d.opt("pattern")==true,d.opt("unlockLook")==true,(d.opt("waitMs") as? Number)?.toLong() ?: 0L).checked())
    }
    /** NativeSession.freeDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the pad asked in Kotlin, held to the
     * request's rules; the trust check and the pad's body (the call's Work) as before. */
    internal fun collectCodeDirect(call:NativeAccountEntryNativeTextCall,ask:CodeAsk)=trusted(call) {
        try { collectCodeTyped(call,ask.checked()) } catch(error:Throwable) { reject(call,error) } }
    private fun collectCodeTyped(call:NativeAccountEntryNativeTextCall,ask:CodeAsk) {
        val pattern=ask.pattern;val message=ask.message;val title=ask.title;val note=ask.note;val repeatTitle=ask.repeat
        val mismatch=ask.mismatch ?: "";val shortText=ask.short ?: "";val sameText=ask.same ?: ""
        val minDigits=ask.minDigits;val differentFrom=ask.differentFrom;val spares=ask.spare
        val exact=if(ask.matchLength)com.skammessenger.history.NativeCodePad.knownLength(context) else 0
        val held=call.requireWork().fork()
        val expectedPage=pageEpoch.get()
        try {
            unlockPad?.close();unlockPad=null
            val pad=com.skammessenger.history.NativeUnlockPad(activity,pattern);unlockPad=pad
            val cancelled=held.onCancel { activity.runOnUiThread { if(unlockPad===pad) { unlockPad=null;pad.close() } } }
            fun answer(code:CharArray?) {
                if(unlockPad===pad)unlockPad=null
                runCatching { cancelled.close() }
                // A new
                // PIN made for the wallet (two spare references) goes on as the wallet's opening at once, over everything.
                if(code!=null && spares>=2)activity.runOnUiThread { if(!destroyed.get())com.skammessenger.history.NativeCreatingCover.overAll(activity,
                    com.skammessenger.wallet.WalletUi(activity),activity.getString(R.string.wallet_opening),wallet=true,limitMs=12_000) }
                if(destroyed.get() || pageEpoch.get()!=expectedPage) { code?.fill('\u0000');held.close();return }
                try {
                    val posted=held.postMain({ child -> call.inWork(child) {
                        if(code==null) call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED)))
                        else {
                            // {handle, spare?}: a second reference to the same code when asked (one check now, one later).
                            val extra=if(spares>=1)com.skammessenger.history.NativeTypedCode.put(code.copyOf()) else null
                            val extra2=if(spares>=2)com.skammessenger.history.NativeTypedCode.put(code.copyOf()) else null
                            val reply=JSObject().put("handle",com.skammessenger.history.NativeTypedCode.put(code))
                            if(extra!=null)reply.put("spare",extra)
                            if(extra2!=null)reply.put("spare2",extra2)
                            call.requireWork().reply(Result.success(reply))
                        }
                    } },{ code?.fill('\u0000') })
                    if(!posted)code?.fill('\u0000')
                } catch(error:Throwable) { code?.fill('\u0000') } finally { held.close() }
            }
            // The rules the page's pad checked: the digits' minimum, not the current code; the repeat compared here.
            val check:(CharArray)->String? = { typed -> when {
                !pattern && typed.size<minDigits -> shortText.ifEmpty { null }
                !pattern && exact>0 && typed.size!=exact -> shortText.ifEmpty { null }
                differentFrom!=null && com.skammessenger.history.NativeTypedCode.matches(differentFrom,typed) -> sameText.ifEmpty { null }
                else -> null
            } }
            lateinit var first:(String?)->Unit
            // «Войти по коду» on a phone without accounts - the lock screen's own pad, so it looks as
            // on a phone with a hidden account.
            if(ask.unlockLook && !pattern && repeatTitle==null) {
                val waitMs=ask.waitMs
                pad.show(message,{ code -> answer(code) },{ answer(null) },stay=true,pauseMs=waitMs)
                return
            }
            first={ problem -> pad.show(problem,{ code ->
                if(repeatTitle==null) answer(code)
                else pad.show(null,{ again ->
                    val same=code.size==again.size && code.indices.all { code[it]==again[it] };again.fill('\u0000')
                    if(same) answer(code) else { code.fill('\u0000');first(mismatch.ifEmpty { null }) }
                },{ code.fill('\u0000');answer(null) },repeatTitle,null,fresh=true,exact=exact)
            },{ answer(null) },title,note,check,fresh=repeatTitle!=null,exact=exact) }
            first(message)
        } catch(error:Throwable) { held.close();throw error }
    }
    /** Review 2026-10-20 (6): a code flow that ends (cancelled, refused) drops the references it still holds. */
    /** NativeSessionCalls.direct's ways in with nothing to hand over (docs/json-wire-plan-2026-11-24.md, stage 4b): the
     * trust check and the typed method, the call's Work as before. */
    internal fun dropCodesDirect(call:NativeAccountEntryNativeTextCall)=dropCodes(call)
    internal fun collectRestorePhraseDirect(call:NativeAccountEntryNativeTextCall)=collectRestorePhrase(call)
    internal fun collectDeviceLinkDirect(call:NativeAccountEntryNativeTextCall)=collectDeviceLink(call)
    fun dropCodes(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) {
            try { com.skammessenger.history.NativeTypedCode.drop();call.requireWork().reply(Result.success(JSObject().put("dropped",true))) }
            catch(error:Throwable) { reject(call,error) };return@trusted
        }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    fun openPad(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedOpenPad(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** Review P2-3: the page's «Войти по фразе восстановления» for an account without a PIN whose device
     * key no longer opens it. The 24 words are typed into a native secure window (never the page); their seed's derived code
     * opens through openWithCodeRetry exactly as a typed code would (counted, the same retry), then the device record is made
     * again. The page sends only the request id; closing the window answers CANCELLED. The prompt outlives this method, so a
     * fork of the call's Work is held until its answer continues on Main. */
    private fun typedOpenPhrase(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"requestId")
        openPhraseTyped(call,NativeDmBridgeWire.requestId(call.data))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the request id in Kotlin, held to the wire's
     * rule; the trust check and the typed body (its reservation, queue and the call's Work) as before. */
    internal fun openPhraseDirect(call:NativeAccountEntryNativeTextCall,requestId:String)=trusted(call) {
        try { openPhraseTyped(call,NativeDmBridgeWire.requestIdOf(requestId)) } catch(error:Throwable) { reject(call,error) } }
    private fun openPhraseTyped(call:NativeAccountEntryNativeTextCall,requestId:String) {
        val held=call.requireWork().fork()
        val expectedPage=pageEpoch.get()
        try {
            phraseEntryScreen?.close();phraseEntryScreen=null // One phrase window at a time (its close answers its own call).
            phraseEntryRequest=requestId
            phraseEntryScreen=NativeRecoveryPhraseEntryScreen.show(activity) { seed ->
                phraseEntryScreen=null;if(phraseEntryRequest==requestId)phraseEntryRequest=null
                // Opening an account on this phone by its words makes nothing - no 12 words' entropy waits.
                NativePhrasePending.drop()
                val wipe={ seed?.fill(0);Unit }
                // Review P3-3: words typed into a window of an older page never reserve against the current page.
                if(destroyed.get() || pageEpoch.get()!=expectedPage) { wipe();held.close();return@show }
                try {
                    // The failure's kind only (never the words or the code): the page then answers the person.
                    val posted=held.postMain({ child -> call.inWork(child) {
                        try {
                            if(seed==null) call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED)))
                            else openWithCodeRetry(call,requestId,{ exact -> exact.openPhrase(seed) },wipe)
                        } catch(error:Throwable) {
                            android.util.Log.w("SKAM","recovery phrase open refused before submission: "+error.javaClass.simpleName+" "+(error as? VaultException)?.code)
                            call.requireWork().reply(Result.failure(error))
                        }
                    } },{ wipe();android.util.Log.w("SKAM","recovery phrase answer dropped: the call is no longer current") })
                    if(!posted)android.util.Log.w("SKAM","recovery phrase answer not posted")
                } catch(error:Throwable) { wipe();android.util.Log.w("SKAM","recovery phrase answer failed: "+error.javaClass.simpleName) } finally { held.close() }
            }
        } catch(error:Throwable) { held.close();throw error }
    }
    /** TypedOpenCode without a code and without a retry. A refusal ends this
     * reservation (the page falls back to its code screen); an open native finds unfinished mounts the native entry, as the
     * code's does. The page supplies only the request id. */
    /** Review 2026-10-12 (P1-2): an open without a code only while SKAM is on a started, interactive screen with the
     * phone's keyguard not showing - never in the background, with the screen off or behind the phone's lock screen, so a
     * screen-off or background lock stays a lock until the person comes back. */
    private fun deviceOpenAllowedNow():Boolean {
        val owner=activity as? androidx.lifecycle.LifecycleOwner ?: return false
        if(activity.isFinishing || !owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED))return false
        val power=context.getSystemService(android.os.PowerManager::class.java)
        val keyguard=context.getSystemService(android.app.KeyguardManager::class.java)
        return power?.isInteractive==true && keyguard?.isKeyguardLocked!=true
    }
    private fun typedOpenDevice(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"requestId")
        openDeviceTyped(call,NativeDmBridgeWire.requestId(call.data))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the request id in Kotlin, held to the wire's
     * rule; the trust check and the typed body (its reservation, queue and the call's Work) as before. */
    internal fun openDeviceDirect(call:NativeAccountEntryNativeTextCall,requestId:String)=trusted(call) {
        try { openDeviceTyped(call,NativeDmBridgeWire.requestIdOf(requestId)) } catch(error:Throwable) { reject(call,error) } }
    private fun openDeviceTyped(call:NativeAccountEntryNativeTextCall,requestId:String) {
        val hideStartLook={ activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.hide();com.skammessenger.chats.StartSnapshot.dropBrand() } }
        dropEarlyPad()
        // Cohort source312 (2026-10-18): a reopening's device open was refused LOCKED with nothing logged; each early refusal
        // now names its stage.
        var stage="screen"
        var scope:PageOpen?=null
        try {
            demand(deviceOpenAllowedNow(),VaultError.LOCKED)
            stage="reservation"
            val reserved=gateway.reserveCapturedOpen(requestId)
            stage="previous open"
            try {gateway.closeCapturedPrevious(reserved)} catch(original:Throwable) {disposeHeld(call,reserved.detached);throw original}
            stage="page open"
            val exact=reservePageOpen(reserved);scope=exact
            stage="queued"
            val expectedPage=pageEpoch.get()
            val asked=android.os.SystemClock.elapsedRealtime()
            val state=NativeAccountEntryNativeTextCommon.enqueue(call,NativeAccountEntryHost::submitScopeCleanup,
                {!destroyed.get() && pageEpoch.get()==expectedPage},{ticket->gateway.replyCurrent(ticket)},{
                    try {
                        val begun=android.os.SystemClock.elapsedRealtime()
                        val opened=gateway.openCapturedReserved(reserved,exact) {exact.openDevice()}
                        val done=android.os.SystemClock.elapsedRealtime()
                        android.util.Log.w("SKAM","timing: device open call ${done-asked} ms (queued ${begun-asked}, open ${done-begun})")
                        startEntry=opened.ticket to expectedPage
                        opened.ticket to NativeDmBridgeWire.opened(opened)
                    }catch(original:Throwable) {
                        android.util.Log.w("SKAM","opening without a code refused: "+original.javaClass.simpleName+" "+(original as? VaultException)?.code)
                        hideStartLook()
                        exact.close();mountNativeEntryIfNeeded(exact);throw original
                    }
                },{},{cleanupFailed.set(true)})
            if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)exact.close()
        } catch(original:Throwable) {
            try { android.util.Log.w("SKAM","opening without a code refused at the "+stage+": "+original.javaClass.simpleName+" "+(original as? VaultException)?.code) } catch(_:Throwable) { }
            hideStartLook()
            scope?.close();throw original
        }
    }
    /** Native Net ingress uses the exact pending captured binding. No page account,
     * Slot or identity selector; final reply checks that same native ticket. */
    internal fun hasCapturedPageEntry()=gateway.hasCapturedBinding()
    /** v1 remains ordinary only while the native v2 gate is OFF and this
     * instance has never acquired a captured scope. No fallback after v2. */
    internal fun capturedNetRequired()=NativeDmBridgeWire.ORDINARY_AVAILABLE || gateway.hasCapturedScopes()
    internal fun connectCapturedPage(net:NetPlugin,name:String?,done:(Result<JSObject>,()->Boolean)->Unit) {
        val ticket=gateway.capturedBindingTicket()
        val task=Runnable {
            val result=runCatching {gateway.connectCaptured(net,name,ticket)}
            done(result) {gateway.replyCurrent(ticket)}
        }
        if(!NativeAccountEntryHost.submitScopeCleanup(task))done(Result.failure(VaultException(VaultError.UNAVAILABLE))) {false}
    }
    /** The lock screen's status: vault-wide code attempts {failures, waitMs}, whether a fingerprint unlock
     * exists at all (never which account it opens) and whether the phone
     * opens its one account without a code. Behind the same product gate as open; no ticket. */
    fun unlockStatus(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedUnlockStatus(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        try {
            NativeDmBridgeWire.exact(call.data)
            val expectedPage=pageEpoch.get()
            operations.execute {
                try {
                    demand(!destroyed.get() && pageEpoch.get()==expectedPage && gateway.isAvailable(),VaultError.UNAVAILABLE)
                    val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
                    val result=JSObject().put("failures",store.unlockFailures()).put("waitMs",store.unlockWait())
                        .put("biometric",store.biometricUnlockOffered()).put("device",store.deviceUnlockOffered())
                        .let { r -> val has=store.hasAccounts();r.put("signedOut",signedOutCard(has)).put("accounts",accountCards(has)) }
                    activity.runOnUiThread {
                        if(!destroyed.get() && pageEpoch.get()==expectedPage && appTrusted())call.resolve(result)
                        else call.reject("Вход изменился","LOCKED")
                    }
                } catch(error:Throwable) { reject(call,error) }
            }
        } catch(error:Throwable) { reject(call,error) }
    }
    /** The system prompt over [cipher]: STRONG biometrics only — never the phone's own PIN, which must not open
     * an account — with «Ввести код» as the way out. [done] gets the authorized cipher, or null, exactly once. */
    private fun biometricPrompt(title:String,cipher:javax.crypto.Cipher,done:(javax.crypto.Cipher?)->Unit) {
        val once=AtomicBoolean(false);val finish={ value:javax.crypto.Cipher? -> if(once.compareAndSet(false,true))done(value) }
        if(android.os.Build.VERSION.SDK_INT<30) { finish(null);return }
        try { promptApi30(title,cipher,finish) } catch(_:Exception) { finish(null) }
    }
    @androidx.annotation.RequiresApi(30)
    private fun promptApi30(title:String,cipher:javax.crypto.Cipher,done:(javax.crypto.Cipher?)->Unit) {
        val prompt=android.hardware.biometrics.BiometricPrompt.Builder(activity).setTitle(title)
            .setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton(activity.getString(R.string.biometric_enter_code),activity.mainExecutor) { _,_ -> done(null) }.build()
        prompt.authenticate(android.hardware.biometrics.BiometricPrompt.CryptoObject(cipher),android.os.CancellationSignal(),activity.mainExecutor,
            object:android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result:android.hardware.biometrics.BiometricPrompt.AuthenticationResult) { done(result.cryptoObject?.cipher) }
                override fun onAuthenticationError(errorCode:Int,errString:CharSequence) { done(null) }
            })
    }
    /** Lock screen: the fingerprint of the one chosen account; the page supplies no account. The same reply as
     * open; a cancelled prompt answers CANCELLED and the code entry stays. */
    fun openBiometric(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedOpenBiometric(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        try {
            NativeDmBridgeWire.exact(call.data,"requestId")
            val reserved=gateway.reserveOpen(NativeDmBridgeWire.requestId(call.data))
            dispose(reserved.detached)
            val expectedPage=pageEpoch.get()
            operations.execute {
                try {
                    demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                    val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
                    val cipher=store.beginBiometricUnlock()
                    activity.runOnUiThread {
                        if(destroyed.get() || pageEpoch.get()!=expectedPage) { dispose(gateway.cancelOpen(reserved.id));call.reject("Вход изменился","LOCKED") }
                        else biometricPrompt(activity.getString(R.string.biometric_title_entry),cipher) { authorized ->
                            if(authorized==null) { dispose(gateway.cancelOpen(reserved.id));call.reject("Вход по отпечатку отменён","CANCELLED") }
                            else enqueue(call,{
                                val result=gateway.openBiometricReserved(authorized,reserved)
                                result.ticket to NativeDmBridgeWire.opened(result)
                            })
                        }
                    }
                } catch(error:Throwable) { dispose(gateway.cancelOpen(reserved.id));reject(call,error) }
            }
        } catch(error:Throwable) { reject(call,error) }
    }
    /** The opening without a code - the vault's device record, no prompt of
     * SKAM's own and no page value but the request id. The same reply as open. Only the private page's typed route has it. */
    fun openDevice(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedOpenDevice(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** Review P2-3: the account without a PIN by its recovery phrase on the same phone (typedOpenPhrase). The same reply and
     * retry as open; only the private page's typed route has it. */
    /** Secrets review 2026-10-20 (point 51): the setup screen's restoration by phrase - the words in the native secure window;
     * the page gets only a one-time handle for CryptoPlugin.unlock({phrase}). Closing the window answers CANCELLED. */
    fun collectRestorePhrase(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedCollectRestorePhrase(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    private fun typedCollectRestorePhrase(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data)
        val held=call.requireWork().fork()
        val expectedPage=pageEpoch.get()
        try {
            phraseEntryScreen?.close();phraseEntryScreen=null
            phraseEntryScreen=NativeRecoveryPhraseEntryScreen.show(activity) { seed ->
                phraseEntryScreen=null
                if(destroyed.get() || pageEpoch.get()!=expectedPage) { seed?.fill(0);held.close();return@show }
                try {
                    val posted=held.postMain({ child -> call.inWork(child) {
                        if(seed==null) call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED)))
                        else call.requireWork().reply(Result.success(JSObject().put("handle",com.skammessenger.history.NativeRestorePhrase.put(seed))))
                    } },{ seed?.fill(0) })
                    if(!posted)seed?.fill(0)
                } catch(error:Throwable) { seed?.fill(0) } finally { held.close() }
            }
        } catch(error:Throwable) { held.close();throw error }
    }
    /** «Войти с другого телефона» - the QR, the code from the old phone's
     * «S.K.A.M — system», then the account's seed kept natively as collectRestorePhrase keeps it: the page gets its one-time
     * handle for CryptoPlugin.unlock({phrase}) and the account's name. Closing the window answers CANCELLED. */
    fun collectDeviceLink(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedCollectDeviceLink(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    private var deviceLinkScreen:com.skammessenger.history.NativeDeviceLinkScreen?=null
    private fun typedCollectDeviceLink(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data)
        val owner=activity as? androidx.activity.ComponentActivity ?: throw VaultException(VaultError.UNAVAILABLE)
        val held=call.requireWork().fork()
        val expectedPage=pageEpoch.get()
        try {
            deviceLinkScreen?.close();deviceLinkScreen=null
            deviceLinkScreen=com.skammessenger.history.NativeDeviceLinkScreen.show(owner,com.skammessenger.history.DeviceLinkHttp.buildOrigin()) { seed,name ->
                deviceLinkScreen=null
                if(destroyed.get() || pageEpoch.get()!=expectedPage) { seed?.fill(0);held.close();return@show }
                try {
                    val posted=held.postMain({ child -> call.inWork(child) {
                        if(seed==null) call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED)))
                        else call.requireWork().reply(Result.success(JSObject().put("handle",com.skammessenger.history.NativeTwelve.handleOf(seed)).put("name",name)))
                    } },{ seed?.fill(0) })
                    if(!posted)seed?.fill(0)
                } catch(error:Throwable) { seed?.fill(0) } finally { held.close() }
            }
        } catch(error:Throwable) { held.close();throw error }
    }
    fun openPhrase(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedOpenPhrase(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    fun biometric(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");biometricBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun biometricDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        biometricBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun biometricBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        ticket to JSONObject().put("ticket",ticket).put("enabled",gateway.biometricEnabled(ticket))
    }
    /** Turning it on asks for the fingerprint once (the key needs it to seal); turning it off does not. */
    fun setBiometric(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedSetBiometric(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        try {
            NativeDmBridgeWire.exact(call.data,"ticket","enabled")
            val ticket=NativeDmBridgeWire.ticket(call.data);val enabled=NativeDmBridgeWire.boolean(call.data,"enabled")
            if(!enabled) enqueue(call,{ gateway.disableBiometric(ticket);ticket to JSONObject().put("ticket",ticket).put("enabled",false) })
            else {
                val expectedPage=pageEpoch.get()
                operations.execute {
                    try {
                        demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                        val enrollment=gateway.beginBiometricEnrollment(ticket)
                        val abandon={ operations.execute { try { vault?.abandonBiometricEnrollment(enrollment) } catch(_:Throwable) { } } }
                        activity.runOnUiThread {
                            if(destroyed.get() || pageEpoch.get()!=expectedPage) { abandon();call.reject("Вход изменился","LOCKED") }
                            else biometricPrompt(activity.getString(R.string.biometric_title_enroll),enrollment.cipher) { authorized ->
                                if(authorized==null) { abandon();call.reject("Отпечаток не подтверждён","CANCELLED") }
                                else enqueue(call,{
                                    // A stale entry refuses before the store can retire the fresh key itself.
                                    try { gateway.finishBiometricEnrollment(ticket,enrollment,authorized) }
                                    catch(error:Throwable) { try { vault?.abandonBiometricEnrollment(enrollment) } catch(_:Throwable) { };throw error }
                                    ticket to JSONObject().put("ticket",ticket).put("enabled",true)
                                })
                            }
                        }
                    } catch(error:Throwable) { reject(call,error) }
                }
            }
        } catch(error:Throwable) { reject(call,error) }
    }
    /** Display state of this account's own messages in one chat: queued, sent or delivered (never read status). */
    fun deliveryStates(call:ModuleCall)=run(call) {
        val (peer,ids)=NativeDmBridgeWire.deliveryRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.deliveryStates(ticket,gateway.deliveryStates(ticket,peer,ids))
    }
    /** Display state of this account's own messages in one v2 group: queued, sent, delivered (the server's signed word) or
     * refused. */
    fun groupDeliveryStates(call:ModuleCall)=run(call) {
        val (group,ids)=NativeDmBridgeWire.groupDeliveryRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.deliveryStates(ticket,gateway.groupDeliveryStates(ticket,group,ids))
    }
    fun autoLock(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");autoLockBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun autoLockDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        autoLockBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun autoLockBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        ticket to JSONObject().put("ticket",ticket).put("seconds",gateway.autoLock(ticket).milliseconds/1000)
    }
    fun setAutoLock(call:ModuleCall)=run(call) {
        val value=NativeDmBridgeWire.autoLock(call.data);setAutoLockBody(NativeDmBridgeWire.ticket(call.data),value) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the delay in Kotlin, held to the rule. */
    internal fun setAutoLockDirect(call:NativeAccountEntryNativeTextCall,ticket:String,seconds:Int)=run(call) {
        setAutoLockBody(NativeDmBridgeWire.ticketOf(ticket),NativeDmBridgeWire.autoLockOf(seconds.toLong())) }
    private fun setAutoLockBody(ticket:String,value:HistoryAutoLock):Pair<String,JSONObject> {
        gateway.setAutoLock(ticket,value)
        return ticket to JSONObject().put("ticket",ticket).put("seconds",value.milliseconds/1000)
    }
    /** The open account changes its own code (a wrong old code counts in the vault attempt counter). Success
     * ends this entry, so the reply is not tied to its ticket; both codes are wiped after the call. */
    fun changeCode(call:ModuleCall)=trusted(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        if(call is NativeAccountEntryNativeTextCall) { typedChangeCode(call);return@trusted }
        var codes:Pair<CharArray,CharArray>?=null
        try {
            val parsed=NativeDmBridgeWire.codeChange(call.data);codes=parsed
            val ticket=NativeDmBridgeWire.ticket(call.data)
            val expectedPage=pageEpoch.get()
            operations.execute {
                var wrong=false
                try {
                    demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                    val ended=try { gateway.changeCode(ticket,parsed.first,parsed.second) } catch(error:VaultException) {
                        // The vault answers a wrong current code with LOCKED; while this entry is still open that is
                        // all it can mean here, and the page must keep the entry instead of signing out.
                        wrong=error.code==VaultError.LOCKED && gateway.replyCurrent(ticket);throw error
                    }
                    dispose(ended)
                    activity.runOnUiThread {
                        if(!destroyed.get() && pageEpoch.get()==expectedPage && appTrusted())call.resolve(JSObject().put("changed",true))
                        else call.reject("Вход изменился","LOCKED")
                    }
                } catch(error:Throwable) { if(wrong)call.reject("Неверный текущий код","WRONG_CODE") else reject(call,error) }
                finally { parsed.first.fill('\u0000');parsed.second.fill('\u0000') }
            }
            codes=null // The worker owns and wipes them now.
        } catch(error:Throwable) { codes?.let { it.first.fill('\u0000');it.second.fill('\u0000') };reject(call,error) }
    }
    /** The open account's opening PIN on ({enabled:true}, the new PIN the
     * page asked twice) or off ({enabled:false}, the current PIN). Success ends this entry like a code change: on, the next
     * open asks the PIN; off, the page reopens without a code. A wrong current PIN keeps the entry (WRONG_CODE). Only the
     * private page's typed route has it. */
    fun setPin(call:ModuleCall)=trusted(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        if(call is NativeAccountEntryNativeTextCall) { typedSetPin(call);return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    private var welcomeScreen:com.skammessenger.history.NativeStartScreen?=null
    private var welcomeKind=""
    /** The welcome / registration screen natively (history/NativeWelcomeScreen),
     * before any account: {state} opens it or gives the open one the page's state ({close:true} closes it). Its password stays
     * native (NativeSetupPassword, for the page's createAndSeal {held:true}); the page gets only the screen's actions.
     * {screen:"accounts"}: the accounts' start page instead (history/NativeAccountsStartScreen). A close names its screen and
     * closes only that one (the page's two screens hand over to each other). */
    fun welcome(call:ModuleCall)=trusted(call) {
        try {
            NativeDmBridgeWire.exact(call.data,"state")
            val state=call.data.optJSONObject("state") ?: throw VaultException(VaultError.INVALID)
            val screen=state.optString("screen","welcome")
            val open=welcomeScreen
            val opening=!state.optBoolean("close") && !(open!=null && welcomeKind==screen)
            // After an erase SKAM starts again (endAfterErase): the dying page shows nothing of its own meanwhile.
            if(opening && ending) { val none=JSObject().put("shown",false)
                if(call is NativeAccountEntryNativeTextCall) call.requireWork().reply(Result.success(none)) else call.resolve(none);return@trusted }
            com.skammessenger.chats.StartSnapshot.hide();dropEarlyPad()
            // A start screen fades in over the start's mark, which goes once it is there (never the page's
            // own black between them); a new start screen also ends a creation's picture (it failed back to the welcome).
            if(opening) { com.skammessenger.chats.StartSnapshot.dropBrandAfter(260);com.skammessenger.history.NativeCreatingCover.dropWhole() }
            else com.skammessenger.chats.StartSnapshot.dropBrand()
            demand(screen=="welcome" || screen=="accounts",VaultError.INVALID)
            when {
                state.optBoolean("close") -> if(open!=null && welcomeKind==screen) { welcomeScreen=null;open.close() }
                open!=null && welcomeKind==screen -> open.update(state)
                else -> {
                    welcomeScreen=null;open?.close()
                    val owner=activity as? androidx.activity.ComponentActivity ?: throw VaultException(VaultError.UNAVAILABLE)
                    // "cancel": Back on «Новый аккаунт».
                    val kinds=if(screen=="accounts")setOf("open","add","byCode") else setOf("create","lang","restore","cancel","code")
                    val epoch=pageEpoch.get() // A tap goes to the page that opened the screen, never to a newer one.
                    val act={ kind:String,data:JSONObject ->
                        if(!destroyed.get() && kind in kinds && pageEpoch.get()==epoch) {
                            // The welcome's language is the native screens' too.
                            if(kind=="lang")data.optString("code").takeIf { it.isNotEmpty() }?.let { AppLanguage.apply(activity,it) }
                        }
                    }
                    var made:com.skammessenger.history.NativeStartScreen?=null
                    val closed={ if(welcomeScreen===made)welcomeScreen=null }
                    made=if(screen=="accounts")com.skammessenger.history.NativeAccountsStartScreen.show(owner,state,act,closed)
                        else com.skammessenger.history.NativeWelcomeScreen.show(owner,state,act,closed)
                    welcomeScreen=made;welcomeKind=screen
                }
            }
            val result=JSObject().put("shown",welcomeScreen!=null)
            if(call is NativeAccountEntryNativeTextCall) call.requireWork().reply(Result.success(result)) else call.resolve(result)
        } catch(error:Throwable) { reject(call,error) }
    }
    /** The open account's recovery phrase in its own
     * secure window (NativeIdentityBackupScreen) - for the account's PIN, or, for the phone's one account without a PIN, after
     * the phone's own screen lock. The page only asks ({ticket, kind: "pin"|"pattern"}, the pad shown first); the words never
     * reach it. Only the private page's typed route has it. */
    fun showRecoveryPhrase(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { typedShowRecoveryPhrase(call);return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** The WebView plan's S2: a start notice in a native window with the page's own words. Typed route only. */
    fun notice(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedNotice(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** Review P1-1: the V2 backup string in its own native window (typedShowBackupString). Typed route only. */
    fun showBackupString(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedShowBackupString(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** {ticket} - before the first connect, the entry's line without dialing; then
     * authenticate opens the vault on it at once (the chats are drawn) and the page's reconnect signs it in. {local:false}:
     * the ordinary first connect (a device not enrolled or removed). */
    fun openLocal(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");openLocalBody(NativeDmBridgeWire.ticket(call.data))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the local open of [ticket], in Kotlin. */
    internal fun openLocalDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) { openLocalBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun openLocalBody(ticket:String):Pair<String,JSONObject> {
        val local=gateway.prepareLocalCaptured(net(),ticket)
        if(local)localEntry=ticket to pageEpoch.get()
        return ticket to JSONObject().put("ticket",ticket).put("local",local)
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the sign-in of [ticket], with the ticket in
     * Kotlin held to the wire's rule; the trust check, the queue and the call's Work as before. */
    // S23 2026-11-24 (475 chats): the reconnect's sign-in waited 0.76 s behind the list's first whole read - it goes first now.
    internal fun authenticateDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=runFirst(call) {
        val t=NativeDmBridgeWire.ticketOf(ticket)
        authenticateEntry(t)
        startListEarly(t)
        t to NativeDmBridgeWire.ready(t)
    }
    fun authenticate(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket")
        val ticket=NativeDmBridgeWire.ticket(call.data)
        authenticateEntry(ticket)
        startListEarly(ticket)
        ticket to NativeDmBridgeWire.ready(ticket)
    }
    /** S5a: the request of the pad the start flow shows (its fingerprint key goes to the flow, not to the page), and that pad. */
    @Volatile private var startPadRequest:String?=null
    private var startPad:com.skammessenger.history.NativeUnlockPad?=null
    internal fun startPage()=pageEpoch.get()
    /** The start flow's entry ends (a start it gives back, or the page went): the open being made, or the open entry. */
    internal fun releaseStartEntry(ticket:String?,requestId:String?) {
        // S5a: the flow's own pad goes with it (its close answers the flow's call, which is no longer live).
        // S5a review: only that pad - another one shown since (the page's own) stays.
        if(requestId!=null && startPadRequest==requestId) { val p=startPad;startPadRequest=null;startPad=null
            if(p!=null && unlockPad===p) { unlockPad=null;p.close() } }
        // S6b review (1): the flow's phrase window goes too - words typed in it after the give-back would open over the page's.
        if(requestId!=null && phraseEntryRequest==requestId) { phraseEntryRequest=null;phraseEntryScreen?.close();phraseEntryScreen=null }
        if(requestId!=null)dispose(gateway.cancelOpen(requestId))
        if(ticket!=null)dispose(gateway.cancel(ticket))
    }
    /** S6c: a pad the native start or the native lock shows; typedOpenPad routes its keys to it, never to the page. */
    interface PadOwner { val pageEpoch:Long;fun owns(id:String):Boolean;fun padAction(kind:String) }
    /** S6c: the reopening after a lock the page asked for (NativeLockFlow); one at a time, this page's only. */
    @Volatile private var lockFlow:NativeLockFlow?=null
    /** The page epoch whose page let native carry its locks with a code (lockOwner); -1: none. */
    @Volatile private var nativeLocksEpoch=-1L
    /** S6c: the page's lock hook ([script] on window.__skamNativeLock); [done] false when the page has none. */
    internal fun tellPageLock(script:String,done:(Boolean)->Unit) {
        linkMain.post { done(false) } // No page with a lock hook.
    }
    /** S6c handshake: {native} - whether this page's locks with a code reopen natively (the native start chosen, QA builds, the
     * page in the document, fewer than two reopenings in a row not taken). Asked once at the page's first sign-in. */
    fun lockOwner(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedLockOwner(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    private fun typedLockOwner(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data)
        val native=BuildConfig.QA_BUILD && StartOwner.effective(context)==StartOwner.Mode.HYBRID && !NativeSessionSwitch.runs(context) &&
            StartOwner.lockFails(context)<2 && !destroyed.get()
        if(native)nativeLocksEpoch=pageEpoch.get()
        call.requireWork().reply(Result.success(JSObject().put("native",native)))
    }
    /** S6c: the entry the native lock reopened and signed in, taken once by its page;
     * {adopted:false} otherwise, answered after the flow's entry was released. */
    fun adoptReopened(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedAdoptReopened(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    private fun typedAdoptReopened(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data)
        val expectedPage=pageEpoch.get()
        val page={ !destroyed.get() && pageEpoch.get()==expectedPage }
        val held=call.requireWork().fork()
        val answered=AtomicBoolean(false)
        val answer={ json:JSObject,final:()->Boolean ->
            if(answered.compareAndSet(false,true)) try {
                held.postMain({ child -> call.inWork(child) { call.requireWork().reply(Result.success(json),final) } },
                    { android.util.Log.w("SKAM","lock flow: the adoption's answer was dropped") })
            } catch(error:Throwable) { android.util.Log.w("SKAM","lock flow: the adoption's answer failed "+error.javaClass.simpleName) } finally { held.close() }
        }
        activity.runOnUiThread {
            val flow=lockFlow?.takeIf { it.epoch==expectedPage }
            if(!page() || flow==null) { answer(JSObject().put("adopted",false),page);return@runOnUiThread }
            try {
                val e=flow.claim({ t -> runCatching { gateway.replyCurrent(t) }.getOrDefault(false) }) { deviceOpenAllowedNow() }
                if(e!=null) {
                    val json=JSObject().put("adopted",true).put("protocol",2).put("phase","ready").put("ticket",e.ticket).put("pubkey",e.pubkey)
                        .put("server",e.server).put("local",e.local).put("offline",e.offline).put("reply",e.reply ?: JSONObject.NULL)
                        .put("asked",e.asked)
                    answer(json) { page() && runCatching { gateway.replyCurrent(e.ticket) }.getOrDefault(false) }
                } else {
                    flow.giveBack("not taken")
                    val failed=flow.localFailed
                    afterRelease(0) { answer(JSObject().put("adopted",false).apply { if(failed)put("localFailed",true) },page) }
                }
            } catch(error:Throwable) {
                android.util.Log.w("SKAM","lock flow: the adoption failed "+error.javaClass.simpleName)
                runCatching { flow.giveBack("the adoption failed") }
                afterRelease(0) { answer(JSObject().put("adopted",false),page) }
            }
        }
    }
    /** S6c: [done] on Main once a flow's given-back entry was released (afterRelease). */
    internal fun afterFlowRelease(done:()->Unit) { linkMain.post { afterRelease(0,done) } }
    /** Main: [done] once the given-back entry's release ended (at most 5 s), so the page's own open is not refused for it. */
    private fun afterRelease(waited:Int,done:()->Unit) {
        if(waited>=5000 || runCatching { gateway.capturedCleanupReturned() }.getOrDefault(true)) { done();return }
        linkMain.postDelayed({ afterRelease(waited+50,done) },50)
    }
    /** The entry the start opened in this page (the device key, a code or the phrase on the pad, the fingerprint) and that
     * page's epoch; never a registration's or a reopening's within a page (S1 checks the page's own first list too). */
    @Volatile private var startEntry:Pair<String,Long>?=null
    /** The entry opened on its line without dialing in this page (openLocal said so): review 2026-11-09 - only such a start
     * gets the early list, as its page then signs in offline (no terms, no server state that could still stop the start). */
    @Volatile private var localEntry:Pair<String,Long>?=null
    /** The page epoch whose page asked for a native list first (its own first pass): the page carries the list from then on. */
    @Volatile private var pageListEpoch=-1L
    /** S1's list mounted natively and not yet taken over by the page: (ticket, page epoch). Main thread. */
    private var earlyList:Pair<String,Long>?=null
    /** The WebView plan's S1 (2026-11-09): with the native start chosen (StartOwner HYBRID, QA builds), the start's chat list
     * and its tab bar come at the sign-in itself, not at the page's first pass after its own steps (settings, terms, the
     * server's state, the names: about 1.5 s on an emulator). Only the entry the start opened, before the page's first list,
     * never for an account signed out of (its chats wait for the password, confirmSignIn) nor at a registration (its phrase
     * page comes first). On the text thread, right after the sign-in. */
    private fun startListEarly(ticket:String) {
        if(StartOwner.effective(context)!=StartOwner.Mode.HYBRID)return
        val epoch=pageEpoch.get()
        val opened=startEntry ?: return
        if(opened.first!=ticket || opened.second!=epoch || pageListEpoch==epoch)return
        if(PageFlags.get("sm_v2_offer_phrase")=="1")return
        if(localEntry!=ticket to epoch)return
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        if(NativeSignedOut.card(context,me)?.signedOut==true)return
        // Review 2026-11-09: the account's own «keep media» before any chat opens (the page's pass says it only later).
        val keep=runCatching { com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).keepMedia() }.getOrNull() ?: return
        chatKeepMedia=keep
        startEntry=null
        linkMain.post { mountEarlyList(ticket,me,epoch) }
    }
    /** A page that has not taken the early list over in 20 s (its start stopped on a screen of its own) gets its screen back. */
    private val earlyWatch=Runnable {
        val e=earlyList ?: return@Runnable
        earlyList=null;earlyTaps.clear()
        if(pageListEpoch==e.second || pageEpoch.get()!=e.second)return@Runnable
        android.util.Log.w("SKAM","start: the page did not take the early list in 20 s")
        // Review 2026-11-09: what was opened from it goes too, not only the list (the page's start stopped on its own screen).
        chatScreen?.close();chatScreen=null;contactCard?.close();contactCard=null;groupPanel?.let { p -> groupPanel=null;p.close() }
        findUser?.close();findUser=null;createGroup?.close();createGroup=null
        if(chatListTicket==e.first) { chatList?.close();chatList=null;chatListTicket=null }
        tabBar?.close();tabBar=null
    }
    /** Main: a lock or a new page - an early list's state of the page before goes. */
    private fun forgetEarlyList() { earlyList=null;earlyTaps.clear();linkMain.removeCallbacks(earlyWatch) }
    private fun mountEarlyList(ticket:String,me:String,epoch:Long) {
        val current={ !destroyed.get() && pageEpoch.get()==epoch && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        if(!current() || pageListEpoch==epoch || chatList!=null)return
        StartOwner.startedOnce(context,epoch)
        earlyList=ticket to epoch
        val b=NativeTabsLayout.keptBottom(context,pageAnchor()) ?: NativeTabsLayout.bottomShare(activity);tabBottom=b
        syncLanguage(ticket)
        showChatList(ticket,me,current,true,b)
        showTabBar(ticket,me,current,true)
        StartTiming.mark("list mounted natively",again=true)
        linkMain.removeCallbacks(earlyWatch);linkMain.postDelayed(earlyWatch,20_000)
    }
    /** The page's first list call in its page: it carries the list from here (S1's early list is its now). */
    private fun pageTookList(epoch:Long) {
        if(pageListEpoch==epoch)return
        pageListEpoch=epoch
        linkMain.post { val e=earlyList ?: return@post
            if(e.second!=epoch)return@post
            earlyList=null;linkMain.removeCallbacks(earlyWatch);StartOwner.ended(context)
            StartTiming.mark("page took the early list",again=true)
            // Taps of the early bar and lock were kept for a page; there is none to take them any more.
            earlyTaps.clear() }
    }
    /** S1 review 2026-11-09: what was tapped on the early list's tab bar or its lock before the page took the list (its calls
     * would go nowhere), kept for the page - the last tab and the lock. Main thread. */
    private val earlyTaps=ArrayList<String>()
    private fun earlyWaiting()=earlyList?.let { pageListEpoch!=it.second } ?: false
    /** The sign-in of [ticket]'s entry on its line, the page's (authenticate) or native's own (the WebView plan's S3 reconnect):
     * the vault's session, the kill token and the start page's card. Off Main. */
    private fun authenticateEntry(ticket:String) {
        // How long the native part of the first sign-in takes (durations only).
        val started=android.os.SystemClock.elapsedRealtime()
        gateway.authenticate(ticket)
        // The kill token natively after every sign-in (kill-token-sync.js was the page's): read
        // the server's state, register when it differs; a registered one costs one read, a failure waits for the next sign-in.
        runCatching { val me=gateway.scope(ticket).account
            syncKillTokenNative(ticket,me) { !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
            // This window's intake key to the server, now and when a later one is sealed.
            intakeSignedIn=ticket to me
            vault?.intakeSealed={ intakeSignedIn?.let { (t,who) -> registerIntakeKey(t,who) } }
            registerIntakeKey(ticket,me)
            // The start page's card from the server's sign-in reply.
            runCatching { net().lastAuthed }.getOrNull()?.takeIf { it.first==me }?.let { (_,name,handle) ->
                // Cleaned as the page did (native-text.js rememberAccount): no control characters, at most 64.
                val shown=name.orEmpty().filterNot { it.isISOControl() }.trim().take(64).ifBlank { "SKAM" }
                runCatching { rememberCard(ticket,shown,handle.orEmpty()) } } }
        try { android.util.Log.w("SKAM","timing: authenticate "+(android.os.SystemClock.elapsedRealtime()-started)+" ms ("+finishTiming+")") } catch(_:Throwable) { }
        StartTiming.mark("authenticated",again=true)
    }
    fun prepareText(call:ModuleCall)=run(call) {
        val draft=NativeDmBridgeWire.draft(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val manifest=gateway.prepare(ticket,draft)
        ticket to JSONObject().put("ticket",ticket).put("logicalId",manifest.logicalId).put("status","queued")
    }
    /** A reply, a forward or a reaction (inner format 2); the same durable queue admission as prepareText. */
    fun prepareMessage(call:ModuleCall)=run(call) {
        val draft=NativeDmBridgeWire.messageDraft(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val manifest=gateway.prepareMessage(ticket,draft)
        ticket to JSONObject().put("ticket",ticket).put("logicalId",manifest.logicalId).put("status","queued")
    }
    fun page(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer","afterSequence","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val after=NativeDmBridgeWire.integer(call.data,"afterSequence",0,9007199254740991L)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val scope=gateway.scope(ticket)
        val page=gateway.page(ticket,peer,after,limit)
        ticket to NativeDmBridgeWire.page(ticket,scope,peer,page)
    }
    /** The last rows of one chat, in the page format: the chat list's preview and unread count. */
    fun tail(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val scope=gateway.scope(ticket)
        ticket to NativeDmBridgeWire.page(ticket,scope,peer,gateway.tail(ticket,peer,limit))
    }
    /** The tails of up to 16 chats in one read: the chat list's lines. */
    fun tails(call:ModuleCall)=run(call) {
        val (peers,limit)=NativeDmBridgeWire.tailsRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val scope=gateway.scope(ticket)
        val pages=gateway.tails(ticket,peers,limit)
        try { ticket to NativeDmBridgeWire.tails(ticket,scope,peers,pages) } finally { pages.forEach { p -> p.messages.forEach { it.wipe() } } }
    }
    /** This device's own chat marks (kept in the vault, never sent): seen up to, cleared before. */
    fun chatMarks(call:ModuleCall)=run(call) {
        val peers=NativeDmBridgeWire.marksRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.marks(ticket,gateway.chatMarks(ticket,peers,NativeDmBridgeWire.MARK_KINDS))
    }
    fun setChatSeen(call:ModuleCall)=setChatMark(call,NativeHistoryStore.ChatMark.SEEN)
    private fun setChatMark(call:ModuleCall,mark:NativeHistoryStore.ChatMark)=run(call) {
        val (peer,at)=NativeDmBridgeWire.setMark(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.setChatMark(ticket,mark,peer,at)
        ticket to JSONObject().put("ticket",ticket)
    }
    /** Whether this account accepted one invitation ({ticket, group, invitationId}). */
    fun groupInvite(call:ModuleCall)=run(call) {
        val (group,id)=NativeDmBridgeWire.invitationKey(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.invitation(ticket,gateway.groupInvitation(ticket,group,id))
    }
    // ---------- Groups v2 (2026-10-07): additive; the same ticket, page and origin rules as the chat methods ----------
    /** {ticket, afterRecordId, limit}: the group list with each group's members, roles and name. */
    fun groupChats(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","afterRecordId","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data);val after=NativeDmBridgeWire.directoryCursor(call.data)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val (page,views)=gateway.groupChats(ticket,after,limit)
        ticket to NativeDmBridgeWire.groupChats(ticket,page,views)
    }
    /** {ticket, groups}: this device's marks of these group chats (kept in the vault, never sent). */
    fun groupMarks(call:ModuleCall)=run(call) {
        val groups=NativeDmBridgeWire.groupMarksRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.groupMarks(ticket,gateway.groupChatMarks(ticket,groups))
    }
    /** {ticket, group, mark, at}: seen up to / cleared before (only forward), muted until or the screenshot choice of a group chat. */
    fun setGroupMark(call:ModuleCall)=run(call) {
        val (group,mark,at)=NativeDmBridgeWire.setGroupMark(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.setGroupChatMark(ticket,group,mark,at)
        ticket to JSONObject().put("ticket",ticket)
    }
    /** {ticket}: every group this device pins (a group with no message yet too), with when it first pinned it. */
    fun groupList(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.groupList(ticket,gateway.groupList(ticket))
    }
    /** {ticket, group}: one group's pinned head (members, owner, administrators) and name, or null. */
    fun groupRoster(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    fun groupPage(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data,"afterSequence","limit");val ticket=NativeDmBridgeWire.ticket(call.data)
        val after=NativeDmBridgeWire.integer(call.data,"afterSequence",0,9007199254740991L)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val scope=gateway.scope(ticket)
        ticket to NativeDmBridgeWire.groupPage(ticket,scope,group,gateway.groupPage(ticket,group,after,limit))
    }
    /** The tails of up to 16 v2 groups in one read: the group list's lines. */
    fun groupTails(call:ModuleCall)=run(call) {
        val (groups,limit)=NativeDmBridgeWire.groupTailsRequest(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val scope=gateway.scope(ticket)
        val pages=gateway.groupTails(ticket,groups,limit)
        try { ticket to NativeDmBridgeWire.groupTails(ticket,scope,groups,pages) } finally { pages.forEach { p -> p.messages.forEach { it.wipe() } } }
    }
    fun groupTail(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data,"limit");val ticket=NativeDmBridgeWire.ticket(call.data)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val scope=gateway.scope(ticket)
        ticket to NativeDmBridgeWire.groupPage(ticket,scope,group,gateway.groupTail(ticket,group,limit))
    }
    /** A group message: sent now, or queued for the outgoing group lane, or refused for good. */
    fun sendGroup(call:ModuleCall)=run(call) {
        val draft=NativeDmBridgeWire.groupMessageDraft(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.groupSent(ticket,draft.logicalId,gateway.sendGroup(ticket,draft))
    }
    fun createGroup(call:ModuleCall)=run(call) {
        val (requestId,name)=NativeDmBridgeWire.groupCreation(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val head=gateway.createGroup(ticket,requestId,name)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,head.group))
    }
    // ---------- «Пространства» ----------
    private fun spaceKeys(o:JSONObject,vararg keys:String) { demand(o.keys().asSequence().toSet()==keys.toSet(),VaultError.INVALID) }
    private fun spaceText(o:JSONObject,k:String)=o.opt(k) as? String ?: throw VaultException(VaultError.INVALID)
    private fun spaceLong(o:JSONObject,k:String)=when(val v=o.opt(k)) { is Int -> v.toLong();is Long -> v;else -> throw VaultException(VaultError.INVALID) }
    /** {ticket, space, name, roles:[{id,name,color}], channels:[{id,group,name,kind,roles}], members:{account:role}}: this account
     * publishes its space's next revision - every channel a group it owns - signed by its account key, kept, and sent to
     * the members by every channel open to all of them (its general channels). */
    fun publishSpace(call:ModuleCall)=run(call) {
        val d=call.data;spaceKeys(d,"ticket","space","base","name","roles","channels","members")
        val ticket=NativeDmBridgeWire.ticket(d)
        ticket to publishSpaceDraft(ticket,d)
    }
    /** A draft's folds, roles, channels and members as the page or the native screen sent them (checked: keys, types). */
    private class SpaceDraftParts(val categories:List<com.skammessenger.spaces.SpaceManifest.Category>,val roles:List<com.skammessenger.spaces.SpaceManifest.Role>,
                                  val channels:List<com.skammessenger.spaces.SpaceManifest.Channel>,val members:Map<String,String>)
    private fun spaceDraftParts(d:JSONObject):SpaceDraftParts {
        // A draft may name categories, a channel's category and a role's rights and access.
        val two=d.has("categories")
        val categories=if(!two) emptyList() else (d.opt("categories") as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)).let { a -> List(a.length()) { i ->
            val c=a.opt(i) as? JSONObject ?: throw VaultException(VaultError.INVALID);spaceKeys(c,"id","name")
            com.skammessenger.spaces.SpaceManifest.Category(spaceText(c,"id"),spaceText(c,"name")) } }
        val roles=(d.opt("roles") as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)).let { a -> List(a.length()) { i ->
            val r=a.opt(i) as? JSONObject ?: throw VaultException(VaultError.INVALID)
            if(two && r.has("perms")) {
                spaceKeys(r,"id","name","color","perms","access")
                val acc=r.opt("access") as? JSONObject ?: throw VaultException(VaultError.INVALID)
                val access=acc.keys().asSequence().associateWith { k -> when(spaceText(acc,k)) { "hide" -> com.skammessenger.spaces.SpaceManifest.Level.HIDE
                    "read" -> com.skammessenger.spaces.SpaceManifest.Level.READ;"write" -> com.skammessenger.spaces.SpaceManifest.Level.WRITE
                    else -> throw VaultException(VaultError.INVALID) } }
                com.skammessenger.spaces.SpaceManifest.Role(spaceText(r,"id"),spaceText(r,"name"),spaceLong(r,"color").toInt(),spaceLong(r,"perms").toInt(),access)
            } else { spaceKeys(r,"id","name","color")
                com.skammessenger.spaces.SpaceManifest.Role(spaceText(r,"id"),spaceText(r,"name"),spaceLong(r,"color").toInt()) } } }
        val channels=(d.opt("channels") as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)).let { a -> List(a.length()) { i ->
            val c=a.opt(i) as? JSONObject ?: throw VaultException(VaultError.INVALID)
            if(two && c.has("category"))spaceKeys(c,"id","group","name","kind","roles","category") else spaceKeys(c,"id","group","name","kind","roles")
            val kind=when(spaceText(c,"kind")) { "text" -> com.skammessenger.spaces.SpaceManifest.Kind.TEXT;"voice" -> com.skammessenger.spaces.SpaceManifest.Kind.VOICE
                else -> throw VaultException(VaultError.INVALID) }
            val allowed=(c.opt("roles") as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)).let { r -> List(r.length()) { j -> r.opt(j) as? String ?: throw VaultException(VaultError.INVALID) } }
            val category=if(!c.has("category") || c.isNull("category")) null else spaceText(c,"category")
            com.skammessenger.spaces.SpaceManifest.Channel(spaceText(c,"id"),spaceLong(c,"group"),spaceText(c,"name"),kind,allowed,category) } }
        val membersObj=d.opt("members") as? JSONObject ?: throw VaultException(VaultError.INVALID)
        val members=membersObj.keys().asSequence().associateWith { spaceText(membersObj,it) }
        return SpaceDraftParts(categories,roles,channels,members)
    }
    /** Operations thread: [d] ({space, base, name, roles, channels, members} and, from the native screen, categories - version
     * 2) signed, kept and sent as publishSpace says; {ticket, space, revision, refused}. */
    private fun publishSpaceDraft(ticket:String,d:JSONObject):JSONObject {
        val me=gateway.scope(ticket)
        val space=spaceText(d,"space")
        val two=d.has("categories")
        spaceKeys(d,*(listOf("space","base","name","roles","channels","members")+(if(two)listOf("categories") else emptyList())+(if(d.has("ticket"))listOf("ticket") else emptyList())).toTypedArray())
        val parts=spaceDraftParts(d)
        val categories=parts.categories;val roles=parts.roles;val channels=parts.channels;val members=parts.members
        val (revision,parent)=gateway.nextSpaceRevision(ticket,space)
        // The revision the page built its draft on: another phone of this account published since -> STALE, never undone (review M5).
        demand(spaceLong(d,"base")==revision-1,VaultError.STALE)
        // A draft that knows nothing of version 2 (the page's) never writes over a version 2 document: its categories and
        // rights would be lost without a word.
        if(!two && revision>1L) {
            val kept=gateway.spaceDocuments(ticket).firstOrNull { runCatching { JSONObject(it.first).optString("space")==space && JSONObject(it.first).optString("owner")==me.account }.getOrDefault(false) }
            demand(kept==null || JSONObject(kept.first).optInt("v",1)<2,VaultError.STALE)
        }
        val m=try { com.skammessenger.spaces.SpaceManifest(com.skammessenger.spaces.SpaceManifest.VERSION,me.server,space,me.account,revision,parent,spaceText(d,"name"),roles,channels,members,
            System.currentTimeMillis(),categories).let { if(it.needsV2()) it else it.copy(v=1) }.validate() } catch(_:com.skammessenger.spaces.SpaceManifest.Invalid) { throw VaultException(VaultError.INVALID) }
        for(c in m.channels)demand(gateway.ownsGroup(ticket,c.group),VaultError.INVALID)
        val general=m.general()
        demand(general.isNotEmpty(),VaultError.INVALID)
        val payload=com.skammessenger.spaces.SpaceManifestWire.encode(m)
        val sig=crypto().signSpaceForPlugins(payload)
        gateway.keepOwnSpace(ticket,payload,sig)
        var refused=0
        for(c in general)refused+=gateway.shareSpaceDocument(ticket,c.group,m.space,m.revision,"$sig.$payload").refused.size
        return JSONObject().put("ticket",ticket).put("space",m.space).put("revision",m.revision).put("refused",refused)
    }
    /** Off the operations thread:
     * what [next] says each role may in its text channels laid onto their groups (spaces/SpaceRights): administrators with
     * their role's rights, who of the members writes. [previous]: the document before (null: a new space). The vault's
     * steps go to the operations thread one by one, the server's calls stay here. How many changes did not go through now
     * (made again with the next publish: the document is the channels' rule). */
    private fun applySpaceRights(ticket:String,me:String,previous:com.skammessenger.spaces.SpaceManifest?,next:com.skammessenger.spaces.SpaceManifest):Int {
        var failed=0
        for(c in next.channels.filter { it.kind==com.skammessenger.spaces.SpaceManifest.Kind.TEXT }) {
            val state=runCatching {
                val head=onOperations { gateway.groupView(ticket,c.group)?.head } ?: return@runCatching null
                val p=net().requestNative(me,JSONObject().put("t","get_group_permissions_v2").put("group",c.group))
                val a=p.optJSONArray("restricted") ?: org.json.JSONArray()
                com.skammessenger.spaces.SpaceRights.GroupState(head.admins.toSet(),adminRightsOf(p),(0 until a.length()).mapNotNull { a.optJSONObject(it) }
                    .associate { it.optString("account") to (if(it.isNull("until"))null else it.optLong("until")) },p.optBoolean("membersWrite",true))
            }.getOrNull()
            if(state==null) { failed++;continue }
            val plan=com.skammessenger.spaces.SpaceRights.plan(previous,next,c,state)
            if(plan.empty)continue
            fun step(block:()->Unit):Boolean { val ok=runCatching(block).isSuccess;if(!ok)failed++;return ok }
            fun setRights(a:String,bits:Int) {
                val r=net().requestNative(me,JSONObject().put("t","set_group_admin_rights_v2").put("group",c.group).put("account",a).put("rights",bits))
                demand(r.optString("t")=="group_admin_rights_set_v2",VaultError.INVALID)
                groupAdminRights[c.group]=(groupAdminRights[c.group] ?: emptyMap())+(a to bits) }
            for(a in plan.unadmin)step { onOperations { gateway.changeGroupRoster(ticket,c.group,"unadmin",a) } }
            // Review 2026-10-25: the rights before the promotion - an administrator without a rights row holds them all on the
            // server. A server that takes rights only for administrators: promoted, then the rights at once, and taken back
            // if they did not go through.
            for((a,bits) in plan.rights)if(a !in plan.admin)step { setRights(a,bits) }
            for(a in plan.admin) {
                val bits=plan.rights[a] ?: 0
                val early=runCatching { setRights(a,bits) }.isSuccess
                if(!step { onOperations { gateway.changeGroupRoster(ticket,c.group,"admin",a) } })continue
                if(!early && !step { setRights(a,bits) })runCatching { onOperations { gateway.changeGroupRoster(ticket,c.group,"unadmin",a) } }
            }
            plan.membersWrite?.let { on -> step { net().requestNative(me,JSONObject().put("t","set_group_permissions_v2").put("group",c.group).put("membersWrite",on)) } }
            for(a in plan.restrict)step { net().requestNative(me,JSONObject().put("t","restrict_group_member_v2").put("group",c.group).put("account",a).put("forMs",JSONObject.NULL)) }
            for(a in plan.lift)step { net().requestNative(me,JSONObject().put("t","restrict_group_member_v2").put("group",c.group).put("account",a).put("forMs",0)) }
        }
        return failed
    }
    /** This account's own kept document of [space], decoded (null: none, or unreadable). */
    private fun ownSpaceManifest(ticket:String,me:String,space:String)=runCatching {
        gateway.spaceDocuments(ticket).asSequence().mapNotNull { (payload,_) -> runCatching { com.skammessenger.spaces.SpaceManifestWire.decode(payload) }.getOrNull() }
            .firstOrNull { it.space==space && it.owner==me } }.getOrNull()
    /** {ticket}: this account's spaces, each its signed document's content as kept. */
    fun spaces(call:ModuleCall)=run(call) {
        spaceKeys(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        val list=org.json.JSONArray()
        for((payload,_) in gateway.spaceDocuments(ticket))list.put(JSONObject(payload))
        ticket to JSONObject().put("ticket",ticket).put("spaces",list)
    }
    /** {ticket, space, period, members, extra}: the owner's payout planned - its lines written PLANNED in the journal before
     * anything is signed - with each person's verified USDT TRC-20 address; who has none is reported. The wallet pays them. */
    fun preparePayout(call:ModuleCall)=run(call) {
        val d=call.data;spaceKeys(d,"ticket","space","period","members","extra");val ticket=NativeDmBridgeWire.ticket(d)
        ticket to preparePayoutFor(ticket,d)
    }
    /** Operations thread: preparePayout of [d] ({space, period, members, extra}); {ticket, lines, noAddress, token}. */
    private fun preparePayoutFor(ticket:String,d:JSONObject):JSONObject {
        fun list(k:String)=(d.opt(k) as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)).let { a -> demand(a.length()<=200,VaultError.INVALID)
            List(a.length()) { i -> a.opt(i) as? String ?: throw VaultException(VaultError.INVALID) } }
        val space=spaceText(d,"space")
        // A payout planned before and never handed to a wallet (its token not taken: nothing was signed) is released first,
        // so its people are not held "planned" for good; a wallet opening it now finds its token gone and pays nothing.
        val me=gateway.scope(ticket).account
        releaseOrphans(ticket,me,space)
        val p=gateway.preparePayout(ticket,space,spaceText(d,"period"),list("members"),list("extra").toSet())
        val lines=org.json.JSONArray();for(l in p.lines)lines.put(JSONObject().put("id",l.id).put("member",l.member).put("address",l.address).put("amount",l.amount))
        // The wallet gets these exact lines from here (a one-time token), never from the page; the names it shows are this
        // account's own for each person (review: the page names nothing the wallet pays).
        var token:String?=null
        if(p.lines.isNotEmpty()) {
            val owner=gateway.scope(ticket).account
            val named=p.lines.map { l -> val n=runCatching { gateway.contact(ticket,l.member,false)?.let { c -> c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" } } }.getOrNull()
                HeldPayoutLine(l.id,n.orEmpty().ifEmpty { l.member.take(8)+"…" },l.address,l.amount) }
            token=com.skammessenger.ratchet.DmV2Wire.base64Url(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) })
            synchronized(heldPayouts) {
                val now=android.os.SystemClock.elapsedRealtime()
                heldPayouts.entries.removeAll { it.value.expires<now }
                heldPayouts[token]=HeldPayout(owner,space,named,now+10*60_000L)
            }
        }
        return JSONObject().put("ticket",ticket).put("lines",lines).put("noAddress",org.json.JSONArray(p.noAddress)).put("token",token ?: JSONObject.NULL)
    }
    /**
     * Review 2026-10-20: a PLANNED line can be paid only through a live payout - held for a wallet (its token not taken) or
     * taken by an open wallet visit, at most 30 minutes old. Every other PLANNED line of [owner]'s [space] (its token never
     * taken, refused, expired, its visit failed to start, its end not recorded, this process restarted) can never be kept
     * any more, so it is released as FAILED and its person can be paid. Held payouts of the space are dropped first.
     */
    private fun releaseOrphans(ticket:String,owner:String,space:String) {
        val text=gateway.payrollBook(ticket,space) ?: return
        val planned=try { com.skammessenger.spaces.PayrollWire.decode(text).second.toSend().map { it.id } } catch(_:Exception) { return }
        if(planned.isEmpty())return
        val live=HashSet<String>()
        synchronized(heldPayouts) { synchronized(takenPayouts) {
            heldPayouts.entries.removeAll { it.value.owner==owner && it.value.space==space }
            for(h in heldPayouts.values)if(h.owner==owner && h.space==space)h.lines.forEach { live.add(it.id) }
            val now=android.os.SystemClock.elapsedRealtime()
            val it=takenPayouts.values.iterator()
            while(it.hasNext()) { val t=it.next()
                synchronized(t) { if(t.open && now-t.taken>30*60_000L)t.open=false
                    if(t.open && t.owner==owner && t.space==space)live.addAll(t.lines.keys) else if(!t.open)it.remove() } }
        } }
        runCatching { gateway.releaseOrphanPayouts(ticket,space,live) }
    }
    /** {ticket, space}: the owner's payroll book of its own space, or null. */
    fun payrollBook(call:ModuleCall)=run(call) {
        spaceKeys(call.data,"ticket","space");val ticket=NativeDmBridgeWire.ticket(call.data)
        val text=gateway.payrollBook(ticket,spaceText(call.data,"space"))
        ticket to JSONObject().put("ticket",ticket).put("book",if(text==null)JSONObject.NULL else JSONObject(text))
    }
    fun inviteToGroup(call:ModuleCall)=run(call) {
        val (group,peer)=NativeDmBridgeWire.groupPeer(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.inviteToGroup(ticket,group,peer)
        ticket to JSONObject().put("ticket",ticket)
    }
    fun addGroupMember(call:ModuleCall)=run(call) {
        val (group,peer)=NativeDmBridgeWire.groupPeer(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.addGroupMember(ticket,group,peer)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    fun joinGroup(call:ModuleCall)=run(call) {
        val (group,id)=NativeDmBridgeWire.groupJoin(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.joinGroup(ticket,group,id)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    /** {ticket, group, kind, peer}: the owner makes peer an administrator or not, removes it, or passes the group to it. */
    fun closeGroup(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.closeGroup(ticket,group)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    fun changeGroupRoster(call:ModuleCall)=run(call) {
        val (group,kind,peer)=NativeDmBridgeWire.groupRosterChange(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.changeGroupRoster(ticket,group,kind,peer)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    /** This account leaves a v2 group (its exit statement signed natively by the account key); the group as this phone shows it
     * then (without this account). */
    fun leaveGroup(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.leaveGroup(ticket,group)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,group))
    }
    /** A new name (and photo) of a v2 group by its owner or an administrator; without a photo field the photo stays. */
    fun setGroupInfo(call:ModuleCall)=run(call) {
        val change=NativeDmBridgeWire.groupInfoChange(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.setGroupInfo(ticket,change.group,change.name,change.photo,change.keepPhoto)
        ticket to NativeDmBridgeWire.groupRoster(ticket,gateway.groupView(ticket,change.group))
    }
    /** The card of the account its owner signed out of ({name, handle}),
     * or null. A marker with no account behind it any more (erased, deleted) is dropped here. */
    private fun signedOutCard(hasAccounts:Boolean):Any {
        if(!hasAccounts) { NativeSignedOut.clear(context);return JSONObject.NULL }
        val card=NativeSignedOut.cards(context).firstOrNull { it.signedOut } ?: NativeSignedOut.legacyCard(context) ?: return JSONObject.NULL
        return JSONObject().put("name",card.name).put("handle",card.handle)
    }
    /** The visible accounts' cards [{id, name, handle, signedOut, device}] for the start
     * page; a hidden account never has one. */
    private fun accountCards(hasAccounts:Boolean):org.json.JSONArray {
        val out=org.json.JSONArray()
        if(!hasAccounts)return out
        val cards=NativeSignedOut.cards(context).ifEmpty { listOfNotNull(NativeSignedOut.legacyCard(context)) }
        for(c in cards)out.put(JSONObject().put("id",c.tag).put("name",c.name).put("handle",c.handle).put("signedOut",c.signedOut).put("device",c.device))
        return out
    }
    /** The open account's card for the start page - its name and @handle as the page shows them; the card
     * also says whether it opens without a code. Written on each open and name change. */
    fun rememberAccount(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","name","handle");val ticket=NativeDmBridgeWire.ticket(call.data)
        val name=NativeDmBridgeWire.string(call.data,"name");val handle=NativeDmBridgeWire.string(call.data,"handle")
        ticket to JSONObject().put("ticket",ticket).put("hidden",rememberCard(ticket,name,handle))
    }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the card's name and @handle in Kotlin. */
    internal fun rememberAccountDirect(call:NativeAccountEntryNativeTextCall,ticket:String,name:String,handle:String)=run(call) {
        val t=NativeDmBridgeWire.ticketOf(ticket)
        t to JSONObject().put("ticket",t).put("hidden",rememberCard(t,name,handle)) }
    /** This account's card for the phone's start page; true when the account is hidden (never listed: its card goes). */
    private fun rememberCard(ticket:String,name:String,handle:String):Boolean {
        demand(NativeSignedOut.validName(name) && NativeSignedOut.validHandle(handle),VaultError.INVALID)
        val account=gateway.scope(ticket).account
        // A hidden account is never listed: its card, if one was left, goes.
        if(gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.hidden() }) { NativeSignedOut.remove(context,account);return true }
        val device=gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.deviceAccount() }
        NativeSignedOut.remember(context,account,name,handle,device)
        return false
    }
    /** «Скрыть аккаунт» - the open account's hidden mark, its card gone, its fingerprint off; the
     * page then changes its code to the hidden password (the ordinary code change, which closes the account). An account
     * without a code is refused (CONFLICT): it needs its own password to be found again. */
    fun hideAccount(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        NativeDmBridgeWire.exact(call.data,"ticket");hideAccountBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun hideAccountDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        hideAccountBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun hideAccountBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        val account=gateway.scope(ticket).account
        // Point 34 (audit 2026-10-20): a hidden account keeps nothing of the phone's notifications - its route goes (the
        // lane removes it from the server), its names with it, and a notice already shown is taken down. Before the mark,
        // while the account is still the open one.
        if(runCatching { gateway.pushChoice(ticket).on }.getOrDefault(false))gateway.setPushChoice(ticket,false)
        NativePushWake.cancel(context)
        gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.markHidden() }
        NativeSignedOut.remove(context,account)
        ticket to JSONObject().put("ticket",ticket)
    }
    /** The duress code - {ticket, code} to set it, {ticket, oldCode, newCode} to change it,
     * {ticket, code} to turn it off. The code entered at the lock erases the hidden accounts and opens this one. */
    private fun duressCode(o:JSONObject,key:String):CharArray {
        val text=o.opt(key) as? String ?: throw VaultException(VaultError.INVALID)
        com.skammessenger.history.NativeTypedCode.resolve(text)?.let { return it }
        demand(text.isNotEmpty() && text.length<=VaultFormat.MAX_CODE_BYTES,VaultError.INVALID)
        VaultFormat.textBound(text,VaultFormat.MAX_CODE_BYTES);return text.toCharArray()
    }
    /** {ticket, state} - state is the server's kill_token_state {incarnation,
     * revision, hash, requestId}; the answer {ticket, registration, sig} (base64url, or null: nothing to send). */
    private fun killState(o:JSONObject,account:HistoryAccount):KillTokenServerState {
        val st=o.optJSONObject("state") ?: throw VaultException(VaultError.INVALID)
        demand(st.keys().asSequence().toSet().all { it in setOf("incarnation","revision","hash","requestId") },VaultError.INVALID)
        val revision=st.opt("revision") as? Number ?: throw VaultException(VaultError.INVALID)
        fun text(key:String):String? = if(st.isNull(key)) null else (st.opt(key) as? String ?: throw VaultException(VaultError.INVALID))
        return try { KillTokenServerState(account,text("incarnation") ?: throw VaultException(VaultError.INVALID),revision.toLong(),text("hash"),text("requestId")) }
            catch(e:VaultException) { throw e } catch(_:Exception) { throw VaultException(VaultError.INVALID) }
    }
    fun killTokenStep(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","state");val ticket=NativeDmBridgeWire.ticket(call.data)
        val remote=killState(call.data,gateway.scope(ticket))
        val step=gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.killTokenStep(remote) }
        val encoder=java.util.Base64.getUrlEncoder().withoutPadding()
        val reply=JSONObject().put("ticket",ticket)
        if(step==null)reply.put("registration",JSONObject.NULL).put("sig",JSONObject.NULL)
        else try { reply.put("registration",encoder.encodeToString(step.first)).put("sig",encoder.encodeToString(step.second)) } finally { step.first.fill(0);step.second.fill(0) }
        ticket to reply
    }
    /** One kill-token sync of [ticket] at a time (kill-token-sync.js running). */
    private val killSyncs=java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String,Boolean>())
    /** The signed-in entry (ticket, account) whose window's
     * intake key is registered - the public part, for this phone's device - so the closed app can sign in for intake only. */
    @Volatile private var intakeSignedIn:Pair<String,String>?=null
    private val intakeRegistering=AtomicBoolean(false)
    private fun registerIntakeKey(ticket:String,me:String) {
        val store=vault ?: return
        val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        if(!current())return
        // Review 2026-11-22: only this account's own window (another account's key never goes under this one).
        val pending=store.takeIntakeRegistration()?.takeIf { it.account==me } ?: return
        if(!intakeRegistering.compareAndSet(false,true))return
        Thread({
            try {
                // A sign-in reported before its socket is up answers «нет соединения»: tried again for a minute.
                for(attempt in 0 until 20) {
                    if(!current() || store.takeIntakeRegistration()!==pending)return@Thread
                    val done=try {
                        val target=onOperations { gateway.withCapturedSlot(ticket) { slot,_,_ ->
                            slot.history.namespaceDmState(slot.session,slot.account,slot.openHistoryNamespace()).transaction {
                                val r=enrollment() ?: throw VaultException(VaultError.UNAVAILABLE)
                                try { r.deviceId to r.epoch } finally { r.deviceSigningSecret.fill(0) }
                            }
                        } }
                        val reply=net().requestNative(me,JSONObject().put("t","set_intake_key").put("device",target.first)
                            .put("epoch",target.second).put("key",pending.publicKey).put("until",pending.until))
                        if(reply.optString("t")=="ok") { store.intakeRegistered(pending);true }
                        else { android.util.Log.w("SKAM","intake key refused: "+reply.optString("error").take(60));true }
                    } catch(e:com.skammessenger.ratchet.DmV2TransportFailure) { false }
                    if(done)return@Thread
                    Thread.sleep(3_000)
                }
                android.util.Log.w("SKAM","intake key not registered: no connection")
            } catch(e:Throwable) { android.util.Log.w("SKAM","intake key not registered: "+e.javaClass.simpleName+" "+(e.message?.take(60) ?: "")) }
            finally { intakeRegistering.set(false) }
        },"skam-intake-key").apply { isDaemon=true }.start()
    }
    /**
     * The open V2 account registers its kill token natively (kill-token-sync.js syncKillToken, for when the page no longer
     * signs in): the server's state read, the next step built and signed by the slot, the registration sent - at most three
     * rounds, a registered or conflicting answer read again and observed. Silent: a server without kill tokens says so and
     * nothing happens; a failure waits for the next sign-in. Its own thread; the slot's work on the operations thread.
     * Called by every authenticate; the page no longer syncs it.
     */
    private fun syncKillTokenNative(ticket:String,me:String,current:()->Boolean) {
        if(!killSyncs.add(ticket))return
        Thread({
            try {
                val account=onOperations { gateway.scope(ticket) }
                for(round in 0 until 3) {
                    if(!current())return@Thread
                    val remote=net().requestNative(me,JSONObject().put("t","get_kill_token_state"))
                    if(remote.optString("t")!="kill_token_state" || !current())return@Thread
                    val state=JSONObject().put("state",JSONObject().put("incarnation",remote.opt("incarnation")).put("revision",remote.opt("revision"))
                        .put("hash",remote.opt("hash") ?: JSONObject.NULL).put("requestId",remote.opt("requestId") ?: JSONObject.NULL))
                    val step=onOperations { demand(current(),VaultError.LOCKED);gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.killTokenStep(killState(state,account)) } }
                        ?: return@Thread // registered already, or displaced by another installation
                    val encoder=java.util.Base64.getUrlEncoder().withoutPadding()
                    val reply=try { net().requestNative(me,JSONObject().put("t","register_kill_token")
                        .put("registration",encoder.encodeToString(step.first)).put("sig",encoder.encodeToString(step.second))) } finally { step.first.fill(0);step.second.fill(0) }
                    if(!current())return@Thread
                    val t=reply.optString("t")
                    if(t!="kill_token_registered" && t!="kill_token_conflict")return@Thread
                }
            } catch(_:Throwable) { } finally { killSyncs.remove(ticket) }
        },"skam-kill-token").apply { isDaemon=true }.start()
    }
    fun killTokenObserve(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","state");val ticket=NativeDmBridgeWire.ticket(call.data)
        val remote=killState(call.data,gateway.scope(ticket))
        ticket to JSONObject().put("ticket",ticket).put("phase",gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.killTokenObserve(remote) }.name.lowercase())
    }
    /** A wrong duress code answers LOCKED from the vault; while this entry is still open that is all it can mean, and the
     * page must keep the entry (WRONG_CODE), as for a wrong current code at a code change. */
    private fun <T> duressChecked(ticket:String,block:()->T):T = try { block() } catch(error:VaultException) {
        if(error.code==VaultError.LOCKED && gateway.replyCurrent(ticket))
            throw NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.WRONG_CODE)
        throw error
    }
    /** {ticket, code} - whether the code opens this open account (for «Скрыть аккаунт»'s early check). */
    fun verifyOpenCode(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","code")
        verifyOpenCodeBody(NativeDmBridgeWire.ticket(call.data),call.data.opt("code") as? String ?: throw VaultException(VaultError.INVALID)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the code (a typed code's handle, or
     * its text) in Kotlin; checked in the body as before. */
    internal fun verifyOpenCodeDirect(call:NativeAccountEntryNativeTextCall,ticket:String,code:String)=run(call) {
        verifyOpenCodeBody(NativeDmBridgeWire.ticketOf(ticket),code) }
    private fun verifyOpenCodeBody(ticket:String,text:String):Pair<String,JSONObject> = kotlin.run {
        val code=com.skammessenger.history.NativeTypedCode.resolve(text) ?: run {
            demand(text.isNotEmpty() && text.length<=VaultFormat.MAX_CODE_BYTES,VaultError.INVALID)
            VaultFormat.textBound(text,VaultFormat.MAX_CODE_BYTES);text.toCharArray() }
        val ok=try { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.verifyOpenCode(code) }.also { if(it)com.skammessenger.history.NativeCodePad.remember(context,code) } } finally { code.fill('\u0000') }
        ticket to JSONObject().put("ticket",ticket).put("ok",ok)
    }
    fun configureDuress(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        NativeDmBridgeWire.exact(call.data,"ticket","code");val ticket=NativeDmBridgeWire.ticket(call.data)
        val code=duressCode(call.data,"code")
        try { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.configureDuress(code) } } finally { code.fill('\u0000') }
        ticket to JSONObject().put("ticket",ticket)
    }
    fun changeDuressCode(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","oldCode","newCode");val ticket=NativeDmBridgeWire.ticket(call.data)
        val old=duressCode(call.data,"oldCode");val new=try { duressCode(call.data,"newCode") } catch(e:Throwable) { old.fill('\u0000');throw e }
        try { duressChecked(ticket) { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.changeDuressCode(old,new) } } } finally { old.fill('\u0000');new.fill('\u0000') }
        ticket to JSONObject().put("ticket",ticket)
    }
    fun disableDuress(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","code");val ticket=NativeDmBridgeWire.ticket(call.data)
        val code=duressCode(call.data,"code")
        try { duressChecked(ticket) { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.disableDuress(code) } } } finally { code.fill('\u0000') }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** {ticket, code, on} - the 5th wrong code in a row erases the hidden accounts (off by default). */
    fun setFailureWipe(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","code","on");val ticket=NativeDmBridgeWire.ticket(call.data)
        val on=call.data.opt("on") as? Boolean ?: throw VaultException(VaultError.INVALID)
        val code=duressCode(call.data,"code")
        try { duressChecked(ticket) { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.setFailureWipe(code,on) } } } finally { code.fill('\u0000') }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** {ticket} - «Скрыть аккаунт»'s offer, in the hidden account: the 5th wrong code in a row erases the
     * hidden accounts. */
    fun enableHiddenWipe(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");enableHiddenWipeBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun enableHiddenWipeDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        enableHiddenWipeBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun enableHiddenWipeBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.enableHiddenWipe() }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** The hidden account back in the list («Показать в списке аккаунтов»); its card is written by the next rememberAccount. */
    fun unhideAccount(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        NativeDmBridgeWire.exact(call.data,"ticket");unhideAccountBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun unhideAccountDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        unhideAccountBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun unhideAccountBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.unmarkHidden() }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** {ticket} - whether a second account still fits (only one account on the phone). */
    fun roomForAccount(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");roomForAccountBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun roomForAccountDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        roomForAccountBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun roomForAccountBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        ticket to JSONObject().put("ticket",ticket).put("room",gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.roomForAccount() })
    }
    fun accountHidden(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");accountHiddenBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the open entry's ticket in
     * Kotlin, held to the wire's rule; the queue and the call's Work as before. */
    internal fun accountHiddenDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        accountHiddenBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun accountHiddenBody(ticket:String):Pair<String,JSONObject> = kotlin.run {
        ticket to JSONObject().put("ticket",ticket).put("hidden",gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.hidden() })
    }
    /** No account signs out any more - one made
     * after hiding has no password of its own to come back with, a hidden one would show on the start page; deleting is the
     * way out. (2026-10-19 had «Выйти» keep the card and ask the SKAM password at the next entry.) */
    fun signOut(call:ModuleCall)=run(call) { throw VaultException(VaultError.PROTECTED) }
    /** Back into the signed-out account - the SKAM password in its own window (typedConfirmSignIn). */
    fun confirmSignIn(call:ModuleCall)=trusted(call) {
        if(call is NativeAccountEntryNativeTextCall) { try { typedConfirmSignIn(call) } catch(error:Throwable) { reject(call,error) };return@trusted }
        reject(call,VaultException(VaultError.UNAVAILABLE))
    }
    /** The frame each of the given accounts (this one among them) names in its newest card on this phone. */
    fun profileFrames(call:ModuleCall)=run(call) {
        val peers=NativeDmBridgeWire.profilePeers(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.profileFrames(ticket,gateway.profileFrames(ticket,peers))
    }
    /** The photo each of the given accounts (this one among them) names in its newest card on this phone. */
    fun profilePhotos(call:ModuleCall)=run(call) {
        val peers=NativeDmBridgeWire.profilePeers(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.profilePhotos(ticket,gateway.profilePhotos(ticket,peers))
    }
    /** The gift profile each of the given accounts (this one among them) gives in its newest card on this phone. */
    fun giftProfiles(call:ModuleCall)=run(call) {
        val peers=NativeDmBridgeWire.profilePeers(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.giftProfiles(ticket,gateway.giftProfiles(ticket,peers))
    }
    /** The decrypted profile photo this phone keeps for an account's current photo, or null (the page then downloads it). */
    fun profilePhotoBytes(call:ModuleCall)=run(call) {
        val peer=NativeDmBridgeWire.profilePeer(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val bytes=gateway.profilePhotoBytes(ticket,peer)
        try { ticket to NativeDmBridgeWire.profilePhotoBytes(ticket,peer,bytes) } finally { bytes?.fill(0) }
    }
    /** One chunk of a v2 attachment's encrypted box to keep in this account's vault. */
    fun keepMediaChunk(call:ModuleCall)=run(call) {
        val chunk=NativeDmBridgeWire.mediaKeepChunk(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val kept=try { gateway.keepMediaChunk(ticket,chunk.id,chunk.kind,chunk.size,chunk.offset,chunk.bytes,chunk.outbox) } finally { chunk.bytes.fill(0) }
        ticket to JSONObject().put("ticket",ticket).put("kept",kept)
    }
    /** The next chunk of a kept v2 attachment's encrypted box, or none kept. */
    fun keptMediaChunk(call:ModuleCall)=run(call) {
        val (id,offset,outbox)=NativeDmBridgeWire.mediaReadChunk(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val chunk=gateway.keptMediaChunk(ticket,id,offset,outbox)
        try { ticket to NativeDmBridgeWire.mediaChunk(ticket,id,offset,chunk) } finally { chunk?.second?.fill(0) }
    }
    /** The page's outbox of v2 sends kept in the vault across restarts (2026-10-08): its rows, one put, one removed, and a
     * waiting send's part forgotten. */
    fun outboxRows(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.outboxRows(ticket,gateway.outboxRows(ticket))
    }
    fun putOutboxRow(call:ModuleCall)=run(call) {
        val (id,row)=NativeDmBridgeWire.outboxRow(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.putOutboxRow(ticket,id,row)
        ticket to JSONObject().put("ticket",ticket)
    }
    fun removeOutboxRow(call:ModuleCall)=run(call) {
        val id=NativeDmBridgeWire.outboxRowId(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to JSONObject().put("ticket",ticket).put("removed",gateway.removeOutboxRow(ticket,id))
    }
    /** This account's interface settings and chat background photo, kept in its vault. */
    fun uiSettings(call:ModuleCall)=run(call) {
        // {photo:false} - the settings alone at the sign-in (the background photo, up to
        // 1.6 MB through the bridge, is asked a moment later).
        val withPhoto=call.data.opt("photo")!=false
        NativeDmBridgeWire.exact(call.data,*listOfNotNull("ticket","photo".takeIf { call.data.has("photo") }).toTypedArray())
        val ticket=NativeDmBridgeWire.ticket(call.data)
        if(!withPhoto)return@run ticket to NativeDmBridgeWire.uiSettings(ticket,pageSettings(gateway.uiSettingsText(ticket)),null)
        val (settings,photo)=gateway.uiSettings(ticket)
        try { ticket to NativeDmBridgeWire.uiSettings(ticket,pageSettings(settings),photo) } finally { photo?.fill(0) }
    }
    /** Keys this native side keeps in the account's settings ("nk_…", e.g. the secrets of
     * the owner's group links) - never handed to the page, and kept when the page writes its own. */
    private fun pageSettings(json:String?):String? {
        val o=json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return json
        val native=o.keys().asSequence().filter { it.startsWith("nk_") }.toList()
        if(native.isEmpty())return json
        native.forEach { o.remove(it) };return o.toString()
    }
    /** Settings [writeAccountSetting] wrote (key to its account's ticket and value) that no page snapshot has carried yet: one
     * the page took before them (a save waiting its 300 ms, the flush at a lock) keeps them (review 2026-11-03). Operations
     * thread; the lock for [noteKeepMedia] on Main. */
    private val nativeWrites=HashMap<String,Pair<String,String?>>()
    fun forgetOutboxPart(call:ModuleCall)=run(call) {
        val id=NativeDmBridgeWire.mediaId(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to JSONObject().put("ticket",ticket).put("removed",gateway.forgetOutboxPart(ticket,id))
    }
    /** Whether this phone keeps a v2 attachment (its index only). */
    fun hasKeptMedia(call:ModuleCall)=run(call) {
        val id=NativeDmBridgeWire.mediaId(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to JSONObject().put("ticket",ticket).put("kept",gateway.hasKeptMedia(ticket,id))
    }
    /** Forgets a kept v2 attachment (a copy that does not open). */
    fun forgetMedia(call:ModuleCall)=run(call) {
        val id=NativeDmBridgeWire.mediaId(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to JSONObject().put("ticket",ticket).put("removed",gateway.forgetMedia(ticket,id))
    }
    /** Forgets every kept v2 attachment of this account (Settings, «Стереть сохранённые вложения»). */
    fun clearKeptMedia(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to JSONObject().put("ticket",ticket).put("removed",gateway.clearKeptMedia(ticket))
    }
    /** How many v2 attachments this account keeps and their bytes. */
    fun keptMediaUsage(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        val (count,bytes)=gateway.keptMediaUsage(ticket)
        ticket to JSONObject().put("ticket",ticket).put("count",count).put("bytes",bytes)
    }
    /** The ids of the v2 attachments this account keeps (the contact page's «Вложения в чате»). */
    fun keptMediaIds(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.keptMediaIds(ticket,gateway.keptMediaIds(ticket))
    }
    /** «Устройства»: this account's phones from its own signed device list. */
    fun ownDevices(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        ticket to NativeDmBridgeWire.ownDevices(ticket,gateway.ownDevices(ticket))
    }
    /** {ticket, device}: another phone of this account removed (its signed list, revision + 1); never this phone. */
    fun revokeDevice(call:ModuleCall)=run(call) {
        val device=NativeDmBridgeWire.ownDevice(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.revokeDevice(ticket,device)
        ticket to JSONObject().put("ticket",ticket)
    }
    /** Settings -> delete account. The native screen is the one confirmation; its button
     * deletes the account on the server (CapturedEntry.deleteOnServer) and then erases it here; SKAM then starts again. */
    fun deleteAccount(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context); eraseScreen(requestTicket(call),true) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): «Удалить аккаунт», the ticket in Kotlin. */
    internal fun deleteAccountDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        com.skammessenger.chats.StartSnapshot.clear(context);eraseScreen(NativeDmBridgeWire.ticketOf(ticket),true) }
    /** A request's ticket, the only field it has. */
    private fun requestTicket(call:ModuleCall):String { NativeDmBridgeWire.exact(call.data,"ticket");return NativeDmBridgeWire.ticket(call.data) }
    /** An account the server refused as deleted at a later open, which this phone itself
     * asked to delete (its vault mark): erased at once, no screen, then SKAM starts again. Without the mark CONFLICT, and
     * nothing is erased - a server's word alone never erases. A delete screen already up answers as it is. */
    fun eraseDeletedAccount(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context);
        NativeDmBridgeWire.exact(call.data,"ticket");eraseDeletedBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the deleted account's erasure, the ticket in
     * Kotlin held to the wire's rule; the queue and the call's Work as before. */
    internal fun eraseDeletedDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        com.skammessenger.chats.StartSnapshot.clear(context);eraseDeletedBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun eraseDeletedBody(ticket:String):Pair<String,JSONObject> {
        val account=gateway.scope(ticket)
        demand(gateway.deletionRequested(ticket),VaultError.CONFLICT)
        if(eraseCover==null) {
            val erasure=gateway.captureAccountErasure(account.account)
            try { erasure.erase { erased -> try { erasure.close() } catch(_:Throwable) { };activity.runOnUiThread { endAfterErase(erased==true) } } }
            catch(error:Throwable) { try { erasure.close() } catch(_:Throwable) { };throw error }
        }
        return ticket to JSONObject().put("ticket",ticket)
    }
    /** Another device of the account removed this phone. Its open was refused before
     * any session (DEVICE_REVOKED) and kept for this: the native erase screen (its own confirmation) erases the account here;
     * SKAM then starts again, where the recovery phrase connects the phone as a new device. */
    /** The revoked account's erase with
     * no screen, as eraseDeletedAccount; SKAM starts again after it (endAfterErase). */
    fun eraseRevokedNow(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context)
        NativeDmBridgeWire.exact(call.data,"ticket");eraseRevokedBody(NativeDmBridgeWire.ticket(call.data)) }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the removed phone's erasure, in Kotlin. */
    internal fun eraseRevokedDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        com.skammessenger.chats.StartSnapshot.clear(context);eraseRevokedBody(NativeDmBridgeWire.ticketOf(ticket)) }
    private fun eraseRevokedBody(ticket:String):Pair<String,JSONObject> {
        if(eraseCover==null) {
            val erasure=gateway.captureRevokedErasure(ticket)
            try { erasure.erase { erased -> try { erasure.close() } catch(_:Throwable) { }
                if(erased==true)runCatching { NativeLegal.clear(context) }
                activity.runOnUiThread { endAfterErase(erased==true) } } }
            catch(error:Throwable) { try { erasure.close() } catch(_:Throwable) { };throw error }
        }
        return ticket to JSONObject().put("ticket",ticket)
    }
    fun eraseRevokedAccount(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context); eraseScreen(requestTicket(call),false,revoked=true) }
    /** Leaving this phone only - the erase screen with its plain words (the account and
     * its messages go from this phone; the server and the other phones keep it), never the deleted-on-server ones. */
    fun signOutHere(call:ModuleCall)=run(call) { com.skammessenger.chats.StartSnapshot.clear(context); eraseScreen(requestTicket(call),false,signOut=true) }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): «Выйти» (this phone only), in Kotlin. */
    internal fun signOutHereDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=run(call) {
        com.skammessenger.chats.StartSnapshot.clear(context);eraseScreen(NativeDmBridgeWire.ticketOf(ticket),false,signOut=true) }
    private fun eraseScreen(ticket:String,delete:Boolean,revoked:Boolean=false,signOut:Boolean=false):Pair<String,JSONObject> {
        val account=gateway.scope(ticket)
        val erasure=if(revoked)gateway.captureRevokedErasure(ticket) else gateway.captureAccountErasure(account.account)
        try {
            // Review 2026-10-14 (L4): the mount is taken by the main thread or abandoned here, never both - a mount that timed out
            // must not appear later with a closed handle (its button would answer «unknown» and end SKAM with nothing erased).
            val mounted=java.util.concurrent.CompletableFuture<Boolean>();val taken=java.util.concurrent.atomic.AtomicInteger(0)
            activity.runOnUiThread {
                if(!taken.compareAndSet(0,1))return@runOnUiThread
                try { mounted.complete(mountErase(ticket,account,erasure,delete,revoked,signOut=signOut)) } catch(error:Throwable) { mounted.completeExceptionally(error) }
            }
            val fresh=try { mounted.get(10,java.util.concurrent.TimeUnit.SECONDS) }
                catch(error:java.util.concurrent.TimeoutException) {
                    if(taken.compareAndSet(0,2))throw VaultException(VaultError.UNAVAILABLE)
                    try { mounted.get() } catch(inner:java.util.concurrent.ExecutionException) { throw inner.cause ?: inner }
                }
                catch(error:java.util.concurrent.ExecutionException) { throw error.cause ?: error }
            // Review 2026-10-14 (M2): the screen already up for this account is an answer - LOCKED would make the page retire
            // its ticket and lock the account under the screen. This call's own handle is not needed then.
            if(!fresh)erasure.close()
        } catch(error:Throwable) { try { erasure.close() } catch(_:Throwable) { };throw error }
        return ticket to JSONObject().put("ticket",ticket)
    }
    @Volatile private var eraseCover:android.widget.FrameLayout?=null
    /** Main thread: one erase screen at a time, over the page, with the account's neutral label (a key prefix - the page's
     * names never reach native screens). The screen owns [erasure] from here and closes it when it ends. False: the screen
     * was already up for this ticket and [erasure] stays the caller's. */
    /** [afterCancel]: the screen was left without erasing (the sign-in window's delete answers then). */
    private fun mountErase(ticket:String,account:HistoryAccount,erasure:NativeAccountErasure,delete:Boolean=false,revoked:Boolean=false,signOut:Boolean=false,
                           afterCancel:(()->Unit)?=null):Boolean {
        demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
        demand(!destroyed.get() && pageBound.get() && gateway.replyCurrent(ticket),VaultError.LOCKED)
        if(eraseCover!=null) { demand(eraseTicket==ticket,VaultError.CONFLICT);return false }
        val host=activity
        val crypto=runCatching { module(CryptoPlugin::class.java) }.getOrNull()
        val cover=android.widget.FrameLayout(host).apply { isClickable=true;isFocusable=true }
        // Review 2026-10-26: opened from the sign-in window, the screen goes with the app leaving the screen before the erase
        // started (a signed-out account is not left open behind it); a running erase still finishes.
        var stopper:androidx.lifecycle.LifecycleEventObserver?=null
        // The account's own name from its visible card (the start page shows it anyway), else the neutral key prefix.
        val screen=NativeAccountEraseScreen.attachAsync(host,NativeSignedOut.card(context,account.account)?.name ?: host.getString(R.string.entry_account_key,account.account.take(8)),
            { done -> erasure.erase(done) },
            { revoke -> crypto?.nativeIdentitySession()?.onRevoked(revoke) ?: Closeable { } },
            { !destroyed.get() && gateway.replyCurrent(ticket) },
            // The page's deleted-account path (the notice after a deletion) or, since 2026-10-15, the delete itself.
            deletedOnServer=!delete && !revoked && !signOut,
            deleteOnServer=if(delete) {{ gateway.deleteOnServer(ticket,net()) }} else null,
            // The delete asks the account's SKAM code first (an account without one: an explicit tick).
            confirmDelete=if(delete) NativeAccountEraseScreen.DeleteConfirm(
                { com.skammessenger.wallet.WalletOpenGate.pinEnabled(this,account.account) },
                { code -> com.skammessenger.wallet.WalletOpenGate.verifyCode(this,account.account,code) }) else null,
            finished={ outcome ->
                stopper?.let { o -> runCatching { (host as? androidx.activity.ComponentActivity)?.lifecycle?.removeObserver(o) } };stopper=null
                // An erase that went
                // through keeps its screen until SKAM starts again; otherwise the screen goes.
                if(outcome==NativeAccountEraseScreen.Outcome.ERASED)ending=true
                eraseCover=null;eraseTicket=null;if(!ending)(cover.parent as? android.view.ViewGroup)?.removeView(cover)
                try { erasure.close() } catch(_:Throwable) { }
                if(outcome==NativeAccountEraseScreen.Outcome.ERASED)try { NativeSignedOut.remove(context,account.account) } catch(_:Throwable) { }
                // The next account on the phone sees the terms itself; with no page running its own clean-up
                // (deleted-account-page.js), what the page kept of the account outside the vault goes here.
                if(outcome==NativeAccountEraseScreen.Outcome.ERASED)runCatching { NativeLegal.clear(context) }
                if(outcome!=NativeAccountEraseScreen.Outcome.CANCELLED)endAfterErase(outcome==NativeAccountEraseScreen.Outcome.ERASED)
                else afterCancel?.let { runCatching { it() } }
            })
        try {
            cover.addView(screen.view,android.widget.FrameLayout.LayoutParams(-1,-1))
            (host.window.decorView as android.view.ViewGroup).addView(cover,android.widget.FrameLayout.LayoutParams(-1,-1))
            // The page's own erase button stays out of TalkBack's reach under the screen (review 2026-10-14).
            eraseCover=cover;eraseTicket=ticket
            if(afterCancel!=null)(host as? androidx.activity.ComponentActivity)?.let { owner ->
                val o=androidx.lifecycle.LifecycleEventObserver { _,event -> if(event==androidx.lifecycle.Lifecycle.Event.ON_STOP)screen.close() }
                stopper=o;owner.lifecycle.addObserver(o)
            }
        } catch(error:Throwable) { screen.close();throw error }
        return true
    }
    private var eraseTicket:String?=null
    // ---- The app without the page ----
    /** The native session running the app (NativeSession); null only before it starts and after it ends. */
    @Volatile internal var session:NativeSession?=null
    /** Main: the native session could not carry this start (NativeSession.giveBack) - nothing to fall back to: said, and
     * SKAM starts afresh when the person asks. */
    internal fun cannotStart() {
        if(destroyed.get() || activity.isFinishing)return
        session?.close();session=null
        // Review 2026-11-13 (finding 1): the native entry took the window (an open that found the cutover unfinished): the
        // old session just ends - a retry here would kill the process in the middle of the entry, again at every start.
        // The entry starts a fresh session when it releases (freshStart).
        if((activity as? MainActivity)?.nativeEntryShown()==true) { android.util.Log.w("SKAM","start ended under the native entry");return }
        com.skammessenger.chats.StartSnapshot.dropBrand()
        runCatching { android.app.AlertDialog.Builder(activity).setMessage(R.string.no_page_start_failed).setCancelable(false)
            .setPositiveButton(R.string.entry_retry) { _,_ -> restartApp() }.show() }
    }
    /** Where the page stood on screen: the window itself now (the tab layout's measure, the overlays' place). */
    private fun pageAnchor():android.view.View=activity.window.decorView
    /** SKAM again in a fresh process (RestartActivity), as after an erase. */
    internal fun restartApp() {
        val host=activity
        runCatching { host.startActivity(android.content.Intent(host,RestartActivity.target(host))
            .putExtra(RestartActivity.PID,android.os.Process.myPid()).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)) }
        android.os.Handler(Looper.getMainLooper()).postDelayed({
            try { host.finishAndRemoveTask() } catch(_:Throwable) { };android.os.Process.killProcess(android.os.Process.myPid()) },1_500)
    }
    /** The open account's line, for the native session (its own reads: safety, privacy, the terms). */
    internal fun sessionNet()=net()
    /** The no-page document, for the session (its relay of the vault's pinned calls, its retirement source) - never the
     * blank one a native entry keeps the page on. */
    /** Main: the open account is the one this run's first setup made (the first steps with no page are its alone). */
    internal fun sessionMadeNow(ticket:String)=runCatching { NativePhraseReminder.madeInThisRun(gateway.scope(ticket).account) }.getOrDefault(false)
    /** Main: the session's welcome opens as the page's did (the typed welcome): the kept list and an early pad go, the start's
     * mark once the screen is there, and a creation's picture left by a failed one. */
    internal fun sessionWelcomeOpens() {
        com.skammessenger.chats.StartSnapshot.hide();dropEarlyPad()
        com.skammessenger.chats.StartSnapshot.dropBrandAfter(260);com.skammessenger.history.NativeCreatingCover.dropWhole()
    }
    /** The first steps with no page: whether the error reports' question was ever answered (report.js errorReportsAsked; an
     * unreadable answer counts as given). [done] on Main. */
    internal fun sessionErrorReportsAsked(ticket:String,done:(Boolean)->Unit) {
        val queued=submitOperation(Runnable {
            val asked=runCatching { com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).raw("sm_error_reports")!=null }.getOrDefault(true)
            linkMain.post { done(asked) } })
        if(!queued)linkMain.post { done(true) }
    }
    /** Main: [done] true when the account open under [ticket] has no code of its own (the phone's key opens it) - the first
     * steps offer it one; false when that cannot be read, so nothing is offered. */
    internal fun sessionDeviceAccount(ticket:String,done:(Boolean)->Unit) {
        val queued=submitOperation(Runnable {
            val device=runCatching { gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.deviceAccount() } }.getOrDefault(false)
            linkMain.post { done(device) } })
        if(!queued)linkMain.post { done(false) }
    }
    /** Main: the code chosen at the first steps' «Защитите вход» - the PIN's own flow, as Settings → «Безопасность» starts it
     * ([finger]: the fingerprint with it after the next opening); [phrase]: the recovery phrase opens by itself then. [ended]
     * once: true just before SKAM starts again with the new PIN, false when it was not set (review 2026-11-24: Back on the
     * pad, a refusal, a lock) - nothing waits for a PIN that never came. */
    internal fun protectNewAccount(ticket:String,finger:Boolean,phrase:Boolean,ended:(Boolean)->Unit) {
        val s=session;val a=activity as? MainActivity
        if(s==null || a==null || s.ticket!=ticket || !runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false)) { ended(false);return }
        NoPageSecurity(a,s,::restartSession) { on -> if(on && phrase)NativeSession.phraseNext=s.me;ended(on) }
            .action(if(finger)"entry:finger" else "entry:pin")
    }
    /** ...and its answer, kept where «Помощь» reads it (the account's settings). */
    internal fun sessionErrorReports(ticket:String,on:Boolean,done:(Boolean)->Unit) {
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        writeAccountSetting(ticket,current,"sm_error_reports",done) { if(on)"1" else "0" }
    }
    /** An erase went through and SKAM is starting again: the page's welcome is not opened in the dying process. */
    @Volatile private var ending=false
    /** After an erase (or one whose outcome is unknown) nothing of the open page is valid: SKAM ends - task and process, as a
     * blocked entry leaves (review 2026-10-14, M3: a relaunch from this dying process is not reliable). Opened again, its entry
     * finds the account gone or settles the interrupted erase with its existing recovery. */
    private fun endAfterErase(erased:Boolean) {
        val host=activity
        // After an erase
        // that went through SKAM starts again in a fresh process - the welcome of a phone without that account. Review
        // 2026-10-27: a failed or unknown erase closes as before (a restart could loop through it again).
        if(erased && runCatching { host.startActivity(android.content.Intent(host,RestartActivity.target(host))
                .putExtra(RestartActivity.PID,android.os.Process.myPid()).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)) }.isSuccess) {
            // Review 2026-10-27: Android may drop a start from the background silently; the restart ends this process within
            // a moment, else SKAM ends as before (never left behind «Аккаунт удалён» with every welcome refused).
            android.os.Handler(Looper.getMainLooper()).postDelayed({
                try { host.finishAndRemoveTask() } catch(_:Throwable) { };android.os.Process.killProcess(android.os.Process.myPid()) },3_000)
            return
        }
        ending=false
        try { host.finishAndRemoveTask() } catch(_:Throwable) { }
        android.os.Handler(Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) },300)
    }
    /** Keeps a decrypted profile photo in the encrypted vault (checked against the account's newest card). */
    fun putProfilePhotoBytes(call:ModuleCall)=run(call) {
        val (peer,id,bytes)=NativeDmBridgeWire.profilePhotoKeep(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        try { gateway.putProfilePhotoBytes(ticket,peer,id,bytes) } finally { bytes.fill(0) }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** Display names for the phone's notifications (the caller's name on a closed app); kept only for the notification slot. */
    fun setPushNames(call:ModuleCall)=run(call) {
        val names=NativeDmBridgeWire.pushNames(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val kept=gateway.setPushNames(ticket,names)
        ticket to JSONObject().put("ticket",ticket).put("kept",kept)
    }
    /** Whether this account gets the phone's closed-app notifications (one account per phone) and was asked about it. */
    fun pushChoice(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
        val choice=gateway.pushChoice(ticket)
        ticket to JSONObject().put("ticket",ticket).put("on",choice.on).put("asked",choice.asked)
    }
    /** The person turns this account's closed-app notifications on (taking them from another account) or off. */
    fun setPushChoice(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","on");val ticket=NativeDmBridgeWire.ticket(call.data)
        gateway.setPushChoice(ticket,NativeDmBridgeWire.boolean(call.data,"on"))
        ticket to JSONObject().put("ticket",ticket)
    }
    /** The decrypted photo of a v2 group this phone keeps for its current photo, or null (the page then downloads it). */
    fun groupPhoto(call:ModuleCall)=run(call) {
        val group=NativeDmBridgeWire.group(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        val bytes=gateway.groupPhoto(ticket,group)
        try { ticket to NativeDmBridgeWire.groupPhoto(ticket,group,bytes) } finally { bytes?.fill(0) }
    }
    /** Keeps the decrypted current photo of a v2 group in the encrypted vault (checked against its name document). */
    fun putGroupPhoto(call:ModuleCall)=run(call) {
        val (group,id,bytes)=NativeDmBridgeWire.groupPhotoKeep(call.data);val ticket=NativeDmBridgeWire.ticket(call.data)
        try { gateway.putGroupPhoto(ticket,group,id,bytes) } finally { bytes.fill(0) }
        ticket to JSONObject().put("ticket",ticket).put("group",group)
    }
    fun chats(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","afterRecordId","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data)
        val after=NativeDmBridgeWire.directoryCursor(call.data)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        ticket to NativeDmBridgeWire.chats(ticket,gateway.chats(ticket,after,limit))
    }
    fun contact(call:ModuleCall)=contactRead(call,false)
    fun refreshContact(call:ModuleCall)=contactRead(call,true)
    private fun contactRead(call:ModuleCall,refresh:Boolean)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val row=gateway.contact(ticket,peer,refresh)
        ticket to NativeDmBridgeWire.contact(ticket,gateway.scope(ticket),peer,row)
    }
    fun contacts(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","afterRecordId","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data);val after=NativeDmBridgeWire.directoryCursor(call.data)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        val page=gateway.contacts(ticket,after,limit)
        ticket to NativeDmBridgeWire.contacts(ticket,gateway.scope(ticket),page)
    }
    fun contactNickname(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer","expectedRevision","nickname")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val revision=NativeDmBridgeWire.integer(call.data,"expectedRevision",0,NativeContactCodec.SAFE)
        val nickname=NativeDmBridgeWire.string(call.data,"nickname")
        val row=gateway.contactNickname(ticket,peer,revision,nickname)
        ticket to NativeDmBridgeWire.contact(ticket,gateway.scope(ticket),peer,row)
    }
    fun contactPermission(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        ticket to NativeDmBridgeWire.contactPermission(ticket,gateway.scope(ticket),peer,gateway.contactPermission(ticket,peer))
    }
    fun contactPermissions(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","afterRecordId","limit")
        val ticket=NativeDmBridgeWire.ticket(call.data);val after=NativeDmBridgeWire.directoryCursor(call.data)
        val limit=NativeDmBridgeWire.integer(call.data,"limit",1,100).toInt()
        ticket to NativeDmBridgeWire.contactPermissions(ticket,gateway.scope(ticket),gateway.contactPermissions(ticket,after,limit))
    }
    fun chooseContact(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer","expectedRevision","added")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val revision=NativeDmBridgeWire.integer(call.data,"expectedRevision",0,NativeContactCodec.SAFE)
        val added=NativeDmBridgeWire.boolean(call.data,"added")
        ticket to NativeDmBridgeWire.contactPermission(ticket,gateway.scope(ticket),peer,gateway.chooseContact(ticket,peer,revision,added))
    }
    fun retryContactPermission(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","peer","requestId")
        val ticket=NativeDmBridgeWire.ticket(call.data);val peer=NativeDmBridgeWire.string(call.data,"peer")
        val requestId=NativeDmBridgeWire.requestId(call.data)
        ticket to NativeDmBridgeWire.contactPermission(ticket,gateway.scope(ticket),peer,gateway.retryContactPermission(ticket,peer,requestId))
    }
    /** Every screen of the open account closed at once (a lock; with no page also the vault's own lock before the start runs
     * again): its pads, links, lists, chats, sheets, calls and covers. Main thread. */
    /** Main, no page: the vault closed the session's account itself (its auto-lock in
     * the background) and nothing reopens it with no page - its screens go and the native start runs again on return (the
     * device key only while SKAM is in front and the phone unlocked, the line, the screens), as the app's own start does. */
    private fun reopenSessionIfLocked() {
        val s=session ?: return
        val t=s.ticket ?: return
        if(destroyed.get() || runCatching { gateway.replyCurrent(t) }.getOrDefault(true))return
        val a=activity as? MainActivity ?: return
        android.util.Log.w("SKAM","session: the vault closed the account, the start runs again")
        runCatching { closeAccountScreens() };runCatching { dispose(gateway.cancel(t)) }
        s.close();session=NativeSession(a,this).also { it.start() }
    }
    private fun closeAccountScreens() {
        dropWalletCover();ecoOffer?.close();ecoOffer=null;dropEarlyPad();com.skammessenger.history.NativeCreatingCover.dropWhole(atLock=true) // A lock: its pad, never under the creation's picture.
        linkOff(true) // Links without the internet: the link and its account source end with the account.
        com.skammessenger.chats.Motion.instantly {
        forgetEarlyList()
        chatScreen?.close();chatScreen=null // A lock ends the native chat at once (its source is no longer alive anyway).
        chatList?.close();chatList=null;closeNotices() // The notices' buttons serve nobody now.
        contactsList?.close();contactsList=null
        contactCard?.close();contactCard=null
        settingsHome?.close();settingsHome=null;com.skammessenger.chats.NativeSecurityScreen.forget();com.skammessenger.chats.Motion.tabReset();chatUnread=null;ownHandle=null;ownSaved=null;ownFrom=null;modState=null;peerStates.clear();peerStatesAsked.clear();stopReconnect();potEngine?.stop();potEngine=null;runCatching { net().lastAuthed=null;net().lastFrames=null;net().moderationTap=null };com.skammessenger.chats.NativeFrames.forget();com.skammessenger.chats.NativeChatScreen.RowCache.forget();groupAdminRights.clear();potsScreen?.close();potsScreen=null;voiceSheet?.close();voiceSheet=null;voiceShown=null;com.skammessenger.chats.VoicePlayback.stop();com.skammessenger.chats.VoicePlayback.onOpen=null;com.skammessenger.chats.PhotoActions.forget(activity)
        closeDeviceLink() // The QR transfer's screens and session end with the account.
        officialScreen?.close();officialScreen=null;officialKept=null;officialReadAt=0L;linkMain.removeCallbacks(officialTick) // The channel too.
        officialMembers=-1
        com.skammessenger.chats.ChatLook.forgetUndo() // As the page's undoLook: never past a lock.
        com.skammessenger.chats.InviteVisibility.rule=null;settingsCache=null;disarmGroupLinks();closeNativeCalls();askSheet?.dismiss();askSheet=null;composeMenu?.close();composeMenu=null;banner?.close();banner=null;tabBar?.close();tabBar=null;frameSheet?.close();frameSheet=null;accountPage?.close();accountPage=null;welcomeScreen?.close();welcomeScreen=null;com.skammessenger.NativeAvatarCrop.closeOpen();findUser?.close();findUser=null;notificationsScreen?.close();notificationsScreen=null;dataScreen?.close();dataScreen=null;privacyScreen?.close();privacyScreen=null;aboutScreen?.close();aboutScreen=null;helpScreen?.close();helpScreen=null;backupScreen?.close();backupScreen=null;appearanceScreen?.close();appearanceScreen=null;adminScreen?.close();adminScreen=null;spacesScreen?.close();spacesScreen=null;financeScreen?.close();financeScreen=null;endWalletEntry();securityScreen?.close();securityScreen=null;languageDialog?.dismiss();languageDialog=null;pushDialog?.dismiss();pushDialog=null;createGroup?.close();createGroup=null;groupPanel?.close();groupPanel=null
        } // Review 2026-10-21: a lock takes the decrypted screens away at once, not sliding over the lock.
    }
    fun lock(call:ModuleCall)=trusted(call) {
        try {
            NativeDmBridgeWire.exact(call.data,"ticket");val ticket=NativeDmBridgeWire.ticket(call.data)
            closeAccountScreens()
            val detached=gateway.cancel(ticket)
            val result=JSObject().put("ticket",ticket).put("phase","locked")
            if(call is NativeAccountEntryNativeTextCall) { disposeHeld(call,detached);call.requireWork().reply(Result.success(result)) }
            else { dispose(detached);call.resolve(result) }
        } catch(error:Throwable) { reject(call,error) }
    }
    /** Typed lock screen status (scope ports, the 32c1c611): after the product gate, the store is borrowed for this
     * call with its own page Use; the three original reads, then the loan's first close returned, then the reply. */
    private fun typedUnlockStatus(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data)
        demand(gateway.isCapturedAvailable(),VaultError.UNAVAILABLE) // Fixed private source only; metadata is never account/runtime authorization.
        val page=entryPage ?: throw VaultException(VaultError.UNAVAILABLE)
        val use=page.begin(page.pageEpoch()) // The loan's page actor, closed after the loan's close returned.
        val expectedPage=pageEpoch.get()
        val state=try { NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
            demand(!destroyed.get() && pageEpoch.get()==expectedPage && gateway.isCapturedAvailable(),VaultError.UNAVAILABLE)
            val store=vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }
            val capture=NativeAccountEntryCloseCapture()
            val loan=store.borrowForNativeEntry(use,capture) { Looper.myLooper()!=Looper.getMainLooper() }
            val status=try {
                JSObject().put("failures",loan.unlockFailures()).put("waitMs",loan.unlockWait()).put("biometric",loan.biometricUnlockOffered())
                    .put("device",loan.deviceUnlockOffered()) 
                    .let { r -> val has=loan.hasAccounts();r.put("signedOut",signedOutCard(has)).put("accounts",accountCards(has)) }
            } finally { try { loan.close() } finally { capture.sealCapture() } }
            if(!capture.awaitFirstReturns(5_000).entries.all { it.returned })cleanupFailed.set(true)
            NativeAccountEntryNativeTextDispatch.main(call) {
                demand(!destroyed.get() && pageEpoch.get()==expectedPage,VaultError.LOCKED)
                call.requireWork().reply(Result.success(status))
            }
        },{ use.close() },{ cleanupFailed.set(true) }) } catch(error:Throwable) { use.close();throw error }
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
    }
    /** Typed fingerprint open through the existing producer/prompt/cleanup helpers: the open is reserved on Main before any
     * queue, the original cipher is produced off Main, the system prompt is the platform port, and the cleanup cancels this
     * exact reservation unless the open completed. */
    /** Review 2026-10-21: a fingerprint open that did not open - the page shows its own way in again. */
    private fun dropBrandLater()=activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.dropBrand() }
    private fun typedOpenBiometric(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"requestId")
        openBiometricTyped(call,NativeDmBridgeWire.requestId(call.data))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the request id in Kotlin, held to the wire's
     * rule; the trust check and the typed body (its reservation, queue and the call's Work) as before. */
    internal fun openBiometricDirect(call:NativeAccountEntryNativeTextCall,requestId:String)=trusted(call) {
        try { openBiometricTyped(call,NativeDmBridgeWire.requestIdOf(requestId)) } catch(error:Throwable) { reject(call,error) } }
    private fun openBiometricTyped(call:NativeAccountEntryNativeTextCall,requestId:String) {
        com.skammessenger.chats.StartSnapshot.hide();dropEarlyPad() // The fingerprint at the start: the kept list goes,
        com.skammessenger.chats.StartSnapshot.holdBrand() // the mark stays under the prompt.
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage }
        val platform=NativeAccountEntryBiometricPlatform.create(activity,{ !destroyed.get() }) { cleanupFailed.set(true) }
        NativeAccountEntryNativeTextBiometric.start(call,NativeAccountEntryHost::submitScopeCleanup,NativeAccountEntryHost::submitScopeCleanup,{
            val reserved=gateway.reserveCapturedOpen(requestId)
            try {gateway.closeCapturedPrevious(reserved)} catch(original:Throwable) {disposeHeld(call,reserved.detached);throw original}
            val scope=reservePageOpen(reserved)
            object:NativeAccountEntryNativeTextBiometric.Pending {
                override fun produce():NativeAccountEntryNativeTextBiometric.Owned {
                    demand(current(),VaultError.LOCKED)
                    val produced=try {scope.cipher()} catch(original:Throwable) {dropBrandLater();scope.close();mountNativeEntryIfNeeded(scope);throw original}
                    val opened=java.util.concurrent.atomic.AtomicReference<String?>(null)
                    return object:NativeAccountEntryNativeTextBiometric.Owned {
                        override val cipher=produced
                        override fun currentOnMain()=current() && scope.currentForPrompt() && appTrusted()
                        override fun currentOnWorker()=current() && scope.currentForWorker()
                        // Device run 2026-10-15 (Fold5): the cleanup closes the open's scope BEFORE the reply, so a refusal
                        // (a cancelled or failed fingerprint) never passed this check and was discarded - the page waited for
                        // ever and ignored the fingerprint button and the PIN. A refusal needs only the same page; an opened
                        // account still needs its live scope and its current reply ticket.
                        override fun finalCurrent()=current() && opened.get().let { it==null || (scope.currentForWorker() && gateway.replyCurrent(it)) }
                        override fun finish(authorized:javax.crypto.Cipher):JSObject {
                            val result=gateway.openCapturedReserved(reserved,scope) {scope.openBiometric(authorized)}
                            opened.set(result.ticket);startEntry=result.ticket to expectedPage
                            activity.runOnUiThread { com.skammessenger.chats.StartSnapshot.holdBrand(8_000)
                                // Review 2026-10-26: a code pad left up beside the prompt goes (its answer: cancelled).
                                unlockPad?.let { p -> unlockPad=null;p.close() } }
                            return JSObject(NativeDmBridgeWire.opened(result).toString())
                        }
                        override fun close() { if(opened.get()==null) { dropBrandLater();scope.close() } }
                    }
                }
                override fun close() {dropBrandLater();scope.close()}
            }
        },{ cipher,signal,done -> platform.start(NativeAccountEntryBiometricPlatform.Purpose.OPEN,cipher,signal,done) }) { cleanupFailed.set(true) }
    }
    /** Typed enrollment borrows the ticket's exact captured owning Slot. The real system prompt authorizes its exact
     * cipher; both worker/provider postchecks and late cancellation independently abandon THAT enrollment. No vault lookup,
     * legacy enrollment fallback or synthetic authorization. A legacy uncaptured binding refuses UNAVAILABLE. */
    private fun typedSetBiometric(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"ticket","enabled")
        setBiometricTyped(call,NativeDmBridgeWire.ticket(call.data),NativeDmBridgeWire.boolean(call.data,"enabled"))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the trust check, then the method with its
     * arguments in Kotlin; the call's Work as before. */
    internal fun setBiometricDirect(call:NativeAccountEntryNativeTextCall,ticket:String,enabled:Boolean)=trusted(call) {
        try { setBiometricTyped(call,NativeDmBridgeWire.ticketOf(ticket),enabled) } catch(error:Throwable) { reject(call,error) } }
    private fun setBiometricTyped(call:NativeAccountEntryNativeTextCall,ticket:String,enabled:Boolean) {
        if(!enabled) {
            enqueue(call,{
                gateway.withCapturedSlot(ticket) {slot,capture,drain->slot.disableBiometricUnlockCaptured(capture,drain)}
                ticket to JSONObject().put("ticket",ticket).put("enabled",false)
            });return
        }
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage }
        val platform=NativeAccountEntryBiometricPlatform.create(activity,{ !destroyed.get() }) { cleanupFailed.set(true) }
        NativeAccountEntryNativeTextBiometric.start(call,::submitOperation,::submitCleanup,
            { capturedBiometricPending(ticket,current) },
            { cipher,signal,done -> platform.start(NativeAccountEntryBiometricPlatform.Purpose.ENROLL,cipher,signal,done) }) { cleanupFailed.set(true) }
    }
    /** The same producer used by typedSetBiometric; no authorization or prompt is performed here. */
    private fun capturedBiometricPending(ticket:String,current:()->Boolean):NativeAccountEntryNativeTextBiometric.Pending =
            object:NativeAccountEntryNativeTextBiometric.Pending {
                private var localSlot:NativeAccountSlot?=null
                private var localCapture:NativeAccountEntryCloseCapture?=null
                private var localDrain:NativeAccountEntryScopeDrain?=null
                private var localEnrollment:NativeAccountSlot.BiometricEnrollmentCaptured?=null
                // Allocate cleanup metadata BEFORE the native producer acquires any fresh alias/cipher.
                private val cleanupActions=listOf<()->Unit>({
                    localEnrollment?.requestNativeClose(checkNotNull(localCapture),checkNotNull(localDrain),checkNotNull(localSlot))
                })
                private fun forget() {localEnrollment=null;localSlot=null;localCapture=null;localDrain=null}
                override fun produce():NativeAccountEntryNativeTextBiometric.Owned {
                    demand(current(),VaultError.LOCKED)
                    try {
                        val returned=gateway.withCapturedSlot(ticket) {slot,capture,drain->
                            localSlot=slot;localCapture=capture;localDrain=drain
                            val exact=slot.beginBiometricEnrollmentCaptured(capture,drain)
                            localEnrollment=exact // Plain retention BEFORE wrapper allocation or either outer postcheck.
                            object:NativeAccountEntryNativeTextBiometric.Owned {
                                override val cipher get()=exact.cipherForPrompt()
                                override fun currentOnMain()=current() && appTrusted() && gateway.replyCurrent(ticket)
                                override fun currentOnWorker()=current() && gateway.replyCurrent(ticket)
                                override fun finalCurrent()=current() && gateway.replyCurrent(ticket)
                                override fun finish(authorized:javax.crypto.Cipher):JSObject {
                                    demand(currentOnWorker(),VaultError.LOCKED)
                                    gateway.withCapturedSlot(ticket) {actual,c,d->
                                        demand(actual===slot && c===capture && d===drain,VaultError.WRONG_SCOPE)
                                        exact.finish(authorized,capture,drain,slot)
                                    }
                                    return JSObject().put("ticket",ticket).put("enabled",true)
                                }
                                override fun close()=exact.requestNativeClose(capture,drain,slot)
                            }
                        }
                        forget();return returned
                    }catch(original:Throwable) {
                        try {localSlot?.compensateNativePreparation(checkNotNull(localCapture),checkNotNull(localDrain),original,cleanupActions)}
                        finally {forget()}
                        throw original
                    }
                }
                override fun close() {try {cleanupActions.forEach {it()}} finally {forget()}}
            }
    /** Typed code change: off Main through the existing gateway; a wrong current code keeps the entry (WRONG_CODE); success
     * ends the entry, its binding closed by a held cleanup; both codes are wiped by the worker that owns them. */
    private fun typedChangeCode(call:NativeAccountEntryNativeTextCall) {
        val parsed=try { NativeDmBridgeWire.codeChange(call.data) } catch(error:Throwable) { reject(call,error);return }
        val ticket=try { NativeDmBridgeWire.ticket(call.data) } catch(error:Throwable) {
            parsed.first.fill('\u0000');parsed.second.fill('\u0000');reject(call,error);return }
        changeCodeTyped(call,ticket,parsed)
    }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the current and the new code in
     * Kotlin (typed codes' handles or text), held to the request's rule; a code resolved before a later check fails is wiped. */
    internal fun changeCodeDirect(call:NativeAccountEntryNativeTextCall,ticket:String,oldCode:String,newCode:String)=trusted(call) {
        com.skammessenger.chats.StartSnapshot.clear(context)
        val t=try { NativeDmBridgeWire.ticketOf(ticket) } catch(error:Throwable) { reject(call,error);return@trusted }
        val old=try { NativeDmBridgeWire.codeOf(oldCode) } catch(error:Throwable) { reject(call,error);return@trusted }
        val new=try { NativeDmBridgeWire.codeOf(newCode) } catch(error:Throwable) { old.fill('\u0000');reject(call,error);return@trusted }
        try { changeCodeTyped(call,t,old to new) } catch(error:Throwable) { reject(call,error) }
    }
    private fun changeCodeTyped(call:NativeAccountEntryNativeTextCall,ticket:String,parsed:Pair<CharArray,CharArray>) {
        val wipe={ parsed.first.fill('\u0000');parsed.second.fill('\u0000') }
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage }
        val state=try { NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
            demand(current(),VaultError.LOCKED)
            val ended=try { gateway.changeCode(ticket,parsed.first,parsed.second) } catch(error:VaultException) {
                // The vault answers a wrong current code with LOCKED; while this entry is still open that is all it can mean.
                if(error.code==VaultError.LOCKED && gateway.replyCurrent(ticket))
                    throw NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.WRONG_CODE)
                throw error
            }
            com.skammessenger.history.NativeCodePad.replace(context,parsed.first,parsed.second)
            disposeHeld(call,ended)
            val carry=parsed.second.copyOf() // The new code opens the restarted session's pad (carryNewCode).
            NativeAccountEntryNativeTextDispatch.main(call) {
                try { demand(current() && appTrusted(),VaultError.LOCKED) } catch(error:Throwable) { carry.fill(' ');throw error }
                carryNewCode(carry)
                call.requireWork().reply(Result.success(JSObject().put("changed",true)),current)
            }
        },wipe,{ cleanupFailed.set(true) }) } catch(error:Throwable) { wipe();throw error } // Nothing was submitted.
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
    }
    /** typedChangeCode for the opening PIN: off Main through the gateway; a
     * wrong current PIN keeps the entry (WRONG_CODE); success ends the entry, its binding closed by a held cleanup; the PIN
     * is wiped by the worker that owns it. */
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the opening PIN on (the new one) or off
     * (the current one), its code in Kotlin (a typed code's handle or text) held to the request's rule. */
    internal fun setPinDirect(call:NativeAccountEntryNativeTextCall,ticket:String,enabled:Boolean,code:String)=trusted(call) {
        com.skammessenger.chats.StartSnapshot.clear(context)
        val t=try { NativeDmBridgeWire.ticketOf(ticket) } catch(error:Throwable) { reject(call,error);return@trusted }
        val c=try { NativeDmBridgeWire.codeOf(code) } catch(error:Throwable) { reject(call,error);return@trusted }
        try { submitSetPin(call,enabled to c,t) { c.fill('\u0000') } } catch(error:Throwable) { c.fill('\u0000');reject(call,error) }
    }
    private fun typedSetPin(call:NativeAccountEntryNativeTextCall) {
        val parsed=try { NativeDmBridgeWire.pinChange(call.data) } catch(error:Throwable) { reject(call,error);return }
        val wipe={ parsed.second.fill('\u0000') }
        val ticket=try { NativeDmBridgeWire.ticket(call.data) } catch(error:Throwable) { wipe();reject(call,error);return }
        // Setting a SKAM PIN asks nothing else - the phone's screen-lock prompt (review P2-2) showed
        // the phone's fingerprint, which reads as a SKAM fingerprint the account never turned on.
        submitSetPin(call,parsed,ticket,wipe)
    }
    @Suppress("unused") private fun typedSetPinAfterScreenLock(call:NativeAccountEntryNativeTextCall,parsed:Pair<Boolean,CharArray>,ticket:String,wipe:()->Unit) {
        // Kept for reference only (review P2-2): a new PIN only after the phone's own screen lock; a refusal is CANCELLED.
        // The prompt outlives this method, so a fork of the call's Work is held until its answer continues on Main.
        val held=try { call.requireWork().fork() } catch(error:Throwable) { wipe();throw error }
        try {
            confirmScreenLock(R.string.entry_pin_confirm_subtitle) { ok ->
                try {
                    held.postMain({ child -> call.inWork(child) {
                        try {
                            if(ok) submitSetPin(call,parsed,ticket,wipe)
                            else { wipe();call.requireWork().reply(Result.failure(NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED))) }
                        } catch(error:Throwable) { call.requireWork().reply(Result.failure(error)) } // A refusal before submission.
                    } },wipe)
                } finally { held.close() }
            }
        } catch(error:Throwable) { wipe();held.close();throw error }
    }
    private fun submitSetPin(call:NativeAccountEntryNativeTextCall,parsed:Pair<Boolean,CharArray>,ticket:String,wipe:()->Unit) {
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage }
        val state=try { NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
            demand(current(),VaultError.LOCKED)
            val ended=try { gateway.setPin(ticket,parsed.first,parsed.second) } catch(error:VaultException) {
                // Turning it off checks the current PIN: the vault's LOCKED while this entry is still open means a wrong PIN.
                if(!parsed.first && error.code==VaultError.LOCKED && gateway.replyCurrent(ticket))
                    throw NativeAccountEntryNativeTextIngress.PublicFailure(NativeAccountEntryNativeTextIngress.PublicOutcome.WRONG_CODE)
                throw error
            }
            // On: the new PIN's length; off: the PIN that was checked goes from the lengths.
            if(parsed.first)com.skammessenger.history.NativeCodePad.replace(context,null,parsed.second)
            else com.skammessenger.history.NativeCodePad.replace(context,parsed.second,null)
            disposeHeld(call,ended)
            val carry=if(parsed.first)parsed.second.copyOf() else null // On: the new PIN opens the restarted session's pad.
            NativeAccountEntryNativeTextDispatch.main(call) {
                try { demand(current() && appTrusted(),VaultError.LOCKED) } catch(error:Throwable) { carry?.fill(' ');throw error }
                if(carry!=null)carryNewCode(carry)
                call.requireWork().reply(Result.success(JSObject().put("changed",true)),current)
            }
        },wipe,{ cleanupFailed.set(true) }) } catch(error:Throwable) { wipe();throw error } // Nothing was submitted.
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
    }
    private var recoveryScreen:NativeIdentityBackupScreen?=null
    /** The open phrase window of typedOpenPhrase (Main only), closed with the page like the others. */
    private var phraseEntryScreen:NativeRecoveryPhraseEntryScreen?=null
    /** The request the phrase window answers (S6b review: the start flow's window goes with its give-back). */
    private var phraseEntryRequest:String?=null
    private var backupStringScreen:NativeBackupStringScreen?=null
    private var chatScreen:com.skammessenger.chats.NativeChatScreen?=null
    /** The open native chat's key ("dm:<peer>" / "group:<id>"): a deleted chat closes only itself (review 2026-10-21). */
    private var chatScreenKey:String?=null
    private var chatList:com.skammessenger.chats.NativeChatListScreen?=null
    private var chatListTicket:String?=null
    private var banner:com.skammessenger.chats.NativeBanner?=null
    private var bannerTicket:String?=null
    /** Main thread: the page's new-message banner natively on top of everything (chats/NativeBanner). */
    /** A new message told about in the app (notifications.js notifyMessage, natively): never during «Не беспокоить», never in
     * a muted chat unless it names this account, never for the chat open on screen nor while the app is not in front; the
     * tone when «Звук на сообщение» is on, the banner with the text when «Показывать текст сообщения» is on. Operations
     * thread (the account's settings and the chat's mark), then Main. */
    private fun notifyIncoming(ticket:String,me:String,current:()->Boolean,key:String,title:String,text:String,mention:Boolean) {
        if(!current())return
        val ui=com.skammessenger.chats.AccountUiSettings.of(accountSettings(ticket)?.toString());val now=System.currentTimeMillis()
        val snooze=ui.snoozeUntil()
        if(snooze!=null && (snooze==-1L || snooze>now))return
        val muted=runCatching { if(key.startsWith("dm:"))gateway.chatMarks(ticket,listOf(key.removePrefix("dm:")),listOf(NativeHistoryStore.ChatMark.MUTED))[NativeHistoryStore.ChatMark.MUTED]?.get(key.removePrefix("dm:"))
            else gateway.groupChatMarks(ticket,listOf(key.removePrefix("group:").toLong()))[key.removePrefix("group:").toLong()]?.muted }.getOrNull() ?: 0L
        if((muted==-1L || muted>now) && !mention)return
        val content=ui.showContent();val sound=ui.messageSound()
        linkMain.post {
            // SKAM behind: the push tells it (the server wakes every phone of the account for every message, open line or not:
            // index.js wakeOffline, dm-v2.js, group-v2-queue.js). A notice from here too came twice on a phone with Firebase
            // (2026-11-19; the local QA server has no Firebase, so behind it nothing is told there).
            if(!current() || !MainActivity.isInForeground())return@post
            if(chatScreenKey==key && chatScreen?.onTop()==true)return@post
            if(sound)MessageSound.play(context) // SKAM's message sound, as in the notifications
            if(chatListInView(ticket))return@post
            val shownTitle=if(mention)activity.getString(R.string.banner_mentioned,title) else title
            showDirectBanner(ticket,me,current,shownTitle,if(content && text.isNotEmpty())text.take(120) else activity.getString(R.string.banner_new_message),key)
        }
    }
    /** Text thread: the chat's own sounds, on as the in-app tone is - «Звук на сообщение» on, no
     * «Не беспокоить», the chat [key] («dm:…» or «group:…») not muted. */
    private fun chatSoundsOn(ticket:String,key:String):Boolean {
        val ui=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket));val now=System.currentTimeMillis()
        if(!ui.messageSound())return false
        val snooze=ui.snoozeUntil()
        if(snooze!=null && (snooze==-1L || snooze>now))return false
        val muted=runCatching { if(key.startsWith("dm:"))gateway.chatMarks(ticket,listOf(key.removePrefix("dm:")),listOf(NativeHistoryStore.ChatMark.MUTED))[NativeHistoryStore.ChatMark.MUTED]?.get(key.removePrefix("dm:"))
            else gateway.groupChatMarks(ticket,listOf(key.removePrefix("group:").toLong()))[key.removePrefix("group:").toLong()]?.muted }.getOrNull() ?: 0L
        return !(muted==-1L || muted>now)
    }
    private fun showDirectBanner(ticket:String,me:String,current:()->Boolean,title:String,text:String,key:String) {
        if(banner==null || bannerTicket!=ticket)showBanner(ticket,me,current,true,direct=true)
        banner?.showDirect(title,text,key)
    }
    private fun showBanner(ticket:String,me:String,current:()->Boolean,shown:Boolean,direct:Boolean=false) {
        val open=banner
        if(open!=null && bannerTicket==ticket) { open.setShown(shown);return }
        if(!shown)return
        open?.close();banner=null
        val source=object:com.skammessenger.chats.BannerSource {
            override val me=me
            override fun mirror(done:(JSONObject?)->Unit)=done(null) // (the page's banner went with the page)
            override fun open(shown:String) {}
            override fun topOffset()=if(nativeCallScreen?.pillShown()==true)(52*activity.resources.displayMetrics.density).toInt() else 0
            override fun dismiss() {}
            override fun openDirect(key:String) { if(!current())return
                if(key==com.skammessenger.chats.SystemChat.KEY) { openSystemChat(ticket,current);return }
                groupPanel?.let { p -> groupPanel=null;p.close() };contactCard?.close();contactCard=null
                if(key.startsWith("dm:"))mountNativeChat(ticket,me,current,peer=key.removePrefix("dm:"))
                else key.removePrefix("group:").toLongOrNull()?.let { mountNativeChat(ticket,me,current,group=it) } }
            override fun photo(key:String)=mirrorPhoto(ticket,me,key)
            override fun run(task:Runnable) { submitOperation(task) }
        }
        var made:com.skammessenger.chats.NativeBanner?=null
        made=com.skammessenger.chats.NativeBanner.show(activity,source) { if(banner===made) { banner=null;bannerTicket=null } }
        banner=made;bannerTicket=ticket
        if(!direct)made.setShown(true)
    }
    // ---------- the one-to-one call natively (2026-10-21; on unless the page's sm_native_call_logic is "0") ----------
    private var nativeCalls:com.skammessenger.calls.NativeCallController?=null
    private var nativeCallsTicket:String?=null
    private var nativeCallScreen:com.skammessenger.chats.NativeCallScreen?=null
    private val callSends=HashMap<Int,(Result<Boolean>)->Unit>()
    private var callSendSeq=0
    @Volatile private var iceCache:Triple<String,org.json.JSONArray,Long>?=null
    private val callTones by lazy { com.skammessenger.calls.CallTones() }
    private var callSound=true
    private val CALL_PEER=Regex("^[A-Za-z0-9_-]{43}$")
    /** {ticket, op, ...}: "start" {peer}, "signal" {peer, data (the decrypted signal's JSON), notice?: {ref, expiresAt,
     * remainingMs}}, "sent" {id, ok, error?, queued?} (the page sealed and sent a signal for native), "back" (the server
     * connection returned), "end" {notify, reason?}. The page keeps the sealed channel, privacy, sounds and the record. */
    /** The call logic says hello: what was there is published again, and the signals go natively from now on. */
    private fun callHello(c:com.skammessenger.calls.NativeCallController,me:String) {
        signalsOffWhenIdle=false;c.republish();nativeVoice?.let { if(nativeCallsMe==me)it.republish() }
        nativeSignals=true;runCatching { net().callSignalTap={ msg -> tapSignal(me,msg) };net().callDeclinedTap={ msg -> onCallDeclined(me,msg) } };learnBlocks(me)
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the call logic's «hello», with Kotlin arguments. */
    internal fun callHelloDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=trusted(call) {
        try {
            val t=NativeDmBridgeWire.ticketOf(ticket)
            val me=gateway.scope(t).account
            val current={ !destroyed.get() && runCatching { gateway.replyCurrent(t) }.getOrDefault(false) }
            demand(current(),VaultError.LOCKED)
            callHello(callController(t,me),me)
            call.requireWork().reply(Result.success(JSObject().put("ticket",t)),current)
        } catch(error:Throwable) { reject(call,error) }
    }
    fun callLogic(call:ModuleCall)=trusted(call) {
        if(call !is NativeAccountEntryNativeTextCall) { reject(call,VaultException(VaultError.UNAVAILABLE));return@trusted }
        try {
            val d=call.data
            NativeDmBridgeWire.exact(d,*listOf("ticket","op","peer","data","notice","id","ok","error","queued","notify","reason","group","title","audience","muted","busy").filter { d.has(it) }.toTypedArray())
            val ticket=NativeDmBridgeWire.ticket(d)
            val me=gateway.scope(ticket).account
            val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
            demand(current(),VaultError.LOCKED)
            val peer={ (d.opt("peer") as? String)?.takeIf { CALL_PEER.matches(it) } ?: throw VaultException(VaultError.INVALID) }
            val c=callController(ticket,me)
            when(d.opt("op")) {
                "start" -> c.start(peer())
                "signal" -> {
                    val text=(d.opt("data") as? String)?.takeIf { it.length<=com.skammessenger.NativeCallSignals.MAX_CHARS && com.skammessenger.NativeCallSignals.valid(it) } ?: throw VaultException(VaultError.INVALID)
                    val notice=d.optJSONObject("notice")?.let { n -> com.skammessenger.calls.CallNotice(n.optString("ref"),n.optLong("expiresAt"),n.optLong("remainingMs",-1),android.os.SystemClock.elapsedRealtime()) }
                    val signal=JSONObject(text)
                    if(signal.optString("kind").startsWith("voice-"))voiceChannel(ticket,me).onSignal(peer(),signal) else c.onSignal(peer(),signal,notice)
                }
                "sent" -> callSends.remove(d.optInt("id",-1))?.invoke(if(d.opt("ok")==true)Result.success(d.opt("queued")==true)
                    else Result.failure(Exception((d.opt("error") as? String)?.take(200) ?: getString(R.string.ncall_failed))))
                "back" -> c.onSignalingBack()
                // The switch went off: the signals are the page's again (a call already on goes on natively).
                "bye" -> { if(c.call==null && nativeVoice?.busy()!=true) { nativeSignals=false;runCatching { net().callSignalTap=null } } else signalsOffWhenIdle=true }
                "hello" -> callHello(c,me)
                "voiceJoin" -> { voiceAudience[group(d)]=audienceOf(d)
                    voiceChannel(ticket,me).joinChannel(group(d),(d.opt("title") as? String)?.take(80).orEmpty(),d.opt("busy")==true || c.call!=null) }
                "voiceAudience" -> { val g=group(d);val a=audienceOf(d);voiceAudience[g]=a;nativeVoice?.setAudience(g,a) }
                "voiceLeave" -> nativeVoice?.leaveChannel()
                "voiceMute" -> nativeVoice?.setMuted(d.opt("muted")==true)
                // The channel's sheet natively (the page asks for it where it drew its own).
                "voiceSheet" -> linkMain.post { if(current())showVoiceSheet(ticket,me) }
                "end" -> c.end(d.opt("notify")==true,(d.opt("reason") as? String)?.takeIf { it in setOf("blocked","timeout","declined") })
                else -> throw VaultException(VaultError.INVALID)
            }
            call.requireWork().reply(Result.success(JSObject().put("ticket",ticket)),current)
        } catch(error:Throwable) { reject(call,error) }
    }
    private fun getString(id:Int)=activity.getString(id)

    // ---------- shared pots natively ----------
    // The background half of pots.js for a V2 account: the wallet's approved events go out as messages of their group
    // (flushPotsV2) and a proposal whose signers reach the threshold is finalized (finalizeReady). The groups' history is the
    // journal (PotLedger, read incrementally, at most 10 000 rows a group). The page keeps the pot pages and its own view.
    // Started by the page (op on, after its sign-in) unless sm_native_pots is "0"; kicked after a wallet action; a pass every
    // 30 s while the account is open. One thread; the vault through onOperations.
    private inner class PotEngine(val ticket:String,val me:String) {
        val current={ !destroyed.get() && potEngine===this && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        // pot-signatures.js: the sender's account key over the pot domain and the payload (Ed25519).
        val ledger=com.skammessenger.wallet.PotLedger { message,sig,key -> runCatching { com.skammessenger.ratchet.DeviceIdentity.verifyExact(message,sig,key) }.getOrDefault(false) }
        val read=HashMap<Long,Long>();val counted=HashMap<Long,Int>();val tried=HashSet<String>()
        val thread=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-pots").apply { isDaemon=true } }
        @Volatile var queued=false
        val tick=object:Runnable { override fun run() { if(!current())return;kick();linkMain.postDelayed(this,30_000) } }
        fun kick() { if(queued)return;queued=true;runCatching { thread.execute { queued=false;runCatching { pass() } } }.onFailure { queued=false } }
        fun stop() { linkMain.removeCallbacks(tick);thread.shutdownNow() }
        private fun pass() {
            if(!current())return
            val groups=onOperations { gateway.groupList(ticket) }.map { it.group }
            // Each group, each event on its own (review 2026-10-22): one that keeps failing never stops the others or the
            // finalizations; a group whose read failed keeps its events with the wallet this pass.
            val unread=HashSet<Long>()
            for(g in groups) { if(!current())return;if(runCatching { scan(g) }.isFailure)unread.add(g) }
            if(!current())return
            val pending=runCatching { com.skammessenger.wallet.WalletPotsV2.pendingIfConfigured(this@NativeTextPlugin,activity.applicationContext,me) }.getOrNull()
                ?: return // unconfigured (or unreadable): neither sends nor finalizations, as the page's readPendingPotsV2
            for(i in 0 until pending.length()) {
                if(!current())return
                runCatching { send(pending.optJSONObject(i) ?: return@runCatching,groups,unread) }
            }
            for((pot,tx) in ledger.finalizable(me,System.currentTimeMillis(),tried)) {
                if(!current())return
                tried.add("${pot.hash}:$tx")
                val payloads=org.json.JSONArray().also { a -> ledger.bundle(pot,tx).forEach { a.put(it.payload) } }
                runCatching { com.skammessenger.wallet.WalletPotsV2.finalize(this@NativeTextPlugin,activity.applicationContext,me,payloads,tx) }
            }
        }
        /** One approved event of the wallet sent as its group's message (pots.js flushPotsV2), then acknowledged. */
        private fun send(row:JSONObject,groups:List<Long>,unread:Set<Long>) {
            val payload=row.optString("payload");val id=row.optString("id")
            val p=runCatching { JSONObject(payload) }.getOrNull() ?: return
            val group=p.optLong("groupId");if(group !in groups || group in unread)return
            val config=ledger.pots().firstOrNull { it.hash==p.optString("configHash") && it.config.optLong("groupId")==group }?.config
                ?: p.optJSONObject("config")?.takeIf { p.optString("type")=="pot_create" }
            if(config==null || config.opt("v")!=2 || runCatching { com.skammessenger.wallet.PotLedger.configHash(config) }.getOrNull()!=p.optString("configHash"))return
            val sig=crypto().signPotEventForPlugins(payload)
            // Kept first, as the page did: an event the ledger refuses is not sent (tried again next pass).
            ledger.ingest(com.skammessenger.wallet.PotLedger.MARK+JSONObject().put("payload",payload).put("sig",sig),me,group)
            val draft=NativeDmBridgeWire.groupMessageDraft(JSONObject().put("ticket",ticket).put("group",group)
                .put("logicalId",com.skammessenger.wallet.PotLedger.messageId(payload)).put("revision",0).put("createdAt",p.optLong("createdAt"))
                .put("content",JSONObject().put("type","pot").put("payload",payload).put("sig",sig)))
            val sent=onOperations { demand(current(),VaultError.LOCKED);gateway.sendGroup(ticket,draft) }
            if(sent.refusal!=null)return // not a member now: the event stays with the wallet, no retry loop
            com.skammessenger.wallet.WalletPotsV2.acknowledge(this@NativeTextPlugin,activity.applicationContext,me,id)
        }
        /** The group's rows since the last pass (the first: its history, at most 10 000 rows as the page read); a group past
         * that is followed by its newest 100 rows each pass (the page's chat tails), so a later pot is still seen. */
        /** The engine's thread: the pots of [group] (null: every group) after their groups' rows were read again. */
        fun fresh(group:Long?):List<com.skammessenger.wallet.LedgerPot> {
            val groups=if(group!=null)listOf(group) else onOperations { gateway.groupList(ticket) }.map { it.group }
            for(g in groups) { if(!current())break;runCatching { scan(g) } }
            return ledger.pots().filter { group==null || it.config.optLong("groupId")==group }
        }
        fun scan(group:Long) {
            var after=read[group] ?: 0L;var count=counted[group] ?: 0
            if(count>=10_000) { ingestRows(group,onOperations { NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),group,gateway.groupTail(ticket,group,100)) });return }
            while(count<10_000 && current()) {
                val page=onOperations { NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),group,gateway.groupPage(ticket,group,after,100)) }
                ingestRows(group,page)
                // The last page is read again from its start next pass (its rows are kept once; not counted twice).
                val next=page.opt("nextSequence") as? Number ?: return
                count+=page.optJSONArray("messages")?.length() ?: 0;after=next.toLong();read[group]=after;counted[group]=count
            }
        }
        private fun ingestRows(group:Long,page:JSONObject) {
            val rows=page.optJSONArray("messages") ?: return
            for(i in 0 until rows.length()) { val r=rows.optJSONObject(i) ?: continue
                if(r.optString("kind")!="pot")continue
                val text=com.skammessenger.wallet.PotLedger.MARK+JSONObject().put("payload",r.optString("payload")).put("sig",r.optString("sig"))
                runCatching { ledger.ingest(text,r.optString("sender"),group) } } // invalid control events never change financial state
        }
    }
    @Volatile private var potEngine:PotEngine?=null
    fun potsEngine(call:ModuleCall)=trusted(call) {
        if(call !is NativeAccountEntryNativeTextCall) { reject(call,VaultException(VaultError.UNAVAILABLE));return@trusted }
        try {
            val d=call.data
            NativeDmBridgeWire.exact(d,"ticket","op")
            potsEngineTyped(call,NativeDmBridgeWire.ticket(d),d.opt("op") as? String)
        } catch(error:Throwable) { reject(call,error) }
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the pots' engine on, with Kotlin arguments. */
    internal fun potsOnDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=trusted(call) {
        try { potsEngineTyped(call,NativeDmBridgeWire.ticketOf(ticket),"on") } catch(error:Throwable) { reject(call,error) } }
    private fun potsEngineTyped(call:NativeAccountEntryNativeTextCall,ticket:String,op:String?) {
            // Never LOCKED, as reconnectLoop (the page would retire its entry): not current, nothing done.
            val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
            demand(op=="on" || op=="off" || op=="kick",VaultError.INVALID)
            val me=runCatching { gateway.scope(ticket).account }.getOrNull()
            // An "on" that cannot start here: UNAVAILABLE, so the page keeps doing the pots itself (review 2026-10-22).
            if(op=="on" && (me==null || !current())) { reject(call,VaultException(VaultError.UNAVAILABLE));return }
            linkMain.post {
                if(destroyed.get() || !current())return@post
                when(op) {
                    "off" -> { potEngine?.stop();potEngine=null }
                    "on" -> { if(me!=null && potEngine?.ticket!=ticket) { potEngine?.stop();potEngine=PotEngine(ticket,me).also { linkMain.post(it.tick) } } }
                    "kick" -> potEngine?.takeIf { it.ticket==ticket }?.kick()
                }
            }
            call.requireWork().reply(Result.success(JSObject().put("ticket",ticket))) { !destroyed.get() }
    }

    // ---------- the reconnect loop natively ----------
    // The page tells a lost connection of its open entry (op lost; stop when its link goes); native keeps the timer with
    // NativeReconnectPolicy (1, 2, 5, 10, 30 s ±20 %, the slow end offline or after AUTH_REJECTED, nothing in the background
    // without a call) and asks the page for each attempt (pageAsk "reconnect": connection.js reconnectNative). The network's
    // return (ConnectivityManager) and the app's return (handleOnResume) try at once. Main thread.
    private var reconnect:com.skammessenger.history.NativeReconnectPolicy?=null
    private var reconnectTicket:String?=null
    private val reconnectRun=Runnable { attemptReconnect() }
    private var netWatch:android.net.ConnectivityManager.NetworkCallback?=null
    private var netWatchedAt=0L;private var netUpAtWatch=false
    /** Busy answers in a row (the page's own attempt still going): past 20 one counts as a failure, never asked forever. */
    private var deferredInRow=0
    /** A loss told while an attempt was out (review 2026-10-22): its answer, even a success, is followed by another try. */
    private var lostWhileBusy=false
    fun reconnectLoop(call:ModuleCall)=trusted(call) {
        if(call !is NativeAccountEntryNativeTextCall) { reject(call,VaultException(VaultError.UNAVAILABLE));return@trusted }
        try {
            val d=call.data
            NativeDmBridgeWire.exact(d,*listOf("ticket","op","now").filter { d.has(it) }.toTypedArray())
            reconnectLoopTyped(call,NativeDmBridgeWire.ticket(d),d.opt("op") as? String,d.opt("now")==true)
        } catch(error:Throwable) { reject(call,error) }
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): a lost line told with Kotlin arguments. */
    internal fun reconnectLostDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=trusted(call) {
        try { reconnectLoopTyped(call,NativeDmBridgeWire.ticketOf(ticket),"lost",false) } catch(error:Throwable) { reject(call,error) } }
    private fun reconnectLoopTyped(call:NativeAccountEntryNativeTextCall,ticket:String,op:String?,now:Boolean) {
            demand(op=="lost" || op=="stop",VaultError.INVALID)
            // Never LOCKED: the page reads a LOCKED answer as its entry ended
            // and retires it, and its first "stop" comes before the sign-in has opened the account. Not current: nothing done.
            val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
            val live=current()
            // A loss told while this account is not open here: UNAVAILABLE (never LOCKED), so the page keeps its own timer
            // (review 2026-10-22: a silent success left neither loop dialling).
            if(op=="lost" && !live) { reconnectLog("op lost refused: not open");reject(call,VaultException(VaultError.UNAVAILABLE));return }
            linkMain.post {
                if(destroyed.get())return@post
                reconnectLog("op $op now=$now live=$live")
                if(op=="stop") { if(reconnectTicket==ticket)stopReconnect();return@post }
                if(!live || !current())return@post
                val p=reconnect?.takeIf { reconnectTicket==ticket && it.ended==null }
                    ?: com.skammessenger.history.NativeReconnectPolicy().also { stopReconnect();reconnect=it;reconnectTicket=ticket;watchNetwork() }
                if(p.busy) { lostWhileBusy=true;return@post } // the attempt's answer comes first, then this loss
                p.markReady();p.markLost();scheduleReconnect(now)
            }
            call.requireWork().reply(Result.success(JSObject().put("ticket",ticket))) { !destroyed.get() }
    }
    private fun reconnectOnline():Boolean {
        val cm=activity.getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps=runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull() ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    private fun scheduleReconnect(now:Boolean) {
        val p=reconnect ?: return
        linkMain.removeCallbacks(reconnectRun)
        val delay=p.next(now,reconnectOnline())
        reconnectLog("schedule now=$now delay=$delay")
        delay ?: return
        linkMain.postDelayed(reconnectRun,delay)
    }
    /** QA diagnostics of the native reconnect loop (no account data). */
    private fun reconnectLog(text:String) { runCatching { android.util.Log.w("SKAM","reconnect: $text") } }
    private fun attemptReconnect() {
        val p=reconnect ?: return;val ticket=reconnectTicket ?: return
        val current={ !destroyed.get() && reconnect===p && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        if(!current()) { if(reconnect===p)stopReconnect();return }
        val online=reconnectOnline()
        // A reply written in a notice's field (UnlockedNotices) counts as a call: the line may come up in the background for it.
        val inCall=nativeCallScreen!=null || nativeVoice?.busy()==true || System.currentTimeMillis()<noticeWakeUntil
        // In the background without a call it waits for the app's return; offline it waits at the slow end (or the network).
        val fg=com.skammessenger.MainActivity.isInForeground()
        if(!p.shouldTry(!fg,inCall,online)) { reconnectLog("wait fg=$fg call=$inCall online=$online ready=${p.ready} lost=${p.lost} busy=${p.busy} ended=${p.ended}");if(!online)scheduleReconnect(false);return }
        reconnectLog("attempt step=${p.step}")
        p.started();lostWhileBusy=false
        // Longer than one page attempt can take (35 s connect, authenticate, three 15 s reads, 5 s ready).
        reconnectAsk(current) { v ->
            if(reconnect!==p)return@reconnectAsk
            reconnectLog("answer ok="+(v?.optBoolean("ok"))+" "+(v?.optJSONObject("v")?.toString()?.take(120) ?: "-"))
            val r=v?.takeIf { it.optBoolean("ok") }?.optJSONObject("v")
            if(r?.optBoolean("busy")!=true)deferredInRow=0
            when {
                r==null -> { if(p.failed(null,null))scheduleReconnect(false) }
                // The page's own attempt still running (review 2026-10-22): neither a success nor a failure, asked again.
                r.optBoolean("busy") -> { if(++deferredInRow>20) { deferredInRow=0;if(p.failed(null,null))scheduleReconnect(false) } else { p.deferred();scheduleReconnect(false) } }
                r.optBoolean("stale") || r.optBoolean("open") -> { p.succeeded(true);linkMain.post(linkPermitsOnline);if(r.optBoolean("open"))pumpOutbox(ticket) }
                r.optBoolean("again") -> { if(p.failed((r.opt("code") as? String)?.takeIf { it=="AUTH_REJECTED" },null))scheduleReconnect(false) }
                else -> { stopReconnect();return@reconnectAsk } // the page ended trying (a lock, an update, a suspension, a deletion)
            }
            if(lostWhileBusy && reconnect===p && p.ended==null) { lostWhileBusy=false;p.markLost();scheduleReconnect(false) }
        }
    }
    /** One reconnection attempt: the native session's own, else the page's (its ASK "reconnect"). */
    private fun reconnectAsk(current:()->Boolean,done:(JSONObject?)->Unit) {
        val s=session
        if(s!=null)s.reconnectAttempt(done) else nativeReconnect(current,done)
    }
    /** The WebView plan's S3: one reconnect attempt natively - the entry's line
     * (connectCapturedPage, what the page's Net.connect does) and its sign-in (authenticateEntry), for a phone that gave the
     * terms' consent already - and the page only takes the open line and does the rest (nativeReconnected), the consent of
     * the current terms version included (review 2026-11-09: native's own one sent a version read at page load). A network failure is
     * the next step's; a refusal (an update, a suspended or deleted account, an entry that ended) and anything unexpected go
     * to the page's own attempt, which knows what to show. sm_native_reconnect "0" or no consent read keeps the page's. */
    private fun nativeReconnect(current:()->Boolean,done:(JSONObject?)->Unit) {
        val ticket=reconnectTicket
        val consent=PageFlags.get("sm_accepted_policy")
        val page={ linkMain.post { if(current())pageAsk("reconnect",null,current,120_000,done) else done(null) } }
        // Until it is checked on the owner's phones, only the QA build reconnects natively; the Play build keeps the page's.
        if(!BuildConfig.QA_BUILD || ticket==null || consent.isNullOrEmpty() || PageFlags.get("sm_native_reconnect")=="0") { page();return }
        val answer={ v:JSONObject -> linkMain.post { done(JSONObject().put("ok",true).put("v",v)) } }
        val net=runCatching { net() }.getOrNull() ?: run { page();return }
        try {
            connectCapturedPage(net,null) { result,still ->
                if(!still() || !current()) { answer(JSONObject().put("stale",true));return@connectCapturedPage }
                val failure=result.exceptionOrNull()
                if(failure!=null) {
                    android.util.Log.w("SKAM","reconnect: native line "+(if(isOfflineNetOutcome(failure))"offline" else "refused, the page decides"))
                    if(isOfflineNetOutcome(failure))answer(JSONObject().put("open",false).put("again",true).put("code","UNAVAILABLE")) else page()
                    return@connectCapturedPage
                }
                if(!submitOperation(Runnable {
                    try {
                        demand(current(),VaultError.LOCKED)
                        authenticateEntry(ticket)
                        // The server's sign-in reply, as the page's own login gets it (its name, @handle, frame and role).
                        val reply=result.getOrNull()
                        val info=JSONObject()
                        for(k in listOf("name","handle","frame","role","frameItems","frameTestPurchases"))if(reply!=null && reply.has(k))info.put(k,reply.opt(k))
                        android.util.Log.w("SKAM","reconnect: native sign-in done, the page takes the line")
                        // No answer (a page without this question, or one that never answers) → the page's own attempt, which finds
                        // the line back already; the wait is the page's own (its terms window may be open).
                        linkMain.post { if(!current())done(null) else pageAsk("nativeReconnected",info.toString(),current,120_000) { r -> if(r==null)page() else done(r) } }
                    } catch(error:Throwable) {
                        android.util.Log.w("SKAM","reconnect: native sign-in "+error.javaClass.simpleName+", the page decides");page()
                    }
                }))page()
            }
        } catch(_:Throwable) { page() }
    }
    private fun watchNetwork() {
        if(netWatch!=null)return
        val cm=activity.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb=object:android.net.ConnectivityManager.NetworkCallback() {
            // The callback's first call on registering (a network already up) is no return of the network (review 2026-10-22).
            // Only the first call, and only when a network was up at registering, is skipped (review 2026-10-22).
            override fun onAvailable(network:android.net.Network) { linkMain.post {
                if(netWatch!==this)return@post
                if(netUpAtWatch && android.os.SystemClock.elapsedRealtime()-netWatchedAt<=1000) { netUpAtWatch=false;return@post }
                scheduleReconnect(true) } }
        }
        netWatchedAt=android.os.SystemClock.elapsedRealtime();netUpAtWatch=reconnectOnline()
        if(runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess)netWatch=cb
    }
    private fun stopReconnect() {
        linkMain.removeCallbacks(reconnectRun)
        reconnect?.stop();reconnect=null;reconnectTicket=null;lostWhileBusy=false
        netWatch?.let { cb -> runCatching { activity.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } };netWatch=null
    }
    override fun handleOnResume() { super.handleOnResume();presenceAway(false);reopenSessionIfLocked();if(reconnect!=null)scheduleReconnect(true);deliverFramePurchases()
        activity.window?.decorView?.removeCallbacks(linkPauseOff);linkPaused=false;unwatchLinkNetwork();com.skammessenger.link.LinkService.stop(context);linkAuto()
        // A ringing call on screen again: its own screen has the buttons, the shade's line goes (and comes back if SKAM leaves).
        if(ringNotice!=null)SocketCallNotice.hide(context) }
    /** Review 2026-11-23: «в сети» only while the app is in front - the line stays open behind it. */
    private fun presenceAway(away:Boolean) {
        val ticket=chatListTicket ?: return
        Thread({ runCatching { net().requestNative(gateway.scope(ticket).account,JSONObject().put("t","presence_state_v1").put("away",away),5) } },
            "skam-presence-state").apply { isDaemon=true }.start()
    }
    override fun handleOnPause() { super.handleOnPause();presenceAway(true);if(ringNotice!=null)showCallNotice();linkPaused=true
        // A running link goes on in the background under its foreground service (a quiet line in
        // the shade). Otherwise it goes off only after 30 s away: a picker or a quick switch keeps it for the moment SKAM is back.
        // Only while the link is what carries the
        // messages - no internet now, or a contact whose way is «Только Bluetooth» / «Только Wi-Fi» (never through the server).
        // With the internet the server and its push bring everything, and the link goes off like the rest after 30 s away.
        if(com.skammessenger.link.LinkSession.running && com.skammessenger.link.NearbyLink.permitted(context) &&
            (com.skammessenger.link.LinkSession.strict() || !internetNow())) {
            com.skammessenger.link.LinkService.start(context);watchLinkNetwork();return }
        activity.window?.decorView?.let { it.removeCallbacks(linkPauseOff);it.postDelayed(linkPauseOff,30_000) } }
    private val linkPauseOff=Runnable { if(linkPaused && !destroyed.get())linkOff(false) }
    /** The phone's default network reaches the internet (validated), as Android sees it now. */
    private fun internetNow():Boolean = runCatching {
        val cm=activity.getSystemService(android.net.ConnectivityManager::class.java)
        val caps=cm?.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)
    /** While SKAM is away with the link's service on for want of the internet: the internet back (and no «Только …» contact)
     * ends the service and the link - the server and its push carry the messages again. */
    private var linkNetWatch:android.net.ConnectivityManager.NetworkCallback?=null
    private fun watchLinkNetwork() {
        if(linkNetWatch!=null || com.skammessenger.link.LinkSession.strict())return
        val cm=activity.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb=object:android.net.ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network:android.net.Network,caps:android.net.NetworkCapabilities) {
                if(!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED))return
                linkMain.post {
                    if(linkNetWatch!==this || !linkPaused || com.skammessenger.link.LinkSession.strict())return@post
                    android.util.Log.i("SKAMLINK","internet back: the link's service stops")
                    unwatchLinkNetwork();com.skammessenger.link.LinkService.stop(context);linkOff(false)
                }
            }
        }
        if(runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess)linkNetWatch=cb
    }
    private fun unwatchLinkNetwork() {
        val cb=linkNetWatch ?: return;linkNetWatch=null
        runCatching { activity.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }
    /** A frame paid in Google Play but not delivered yet (the app closed in between, a payment that waited)
     * goes to the server whenever SKAM comes back with an account's chats open - not only when the frames open (Google
     * refunds a purchase not consumed in 3 days). The Google Play build only. */
    private fun deliverFramePurchases() {
        if(!Store.play(activity))return
        val ticket=chatListTicket ?: return
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val current={ !destroyed.get() && chatListTicket==ticket && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        runCatching { com.skammessenger.chats.FrameShop.deliverPending(owner,{ payload,seconds -> demand(current(),VaultError.LOCKED);net().requestNative(me,payload,seconds) }) { items ->
            // With no page the items are kept here (the frame sheet reads them from the sign-in's facts).
            if(current()) { if(session!=null)keepFrameItems(me,org.json.JSONArray(items)) } } }
    }
    /** This account's settings kept in its vault (the page's localStorage keys as text), read at most every 3 s. */
    @Volatile private var settingsCache:Triple<String,Long,JSONObject?>?=null
    private fun accountSettings(ticket:String):JSONObject? {
        settingsCache?.let { (t,at,v) -> if(t==ticket && android.os.SystemClock.elapsedRealtime()-at<3_000)return v }
        val v=runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it) } }.getOrNull()
        settingsCache=Triple(ticket,android.os.SystemClock.elapsedRealtime(),v)
        return v
    }
    /** Ed25519 of the links' join keys (GroupLinkLane), with this app's sodium. */
    private object LinkSigner:com.skammessenger.chats.GroupLinkSigner {
        private val sodium by lazy { SodiumRuntime.instance }
        private fun pair(seed:ByteArray):Pair<ByteArray,ByteArray> { val pk=ByteArray(32);val sk=ByteArray(64)
            check(sodium.cryptoSignSeedKeypair(pk,sk,seed)) { "join key" };return pk to sk }
        override fun publicKey(seed:ByteArray):ByteArray { val (pk,sk)=pair(seed);sk.fill(0);return pk }
        override fun sign(seed:ByteArray,message:ByteArray):ByteArray { val (_,sk)=pair(seed)
            try { val sig=ByteArray(64);check(sodium.cryptoSignDetached(sig,message,message.size.toLong(),sk)) { "join signature" };return sig } finally { sk.fill(0) } }
        override fun verify(publicKey:ByteArray,message:ByteArray,signature:ByteArray)=
            runCatching { sodium.cryptoSignVerifyDetached(signature,message,message.size,publicKey) }.getOrDefault(false)
    }
    /** The WebView plan's step 12 (2026-11-09): the texts written without a connection whose chat was closed since go out
     * natively, after a reconnect and when the chat list mounts - as the open chat's own thread does (NativeChatScreen
     * sendRow): the same logical id and time on every try, so a text queued or sent already is never a second message (the
     * flow returns the kept fanout). A plain text goes in the page's own format 1 (prepareText), one with a reply quote in
     * format 2, so the page's pass beside it meets the same fanout (review 2026-11-09). A person this account cannot write to
     * (deleted, suspended, blocked by either side) keeps the row, as the page's queue does; after a failed row the rest of
     * that chat waits for the next pass, so the order holds. Direct texts only; the page's outbox pass still runs beside it
     * for now. Off Main and off the operations thread (privacy_check asks the server). */
    private val outboxPumping=AtomicBoolean(false)
    private fun pumpOutbox(ticket:String) {
        if(!outboxPumping.compareAndSet(false,true))return
        val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        Thread({
            try {
                if(!current() || !runCatching { net().online() }.getOrDefault(false))return@Thread
                val me=onOperations { gateway.scope(ticket).account }
                val rows=onOperations { gateway.outboxRows(ticket) }.mapNotNull { (id,json) ->
                    val row=runCatching { JSONObject(json) }.getOrNull() ?: return@mapNotNull null
                    val target=row.optJSONObject("target")
                    if(row.optString("kind")!="text")null
                    // A group's text that waited for the line (NativeChatScreen.holdGroupText) goes here too.
                    else if(target?.optString("type")=="group" && target.optLong("id",0L)>0L)Triple(id,"group:"+target.optLong("id"),row)
                    else if(target?.optString("type")!="dm" || !Regex("[A-Za-z0-9_-]{16,64}").matches(target.optString("id")))null
                    else Triple(id,target.optString("id"),row) }.sortedBy { it.third.optLong("ts") }
                var sent=0
                val held=HashSet<String>()
                for((id,peer,row) in rows) {
                    if(!current())break
                    if(peer in held)continue
                    if(peer.startsWith("group:")) {
                        if(!sendHeldGroupText(ticket,id,peer.removePrefix("group:").toLong(),row,current))held.add(peer) else sent++
                        continue
                    }
                    if(peerWriteBlock(checkPeer(ticket,me,peer))!=null || onOperations { blockedHere(ticket,peer) }) { held.add(peer);continue }
                    try {
                        val reply=row.optJSONObject("nativeReply")
                        val base=JSONObject().put("ticket",ticket).put("peer",peer).put("logicalId",row.optString("nativeId")).put("createdAt",row.optLong("ts"))
                        if(reply==null) {
                            val draft=NativeDmBridgeWire.draft(base.put("text",row.optString("text")))
                            onOperations { demand(current(),VaultError.LOCKED);gateway.prepare(ticket,draft);gateway.removeOutboxRow(ticket,id) }
                        } else {
                            val draft=NativeDmBridgeWire.messageDraft(base.put("revision",0).put("content",
                                JSONObject().put("type","text").put("text",row.optString("text")).put("reply",reply)))
                            onOperations { demand(current(),VaultError.LOCKED);gateway.prepareMessage(ticket,draft);gateway.removeOutboxRow(ticket,id) }
                        }
                        sent++
                    } catch(error:Throwable) { held.add(peer);android.util.Log.w("SKAM","outbox: a text stays queued ("+error.javaClass.simpleName+")") }
                }
                if(sent>0)android.util.Log.w("SKAM","outbox: $sent queued text(s) sent natively")
            } catch(error:Throwable) { android.util.Log.w("SKAM","outbox: pass failed ("+error.javaClass.simpleName+")") }
            finally { outboxPumping.set(false) }
        },"skam-outbox").apply { isDaemon=true }.start()
    }
    /** Operations thread, the gateway (phones 2026-11-27): no line, a contact met (LinkCourier.relayNow) - the direct texts
     * queued while no one was near are prepared now from the devices kept here, under their own id and time (pumpOutbox's
     * way, never a second message); preparing offers each to the contact met at once. A person blocked here keeps the row,
     * and after a failed row the rest of that chat waits, so the order holds. Returns how many were prepared. */
    private fun relayOutbox(ticket:String):Int {
        if(!com.skammessenger.link.LinkCourier.relayNow())return 0
        val rows=gateway.outboxRows(ticket).mapNotNull { (id,json) ->
            val row=runCatching { JSONObject(json) }.getOrNull() ?: return@mapNotNull null
            val target=row.optJSONObject("target")
            if(row.optString("kind")!="text" || target?.optString("type")!="dm" || !Regex("[A-Za-z0-9_-]{16,64}").matches(target.optString("id")))null
            else Triple(id,target.optString("id"),row) }.sortedBy { it.third.optLong("ts") }.take(64)
        var sent=0
        val held=HashSet<String>()
        for((id,peer,row) in rows) {
            if(peer in held)continue
            if(blockedHere(ticket,peer)) { held.add(peer);continue }
            try {
                val reply=row.optJSONObject("nativeReply")
                val base=JSONObject().put("ticket",ticket).put("peer",peer).put("logicalId",row.optString("nativeId")).put("createdAt",row.optLong("ts"))
                if(reply==null)gateway.prepare(ticket,NativeDmBridgeWire.draft(base.put("text",row.optString("text"))))
                else gateway.prepareMessage(ticket,NativeDmBridgeWire.messageDraft(base.put("revision",0).put("content",
                    JSONObject().put("type","text").put("text",row.optString("text")).put("reply",reply))))
                gateway.removeOutboxRow(ticket,id);sent++
            } catch(error:Throwable) { held.add(peer);android.util.Log.i("SKAMLINK","queued text not prepared: "+error.javaClass.simpleName) }
        }
        return sent
    }
    /** One group text from the outbox (pumpOutbox): sent under its own id and time, removed once the group took it or refused it
     * for good; false while it still waits (no line, the members' phones not checked yet). */
    private fun sendHeldGroupText(ticket:String,id:String,group:Long,row:JSONObject,current:()->Boolean):Boolean {
        val content=JSONObject().put("type","text").put("text",row.optString("text"))
        row.optJSONObject("nativeReply")?.let { content.put("reply",it) }
        row.optJSONArray("nativeMentions")?.let { content.put("mentions",it) }
        return try {
            val draft=NativeDmBridgeWire.groupMessageDraft(JSONObject().put("ticket",ticket).put("group",group).put("logicalId",row.optString("nativeId"))
                .put("revision",0).put("createdAt",row.optLong("ts")).put("content",content))
            val sent=onOperations { demand(current(),VaultError.LOCKED);NativeDmBridgeWire.groupSent(ticket,row.optString("nativeId"),gateway.sendGroup(ticket,draft)) }
            if(sent.optString("status")=="refused")android.util.Log.w("SKAM","outbox: a group refused a queued text ("+sent.optString("refusal")+")")
            onOperations { gateway.removeOutboxRow(ticket,id) };true
        } catch(_:com.skammessenger.ratchet.DmV2TransportFailure) { false } catch(_:com.skammessenger.ratchet.GroupV2ReadRefused) { false }
          catch(error:Throwable) { android.util.Log.w("SKAM","outbox: a group text stays queued ("+error.javaClass.simpleName+")");false }
    }
    /** The WebView plan's step 13 (2026-11-09): contact choices already kept but whose protocol step is still pending are
     * retried natively, one every 15 s while the chat list is up - what native-contact-recovery.js does through the page. It
     * never makes or changes a choice: the vault's journal is the authority, the queue here only a schedule. The page's pass
     * still runs beside it until a pending choice is seen retried here on a phone (both resend the same journaled request). */
    private var permissionTicket:String?=null
    private var permissionCursor:String?=null
    private val permissionWaiting=ArrayDeque<Pair<String,String>>()
    private val permissionRunning=AtomicBoolean(false)
    private val permissionTick:Runnable=object:Runnable { override fun run() {
        val ticket=chatListTicket?.takeIf { chatList!=null && !destroyed.get() } ?: return
        linkMain.postDelayed(this,15_000)
        if(!permissionRunning.compareAndSet(false,true))return
        val current={ !destroyed.get() && chatListTicket==ticket && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        if(!submitOperation(Runnable {
            try {
                if(!current())return@Runnable
                if(permissionTicket!=ticket) { permissionTicket=ticket;permissionCursor=null;permissionWaiting.clear() }
                if(permissionWaiting.isEmpty()) {
                    val page=gateway.contactPermissions(ticket,permissionCursor,50)
                    permissionCursor=page.nextRecordId
                    for(view in page.entries)view.work?.takeIf { it.stage=="PENDING" }?.let { permissionWaiting.add(it.choice.peer to it.choice.requestId) }
                }
                val (peer,requestId)=permissionWaiting.removeFirstOrNull() ?: return@Runnable
                try { gateway.retryContactPermission(ticket,peer,requestId);android.util.Log.w("SKAM","contacts: a pending choice retried natively") }
                catch(error:Throwable) { android.util.Log.w("SKAM","contacts: a pending choice waits ("+error.javaClass.simpleName+")") }
            } catch(_:Throwable) { } finally { permissionRunning.set(false) }
        }))permissionRunning.set(false)
    } }
    /** Off the operations thread: [body] on it (the vault's one lane), waited for. */
    private fun <T> onOperations(body:()->T):T { val task=java.util.concurrent.FutureTask(body);demand(submitOperation(task),VaultError.UNAVAILABLE)
        return try { task.get(30,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
    /** Invite links of the open account (chats/GroupLinkLane); its secrets in the account's settings
     * under "nk_group_links". Off Main and off the operations thread. */
    private fun groupLinkLane(ticket:String,me:String,current:()->Boolean)=com.skammessenger.chats.GroupLinkLane(gateway.scope(ticket).server,me,LinkSigner,
        { r -> net().requestNative(me,r) },
        { onOperations { runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).optJSONObject("nk_group_links") } }.getOrNull() ?: JSONObject() } },
        { links -> onOperations { val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
            if(links.length()==0)all.remove("nk_group_links") else all.put("nk_group_links",links)
            gateway.putUiSettings(ticket,all.toString());settingsCache=null } },
        { g,a -> onOperations { demand(current(),VaultError.LOCKED);gateway.inviteToGroup(ticket,g,a) } },
        approvedBy={ g,r -> approvalAdmin(ticket,g,r) },
        signApproval={ g,a,rid,issued -> onOperations { demand(current(),VaultError.LOCKED);gateway.signJoinApproval(ticket,g,a,rid,issued) } })
    /** Phase 2, the owner's phone: the administrator of request [r]'s approval when every check holds - the statement's exact
     * canonical text for this server, group, account and request, under a week old; the administrator in THIS phone's pinned
     * roster (not the server's word); its device certificate and list signed by the administrator's account key, the device
     * active in that list; the approval signed by that device. Else null. Off the operations thread. */
    private fun approvalAdmin(ticket:String,g:Long,r:JSONObject):String? {
        val a=r.optJSONObject("approval") ?: return null
        val text=a.optString("statement");val f=com.skammessenger.chats.GroupLinkFormat.parseApproval(text) ?: return null
        val server=gateway.scope(ticket).server
        if(f.server!=server || f.group!=g || f.account!=r.optString("account") || f.requestId!=r.optString("requestId"))return null
        val issued=runCatching { java.time.Instant.parse(f.issued).toEpochMilli() }.getOrNull() ?: return null
        val now=System.currentTimeMillis();if(issued<now-com.skammessenger.chats.GroupLinkLane.REQUEST_MS || issued>now+300_000)return null
        val head=onOperations { gateway.groupView(ticket,g)?.head } ?: return null
        if(head.closed || f.admin !in head.admins || f.admin !in head.members)return null
        return try {
            val certBytes=a.optString("cert").toByteArray(Charsets.UTF_8);val listBytes=a.optString("list").toByteArray(Charsets.UTF_8)
            val D=com.skammessenger.ratchet.DeviceIdentity;val W=com.skammessenger.ratchet.DmV2Wire
            if(!D.verify(W.DEVICE_DOMAIN,certBytes,a.optString("certSig"),f.admin) || !D.verify(W.DEVICE_LIST_DOMAIN,listBytes,a.optString("listSig"),f.admin))return null
            val cert=D.parseCertificate(certBytes);val list=D.parseDeviceList(listBytes)
            if(cert.server!=server || cert.account!=f.admin || list.server!=server || list.account!=f.admin || cert.device!=f.device || cert.epoch!=f.epoch)return null
            D.authorizeDevice(cert,list)
            // Review 2026-10-21: the certificate valid now, the device not burned here and the list not older than this
            // phone's pinned one (an old list from the server cannot revive a revoked administrator device).
            if(cert.issued.toEpochMilli()>now+300_000 || cert.expires.toEpochMilli()<now-300_000)return null
            if(!onOperations { gateway.deviceEvidenceCurrent(ticket,f.admin,cert.device,cert.epoch,list.revision) })return null
            if(!D.verify(com.skammessenger.chats.GroupLinkFormat.APPROVAL_DOMAIN,text.toByteArray(Charsets.UTF_8),a.optString("sig"),cert.signingKey))return null
            f.admin
        } catch(_:Throwable) { null }
    }
    private val linkPassRunning=java.util.concurrent.atomic.AtomicBoolean(false)
    /** The owner's links «без одобрения» answered (a request came, the list opened, every few minutes): one pass at a time. */
    private fun linkPass(ticket:String,me:String,current:()->Boolean) {
        if(!linkPassRunning.compareAndSet(false,true))return
        Thread({ try { if(current())runCatching { groupLinkLane(ticket,me,current).autoPass() } } finally { linkPassRunning.set(false) } },"skam-group-links").apply { isDaemon=true }.start()
    }
    private val linkMain=android.os.Handler(Looper.getMainLooper())
    private var linkTimer:Runnable?=null
    /** The open account's invite links answer by themselves: at once, when a request comes, and every 4 minutes (a hint
     * missed while offline); a declined request of this account is said. Ends with the account (lock, another account). */
    /** The accounts asked about their closed-app notifications on this opening (once each). */
    private val pushAsked=java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String,Boolean>())
    private var pushDialog:android.app.AlertDialog?=null
    /**
     * Once per account on this phone - show its
     * calls and messages when SKAM is closed? Asked when the chat list is on screen with nothing over it (tried again for a
     * minute); «Включить» takes them for this account, «Не сейчас» or a tap away answers no (the default stays off, Settings →
     * «Уведомления» turns them on). Never asked again once answered.
     */
    /** Notifications of a closed SKAM are simply on - no setting and no question. Once per opening of
     * an account the choice is turned on if it is not (a hidden account's stays as it is: its notifications would show it
     * exists); Android's own notification permission is asked once when it is missing. Turning notifications off is
     * Android's switch (Settings → «Уведомления» opens it). */
    private fun askPushChoice(ticket:String,current:()->Boolean) {
        if(!pushAsked.add(ticket))return
        Thread({
            // One step on the operations thread (review 2026-10-26): hiding the account cannot land between the check and the set.
            val visible=runCatching { onOperations { demand(current(),VaultError.LOCKED)
                if(gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.hidden() })false
                else { if(!gateway.pushChoice(ticket).on)gateway.setPushChoice(ticket,true);true } } }.getOrDefault(false)
            if(!visible) { pushAsked.remove(ticket);return@Thread }
            linkMain.postDelayed({ if(current())askNotificationsOnce() },1500)
        },"skam-push-on").apply { isDaemon=true }.start()
    }
    /** A group invitation that came is accepted by itself at once (the intake's
     * NativeChange.invited), not when the list next folds that chat's line - the list stays the way for one that came while
     * no account was open here. */
    private var stopInvites:()->Unit={}
    private fun acceptInvitesOf(ticket:String,me:String,current:()->Boolean,peers:List<String>) {
        if(BuildConfig.QA_BUILD)runCatching { android.util.Log.w("SKAM","invites: came in "+peers.size+" chats") }
        val pages=gateway.tails(ticket,peers,50)
        try {
            val a=NativeDmBridgeWire.tails(ticket,gateway.scope(ticket),peers,pages).optJSONArray("chats")
            for(i in 0 until (a?.length() ?: 0)) { if(!current())return
                a!!.optJSONObject(i)?.let { o -> o.optJSONArray("messages")?.let { runCatching { acceptInvites(ticket,me,current,o.optString("peer"),it) } } } }
        } finally { pages.forEach { p -> p.messages.forEach { it.wipe() } } }
    }
    private fun armGroupLinks(ticket:String,me:String,current:()->Boolean) {
        askPushChoice(ticket,current)
        stopInvites();stopInvites=com.skammessenger.history.NativeChange.listenInvites { chats ->
            val peers=chats.filter { it.startsWith("dm:") }.map { it.removePrefix("dm:") }
            if(peers.isNotEmpty() && current())submitOperation(Runnable { if(current())runCatching { acceptInvitesOf(ticket,me,current,peers) } }) }
        linkContext=Triple(ticket,me,current);offerPendingLink()
        linkTimer?.let { linkMain.removeCallbacks(it) }
        val timer=object:Runnable { var first=true
            override fun run() { if(!current() || linkTimer!==this)return;linkPass(ticket,me,current);readIncoming(ticket,me,current)
            // The notification names asked every
            // chat's contact one by one on the shared lane right at the start, ahead of the list's first pass - now 8 s later.
            val names=Runnable { submitOperation(Runnable { if(current())runCatching { pushNamesPass(ticket,current) } }) }
            if(first) { first=false;linkMain.postDelayed({ if(current() && linkTimer===this)names.run() },8_000) } else names.run()
            linkMain.postDelayed(this,240_000) } }
        linkTimer=timer;linkMain.post(timer)
        runCatching { net().groupLinkTap={ msg ->
            if(msg.optString("t")=="privacy_changed") { com.skammessenger.chats.IncomingPolicy.parse(msg)?.let { applyIncoming(ticket,current,it) } }
            else if(msg.optString("t")=="group_permissions_changed_v2")linkMain.post { chatScreen?.recheckWrite() }
            else if(msg.optString("t")=="group_join_requests_v2")linkPass(ticket,me,current)
            else if(msg.optBoolean("approved",true)==false)linkMain.post { if(current())com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.join_declined),long=true) }
        } }
    }
    private fun disarmGroupLinks() { stopInvites();stopInvites={};linkTimer?.let { linkMain.removeCallbacks(it) };linkTimer=null;runCatching { net().groupLinkTap=null };linkContext=null;invitesTried.clear();incoming=null;incomingMiss=null;incomingReadAt.clear()
        com.skammessenger.chats.ChatMedia.forget()
        runCatching { joinDialog?.dismiss() };joinDialog=null }
    /** The invitation rows the native screens of the open account leave out (GroupJoin). */
    private fun armInviteRule(ticket:String,me:String) {
        com.skammessenger.chats.InviteVisibility.rule={ sender,ts,group ->
            // Settings that cannot be read hide nothing (review 2026-10-21: the card is then the only way in).
            val raw=runCatching { gateway.uiSettingsText(ticket) }
            val settings=if(raw.isFailure) null else raw.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
            val mode=if(raw.isFailure)com.skammessenger.chats.GroupJoin.Mode("invite",0) else com.skammessenger.chats.GroupJoin.mode(settings)
            // A group asked for by a link keeps its card here until native accepts invitations itself (review 2026-10-21: the
            // page's acceptance may fail, and a hidden card could not be accepted by hand).
            com.skammessenger.chats.GroupJoin.hidden(mode,me,sender,ts,{ p -> runCatching { gateway.contact(ticket,p,false)?.added==true }.getOrDefault(false) })
        }
    }
    private fun group(d:JSONObject)=(d.opt("group") as? Number)?.toLong()?.takeIf { it>0 } ?: throw VaultException(VaultError.INVALID)
    private fun audienceOf(d:JSONObject):Set<String> { val a=d.optJSONArray("audience") ?: throw VaultException(VaultError.INVALID)
        return (0 until minOf(a.length(),64)).mapNotNull { (a.opt(it) as? String)?.takeIf { p -> CALL_PEER.matches(p) } }.toSet() }
    // ---------- the space's voice channel natively (with the same switch; calls/NativeVoiceChannel) ----------
    private var nativeVoice:com.skammessenger.calls.NativeVoiceChannel?=null
    private val voiceAudience=HashMap<Long,Set<String>>()
    private fun voiceChannel(ticket:String,me:String):com.skammessenger.calls.NativeVoiceChannel {
        callController(ticket,me) // The same account binding (and the page's relay) as the call.
        nativeVoice?.let { return it }
        val rtc=runCatching { module(CallRtcPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE)
        val calls=nativeCalls ?: throw VaultException(VaultError.UNAVAILABLE)
        val host=object:com.skammessenger.calls.VoiceHost {
            override val me=me
            override fun current()=nativeCalls===calls && nativeCallsMe==me && (runCatching { gateway.replyCurrent(nativeCallsTicket ?: "") }.getOrDefault(false) ||
                runCatching { gateway.currentTicketOf(me) }.getOrNull()?.also { nativeCallsTicket=it }!=null)
            override fun send(peer:String,signal:JSONObject,done:(Result<Boolean>)->Unit) {
                // Never sealed by another account (a lock, an account change): dropped.
                if(!current())return done(Result.failure(VaultException(VaultError.LOCKED)))
                callRelay(peer,signal,false,done)
            }
            override fun audience(group:Long,done:(Set<String>?)->Unit) { refreshVoiceAudience(group);done(voiceAudience[group]) }
            override fun iceServers(done:(org.json.JSONArray)->Unit)=callIce(me,done)
            override fun requestMic(done:(Boolean)->Unit) { if(!requestChatMic(done))done(false) }
            override fun state(channel:JSONObject?) {
                voiceShown=channel;voiceSheet?.update(channel)
            }
            override fun toast(text:String,error:Boolean)=com.skammessenger.chats.AppNotice.show(activity,text)
            override fun text(key:com.skammessenger.calls.VoiceHost.Text)=getString(when(key) {
                com.skammessenger.calls.VoiceHost.Text.NO_MIC -> R.string.ncall_no_mic
                com.skammessenger.calls.VoiceHost.Text.CALL_FIRST -> R.string.nvoice_call_first
                com.skammessenger.calls.VoiceHost.Text.CHANNEL_NAME -> R.string.nvoice_channel_name
            })
        }
        return com.skammessenger.calls.NativeVoiceChannel(host,com.skammessenger.calls.NativeVoiceEngine(rtc)).also { nativeVoice=it }
    }
    /** Who a space's voice channel [group] is open to: the page asks the space document again (voiceRefresh); with no page it
     * is read here, and the channel hears of a change as from the page (voiceAudience). */
    private fun refreshVoiceAudience(group:Long) {
        if(session==null)return
        val t=nativeCallsTicket ?: return
        submitOperation(Runnable { val a=runCatching { spaceVoiceAudience(t,group)?.second }.getOrNull() ?: return@Runnable
            linkMain.post { voiceAudience[group]=a;nativeVoice?.setAudience(group,a) } })
    }
    /** Operations thread: the voice channel [group]'s name and who it is open to - the space's owner and the members whose
     * role it lets in (every member when it names no role), as spaces.js voiceAudienceOf; null when no space has it. */
    private fun spaceVoiceAudience(ticket:String,group:Long):Pair<String,Set<String>>? {
        val m=gateway.spaceDocuments(ticket).mapNotNull { runCatching { com.skammessenger.spaces.SpaceManifestWire.decode(it.first) }.getOrNull() }
            .firstOrNull { d -> d.channels.any { it.group==group && it.kind==com.skammessenger.spaces.SpaceManifest.Kind.VOICE } } ?: return null
        val c=m.channels.first { it.group==group }
        val who=listOf(m.owner)+m.members.keys.filter { c.roles.isEmpty() || m.members[it] in c.roles }
        return c.name.ifEmpty { getString(R.string.voice_title) } to who.filter { CALL_PEER.matches(it) }.distinct().take(64).toSet()
    }
    // The voice channel's sheet natively and the channel's last state it draws.
    private var voiceSheet:com.skammessenger.chats.NativeVoiceSheet?=null
    private var voiceShown:JSONObject?=null
    private fun showVoiceSheet(ticket:String,me:String) {
        voiceSheet?.close();voiceSheet=null
        val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        val source=object:com.skammessenger.chats.VoiceSheetSource {
            override val me=me
            override val ownName=runCatching { ownFacts(me)?.first }.getOrNull().orEmpty()
            override fun name(account:String)=onOperations { knownContact(ticket,account)?.let { c -> c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" } } }
                .orEmpty().ifEmpty { account.take(9)+"…" }
            override fun run(task:Runnable) { Thread(task,"skam-voice-sheet").apply { isDaemon=true }.start() }
            override fun mute(muted:Boolean) { if(current())nativeVoice?.setMuted(muted) }
            override fun leave() { if(current())nativeVoice?.leaveChannel() }
            override fun sound() {
                val routes=com.skammessenger.calls.AudioRoutes.routes(activity);if(routes.isEmpty())return
                com.skammessenger.chats.RouteChooser.show(activity,com.skammessenger.wallet.WalletUi(activity),routes,com.skammessenger.calls.AudioRoutes.current(activity)) { kind ->
                    val rtc=runCatching { module(CallRtcPlugin::class.java) }.getOrNull() ?: return@show
                    // Through the channel's engine: it remembers whether the speaker is wanted when a headset goes.
                    rtc.setAudioRoute(com.skammessenger.calls.LocalCall("setAudioRoute",com.skammessenger.host.JSObject().put("route",kind.name.lowercase(java.util.Locale.ROOT))) { _ ->
                        linkMain.post { voiceSheet?.update(voiceShown) } })
                }
            }
        }
        var made:com.skammessenger.chats.NativeVoiceSheet?=null
        made=com.skammessenger.chats.NativeVoiceSheet(activity,source) { if(voiceSheet===made)voiceSheet=null }
        voiceSheet=made;made.show(voiceShown)
    }
    private var nativeCallsMe:String?=null
    private var noAnswerSheet:android.app.Dialog?=null
    private fun callController(ticket:String,me:String):com.skammessenger.calls.NativeCallController {
        // A reload of the page (a new ticket of the same account) keeps the call: its host follows the newest ticket.
        nativeCalls?.let { if(nativeCallsMe==me) { if(nativeCallsTicket!=ticket) { nativeCallsTicket=ticket;it.republish() };return it };closeNativeCalls() }
        // A call answered after the page signed in again: the host moves to that account's newest ticket.
        val current={ !destroyed.get() && nativeCallsMe==me && (runCatching { gateway.replyCurrent(nativeCallsTicket ?: "") }.getOrDefault(false) ||
            runCatching { gateway.currentTicketOf(me) }.getOrNull()?.also { nativeCallsTicket=it }!=null) }
        val rtc=runCatching { module(CallRtcPlugin::class.java) }.getOrNull() ?: throw VaultException(VaultError.UNAVAILABLE)
        val host=object:com.skammessenger.calls.CallHost {
            override val me=me
            override fun current()=current()
            override fun send(peer:String,signal:JSONObject,wake:Boolean,done:(Result<Boolean>)->Unit) {
                if(!current())return done(Result.failure(VaultException(VaultError.LOCKED)))
                callRelay(peer,signal,wake,done)
            }
            // The call's context natively, as the page's calls.js context made it.
            override fun context(peer:String,done:(JSONObject?)->Unit) {
                val ticket=nativeCallsTicket
                if(ticket==null || !current())return done(null)
                val asked=submitOperation(Runnable {
                    val ctx=runCatching { callContextOf(ticket,me,peer) }.getOrNull()
                    activity.runOnUiThread {
                        if(ctx!=null) { callSound=ctx.optBoolean("sound",true);if(nativeVoice?.busy()==true)ctx.put("voice",true) }
                        done(ctx?.takeIf { current() })
                    }
                })
                if(!asked)done(null)
            }
            override fun iceServers(done:(org.json.JSONArray)->Unit)=callIce(me,done)
            override fun requestMic(done:(Boolean)->Unit) { if(!requestChatMic(done))done(false) }
            override fun online()=runCatching { net().online() }.getOrDefault(true) ||
                nativeCalls?.call?.peer?.let { com.skammessenger.link.LinkCourier.medium(it)=="wifi" }==true
            // The ring natively (notifications.js notifyCallIncoming / stopCallRing): «Звук на звонок» on, not «Не беспокоить», the
            // chat not muted; a stop always wins over a start still being checked. Out of sight the call also gets its line in
            // the shade (calls/SocketCallNotice), with «Звук на звонок» off too - after a moment, when the server's push has
            // not shown the call meanwhile (it pushes every call; its line is CallMessagingService's).
            override fun ring(peer:String,name:String,on:Boolean) {
                val seq=++ringSeq
                if(!on) { IncomingRingtone.stop();ringNotice=null;SocketCallNotice.hide(context);return }
                val ticket=nativeCallsTicket ?: return
                submitOperation(Runnable {
                    val shown=runCatching { callAnnounced(ticket,peer) }.getOrDefault(false)
                    val ok=shown && runCatching { ringAllowed(ticket,peer) }.getOrDefault(false)
                    activity.runOnUiThread { if(seq==ringSeq && current()) {
                        if(ok)IncomingRingtone.start(context)
                        if(shown) { ringNotice=name;ringStartedAt=android.os.SystemClock.elapsedRealtime()
                            if(!MainActivity.isInForeground())linkMain.postDelayed({ if(seq==ringSeq && !MainActivity.isInForeground())showCallNotice() },PUSH_WAIT_MS) } } }
                })
            }
            // The connection signals natively, when the page's «Звук на звонок» is on (asked with the call's context).
            override fun tone(kind:String) { if(kind=="reconnect-stop" || callSound)callTones.play(kind) }
            override fun lockBypass(on:Boolean)=Unit
            override fun record(peer:String,callId:String,outcome:String,durationMs:Long?) {
                val ticket=nativeCallsTicket ?: return
                submitOperation(Runnable { runCatching { recordCall(ticket,me,peer,callId,outcome,durationMs) }
                    .onFailure { android.util.Log.w("SKAM","call record not kept: ${it.javaClass.simpleName}") } })
            }
            override fun trace(peer:String,callId:String,outcome:String,durationMs:Long?) {
                val ticket=nativeCallsTicket ?: return
                submitOperation(Runnable { runCatching { traceCall(ticket,me,peer,callId,outcome,durationMs) }
                    .onFailure { android.util.Log.w("SKAM","call trace not kept: ${it.javaClass.simpleName}") } })
            }
            override fun callerNamed(ref:String?,name:String) {
                if(ringNotice!=null)ringNotice=name
                if(ref!=null)runCatching { IncomingCallUi.named(context,ref,name) }
            }
            // «X не отвечает» natively (chats/NativeChoiceSheet; the page's showNoAnswer stays for the page's own calls): call
            // back as the contact card does, or write in the native chat. Not over a new call.
            override fun noAnswer(peer:String,name:String) {
                if(!current() || activity.isFinishing || nativeCalls?.call!=null)return
                noAnswerSheet?.dismiss()
                noAnswerSheet=com.skammessenger.chats.NativeChoiceSheet.show(activity,activity.getString(R.string.call_no_answer_title,name),
                    activity.getString(R.string.call_no_answer_text),listOf(
                        activity.getString(R.string.call_no_answer_recall) to { val t=nativeCallsTicket;if(t!=null && current() && nativeCalls?.call==null)callPeer(t,me,peer) },
                        activity.getString(R.string.call_no_answer_write) to {
                            val t=nativeCallsTicket;if(t!=null && current()) { mountNativeChat(t,me,current,peer=peer);session?.showTab("chats") } }),
                    activity.getString(R.string.call_no_answer_close))
            }
            // The person's chat comes up in the list and their card is asked for (calls.js touch: touchRecentDm, lookupUsers).
            // A caller who is not a contact gets the server's name on the call, after askName's look (the
            // same lane, in order).
            override fun touch(peer:String) { val ticket=nativeCallsTicket ?: return
                submitOperation(Runnable { if(current()) {
                    askName(ticket,current,peer)
                    submitOperation(Runnable { if(current()) {
                        val label=runCatching { peerLabel(ticket,peer) }.getOrNull()
                        if(!label.isNullOrBlank())activity.runOnUiThread { if(current())nativeCalls?.named(peer,label) }
                    } })
                } });NativeChange.bump() }
            override fun state(call:JSONObject?)=Unit
            override fun toast(text:String,error:Boolean)=com.skammessenger.chats.AppNotice.show(activity,text)
            override fun log(kind:String,text:String) { android.util.Log.i("SKAM-Call","$kind: $text") }
            override fun text(key:com.skammessenger.calls.CallHost.Text)=getString(when(key) {
                com.skammessenger.calls.CallHost.Text.CALLING -> R.string.ncall_calling
                com.skammessenger.calls.CallHost.Text.INCOMING -> R.string.ncall_incoming
                com.skammessenger.calls.CallHost.Text.LOST -> R.string.ncall_lost
                com.skammessenger.calls.CallHost.Text.ENDED -> R.string.ncall_ended
                com.skammessenger.calls.CallHost.Text.REJECTED -> R.string.ncall_rejected
                com.skammessenger.calls.CallHost.Text.BUSY -> R.string.ncall_busy
                com.skammessenger.calls.CallHost.Text.NO_MIC -> R.string.ncall_no_mic
                com.skammessenger.calls.CallHost.Text.FAILED -> R.string.ncall_failed
                com.skammessenger.calls.CallHost.Text.ACTIVE_ALREADY -> R.string.ncall_active_already
                com.skammessenger.calls.CallHost.Text.VOICE_FIRST -> R.string.ncall_voice_first
                com.skammessenger.calls.CallHost.Text.UNAVAILABLE -> R.string.ncall_unavailable
                com.skammessenger.calls.CallHost.Text.UNKNOWN -> R.string.ncall_unknown
                com.skammessenger.calls.CallHost.Text.ACCEPT -> R.string.ncall_accept
                com.skammessenger.calls.CallHost.Text.REJECT -> R.string.ncall_reject
                com.skammessenger.calls.CallHost.Text.HANGUP -> R.string.ncall_hangup
                com.skammessenger.calls.CallHost.Text.CANCEL -> R.string.ncall_cancel
                com.skammessenger.calls.CallHost.Text.SPEAKER -> R.string.ncall_speaker
                com.skammessenger.calls.CallHost.Text.MIC -> R.string.ncall_mic
                com.skammessenger.calls.CallHost.Text.ANSWERING -> R.string.ncall_answering
            })
        }
        val made=com.skammessenger.calls.NativeCallController(host,com.skammessenger.calls.NativeCallEngine(rtc))
        made.changed={ syncNativeCallScreen(made) }
        nativeCalls=made;nativeCallsTicket=ticket;nativeCallsMe=me
        return made
    }
    /** Main thread: the native call's screen follows its call (shown while there is one). */
    private fun syncNativeCallScreen(controller:com.skammessenger.calls.NativeCallController) {
        if(nativeCalls!==controller)return
        if(signalsOffWhenIdle && controller.call==null && nativeVoice?.busy()!=true) { signalsOffWhenIdle=false;nativeSignals=false;runCatching { net().callSignalTap=null } }
        // The call over: its screen says so a moment and goes by itself; a new call meanwhile gets its own.
        if(controller.call==null) { nativeCallScreen?.let { s -> nativeCallScreen=null;s.finish() };return }
        if(nativeCallScreen!=null)return
        val source=object:com.skammessenger.chats.CallScreenSource {
            override val me=controller.let { nativeCallsTicket?.let { t -> runCatching { gateway.scope(t).account }.getOrNull() } ?: "" }
            override fun alive()=nativeCalls===controller && controller.call!=null
            override fun mirror(done:(JSONObject?)->Unit)=done(controller.screen())
            override fun tap(kind:String)=controller.tap(kind)
            override fun collapse()=controller.setMinimized(true)
            override fun expand()=controller.setMinimized(false)
            override fun photo(peer:String)=nativeCallsTicket?.let { gateway.profilePhotoBytes(it,peer) }
            override fun run(task:Runnable) { submitOperation(task) }
            override fun pageRoom(dp:Int)=Unit
        }
        var made:com.skammessenger.chats.NativeCallScreen?=null
        com.skammessenger.history.NativeCreatingCover.dropWhole() // Review 2026-10-27: a call is never under a creation's or a wallet's picture.
        made=com.skammessenger.chats.NativeCallScreen.show(activity,source,backCollapses=true) { if(nativeCallScreen===made)nativeCallScreen=null }
        nativeCallScreen=made;made.setShown(true)
        if(reconnect!=null)scheduleReconnect(true)
    }
    /** The call signals sealed, sent and opened natively (CryptoPlugin's in-process
     * seal/open, the native line), not through the page - on with the native calls switch (the page's «hello»). */
    @Volatile private var nativeSignals=false
    private val signalsWaiting=java.util.concurrent.atomic.AtomicInteger()
    /** The accounts this one blocked (the server's safety_state / safety_changed), null until known: their call signals are
     * dropped before they are opened and nothing is sent to them (the page's canCommunicate, natively). */
    @Volatile private var nativeBlocked:Set<String>?=null
    private fun blockedOf(o:JSONObject?):Set<String>? = o?.optJSONArray("blocked")?.let { a -> (0 until minOf(a.length(),10_000)).mapNotNull { (a.opt(it) as? String)?.takeIf { p -> CALL_PEER.matches(p) } }.toSet() }
    private fun learnBlocks(me:String) {
        runCatching { net().safetyTap={ msg -> if(nativeCallsMe==me)blockedOf(msg)?.let { set -> nativeBlocked=set;zeroBlockedPermits(me,set);keepBlocked(me,set)
            // A call running with an account blocked now ends here (review 2026-10-21: safety.js toggleBlock ended the page's);
            // nothing is signalled to it - the server already closes both sides' direct channels.
            linkMain.post { if(nativeCallsMe!=me)return@post;nativeCalls?.let { c -> if(c.call?.peer in set)c.end(false,"blocked") } } } } }
        runCatching { sendLane.execute { runCatching { net().requestNative(me,JSONObject().put("t","safety_state")) }.getOrNull()
            ?.let { r -> blockedOf(r)?.let { if(nativeCallsMe==me) { nativeBlocked=it;zeroBlockedPermits(me,it);keepBlocked(me,it) } } } } }
    }
    /** The accounts this one blocked - here, on the page or on
     * another device of the account - take nothing over the direct link either: their kept answers become «nothing» (asked
     * again by the link's refresh once unblocked). */
    /** The block list kept in the vault settings ("nk_blocked", like "nk_privacy"), so the direct
     * link refuses blocked accounts offline too; the identified phones are told again what this account takes. */
    private fun keepBlocked(me:String,blocked:Set<String>) {
        val t=linkHostFor ?: return
        submitOperation { runCatching {
            if(gateway.scope(t).account!=me)return@runCatching
            val all=gateway.uiSettingsText(t)?.let { JSONObject(it) } ?: JSONObject()
            val list=org.json.JSONArray().also { a -> blocked.sorted().take(10_000).forEach { a.put(it) } }
            if(all.optJSONArray("nk_blocked")?.toString()!=list.toString()) { all.put("nk_blocked",list);gateway.putUiSettings(t,all.toString());settingsCache=null }
        } }
        com.skammessenger.link.LinkSession.republishPermits()
    }
    /** Operations thread: whether this account blocked [peer] - the list read this run, else the kept one (unknown: no). */
    /** Main: a contact's facts from the vault - muted by this phone's
     * mark (for good or until later than now), blocked by this account's own list; [done] on Main. */
    private fun peerFacts(ticket:String,peer:String,done:(Boolean,Boolean)->Unit) {
        val queued=submitOperation(Runnable {
            val now=System.currentTimeMillis()
            val until=runCatching { gateway.chatMarks(ticket,listOf(peer),listOf(NativeHistoryStore.ChatMark.MUTED))[NativeHistoryStore.ChatMark.MUTED]?.get(peer) ?: 0L }.getOrDefault(0L)
            val blocked=runCatching { blockedHere(ticket,peer) }.getOrDefault(false)
            linkMain.post { done(until==-1L || until>now,blocked) }
        })
        if(!queued)linkMain.post { done(false,false) }
    }
    private fun blockedHere(ticket:String,peer:String):Boolean {
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return false
        nativeBlocked?.takeIf { nativeCallsMe==me }?.let { return peer in it }
        return peer in keptBlocked(ticket)
    }
    /** Operations thread (step 3): what arrives over the direct link from [peer] is refused - blocked, or [kind] ("message",
     * "media", "voice") not taken from it by this account's kept choice (none kept: text yes, photos and voice no, as the
     * chat shows them). */
    private fun linkRefuses(ticket:String,peer:String,kind:String):Boolean {
        if(blockedHere(ticket,peer))return true
        val p=incomingFor(ticket) ?: return kind!="message"
        return !p.accepts(peer,kind)
    }
    /** Operations thread (step 2): bits of what this account takes from [peer] (1 messages, 2 photos and files, 4 voice; 0 when
     * blocked), or null when no choice is kept here. */
    private fun linkPermitsFor(ticket:String,peer:String):Int? {
        if(blockedHere(ticket,peer))return 0
        val p=incomingFor(ticket) ?: return null
        return (if(p.accepts(peer,"message"))1 else 0) or (if(p.accepts(peer,"media"))2 else 0) or (if(p.accepts(peer,"voice"))4 else 0)
    }
    private fun zeroBlockedPermits(me:String,blocked:Set<String>) {
        val t=linkHostFor ?: return
        if(blocked.isEmpty())return
        submitOperation { runCatching {
            if(gateway.scope(t).account!=me)return@runCatching
            for(p in blocked.take(500)) { val bits=runCatching { gateway.linkPermit(t,p) }.getOrNull()
                if(bits!=null && bits!=0)runCatching { gateway.putLinkPermit(t,p,0) } }
        } }
    }
    /** Operations thread: what a call with [peer] may do (calls.js context, natively): {allowed - not blocked (the server's
     * safety_state, read now when not known yet; unknown: null, asked again by the call), incomingOk - «who can write me»
     * lets them (not known yet: yes, as the page), voice, sound - «Звук на звонок», name}. */
    private fun callContextOf(ticket:String,me:String,peer:String):JSONObject? {
        if(!gateway.replyCurrent(ticket))return null
        // Stage 2a: no server and the person nearby - the blocks kept on this phone answer instead.
        val near=callNear(peer)
        val blocked=nativeBlocked ?: (if(near)null else runCatching { blockedOf(net().requestNative(me,JSONObject().put("t","safety_state"))) }.getOrNull()
            ?.also { if(nativeCallsMe==me)nativeBlocked=it }) ?: (if(near)keptBlocked(ticket) else return null)
        val ui=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket))
        return JSONObject().put("allowed",peer !in blocked)
            .put("incomingOk",peer==me || incomingFor(ticket)?.accepts(peer,"message") ?: true)
            .put("voice",false).put("sound",ui.callSound())
            .put("name",runCatching { peerLabel(ticket,peer) }.getOrNull() ?: "")
            // A person who is not an added contact never learns this phone's address.
            // A call nearby has no relay to go through (and the link already joined the two phones' network).
            .put("relay",peer!=me && !near && runCatching { gateway.contact(ticket,peer)?.added!=true }.getOrDefault(true))
    }
    /** Stage 2a: a call with [peer] goes over the direct link - no server now, [peer] met over the link. */
    private fun callNear(peer:String)=!runCatching { net().online() }.getOrDefault(true) && com.skammessenger.link.LinkCourier.reachable(peer)
    /** The blocks kept on this phone (the account's «nk_blocked»), for when the server cannot be asked. Operations thread. */
    private fun keptBlocked(ticket:String):Set<String> {
        val a=runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).optJSONArray("nk_blocked") } }.getOrNull() ?: return emptySet()
        return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } }.toSet()
    }
    /** Main: «Позвонить» from a native screen: the native call logic starts it when it
     * carries the calls (its switch on, calls.js startCall → callLogic start); otherwise the page's own call, as before. */
    private fun callPeer(ticket:String,me:String,peer:String) {
        if(!CALL_PEER.matches(peer))return
        if(nativeSignals && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false)) {
            runCatching { callController(ticket,me).start(peer) }.onFailure {
                com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.ncall_failed)) }
            return
        }
        // No page to place the call (audit 2026-11-13): the native call logic is not up yet (its "hello" comes with the sign-in),
        // so the tap says so instead of doing nothing.
        com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.ncall_failed))
    }
    // ---- This account's own facts natively ----
    /** What the native screens saved since the last sign-in reply ([ownFrom]: that reply; a newer one wins). */
    @Volatile private var ownSaved:Triple<String,String?,String?>?=null
    @Volatile private var ownFrom:Any?=null
    /** This account's name and @handle: the server's last sign-in reply (NetPlugin.lastAuthed) with what was saved since; null
     * before the first sign-in of [me] (the page's copy is asked then). */
    private fun ownFacts(me:String):Pair<String,String>? {
        // No page: before the server's sign-in answered (a start without dialing, no network)
        // the start page's own card of this account says its name and @handle, as the page's S.myName did.
        val authed=runCatching { net().lastAuthed }.getOrNull()?.takeIf { it.first==me }
            ?: return if(session==null)null else runCatching { com.skammessenger.history.NativeSignedOut.card(context,me) }.getOrNull()?.let { it.name to it.handle }
        val saved=ownSaved?.takeIf { it.first==me && ownFrom===authed }
        return (saved?.second ?: authed.second ?: "") to (saved?.third ?: authed.third ?: "")
    }
    private val SHORT_ID=Regex("^[2-9A-HJKMNP-Z]{6}$")
    /** This account's short SKAM ID from the server's sign-in reply ("" before it, or from an older server). */
    private fun ownShortId(me:String):String = runCatching { net().lastShortId }.getOrNull()?.takeIf { it.first==me }?.second.orEmpty()
    private fun keepOwnFacts(me:String,name:String?=null,handle:String?=null) {
        val authed=runCatching { net().lastAuthed }.getOrNull()?.takeIf { it.first==me } ?: return
        val before=ownSaved?.takeIf { it.first==me && ownFrom===authed }
        ownSaved=Triple(me,name ?: before?.second,handle ?: before?.third);ownFrom=authed
    }
    /** The server's moderation_state of an account (role, open complaints), kept 30 s: (account, reply, when). */
    @Volatile private var modState:Triple<String,JSONObject,Long>?=null
    /** The WebView plan's step 7 (2026-11-09): the administration's events natively (moderation.js connectModeration): a new
     * complaint (and for the owner a new deletion request) is said in a toast and counted for the settings home, a role given
     * or taken is said too, a ban change renews the kept state. The role is read once when the chat list mounts. */
    private fun watchModeration(ticket:String,me:String) {
        val live={ !destroyed.get() && chatListTicket==ticket }
        runCatching { net().moderationTap={ msg -> if(live())moderationEvent(me,msg) } }
        runCatching { net().deletionCodeTap={ msg -> if(live())deletionCode(ticket,me,msg,live) }
            net().deletionCodeWaiting?.let { msg -> net().deletionCodeWaiting=null;deletionCode(ticket,me,msg,live) } }
        runCatching { if(net().deletionCancelled) { net().deletionCancelled=false;modToast(R.string.deletion_request_cancelled) } }
        runCatching { net().restrictionTap={ who,msg -> if(who==me)activity.runOnUiThread { if(live())restrictionNotice(me,msg) } }
            net().restrictionLast?.takeIf { it.first==me }?.let { (_,msg) -> activity.runOnUiThread { if(live())restrictionNotice(me,msg) } } }
        Thread({ runCatching { net().requestNative(me,JSONObject().put("t","moderation_state")) }.getOrNull()
            ?.let { if(live())modState=Triple(me,it,android.os.SystemClock.elapsedRealtime()) } },"skam-moderation").apply { isDaemon=true }.start()
    }
    /** The server's code for deleting this account on the site: kept in «S.K.A.M — system» until it no longer works, and
     * told as a message is - never the code itself. */
    private fun deletionCode(ticket:String,me:String,msg:JSObject,current:()->Boolean) {
        val id=msg.optString("ref").takeIf { it.matches(Regex("^[a-f0-9]{16}$")) } ?: return
        val code=msg.optString("code").takeIf { it.matches(Regex("^[0-9]{6}$")) } ?: return
        val until=msg.optLong("until",0L).takeIf { it>System.currentTimeMillis() } ?: return
        Thread({ runCatching { if(!current())return@Thread
            onOperations { changeSystem(ticket) { com.skammessenger.chats.SystemChat.added(it,com.skammessenger.chats.SystemChat.Message("d$id",System.currentTimeMillis(),code,until,
                com.skammessenger.chats.SystemChat.State.DELETE)) } }
            tellSystemCode(ticket,me,current,R.string.system_preview_delete) } },"skam-deletion-code").apply { isDaemon=true }.start()
    }
    private fun moderationEvent(me:String,msg:JSObject) {
        val kept=modState?.takeIf { it.first==me }?.second
        val role=kept?.optString("role")?.takeIf { it=="owner" || it=="admin" }
        val open=msg.opt("open") as? Int
        when(msg.optString("t")) {
            "reports_changed" -> if(kept!=null && role!=null && open!=null) { if(open>kept.optInt("open",0))modToast(R.string.mod_new_report);kept.put("open",open) }
            "deletion_requests_changed" -> if(kept!=null && role=="owner" && open!=null) { if(open>kept.optInt("deletions",0))modToast(R.string.mod_new_deletion);kept.put("deletions",open) }
            "bans_changed" -> modState=null
            "deletion_request_cancelled" -> { runCatching { net().deletionCancelled=false };modToast(R.string.deletion_request_cancelled) }
            "moderation_changed" -> Thread({
                val now=android.os.SystemClock.elapsedRealtime()
                val r=runCatching { net().requestNative(me,JSONObject().put("t","moderation_state")) }.getOrNull() ?: return@Thread
                val after=r.optString("role").takeIf { it=="owner" || it=="admin" }
                modState=Triple(me,r,now)
                if(after!=role)modToast(if(after!=null)R.string.mod_role_given else R.string.mod_role_taken)
            },"skam-moderation").apply { isDaemon=true }.start()
        }
    }
    private fun modToast(id:Int)=activity.runOnUiThread { if(!destroyed.get())com.skammessenger.chats.AppNotice.show(activity,activity.getString(id)) }
    /** The restrictions this run already said, as "account level since". */
    private val restrictionsSaid=HashSet<String>()
    /** Main thread: this account's restriction by the SKAM administration, said once a run and again whenever it changes -
     * what it is, the reason and the date, and where to appeal it (DSA art. 17); its lifting in a toast. */
    private fun restrictionNotice(me:String,msg:JSObject) {
        val prefs=activity.getSharedPreferences("skam_restriction",android.content.Context.MODE_PRIVATE)
        val level=msg.optString("level").takeIf { !msg.isNull("level") && it in com.skammessenger.chats.Restriction.SHOWN }
        if(level==null) { if(prefs.contains(me)) { prefs.edit().remove(me).apply();modToast(R.string.restricted_lifted) };return }
        val key="$me $level ${msg.optLong("since")}"
        prefs.edit().putString(me,level).apply()
        if(!restrictionsSaid.add(key))return
        com.skammessenger.chats.Restriction.notice(activity,level,msg.optString("reason").takeIf { !msg.isNull("reason") && it.isNotEmpty() },
            msg.optLong("since"),if(msg.isNull("until"))0L else msg.optLong("until"),ownShortId(me))
    }
    /** Main: what the settings home shows (native-chat-list.js settingsFacts, natively): name, @handle, the SKAM administration
     * role and its open complaints, whether the account opens without a code, the wallet. Answered on Main. */
    private fun settingsFacts(ticket:String,me:String,current:()->Boolean,done:(JSONObject?)->Unit) {
        val own=ownFacts(me)
        if(own==null) { linkMain.post { done(null) };return }
        Thread({
            val now=android.os.SystemClock.elapsedRealtime()
            val mod=modState?.takeIf { it.first==me && now-it.third<30_000L }?.second
                ?: runCatching { net().requestNative(me,JSONObject().put("t","moderation_state")) }.getOrNull()?.also { modState=Triple(me,it,now) }
            val role=mod?.optString("role")?.takeIf { it=="owner" || it=="admin" } ?: ""
            val open=mod?.optInt("open",0) ?: 0
            val noCode=runCatching { onOperations { (vault ?: com.skammessenger.history.VaultProcess.acquire(context).also { vault=it }).deviceUnlockOffered() } }.getOrDefault(false)
            val facts=JSONObject().put("name",own.first).put("handle",own.second).put("role",role).put("noCode",noCode).put("wallet",Store.wallet(activity))
                .put("reports",if(role.isEmpty())"" else if(open>0)activity.getString(R.string.settings_reports_open,open) else activity.getString(R.string.mod_none_open))
            activity.runOnUiThread { if(current())done(facts) }
        },"skam-settings-facts").apply { isDaemon=true }.start()
    }
    /** The ring's turn: a start checked off Main is dropped when a stop (or another start) came meanwhile. Main. */
    private var ringSeq=0
    /** Operations thread: whether an incoming call from [peer] rings (notifications.js startCallRing / notifyCallIncoming). */
    private fun ringAllowed(ticket:String,peer:String):Boolean =
        callAnnounced(ticket,peer) && com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).callSound()
    /** Operations thread: whether an incoming call from [peer] is announced at all - not «Не беспокоить», the chat not muted
     * (notifications.js notifyCallIncoming). */
    private fun callAnnounced(ticket:String,peer:String):Boolean {
        if(!gateway.replyCurrent(ticket))return false
        val ui=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket));val now=System.currentTimeMillis()
        ui.snoozeUntil()?.let { if(it==-1L || it>now)return false }
        val muted=gateway.chatMarks(ticket,listOf(peer),listOf(NativeHistoryStore.ChatMark.MUTED))[NativeHistoryStore.ChatMark.MUTED]?.get(peer) ?: 0L
        return !(muted==-1L || muted>now)
    }
    /** The ringing call's caller while its line may be shown (set when its ring was checked, cleared when it stops). Main. */
    private var ringNotice:String?=null
    /** When the ringing call began to ring here (elapsed realtime): its line goes when its ring time is over. */
    private var ringStartedAt=0L
    /** How long a call that rings out of sight waits for the push's line before SKAM shows its own. */
    private val PUSH_WAIT_MS=3_000L
    /** Main: the ringing incoming call's line in the shade while SKAM is not on screen (calls/SocketCallNotice); its
     * «Отклонить» declines that same call here, its «Ответить» comes back through [callPressed]. */
    private fun showCallNotice() {
        val name=ringNotice ?: return
        val calls=nativeCalls ?: return
        val c=calls.call?.takeIf { it.direction==com.skammessenger.calls.NativeCallController.Direction.IN &&
            it.status==com.skammessenger.calls.NativeCallController.Status.RINGING } ?: return
        val left=com.skammessenger.calls.CallTiming.RING_MS-(android.os.SystemClock.elapsedRealtime()-ringStartedAt)
        SocketCallNotice.show(context,c.callId,name,left) {
            if(nativeCalls===calls && calls.call===c && c.status==com.skammessenger.calls.NativeCallController.Status.RINGING)calls.reject() }
    }
    /** Main: SKAM brought up by the call's line - «Ответить» answers the call still ringing; a tap on the line only opens. */
    private fun callPressed(intent:android.content.Intent?) {
        val id=SocketCallNotice.answered(intent) ?: return
        val calls=nativeCalls ?: return
        val c=calls.call ?: return
        if(c.callId==id && c.direction==com.skammessenger.calls.NativeCallController.Direction.IN &&
            c.status==com.skammessenger.calls.NativeCallController.Status.RINGING)calls.accept()
    }
    /** Operations thread: the call's line in the chat (messages.js sendNativeCallRecord): an ordinary content message of type
     * "call" through the outbox - not to a blocked account, nor to one whose «who can write me» refuses this one now (asked
     * when online; offline it is queued and the server checks it when it goes, as for a text). */
    private fun recordCall(ticket:String,me:String,peer:String,callId:String,outcome:String,durationMs:Long?) {
        if(!gateway.replyCurrent(ticket) || nativeBlocked?.contains(peer)==true)return
        if(peer!=me && runCatching { net().online() }.getOrDefault(false)) {
            val allowed=runCatching { net().requestNative(me,JSONObject().put("t","privacy_check").put("peer",peer)).optJSONObject("allowed") }
            if(allowed.isSuccess && allowed.getOrNull()?.optBoolean("message")!=true)return
            if(allowed.isFailure && (allowed.exceptionOrNull()?.message ?: "")=="Получатель не найден")return
        }
        val content=JSONObject().put("type","call").put("callId",callId).put("outcome",outcome)
        if(outcome=="answered" && durationMs!=null)content.put("durationMs",durationMs)
        gateway.prepareMessage(ticket,NativeDmBridgeWire.messageDraft(JSONObject().put("ticket",ticket).put("peer",peer)
            .put("logicalId",com.skammessenger.chats.NativeChatScreen.logicalId()).put("revision",0).put("createdAt",System.currentTimeMillis())
            .put("content",content)))
        NativeChange.bump()
    }
    /** Operations thread: the line of a call [peer] made to this phone,
     * kept on this phone only - the caller's own record of it may never come (their app closed in the call); when it does, the
     * chat shows one line (NativeRowFold). Not for a blocked account. */
    private fun traceCall(ticket:String,me:String,peer:String,callId:String,outcome:String,durationMs:Long?) {
        if(!gateway.replyCurrent(ticket) || peer==me || nativeBlocked?.contains(peer)==true)return
        gateway.keepCallTrace(ticket,peer,callId,outcome,if(outcome=="answered")durationMs ?: 0L else null,
            com.skammessenger.chats.NativeChatScreen.logicalId(),System.currentTimeMillis())
        NativeChange.bump()
    }
    /** The switch went off during a call or a channel: the signals go back to the page once both are over. */
    @Volatile private var signalsOffWhenIdle=false
    // Sent in order on one lane, opened in order on another (a slow send never holds the signals coming in).
    private val signalLane=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-call-signals").apply { isDaemon=true } }
    private val sendLane=java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r,"skam-call-send").apply { isDaemon=true } }
    private fun cryptoOrNull()=runCatching { crypto() }.getOrNull()
    private fun nativeSend(me:String,peer:String,signal:JSONObject,wake:Boolean,done:(Result<Boolean>)->Unit) {
        val c=cryptoOrNull() ?: return done(Result.failure(VaultException(VaultError.UNAVAILABLE)))
        if(nativeBlocked?.contains(peer)==true)return done(Result.failure(Exception(getString(R.string.ncall_unavailable))))
        // No server now and the person met over the direct link - the same sealed
        // signal goes that way (on Wi-Fi only: the call needs an IP network between the phones).
        val near=callNear(peer)
        runCatching { sendLane.execute {
            val r=runCatching {
                val (ciphertext,nonce)=c.sealCallSignalNative(me,signal.toString(),peer)
                if(near) {
                    val box=JSONObject().put("ciphertext",ciphertext).put("nonce",nonce).toString().toByteArray(Charsets.UTF_8)
                    if(!com.skammessenger.link.LinkSession.sendCall(peer,box))throw Exception(getString(R.string.ncall_near_wifi_only))
                    return@runCatching false
                }
                val req=JSONObject().put("t","rtc_signal").put("to",peer).put("payload",JSONObject().put("ciphertext",ciphertext).put("nonce",nonce))
                if(wake) {
                    req.put("wake","call")
                    // The server's ref of this invite (its digest), so its `call_declined` reaches this call.
                    val ref=java.security.MessageDigest.getInstance("SHA-256").digest((nonce+"\n"+ciphertext).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                    synchronized(outgoingInvites) { outgoingInvites[ref]=peer to signal.optString("callId") }
                }
                net().requestNative(me,req).optBoolean("queued")
            }
            activity.runOnUiThread { done(r) }
        } }.onFailure { done(Result.failure(it)) }
    }
    /** The invites this phone placed, by the server's ref (see [nativeSend]), for `call_declined`. */
    private val outgoingInvites=object:LinkedHashMap<String,Pair<String,String>>() {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Pair<String,String>>?)=size>32
    }
    /** The server's `call_declined` (NetPlugin.callDeclinedTap): a call this phone placed was declined from the called
     * account's locked phone (its decline-only key, calls/CallDeclineKey) - «отклонено» at once, as its own reject; or a call
     * ringing here was declined on another phone of this account - it stops ringing. */
    private fun onCallDeclined(me:String,msg:JSObject) {
        val ref=msg.optString("ref");if(!Regex("[0-9a-f]{64}").matches(ref))return
        val placed=synchronized(outgoingInvites) { outgoingInvites.remove(ref) }
        activity.runOnUiThread {
            if(nativeCallsMe!=me)return@runOnUiThread
            val c=nativeCalls ?: return@runOnUiThread
            runCatching {
                if(placed!=null)c.onSignal(placed.first,JSONObject().put("kind","reject").put("callId",placed.second).put("call",true),null)
                else c.declinedElsewhere(ref)
            }
        }
    }
    /** A call signal from the socket (NetPlugin.callSignalTap), opened natively and handed to the call or the voice channel in
     * the order it came; the system notice of an invite as the page made it (its digest, the server's ring time). */
    private fun tapSignal(me:String,msg:JSObject):Boolean {
        if(!nativeSignals)return false
        val from=msg.optString("from");val payload=msg.optJSONObject("payload") ?: return true
        if(!CALL_PEER.matches(from))return true
        if(nativeBlocked?.contains(from)==true)return true // Blocked: dropped unopened, as the page did.
        val c=cryptoOrNull() ?: return false
        // Bounded (security review 2026-10-21): a box larger than the largest signal, or a queue already long, is dropped.
        if(payload.optString("ciphertext").length>90_000 || payload.optString("nonce").length>64)return true
        if(signalsWaiting.incrementAndGet()>256) { signalsWaiting.decrementAndGet();return true }
        val receivedAt=android.os.SystemClock.elapsedRealtime()
        runCatching { signalLane.execute { try {
            val ct=payload.optString("ciphertext");val nonce=payload.optString("nonce")
            val text=runCatching { c.openCallSignalNative(me,ct,nonce,from) }.getOrNull() ?: return@execute
            val data=runCatching { JSONObject(text) }.getOrNull() ?: return@execute
            if(data.opt("call")!=true)return@execute
            val expires=msg.opt("callExpiresAt") as? Number;val remaining=msg.opt("callRemainingMs") as? Number
            val notice=if(data.optString("kind")=="invite" && expires!=null && remaining!=null && remaining.toLong() in 0..com.skammessenger.calls.CallTiming.RING_MS) {
                val ref=java.security.MessageDigest.getInstance("SHA-256").digest((nonce+"\n"+ct).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                com.skammessenger.calls.CallNotice(ref,expires.toLong(),remaining.toLong(),receivedAt)
            } else null
            activity.runOnUiThread {
                if(!nativeSignals || nativeCallsMe!=me)return@runOnUiThread
                // Never the process (security review 2026-10-21): a sealed but odd signal is dropped.
                runCatching { if(data.optString("kind").startsWith("voice-"))nativeVoice?.onSignal(from,data) else nativeCalls?.onSignal(from,data,notice) }
            }
        } finally { signalsWaiting.decrementAndGet() } } }.onFailure { signalsWaiting.decrementAndGet() }
        return true
    }
    /** Through the page: the signal sealed and sent; [done] when the page told (20 s: counted as not sent). */
    private fun callRelay(peer:String,signal:JSONObject,wake:Boolean,done:(Result<Boolean>)->Unit) {
        nativeCallsMe?.let { me -> if(nativeSignals && cryptoOrNull()!=null)return nativeSend(me,peer,signal,wake,done) }
        val id=++callSendSeq;callSends[id]=done
        activity.window.decorView.postDelayed({ callSends.remove(id)?.invoke(Result.failure(Exception(getString(R.string.ncall_failed)))) },20_000)
    }
    /** STUN and this account's TURN pass for an hour (turn_credentials on the native line); STUN alone without an answer. */
    private fun callIce(me:String,done:(org.json.JSONArray)->Unit) {
        val stun=JSONObject().put("urls",org.json.JSONArray().put("stun:stun.l.google.com:19302").put("stun:stun1.l.google.com:19302"))
        iceCache?.let { (owner,servers,until) -> if(owner==me && System.currentTimeMillis()<until)return done(servers) }
        // No server (a call nearby, stage 2a): the phones' own addresses are enough, no 4 s wait for a pass.
        if(!runCatching { net().online() }.getOrDefault(true))return done(org.json.JSONArray().put(stun))
        Thread({
            val servers=try {
                val res=net().requestNative(me,JSONObject().put("t","turn_credentials"),4)
                val urls=res.optJSONArray("urls") ?: throw IllegalStateException()
                org.json.JSONArray().put(stun).put(JSONObject().put("urls",urls).put("username",res.optString("username")).put("credential",res.optString("credential")))
                    .also { iceCache=Triple(me,it,System.currentTimeMillis()+maxOf(60L,res.optLong("ttl",3600)/2)*1000) } // review 2026-11-24: half its time left at least
            } catch(_:Throwable) { org.json.JSONArray().put(stun) }
            activity.runOnUiThread { done(servers) }
        },"skam-call-ice").apply { isDaemon=true }.start()
    }
    private fun closeNativeCalls() {
        nativeSignals=false;runCatching { net().callSignalTap=null;net().safetyTap=null;net().callDeclinedTap=null };nativeBlocked=null
        nativeVoice?.close();nativeVoice=null;voiceAudience.clear()
        nativeCalls?.close();nativeCalls=null;nativeCallsTicket=null;nativeCallsMe=null;iceCache=null
        nativeCallScreen?.close();nativeCallScreen=null
        noAnswerSheet?.dismiss();noAnswerSheet=null;photoDialog?.dismiss();photoDialog=null
        val waiting=ArrayList(callSends.values);callSends.clear()
        for(done in waiting)runCatching { done(Result.failure(VaultException(VaultError.LOCKED))) }
    }
    private var frameSheet:com.skammessenger.chats.NativeFrameSheet?=null
    /** «Фото и рамка» natively (chats/NativeFrameSheet) - {ticket, state}: opens
     * the sheet with the page's state, or gives the open one the page's new state ({close:true} closes it). The page keeps
     * the logic for now (set_avatar_frame, the QA stand's test purchases, the photo change): the sheet's taps go back to it. */
    fun frameSheet(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,"ticket","state");val ticket=NativeDmBridgeWire.ticket(call.data)
        val state=call.data.optJSONObject("state") ?: throw VaultException(VaultError.INVALID)
        val me=gateway.scope(ticket).account
        val opening=state.has("list")
        val side=(140f*context.resources.displayMetrics.density).toInt()
        val photo=if(opening)runCatching { com.skammessenger.chats.ChatAvatar.decode(gateway.profilePhotoBytes(ticket,me),side) }.getOrNull() else null
        val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        activity.runOnUiThread {
            if(!current())return@runOnUiThread
            val open=frameSheet
            if(open!=null) { open.update(state);return@runOnUiThread }
            if(!opening || state.optBoolean("close"))return@runOnUiThread
            showFrameSheet(ticket,me,current,state,photo)
        }
        ticket to JSONObject().put("ticket",ticket)
    }
    /** Main thread: the sheet itself with [state] (the page's, or [frameState] with no page) and what its taps do. */
    private fun showFrameSheet(ticket:String,me:String,current:()->Boolean,state:JSONObject,photo:android.graphics.Bitmap?) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.FrameSheetSource {
            override fun action(kind:String,data:JSONObject) {
                if(!current())return
                // «Убрать фото?» asked and done natively (the page's askConfirm came through the mirror).
                if(kind=="photo" && data.optString("source")=="remove") {
                    // The page's sheet state goes too (review 2026-10-25: a slow frame change reopened the sheet after the confirm).
                    confirmOwnPhotoRemoval(ticket,current);return }
                // The page made native, step 3a: its gallery and camera change the photo natively too (one way, one at a time).
                if(kind=="photo" && data.optString("source") in setOf("gallery","camera")) {
                    nativeOwnPhoto(ticket,me,current,data.optString("source"));return }
                // With no page its part of the sheet is done here.
                if(session!=null) {
                    if(kind=="items" || kind=="wear")data.optJSONArray("items")?.let { keepFrameItems(me,it) }
                    if(kind=="wear" || kind=="buy")wearFrameNatively(me,current,data.optJSONObject("frame"))
                    return
                }
                if(kind=="wear")com.skammessenger.chats.NativeFrames.ownChanged(me,data.optJSONObject("frame"))
            }
        }
        val letter=state.optString("letter").take(2).ifEmpty { "?" }
        var made:com.skammessenger.chats.NativeFrameSheet?=null
        // Premium frames for money (Google Play) only, through the server's frame shop.
        val shop=com.skammessenger.chats.FrameShop(owner,{ payload,seconds -> demand(current(),VaultError.LOCKED);net().requestNative(me,payload,seconds) },
            {}) {
            // After a frame bought, «S.K.A.M — system» thanks for it (unread until the chat is opened).
            if(current())submitOperation(Runnable { runCatching { val now=System.currentTimeMillis()
                changeSystem(ticket) { com.skammessenger.chats.SystemChat.added(it,com.skammessenger.chats.SystemChat.Message("thanks$now",now,null,0L,
                    com.skammessenger.chats.SystemChat.State.THANKS)) } } })
        }
        made=com.skammessenger.chats.NativeFrameSheet.show(owner,source,state,photo,letter,com.skammessenger.chats.AvatarTone.colors(me),shop) { if(frameSheet===made)frameSheet=null }
        frameSheet=made
    }
    // ---- «Фото и рамка» with no page: avatar-frame-sheet.js's part natively ----
    /** What the server's sign-in said of [me]'s frames ({frame, role, frameTestPurchases, frameItems}) with its answers
     * since; null before the first sign-in. */
    private fun frameFacts(me:String)=runCatching { net().lastFrames }.getOrNull()?.takeIf { it.first==me }
    private val frameFactsLock=Any()
    /** The server's later word (a frame worn, an item bought) kept with the sign-in's - a newer sign-in's reply wins. */
    private fun keepFrameFacts(me:String,change:(JSONObject)->Unit) { synchronized(frameFactsLock) {
        val seen=frameFacts(me) ?: return
        val next=runCatching { JSONObject(seen.second.toString()).also(change) }.getOrNull() ?: return
        runCatching { if(net().lastFrames===seen)net().lastFrames=me to next } } }
    /** Every item the account holds now (the page's learnItems): the server checked them. */
    private fun keepFrameItems(me:String,items:org.json.JSONArray) {
        val list=org.json.JSONArray();for(i in 0 until items.length())(items.opt(i) as? String)?.let { list.put(it) }
        keepFrameFacts(me) { it.put("frameItems",list) }
    }
    /** The sheet's state as the page gave it (nativeState): the frame worn, the items held, the tiles. The
     * same tiles for everyone (the free ones, then the sold ones by rarity); the administration holds its own frames, as
     * the server lets it wear them unbought. Null before the first sign-in. */
    private fun frameState(me:String,error:String?=null):JSONObject? {
        val own=frameFacts(me)?.second ?: return null
        val test=own.optBoolean("frameTestPurchases",false)
        val tiles=listOf("classic")+com.skammessenger.chats.FrameCatalog.PREMIUM.keys
        val items=org.json.JSONArray(own.optJSONArray("frameItems")?.let { a -> (0 until a.length()).map { a.opt(it) } } ?: emptyList<Any?>())
        if(own.optString("role")=="admin" || test)for(f in com.skammessenger.chats.FrameCatalog.ADMIN)items.put(f)
        val state=JSONObject().put("worn",com.skammessenger.chats.NativeFrames.settings(com.skammessenger.chats.NativeFrames.own(me,own)))
            .put("items",items).put("list",org.json.JSONArray(tiles)).put("test",test).put("photo",true)
            .put("letter",(ownFacts(me)?.first ?: "").trim().take(1).uppercase().ifEmpty { "?" })
        if(error!=null)state.put("error",error)
        return state
    }
    /** «Фото и рамка» from the account page with no page behind it. */
    private fun openFrameSheetNatively(ticket:String,me:String,current:()->Boolean) {
        if(frameSheet!=null)return
        val state=frameState(me) ?: return toastNoPage(R.string.no_page_offline)
        val side=(140f*context.resources.displayMetrics.density).toInt()
        val asked=submitOperation(Runnable {
            val photo=runCatching { com.skammessenger.chats.ChatAvatar.decode(gateway.profilePhotoBytes(ticket,me),side) }.getOrNull()
            linkMain.post { if(current() && frameSheet==null)showFrameSheet(ticket,me,current,state,photo) } })
        if(!asked)toastNoPage(R.string.frames_failed)
    }
    /** The sheet's «wear» and «buy» (the page's nativeFrameSheetAction): what [frame] still needs is taken on the QA stand's
     * test purchases (a premium frame and a premium tint are two items), then set_avatar_frame; the sheet gets the new
     * state, with the reason when the server refused or there was no line (the previous frame stays). */
    private fun wearFrameNatively(me:String,current:()->Boolean,frame:JSONObject?) {
        val wanted=com.skammessenger.chats.NativeFrames.normal(frame)
        Thread({
            val failed:String?=try {
                val spec=com.skammessenger.chats.FrameSpec.of(com.skammessenger.chats.NativeFrames.settings(wanted)) ?: throw VaultException(VaultError.INVALID)
                val held={ (frameFacts(me)?.second ?: throw VaultException(VaultError.LOCKED)).optJSONArray("frameItems")
                    ?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet() }
                var need=com.skammessenger.chats.FrameCatalog.need(spec,held())
                if(need!=null && frameFacts(me)?.second?.optBoolean("frameTestPurchases",false)!=true)activity.getString(R.string.frames_buy_later)
                else {
                    var bought=0
                    while(need!=null && bought<2) {
                        demand(current(),VaultError.LOCKED)
                        val items=net().requestNative(me,JSONObject().put("t","test_buy_frame_item").put("item",need.item),8).optJSONArray("items")
                        if(items!=null)keepFrameItems(me,items)
                        need=com.skammessenger.chats.FrameCatalog.need(spec,held());bought++
                    }
                    if(need==null) {
                        demand(current(),VaultError.LOCKED)
                        // «Классика» with no colour is no frame at all (the page's serverFrame).
                        val plain=wanted.optString("style")=="classic" && !wanted.has("color")
                        val answer=net().requestNative(me,JSONObject().put("t","set_avatar_frame").put("frame",if(plain)JSONObject.NULL else wanted),12)
                        keepFrameFacts(me) { it.put("frame",answer.opt("frame") ?: JSONObject.NULL) }
                        com.skammessenger.chats.NativeFrames.ownChanged(me,com.skammessenger.chats.NativeFrames.normal(answer.opt("frame")))
                    }
                    null
                }
            } catch(e:Throwable) {
                (e as? com.skammessenger.ratchet.DmV2Refusal)?.message?.takeIf { it.isNotBlank() } ?: activity.getString(R.string.no_page_frame_offline)
            }
            linkMain.post { if(current())frameState(me,failed)?.let { frameSheet?.update(it) } }
        },"skam-frame").apply { isDaemon=true }.start()
    }
    private var askSheet:android.app.Dialog?=null
    /** Kotlin port: a short page sheet natively (chats/NativeChoiceSheet) - {ticket, id, title, text?,
     * choices: [label…] (1..4), dismiss}: shown at once ({shown}); the choice goes back to the page as sheetChoice(id, index),
     * -1 for the dismiss, Back or a lock. Words only - never a code or a key. */
    fun askSheet(call:ModuleCall)=run(call) {
        NativeDmBridgeWire.exact(call.data,*listOfNotNull("ticket","id","title","text".takeIf { call.data.has("text") },"choices","dismiss").toTypedArray())
        val ticket=NativeDmBridgeWire.ticket(call.data)
        val id=call.data.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,40}")) } ?: throw VaultException(VaultError.INVALID)
        fun words(key:String,max:Int)=(call.data.opt(key) as? String)?.takeIf { it.isNotBlank() && it.length<=max } ?: throw VaultException(VaultError.INVALID)
        val title=words("title",120);val dismiss=words("dismiss",60)
        // 1200: the error reports' list (report-consent.js) is longer than the 600 it was.
        val text=if(call.data.has("text"))words("text",1200) else null
        val raw=call.data.opt("choices") as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)
        demand(raw.length() in 1..4,VaultError.INVALID)
        val choices=(0 until raw.length()).map { (raw.opt(it) as? String)?.takeIf { s -> s.isNotBlank() && s.length<=60 } ?: throw VaultException(VaultError.INVALID) }
        val current={ !destroyed.get() && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        activity.runOnUiThread { com.skammessenger.history.NativeCreatingCover.afterWhole {
            if(!current())return@afterWhole
            askSheet?.dismiss()
            var answered=false
            fun answer(index:Int) { if(answered)return;answered=true; }
            val made=com.skammessenger.chats.NativeChoiceSheet.show(activity,title,text,choices.mapIndexed { i,label -> label to { answer(i) } },dismiss)
            // Back, the dismiss or a lock closing it: -1 (posted after a choice's own answer, so a choice wins).
            made.setOnDismissListener { if(askSheet===made)askSheet=null;answer(-1) }
            askSheet=made
        } } // A sheet asked under a creation's picture comes over the chats once they are drawn.
        ticket to JSONObject().put("shown",true)
    }
    private var tabBar:com.skammessenger.chats.NativeTabBar?=null
    /** The tab screens' bottom share the page gave last (the room of its tab bar), for [switchTabNatively]. */
    @Volatile private var tabBottom=0f
    /** The page made native, step 2a: a tab tapped on the native bar shows its native screen at
     * once instead of after the page's next pass. The page follows (its own tab: «Настройки» is always the home there, the
     * account page and a section go), then its pass says the same, which the tab screens ignore. A screen not made yet (or
     * one the page keeps as its own) is left to the page entirely. Main thread. */
    private fun switchTabNatively(ticket:String,me:String,current:()->Boolean,id:String) {
        if(!current())return
        val b=tabBottom
        val list=chatList?.takeIf { chatListTicket==ticket }
        val made=when(id) { "chats" -> list!=null;"contacts" -> contactsList!=null && contactsTicket==ticket
            else -> settingsHome!=null && settingsTicket==ticket }
        if(!made)return
        if(id!="chats")list?.setShown(false,b)
        if(id!="contacts")showContacts(ticket,me,current,false,b)
        showAccountPage(ticket,me,current,false,b)
        // Only when it is shown: its hiding also closes the settings covers 1.2 s later (the spaces tab among them).
        if(id!="settings" && settingsHome?.tabOn()==true)showSettingsHome(ticket,me,current,false,b)
        when(id) {
            "chats" -> list?.setShown(true,b)
            "contacts" -> showContacts(ticket,me,current,true,b)
            "settings" -> showSettingsHome(ticket,me,current,true,b)
        }
        tabBar?.raise()
    }
    /** The WebView plan's step 8 (2026-11-09): the phone's Back over a native tab screen, natively. «Контакты» and the
     * «Настройки» home go to «Чаты» at once, as a tap on «Чаты» does (the page did showSidebarView("chats") for the settings
     * home; for «Контакты» it left the app, now it goes to the first tab as Android's bottom navigation does). Anything over
     * the tab screens (a chat, a card, a section, the account page, a page sheet, a menu, a call, a cover) keeps its own Back:
     * this callback is added when the chat list mounts, under the screens opened later, and passes Back on while one of them
     * is up. «Чаты» passes it to the page too (it closes its own layers, else leaves the app). Main thread. */
    private var tabBack:androidx.activity.OnBackPressedCallback?=null
    private fun watchTabBack(ticket:String,me:String,current:()->Boolean) {
        tabBack?.remove()
        val made=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() {
            // With no page, Back on «Аккаунт» brings the «Настройки» home, as its arrow.
            if(session!=null && accountPage?.onTop()==true && accountTicket==ticket && !tabsCovered(ticket,account=false)) {
                showAccountPage(ticket,me,current,false,tabBottom);showSettingsHome(ticket,me,current,true,tabBottom);return }
            if(!tabBackOwn(ticket)) { isEnabled=false;try { activity.onBackPressedDispatcher.onBackPressed() } finally { isEnabled=true };return }
            val s=session
            if(s!=null)s.showTab("chats") else { switchTabNatively(ticket,me,current,"chats") }
        } }
        tabBack=made;activity.onBackPressedDispatcher.addCallback(activity,made)
    }
    /** Main thread: «Контакты» or the «Настройки» home is the top screen of this account's chat list, nothing over it. */
    private fun tabBackOwn(ticket:String):Boolean {
        if(tabsCovered(ticket,account=true))return false
        return (contactsList?.tabOn()==true && contactsTicket==ticket) || (settingsHome?.tabOn()==true && settingsTicket==ticket)
    }
    /** Main thread: no chat list of this account, or a screen over its tab screens ([account]: «Аккаунт» counts). */
    /** Main thread: the chat list is what the person sees - its tab with nothing over it, or, in two panes, beside the chat on
     * the right. A new message shows there, so no banner. */
    private fun chatListInView(ticket:String):Boolean {
        if(chatList?.tabOn()!=true)return false
        // «S.K.A.M - news» is a chat too: over the list on a phone, on the right in two panes.
        if(officialScreen==null && !tabsCovered(ticket,account=true))return true
        return com.skammessenger.chats.TwoPane.listWidth(activity)>0 && !tabsCovered(ticket,account=true,ignoreChat=true)
    }
    private fun tabsCovered(ticket:String,account:Boolean,ignoreChat:Boolean=false):Boolean {
        if(destroyed.get() || chatList==null || chatListTicket!=ticket)return true
        return (!ignoreChat && (chatScreen!=null || systemChat!=null)) || groupPanel!=null || contactCard!=null || findUser!=null || createGroup!=null ||
            composeMenu!=null || askSheet!=null || voiceSheet!=null || frameSheet!=null || linkScanner!=null ||
            (account && accountPage?.onTop()==true) ||
            nativeCallScreen?.onTop()==true || spacesScreen!=null || potsScreen!=null ||
            notificationsScreen!=null || dataScreen!=null || privacyScreen!=null || aboutScreen!=null || helpScreen!=null ||
            backupScreen!=null || appearanceScreen!=null || adminScreen!=null || financeScreen!=null || securityScreen!=null
    }
    /** Main thread: the bottom tab bar natively over the page's (chats/NativeTabBar), with the native tab screens. */
    /** Main: the session chose another tab - the bar follows at once (it no longer reads its state every 400 ms). */
    internal fun tabsChanged() { tabBar?.update() }
    private fun showTabBar(ticket:String,me:String,current:()->Boolean,shown:Boolean) {
        val open=tabBar
        // Raised over the tab screens only: whatever is over them (a chat, a card, a sheet, a call) goes above it again.
        if(open!=null) { open.setShown(shown);if(shown) { open.raise();notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();chatScreen?.raise();groupPanel?.raise();contactCard?.raise();findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise() };return }
        if(!shown || !current())return
        val source=object:com.skammessenger.chats.TabBarSource {
            override fun mirror(done:(JSONObject?)->Unit) { val s=session
                if(s!=null)done(s.tabsMirror(pageAnchor())) else linkMain.post { done(earlyList?.takeIf { it.first==ticket && pageListEpoch!=it.second }?.let {
                        NativeTabsLayout.keptMirror(context,pageAnchor(),"chats") ?: NativeTabsLayout.mirror(activity,pageAnchor(),"chats",Store.wallet(context)) }) } }
            override fun tap(id:String) {
                if(!current())return
                // Two panes (TwoPane): «Контакты» and «Настройки» keep the left column, so the chat on the right
                // stays as it is, active, until something chosen there takes its place. Only «Пространства» still takes the whole window: the chat steps away from
                // it and the channel and the system chat (views of their own in the pane) close. The wallet is a window of its own.
                if(id!="wallet" && com.skammessenger.chats.TwoPane.listWidth(activity)>0) {
                    val whole=id==com.skammessenger.chats.NativeTabBar.SPACES
                    chatScreen?.setCovered(whole)
                    if(whole) { officialScreen?.close();officialScreen=null;systemChat?.close();systemChat=null } }
                // «Пространства» is the native spaces list as a tab; any other tab closes it.
                if(id==com.skammessenger.chats.NativeTabBar.SPACES) { if(!(spacesTab && spacesScreen!=null))showSpaces(ticket,current,tab=true) else { spacesScreen?.raise();spacesScreen?.tabChosen() };return }
                if(spacesTab) { spacesScreen?.closeNow();spacesScreen=null;spacesTab=false;tabBar?.lit(null) }
                // «Кошелёк» opens the wallet natively (the page's nav-wallet did openWallet).
                if(id=="wallet") { openWalletNatively(ticket,me,current);return }
                // «Профиль» (the wallet hidden, WalletTab): «Настройки» with «Аккаунт» over it, the tab lit. A tab, so at once:
                // «Аккаунт» comes in the same turn as the «Настройки» home under it (showTabScreen), not sliding over it.
                if(id==com.skammessenger.chats.NativeTabBar.PROFILE) { val s=session
                    if(accountPage?.onTop()==true && accountTicket==ticket) { tabBar?.lit(id);return }
                    if(s!=null) { profileNext=true;s.showTab("settings") }
                    else if(!earlyWaiting())com.skammessenger.chats.Motion.instantly { switchTabNatively(ticket,me,current,"settings");openProfileTab(ticket,me,current) }
                    return }
                if(id in setOf("chats","contacts","settings")) { val s=session
                    profileNext=false
                    // «Аккаунт» stays until the tab's screen is there, then goes at once (showTabScreen). With no page, the
                    // screens over the «Настройки» home go here, as switchTabNatively does in the page's mode.
                    if(s!=null)s.showTab(id)
                    else if(earlyWaiting()) { earlyTaps.removeAll { it.startsWith("tab(") };earlyTaps.add("tab(${JSONObject.quote(id)})") }
                    else if(accountPage?.onTop()==true)com.skammessenger.chats.Motion.instantly { switchTabNatively(ticket,me,current,id) }
                    else switchTabNatively(ticket,me,current,id) }
            }
            override fun page():IntArray? = pageAnchor().takeIf { it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { intArrayOf(it[0],it[1],v.width) } }
            override fun alive()=current()
        }
        var made:com.skammessenger.chats.NativeTabBar?=null
        made=com.skammessenger.chats.NativeTabBar.show(activity,source) { if(tabBar===made)tabBar=null }
        tabBar=made;made.setShown(true)
        // The wallet that asked for a new PIN opens by itself once its account is open again (walletOpenNext).
        if(NativeSession.walletOpenNext==me) { NativeSession.walletOpenNext=null;linkMain.postDelayed({ if(tabBar===made && current())source.tap("wallet") },350) }
        // The same for the recovery phrase that asked for a new PIN (its code is asked on its own pad).
        if(NativeSession.phraseOpenNext==me) { NativeSession.phraseOpenNext=null
            linkMain.postDelayed({ val s=session;if(tabBar===made && current() && s!=null)s.entryDirect("showRecoveryPhrase",{ p,c,t -> p.showRecoveryPhraseDirect(c,t,com.skammessenger.history.NativeCodePad.Kind.PIN,false) }) { r ->
                r.onFailure { toastNoPage(R.string.no_page_phrase_failed) } } },350) }
        notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();chatScreen?.raise();groupPanel?.raise();contactCard?.raise();findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise()
    }
    /** Text thread: a photo the banner names: this account's, a person's or a group's, from this account's own vault;
     * any other key is none. */
    private fun mirrorPhoto(ticket:String,me:String,key:String):ByteArray? = when {
        key=="me" -> gateway.profilePhotoBytes(ticket,me)
        key.startsWith("peer:") -> key.removePrefix("peer:").takeIf { Regex("[A-Za-z0-9_-]{16,64}").matches(it) }?.let { gateway.profilePhotoBytes(ticket,it) }
        key.startsWith("group:") -> key.removePrefix("group:").takeIf { Regex("[0-9]{1,15}").matches(it) }?.toLongOrNull()?.takeIf { it>0 }?.let { gateway.groupPhoto(ticket,it) }
        else -> null
    }
    /** Each chat's unread count as the native list last read it (the open chat's back arrow counts the others). */
    // Kept with the account whose list read it: another account's chat never counts it (review 2026-10-21: after a switch
    // the back arrow showed the other account's count, a hidden account's among them). Cleared at a lock.
    @Volatile private var chatUnread:Pair<String,Map<String,Int>>?=null
    private fun unreadFor(ticket:String)=chatUnread?.takeIf { it.first==ticket }?.second.orEmpty()
    private var settingsHome:com.skammessenger.chats.NativeSettingsHome?=null
    private var settingsTicket:String?=null
    /** The account whose «Настройки» home [settingsHome] is (its key), for a theme put on in place (retheme). */
    private var settingsMe:String?=null
    /** Main thread: the native settings home shown or hidden over the page's «Настройки». */
    private fun showSettingsHome(ticket:String,me:String,current:()->Boolean,shown:Boolean,bottom:Float) {
        val open=settingsHome
        if(open!=null && settingsTicket==ticket) { val was=open.tabOn();open.setShown(shown,bottom);if(shown)warmSecurity(ticket,current)
            // The page left «Настройки» (not a moment's hold, review 2026-10-21): the sections opened from it go too - only
            // when it was there (a repeated hide, the page's resync, must not close the spaces tab opened meanwhile).
            // Two panes: at once - the chat on the right comes back the moment «Настройки» is left.
            if(!shown && was) { if(com.skammessenger.chats.TwoPane.listWidth(activity)>0) com.skammessenger.chats.Motion.instantly { closeSettingsCovers() }
                else linkMain.postDelayed({ if(settingsHome?.onTop()!=true)closeSettingsCovers() },1200) }
            return }
        if(!shown)return
        open?.close();settingsHome=null
        val source=object:com.skammessenger.chats.SettingsHomeSource {
            override val me=me
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            // A phone without its
            // own copy of this account's photo fetches the one its card names (as the chat list does for others); the page
            // reads it again when it is kept (ProfilePhotoSignal).
            override fun photo():ByteArray? { val kept=gateway.profilePhotoBytes(ticket,me);if(kept==null)fetchProfilePhoto(ticket,current,me);return kept }
            override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
            override fun facts(done:(JSONObject?)->Unit)=settingsFacts(ticket,me,current,done)
            // «Уведомления» natively; the other sections are still the page's (mirrored).
            override fun open(key:String) { when(key) {
                "notifications" -> showNotifications(ticket,current)
                "data" -> showData(ticket,current)
                "language" -> pickLanguage(current)
                "privacy" -> showPrivacy(ticket,current)
                "about" -> showAbout(current)
                "help" -> showHelp(ticket,current)
                "backup" -> showBackup(current)
                "chats" -> showAppearance(current)
                "reports","bans","admins","frameshop","deletions" -> showAdmin(ticket,current,key)
                "spaces" -> if(!Store.play(activity))showSpaces(ticket,current)
                "finance" -> showFinance(ticket,me,current)
                "security" -> showSecurity(ticket,current)
                "devices" -> showSecurity(ticket,current,devicesOnly=true)
                // The page made native, step 2a: «Аккаунт» at once over the home, the page follows (its pass says the same).
                // A wide window keeps the home in the left column beside it.
                "profile" -> { if(settingsHome?.tabOn()==true) { if(com.skammessenger.chats.TwoPane.listWidth(activity)<=0)showSettingsHome(ticket,me,current,false,tabBottom)
                    showAccountPage(ticket,me,current,true,tabBottom) } }
                else -> {}
            } }
        }
        var made:com.skammessenger.chats.NativeSettingsHome?=null
        made=com.skammessenger.chats.NativeSettingsHome.show(activity,source,bottom) { if(settingsHome===made) { settingsHome=null;settingsTicket=null } }
        settingsHome=made;settingsTicket=ticket;settingsMe=me;warmSecurity(ticket,current)
        tabBar?.raise();notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();chatScreen?.raise();groupPanel?.raise();contactCard?.raise();findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise()
    }
    private var accountPage:com.skammessenger.chats.NativeAccountPage?=null
    private var accountTicket:String?=null
    /** «Профиль» tapped: «Аккаунт» comes once the «Настройки» home is shown ([showTabScreen]). */
    private var profileNext=false
    /** Main thread: «Аккаунт» as the «Профиль» tab, over the «Настройки» home (beside it in two panes). */
    private fun openProfileTab(ticket:String,me:String,current:()->Boolean) {
        tabBar?.lit(com.skammessenger.chats.NativeTabBar.PROFILE)
        if(com.skammessenger.chats.TwoPane.listWidth(activity)<=0)showSettingsHome(ticket,me,current,false,tabBottom)
        showAccountPage(ticket,me,current,true,tabBottom)
    }
    /** Main thread: «Аккаунт» natively over the page's (chats/NativeAccountPage); its actions are the page's. */
    private fun showAccountPage(ticket:String,me:String,current:()->Boolean,shown:Boolean,bottom:Float) {
        val open=accountPage
        if(!shown)tabBar?.unlit(com.skammessenger.chats.NativeTabBar.PROFILE)
        if(open!=null && accountTicket==ticket) { open.setShown(shown,bottom);if(shown) { tabBar?.raise();nativeCallScreen?.raise();banner?.raise() };return }
        if(!shown)return
        open?.close();accountPage=null
        val source=object:com.skammessenger.chats.AccountPageSource {
            override val me=me
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            // A phone without its
            // own copy of this account's photo fetches the one its card names (as the chat list does for others); the page
            // reads it again when it is kept (ProfilePhotoSignal).
            override fun photo():ByteArray? { val kept=gateway.profilePhotoBytes(ticket,me);if(kept==null)fetchProfilePhoto(ticket,current,me);return kept }
            override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
            override fun facts(done:(JSONObject?)->Unit) { val own=ownFacts(me)
                if(own!=null)done(JSONObject().put("name",own.first).put("handle",own.second).put("shortId",ownShortId(me)))
                else linkMain.post { done(null) } }
            override fun action(kind:String,data:JSONObject) {
                if(!current())return
                // Where the photo comes from is asked natively (the page's «Фото профиля» sheet came through the mirror); the
                // page's editor then runs with that source and no sheet of its own (avatar-editor.js openAvatarEditor).
                // The page made native, step 3a: the photo itself natively too, from the gallery or the camera.
                if(kind=="photo" && !data.has("source")) { photoSourceSheet(current) { s -> nativeOwnPhoto(ticket,me,current,s) };return }
                // «Кто видит фото»: the privacy screen's photo page natively (the page's sheet came through the mirror).
                if(kind=="access") { showPrivacy(ticket,current,photoOnly=true);return }
                // «⋮» → «Убрать фото» asks and removes natively, as the frames sheet's.
                if(kind=="removePhoto") { confirmOwnPhotoRemoval(ticket,current);return }
                // With no page, the back arrow brings the «Настройки» home itself.
                if(kind=="back" && session!=null) { showAccountPage(ticket,me,current,false,tabBottom);showSettingsHome(ticket,me,current,true,tabBottom);return }
                // With no page the frames open from here (the page's own avatar tap opened them).
                if(kind=="frames" && session!=null) { openFrameSheetNatively(ticket,me,current);return }
            }
            /** The server's request on this account's line, off Main; [done] on Main with its answer or its failure. */
            private fun ask(payload:JSONObject,done:(Result<JSONObject>)->Unit) {
                Thread({ val r=runCatching { demand(current(),VaultError.LOCKED);net().requestNative(me,payload) }
                    activity.runOnUiThread { if(current())done(r) } },"skam-account").apply { isDaemon=true }.start()
            }
            private fun words(e:Throwable)=(e as? com.skammessenger.ratchet.DmV2Refusal)?.message?.takeIf { it.isNotBlank() }
                ?: activity.getString(R.string.account_failed)
            override fun handleTaken(handle:String,done:(Boolean?)->Unit)=ask(JSONObject().put("t","find_by_handle").put("handle",handle)) { r ->
                done(r.getOrNull()?.let { it.optJSONObject("user")!=null }) }
            override fun rename(name:String,done:(String?)->Unit)=ask(JSONObject().put("t","rename").put("name",name)) { r ->
                if(r.isSuccess) { keepOwnFacts(me,name=name) }
                done(r.exceptionOrNull()?.let(::words)) }
            override fun saveHandle(handle:String,done:(Result<String>)->Unit)=ask(JSONObject().put("t","set_handle").put("handle",handle)) { r ->
                val kept=r.map { it.optString("handle") }
                kept.onSuccess { h -> keepOwnFacts(me,handle=h) }
                done(kept.recoverCatching { throw Exception(words(it)) }) }
        }
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        var made:com.skammessenger.chats.NativeAccountPage?=null
        made=com.skammessenger.chats.NativeAccountPage.show(owner,source,bottom) { if(accountPage===made) { accountPage=null;accountTicket=null;tabBar?.lit(null) } }
        accountPage=made;accountTicket=ticket
        // A wide window: the page stands on the right in the chat's place, over it; one pane: under the chat.
        tabBar?.raise();notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();if(com.skammessenger.chats.TwoPane.listWidth(activity)<=0) { chatScreen?.raise();groupPanel?.raise();contactCard?.raise() };findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise()
    }
    private var groupPanel:com.skammessenger.chats.NativeGroupPanel?=null
    private fun showGroupPanel(ticket:String,me:String,current:()->Boolean,g:Long,start:String?=null) {
        groupPanel?.close();groupPanel=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        fun <T> onOps(body:()->T):T { val task=java.util.concurrent.FutureTask(body);demand(submitOperation(task),VaultError.UNAVAILABLE)
            return try { task.get(30,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        fun nameOf(account:String):String {
            val c=runCatching { knownContact(ticket,account) }.getOrNull()
            return (c?.nickname?.ifEmpty { c.name } ?: "").ifEmpty { if(c?.handle.isNullOrEmpty())account.take(8)+"…" else "@"+c!!.handle }
        }
        val source=object:com.skammessenger.chats.GroupPanelSource {
            override val me=me
            override val group=g
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-group-panel").apply { isDaemon=true }.start();return true }
            override fun load():com.skammessenger.chats.PanelGroup? = onOps {
                demand(current(),VaultError.LOCKED)
                val view=gateway.groupView(ticket,g) ?: return@onOps null
                val head=view.head
                val ownerName=if(head.owner==me)"" else nameOf(head.owner)
                // This account's own name gives its photo's letter («Вы» stays the row's word; 2026-11-19 the letter read «В»).
                val own=runCatching { ownFacts(me)?.first }.getOrNull().orEmpty()
                com.skammessenger.chats.PanelGroup(view.info?.name ?: if(ownerName.isNotEmpty())activity.getString(R.string.panel_group_of,ownerName) else activity.getString(R.string.panel_title),
                head.owner,head.members.map { com.skammessenger.chats.Invitee(it,if(it==me)own else nameOf(it)) },head.admins.toSet(),head.closed,view.info?.name)
            }
            override fun candidates():List<com.skammessenger.chats.Invitee> {
                val members=onOps { gateway.groupView(ticket,g)?.head?.members?.toSet() ?: emptySet() }
                val out=ArrayList<com.skammessenger.chats.Invitee>();var after:String?=null;var pages=0
                do { val next=onOps { demand(current(),VaultError.LOCKED);val page=gateway.contacts(ticket,after,100)
                        for(c in page.contacts) if(c.added && c.peer!=me && c.peer !in members)
                            out.add(com.skammessenger.chats.Invitee(c.peer,c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else c.peer.take(8)+"…" }))
                        page.nextRecordId }
                    after=next } while(after!=null && ++pages<64)
                // The people this account has chats with too, as «Новая группа» offers them (UI audit 2026-11-04: an account with
                // chats and no contacts read «Все ваши контакты уже в группе» and could add nobody it could create a group with).
                val listed=out.map { it.account }.toHashSet();after=null;pages=0
                do { val next=onOps { demand(current(),VaultError.LOCKED);val page=gateway.chats(ticket,after,100)
                        for(c in page.chats) if(c.peer!=me && c.peer !in members && listed.add(c.peer)) {
                            val k=runCatching { gateway.contact(ticket,c.peer,false) }.getOrNull()
                            out.add(com.skammessenger.chats.Invitee(c.peer,(k?.nickname?.ifEmpty { k.name } ?: "").ifEmpty { if(k?.handle.isNullOrEmpty())c.peer.take(8)+"…" else "@"+k!!.handle })) }
                        page.nextRecordId }
                    after=next } while(after!=null && ++pages<64)
                // A deleted account is offered to no group.
                val gone=deletedNow(ticket,me,out.map { it.account })
                return out.filter { it.account !in gone }.sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale("ru"))) { it.name })
            }
            override fun invite(account:String) { onOps { demand(current(),VaultError.LOCKED);gateway.inviteToGroup(ticket,g,account) } }
            override fun pending():List<com.skammessenger.chats.Invitee> = onOps { demand(current(),VaultError.LOCKED)
                gateway.groupPendingInvitees(ticket,g).map { com.skammessenger.chats.Invitee(it,nameOf(it)) } }
            override fun mutedUntil():Long = onOps { demand(current(),VaultError.LOCKED);gateway.groupChatMarks(ticket,listOf(g))[g]?.muted ?: 0L }
            override fun roster(kind:String,account:String) { onOps { demand(current(),VaultError.LOCKED);gateway.changeGroupRoster(ticket,g,kind,account) } }
            override fun rename(name:String) { onOps { demand(current(),VaultError.LOCKED);gateway.setGroupInfo(ticket,g,name,null,true) } }
            override fun leave() { onOps { demand(current(),VaultError.LOCKED);gateway.leaveGroup(ticket,g) } }
            override fun close() { onOps { demand(current(),VaultError.LOCKED);gateway.closeGroup(ticket,g) } }
            override fun media():List<com.skammessenger.chats.SharedItem> {
                val rows=ArrayList<com.skammessenger.chats.NativeRow>();var after=0L;var guard=0
                while(guard++<50) {
                    val page=onOps { demand(current(),VaultError.LOCKED)
                        NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),g,gateway.groupPage(ticket,g,after,100)) }
                    val messages=page.optJSONArray("messages") ?: org.json.JSONArray()
                    for(i in 0 until messages.length())messages.optJSONObject(i)?.let { com.skammessenger.chats.RowParse.row(it) }?.let { rows.add(it) }
                    val next=page.opt("nextSequence")
                    if(next is Number && messages.length()>0)after=next.toLong() else break
                }
                val texts=com.skammessenger.chats.FoldTexts(activity.getString(R.string.chats_unsupported),activity.getString(R.string.chats_unreadable),
                    activity.getString(R.string.chats_group_invite),{ _,_,_ -> "" },{ _,_ -> "" })
                val head=onOps { gateway.groupView(ticket,g)?.head }
                val moderators=head?.let { setOf(it.owner)+it.admins }.orEmpty()
                val kept=onOps { runCatching { gateway.moderationDecisions(ticket,"group:$g") }.getOrDefault(emptyMap()) }
                val hidden=onOps { runCatching { gateway.hiddenMessages(ticket,"group:$g") }.getOrDefault(emptySet()) }
                return com.skammessenger.chats.SharedMedia.items(com.skammessenger.chats.NativeRowFold.fold(rows,texts,me,group=true,moderators=moderators,kept=kept).messages.filter { it.id !in hidden },
                    activity.getString(R.string.chats_file),activity.getString(R.string.chats_voice_message))
            }
            override fun openMessage(key:String) { if(!current())return;groupPanel?.let { p -> groupPanel=null;p.close() };chatScreen?.focus(key) }
            override fun mediaBytes(id:String,key:String,network:Boolean):ByteArray? {
                val kept=runCatching { onOps { keptMediaBox(ticket,id) } }.getOrNull()
                if(kept!=null) return try { com.skammessenger.chats.ChatMedia.open(kept,key) } finally { kept.fill(0) }
                if(!network)return null
                val token=runCatching { onOps { gateway.mediaToken(ticket) } }.getOrNull()?.first ?: return null
                val server=runCatching { onOps { gateway.scope(ticket).server } }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
                val box=runCatching { com.skammessenger.chats.ChatMedia.download(server,token,id) }.getOrNull() ?: return null
                return try { com.skammessenger.chats.ChatMedia.open(box,key) } finally { box.fill(0) }
            }
            // Invite links: the lane, on the panel's own thread.
            private val links by lazy { groupLinkLane(ticket,me,current) }
            override fun links()=links.links(g)
            override fun createLink(approval:Boolean,expiresAt:Long?,usageLimit:Int?)=links.create(g,approval,expiresAt,usageLimit)
            override fun revokeLink(id:String)=links.revoke(g,id)
            override fun requests()=links.requests(g)
            override fun decide(account:String,approve:Boolean)=links.decide(g,account,approve)
            override fun waiting()=links.waiting(g)
            override fun adminDecide(r:com.skammessenger.chats.GroupJoinRequest,approve:Boolean)=links.adminDecide(g,r,approve)
            override fun nameOf(account:String)=runCatching { onOps { nameOf(account) } }.getOrDefault(account.take(8)+"…")
            override fun permissions():com.skammessenger.chats.PanelPermissions? {
                val p=net().requestNative(me,JSONObject().put("t","get_group_permissions_v2").put("group",g))
                val a=p.optJSONArray("restricted") ?: org.json.JSONArray()
                val rights=adminRightsOf(p);groupAdminRights[g]=rights
                return com.skammessenger.chats.PanelPermissions(p.optBoolean("membersWrite",true),(0 until a.length()).mapNotNull { a.optJSONObject(it) }
                    .associate { it.optString("account") to (if(it.isNull("until"))null else it.optLong("until")) },rights,com.skammessenger.chats.ChatNades.Rules.of(p,null,emptyList()))
            }
            override fun setAdminRights(account:String,rights:Int) {
                val r=net().requestNative(me,JSONObject().put("t","set_group_admin_rights_v2").put("group",g).put("account",account).put("rights",rights))
                demand(r.optString("t")=="group_admin_rights_set_v2",VaultError.INVALID)
                groupAdminRights[g]=(groupAdminRights[g] ?: emptyMap())+(account to rights)
            }
            override fun setMembersWrite(on:Boolean) { net().requestNative(me,JSONObject().put("t","set_group_permissions_v2").put("group",g).put("membersWrite",on)) }
            override fun setNades(enabled:Boolean,cooldown:Int) {
                val r=net().requestNative(me,JSONObject().put("t","set_group_nades_v2").put("group",g).put("enabled",enabled).put("cooldown",cooldown))
                demand(r.optString("t")=="group_nades_set_v2",VaultError.INVALID)
            }
            override fun setNadeMember(account:String,allowed:Boolean) {
                val r=net().requestNative(me,JSONObject().put("t","set_group_nade_member_v2").put("group",g).put("account",account).put("allowed",allowed))
                demand(r.optString("t")=="group_nade_member_set_v2",VaultError.INVALID)
            }
            override fun restrict(account:String,forMs:Long?) { net().requestNative(me,JSONObject().put("t","restrict_group_member_v2").put("group",g).put("account",account).put("forMs",forMs ?: JSONObject.NULL)) }
            override fun share(text:String) { if(!current())return
                runCatching { activity.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND)
                    .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT,text),activity.getString(R.string.link_share))) } }
            override fun photo(key:String)=runCatching { onOps { mirrorPhoto(ticket,me,key) } }.getOrNull()
            override fun page(kind:String,account:String) {
                if(!current())return
                // A member's profile: the native contact card over the panel; «Написать» opens the chat with them.
                if(kind=="profile" && Regex("^[A-Za-z0-9_-]{43}$").matches(account)) {
                    showContactCard(ticket,current,account) { groupPanel?.let { p -> groupPanel=null;p.close() };mountNativeChat(ticket,me,current,peer=account) }
                    return
                }
                // The group's sound natively (the same choices as a contact's).
                if(kind=="notif") { nativeMute(ticket,current,"group:$g") { groupPanel?.soundChanged() };return }
                // The group's shared pots natively.
                if(kind=="pots") { showPots(ticket,me,current,g);return }
                if(kind=="capture") { nativeCapture(ticket,current,g);return }
                if(kind=="photo") { nativeGroupPhoto(ticket,current,g);return }
                if(kind=="clear" || kind=="remove") { groupPanel?.let { p -> groupPanel=null;p.close() }
                    nativeClear(ticket,current,"group",g.toString(),remove=kind=="remove");return }
            }
            override fun changed() {}
        }
        var made:com.skammessenger.chats.NativeGroupPanel?=null
        // The chat under it reads its name and photo again.
        made=com.skammessenger.chats.NativeGroupPanel.show(owner,source,{ if(groupPanel===made)groupPanel=null;chatScreen?.headerChanged() },start)
        groupPanel=made
        nativeCallScreen?.raise();banner?.raise()
    }
    private var createGroup:com.skammessenger.chats.NativeCreateGroup?=null
    /** Main thread: the chat list's compose button natively (2026-10-21; the page's menu of chatlist.js: «Создать группу»,
     * «Добавить контакт»), beside the button, each choice the native screen itself - no round trip through the page. */
    private var composeMenu:com.skammessenger.chats.NativeActionMenu?=null
    private fun showComposeMenu(ticket:String,me:String,current:()->Boolean,anchor:android.view.View?) {
        if(composeMenu!=null || !current())return
        val screen=activity.resources.displayMetrics.widthPixels
        val at=anchor?.takeIf { it.isAttachedToWindow && it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { p ->
            JSONObject().put("x",p[0]).put("y",p[1]+v.height+(4*activity.resources.displayMetrics.density).toInt()).put("w",v.width).put("vw",screen) } }
        val items=org.json.JSONArray()
            .put(JSONObject().put("ref","group").put("label",activity.getString(R.string.compose_group)).put("icon","group"))
            .put(JSONObject().put("ref","contact").put("label",activity.getString(R.string.compose_contact)).put("icon","add-member"))
            // «Избранное», the chat with oneself - notes and forwarded messages.
            .put(JSONObject().put("ref","saved").put("label",activity.getString(R.string.saved_title)).put("icon","bookmark"))
        val source=object:com.skammessenger.chats.ActionMenuSource {
            override fun mirror(done:(JSONObject?)->Unit)=done(JSONObject().put("label",activity.getString(R.string.chats_compose)).put("items",items).apply { if(at!=null)put("at",at) })
            override fun tap(ref:String,label:String) { if(!current())return
                if(ref=="group")showCreateGroup(ticket,me,current) else if(ref=="contact")showFindUser(ticket,me,current)
                else if(ref=="saved")mountNativeChat(ticket,me,current,peer=me) }
            override fun dismissed() {}
            override fun page():IntArray = intArrayOf(0,0,screen)
        }
        var made:com.skammessenger.chats.NativeActionMenu?=null
        made=com.skammessenger.chats.NativeActionMenu.show(activity,source) { if(composeMenu===made)composeMenu=null }
        if(composeMenu==null && made!=null)composeMenu=made
    }
    /** A chat's menu beside its row - the sound, «Очистить
     * историю» and «Удалить чат»; a group this account is in is left and deleted at once, its owner closes it first. */
    private var callHistory:com.skammessenger.chats.NativeCallHistoryScreen?=null
    /** «Недавние звонки» - the calls of every direct chat, read from the last 100 rows
     * of each in this phone's history. */
    /** The calls of [ticket]'s direct chats, newest first (at most 300), for «Недавние звонки»; off Main. */
    private fun callEntries(ticket:String,me:String,current:()->Boolean):List<com.skammessenger.chats.CallEntry> {
        // Every direct chat's peer (the marking pass reads them all once).
        fun allPeers():List<String> {
            val peers=ArrayList<String>();var after:String?=null;var guard=0
            while(guard++<20) {
                val page=NativeDmBridgeWire.chats(ticket,gateway.chats(ticket,after,100))
                val a=page.optJSONArray("chats") ?: break
                for(i in 0 until a.length())a.optJSONObject(i)?.optString("peer")?.takeIf { it.isNotEmpty() }?.let { peers.add(it) }
                val next=page.opt("nextRecordId")
                if(next is String && next.isNotEmpty() && a.length()>0)after=next else break
            }
            return peers
        }
        val texts=com.skammessenger.chats.FoldTexts("","","",{ _,_,_ -> "" },{ _,_ -> "" })
        val scope=gateway.scope(ticket)
        val out=ArrayList<com.skammessenger.chats.CallEntry>()
        // Once the chats' call marks are built (sm_call_index),
        // only the chats with a call are read, newest call first; before that one pass reads them all, as before, and
        // marks each chat it finds a call in - the call records themselves mark their chats from then on.
        val marked=runCatching { com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).raw("sm_call_index")=="1" }
            .getOrDefault(false)
        val CALLS=com.skammessenger.history.NativeHistoryStore.ChatMark.CALLS
        val t0=android.os.SystemClock.elapsedRealtime();var failed=0
        // Marked: the calls' chats straight from their one collection (no chat list, no mark read per chat).
        val read=if(!marked)allPeers() else gateway.callMarks(ticket).filterValues { it>0 }.entries.sortedByDescending { it.value }.map { it.key }
        var whole=true
        // The marking pass reads every chat once (a cap would leave the rest unmarked for good).
        for(p in if(marked)read.take(400) else read) {
            if(!current()) { whole=false;break }
            val page=runCatching { NativeDmBridgeWire.page(ticket,scope,p,gateway.tail(ticket,p,100)) }.getOrNull()
            if(page==null) { whole=false;failed++;continue }
            val messages=page.optJSONArray("messages") ?: continue
            val rows=(0 until messages.length()).mapNotNull { messages.optJSONObject(it)?.let { o -> com.skammessenger.chats.RowParse.row(o) } }
            if(rows.none { it.kind=="call" })continue
            val name=contactLabel(ticket,p) ?: activity.getString(R.string.chats_no_name)
            var newest=0L
            for(m in com.skammessenger.chats.NativeRowFold.fold(rows,texts,me).messages) if(m.isCall && !m.deleted) {
                out.add(com.skammessenger.chats.CallEntry(p,name,m.ts,m.callDirection ?: "out",m.callOutcome.orEmpty(),m.callSeconds))
                newest=maxOf(newest,m.ts) }
            if(!marked && newest>0)runCatching { gateway.setChatMark(ticket,CALLS,p,newest) }.onFailure { whole=false;failed++ }
        }
        android.util.Log.w("SKAM","calls: "+(if(marked)"index" else "marking pass")+", "+read.size+" chats, "+out.size+" calls, "+failed+
            " failed, "+(android.os.SystemClock.elapsedRealtime()-t0)+" ms")
        if(!marked && whole)writeAccountSetting(ticket,current,"sm_call_index") { "1" }
        return out.sortedByDescending { it.ts }.take(300)
    }
    /** The chats' call marks built once after a sign-in, in the background - the first
     * «Недавние звонки» then reads only the chats with a call too. A thread of its own at low priority: the whole pass reads
     * the last 100 messages of every chat (~25 s on the S23), which on the shared lane held everything behind it. */
    private val callMarksStarted=java.util.Collections.synchronizedSet(HashSet<String>())
    private fun markCallsOnce(ticket:String) {
        if(!callMarksStarted.add(ticket))return
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage && runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false) }
        Thread({
            runCatching {
                Thread.sleep(20_000L) // after the start's own work
                val marked=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).raw("sm_call_index")=="1"
                if(current() && !marked)callEntries(ticket,gateway.scope(ticket).account,current)
            }
        },"skam-call-marks").apply { isDaemon=true;priority=Thread.MIN_PRIORITY }.start()
    }
    private fun showCallHistory(ticket:String,me:String,current:()->Boolean) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        callHistory?.close();callHistory=null
        val source=object:com.skammessenger.chats.CallHistorySource {
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            override fun calls():List<com.skammessenger.chats.CallEntry> {
                demand(current(),VaultError.LOCKED)
                return callEntries(ticket,me,current)
            }
            // The tab under the chat stays the one
            // it was opened from - Back comes to it, scrolled where it was.
            override fun openChat(peer:String) { if(current()) { callHistory?.let { c -> callHistory=null;c.close() };mountNativeChat(ticket,me,current,peer=peer) } }
            override fun call(peer:String) { if(current())callPeer(ticket,me,peer) }
        }
        var made:com.skammessenger.chats.NativeCallHistoryScreen?=null
        made=com.skammessenger.chats.NativeCallHistoryScreen.show(owner,source) { if(callHistory===made)callHistory=null }
        callHistory=made;raiseOverCovers()
    }
    /** «Избранное»'s picture: a bookmark on the accent, as its own photo (JPEG bytes, as a person's kept photo is). */
    private fun savedPhoto():ByteArray? = runCatching {
        val side=256;val b=android.graphics.Bitmap.createBitmap(side,side,android.graphics.Bitmap.Config.ARGB_8888)
        val c=android.graphics.Canvas(b);val ui=com.skammessenger.wallet.WalletUi(activity)
        c.drawColor(ui.accent)
        val icon=ui.icon("bookmark",ui.accentInk);val s=side/2;val at=(side-s)/2;icon.setBounds(at,at,at+s,at+s);icon.draw(c)
        java.io.ByteArrayOutputStream().use { o -> b.compress(android.graphics.Bitmap.CompressFormat.JPEG,92,o);b.recycle();o.toByteArray() }
    }.getOrNull()
    private var dmMedia:com.skammessenger.chats.NativeSharedMediaScreen?=null
    /** The open card's «Написать» (its chat opened), for a message «Медиа» shows in the chat. */
    private var contactWrite:(()->Unit)?=null
    /** A direct chat's «Медиа» from the person's card - its photos, files, voice
     * messages and links read from this phone's history, as a group panel's «Медиа». */
    private fun showDmMedia(ticket:String,current:()->Boolean,peer:String) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        dmMedia?.close();dmMedia=null
        val source=object:com.skammessenger.chats.SharedMediaSource {
            override val chatKey="dm:$peer"
            // Read off Main with the media (the vault's work never runs on the UI thread).
            @Volatile private var shownName=activity.getString(R.string.chats_no_name)
            override val name get()=shownName
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            override fun media():List<com.skammessenger.chats.SharedItem> {
                demand(current(),VaultError.LOCKED)
                val me=gateway.scope(ticket).account
                contactLabel(ticket,peer)?.let { shownName=it }
                val rows=ArrayList<com.skammessenger.chats.NativeRow>();var after=0L;var guard=0
                while(guard++<50) {
                    val page=NativeDmBridgeWire.page(ticket,gateway.scope(ticket),peer,gateway.page(ticket,peer,after,100))
                    val messages=page.optJSONArray("messages") ?: org.json.JSONArray()
                    for(i in 0 until messages.length())messages.optJSONObject(i)?.let { com.skammessenger.chats.RowParse.row(it) }?.let { rows.add(it) }
                    val next=page.opt("nextSequence")
                    if(next is Number && messages.length()>0)after=next.toLong() else break
                }
                val texts=com.skammessenger.chats.FoldTexts(activity.getString(R.string.chats_unsupported),activity.getString(R.string.chats_unreadable),
                    activity.getString(R.string.chats_group_invite),{ _,_,_ -> "" },{ _,_ -> "" })
                val hidden=runCatching { gateway.hiddenMessages(ticket,"dm:$peer") }.getOrDefault(emptySet())
                val cleared=runCatching { gateway.chatMarks(ticket,listOf(peer),listOf(NativeHistoryStore.ChatMark.CLEARED))[NativeHistoryStore.ChatMark.CLEARED]?.get(peer) }.getOrNull() ?: 0L
                return com.skammessenger.chats.SharedMedia.items(com.skammessenger.chats.NativeRowFold.fold(rows,texts,me).messages.filter { it.id !in hidden && it.ts>cleared },
                    activity.getString(R.string.chats_file),activity.getString(R.string.chats_voice_message))
            }
            override fun mediaBytes(id:String,key:String,network:Boolean):ByteArray? {
                val kept=runCatching { keptMediaBox(ticket,id) }.getOrNull()
                if(kept!=null) return try { com.skammessenger.chats.ChatMedia.open(kept,key) } finally { kept.fill(0) }
                if(!network)return null
                val token=runCatching { gateway.mediaToken(ticket) }.getOrNull()?.first ?: return null
                val server=runCatching { gateway.scope(ticket).server }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
                val box=runCatching { com.skammessenger.chats.ChatMedia.download(server,token,id) }.getOrNull() ?: return null
                return try { com.skammessenger.chats.ChatMedia.open(box,key) } finally { box.fill(0) }
            }
            override fun openMessage(key:String) { if(!current())return
                dmMedia?.let { m -> dmMedia=null;m.close() };contactCard?.close()
                if(chatScreenKey=="dm:$peer")chatScreen?.focus(key) else { contactWrite?.invoke();linkMain.post { if(chatScreenKey=="dm:$peer")chatScreen?.focus(key) } } }
        }
        var made:com.skammessenger.chats.NativeSharedMediaScreen?=null
        made=com.skammessenger.chats.NativeSharedMediaScreen.show(owner,source) { if(dmMedia===made)dmMedia=null }
        dmMedia=made;raiseOverCovers()
    }
    /** What a list row adds to its menu - pinning, the archive, «Отметить прочитанным». */
    private class ChatMenuExtras(val pinned:Boolean,val archived:Boolean,val unread:Boolean,val newest:Long,val changed:()->Unit)
    /** This account's pinned and archived chats (its encrypted settings, «nk_chat_org»). Any thread. */
    private fun chatOrg(ticket:String)=com.skammessenger.chats.ChatOrg.of(runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).optJSONObject("nk_chat_org") } }.getOrNull())
    /** [key] pinned, unpinned, archived or brought back ([action]); [done] on the main thread once kept. */
    private fun organizeChat(ticket:String,current:()->Boolean,key:String,action:String,done:()->Unit) {
        if(!submitOperation(Runnable {
            val ok=runCatching { demand(current(),VaultError.LOCKED)
                val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
                val next=com.skammessenger.chats.ChatOrg.of(all.optJSONObject("nk_chat_org")).apply(key,action,System.currentTimeMillis())
                all.put("nk_chat_org",next.toJson());gateway.putUiSettings(ticket,all.toString());settingsCache=null }.isSuccess
            linkMain.post { if(!current())return@post
                if(ok)done() else com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.chat_org_failed),long=true) }
        }))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.chat_org_failed),long=true)
    }
    /** «Отметить прочитанным» from the list: the chat's seen mark moved to its newest message [at] (and, in a direct chat, the
     * read receipt sent, as opening it does). */
    private fun markChatRead(ticket:String,current:()->Boolean,key:String,at:Long,done:()->Unit) {
        if(at<=0L)return done()
        submitOperation(Runnable {
            runCatching { demand(current(),VaultError.LOCKED)
                if(key.startsWith("dm:")) { val peer=key.removePrefix("dm:");gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.SEEN,peer,at);sendRead(ticket,peer,at) }
                else key.removePrefix("group:").toLongOrNull()?.let { gateway.setGroupChatMark(ticket,it,NativeHistoryStore.ChatMark.SEEN,at) } }
            linkMain.post { if(current())done() }
        })
    }
    private fun showChatMenu(ticket:String,current:()->Boolean,key:String,muted:Boolean,anchor:android.view.View,extras:ChatMenuExtras?=null) {
        if(composeMenu!=null)return
        val group=if(key.startsWith("group:"))key.removePrefix("group:").toLongOrNull() ?: return else null
        val peer=if(group==null)key.removePrefix("dm:") else null
        val screen=activity.resources.displayMetrics.widthPixels
        val at=anchor.takeIf { it.isAttachedToWindow && it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { p ->
            JSONObject().put("x",p[0]+v.width/2).put("y",p[1]+v.height/2).put("w",v.width/2).put("vw",screen) } }
        // A group's place in it is read first: a member leaves, its owner closes, a closed or left one only goes.
        if(!submitOperation(Runnable {
            val head=if(group!=null)runCatching { gateway.groupView(ticket,group)?.head }.getOrNull() else null
            val me=runCatching { gateway.scope(ticket).account }.getOrNull()
            val member=head!=null && !head.closed && me in head.members
            val owner=member && head?.owner==me
            linkMain.post {
                if(!current() || composeMenu!=null)return@post
                val items=org.json.JSONArray()
                fun item(ref:String,label:Int,icon:String,danger:Boolean=false)=items.put(JSONObject().put("ref",ref).put("label",activity.getString(label)).put("icon",icon).put("danger",danger))
                if(extras!=null) {
                    if(!extras.archived)item(if(extras.pinned)"unpin" else "pin",if(extras.pinned)R.string.chat_menu_unpin else R.string.chat_menu_pin,if(extras.pinned)"pin-off" else "pin")
                    item(if(extras.archived)"unarchive" else "archive",if(extras.archived)R.string.chat_menu_unarchive else R.string.chat_menu_archive,if(extras.archived)"unarchive" else "archive")
                    if(extras.unread)item("read",R.string.chat_menu_read,"read")
                }
                item("mute",if(muted)R.string.chat_menu_sound_on else R.string.chat_menu_sound_off,if(muted)"bell" else "bell-off")
                if(group==null || member)item("clear",R.string.chat_menu_clear,"cross")
                when {
                    group==null -> item("delete",R.string.chat_menu_delete,"trash",true)
                    owner -> item("close",R.string.chat_menu_close_group,"trash",true)
                    member -> item("leave",R.string.chat_menu_leave_delete,"trash",true)
                    else -> item("remove",R.string.chat_menu_delete,"trash",true)
                }
                val source=object:com.skammessenger.chats.ActionMenuSource {
                    override fun mirror(done:(JSONObject?)->Unit)=done(JSONObject().put("label",activity.getString(R.string.chat_menu)).put("items",items).apply { if(at!=null)put("at",at) })
                    override fun tap(ref:String,label:String) {
                        if(!current())return
                        when(ref) {
                            "pin","unpin","archive","unarchive" -> organizeChat(ticket,current,key,ref) { extras?.changed?.invoke() }
                            "read" -> extras?.let { e -> markChatRead(ticket,current,key,e.newest) { e.changed() } }
                            "mute" -> nativeMute(ticket,current,key) { extras?.changed?.invoke() }
                            "clear" -> nativeClear(ticket,current,if(group!=null)"group" else "dm",group?.toString() ?: peer!!,remove=false)
                            "delete","remove" -> nativeClear(ticket,current,if(group!=null)"group" else "dm",group?.toString() ?: peer!!,remove=true)
                            "leave" -> if(group!=null)leaveAndDelete(ticket,current,group,closing=false)
                            "close" -> if(group!=null)leaveAndDelete(ticket,current,group,closing=true)
                        }
                    }
                    override fun dismissed() {}
                    override fun page():IntArray = intArrayOf(0,0,screen)
                }
                var made:com.skammessenger.chats.NativeActionMenu?=null
                made=com.skammessenger.chats.NativeActionMenu.show(activity,source) { if(composeMenu===made)composeMenu=null }
                if(composeMenu==null && made!=null)composeMenu=made
            }
        }))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true)
    }
    /** A direct chat's «⋮» - «Очистить историю», «Заблокировать» (or «Разблокировать»),
     * «Пожаловаться» and «Удалить диалог». */
    private fun showDmChatMenu(ticket:String,current:()->Boolean,peer:String,anchor:android.view.View,self:Boolean=false) {
        if(composeMenu!=null)return
        val screen=activity.resources.displayMetrics.widthPixels
        val at=anchor.takeIf { it.isAttachedToWindow && it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { p ->
            JSONObject().put("x",p[0]).put("y",p[1]+v.height+(4*activity.resources.displayMetrics.density).toInt()).put("w",v.width).put("vw",screen) } }
        val blocked=nativeBlocked?.contains(peer)==true
        val items=org.json.JSONArray()
        fun item(ref:String,label:Int,icon:String,danger:Boolean=false)=items.put(JSONObject().put("ref",ref).put("label",activity.getString(label)).put("icon",icon).put("danger",danger))
        // The chat's search first.
        item("search",R.string.chat_find,"search")
        if(chatScreen?.ttlAllowed()==true)item("ttl",R.string.ttl_title,"clock")
        item("clear",R.string.chat_menu_clear,"cross")
        // «Избранное» (the chat with oneself, [self]): no one to block or report.
        if(!self)item("block",if(blocked)R.string.contact_unblock else R.string.contact_block,"lock")
        if(!self)item("report",R.string.contact_report,"shield")
        item("delete",R.string.chat_menu_delete,"trash",true)
        val source=object:com.skammessenger.chats.ActionMenuSource {
            override fun mirror(done:(JSONObject?)->Unit)=done(JSONObject().put("label",activity.getString(R.string.chat_menu)).put("items",items).apply { if(at!=null)put("at",at) })
            override fun tap(ref:String,label:String) {
                if(!current())return
                when(ref) {
                    "search" -> chatScreen?.startSearch()
                    "ttl" -> chatScreen?.askTtl()
                    "clear" -> nativeClear(ticket,current,"dm",peer,remove=false)
                    "delete" -> nativeClear(ticket,current,"dm",peer,remove=true)
                    "block" -> nativeBlock(ticket,current,peer)
                    "report" -> nativeReport(ticket,current,peer)
                }
            }
            override fun dismissed() {}
            override fun page():IntArray = intArrayOf(0,0,screen)
        }
        var made:com.skammessenger.chats.NativeActionMenu?=null
        made=com.skammessenger.chats.NativeActionMenu.show(activity,source) { if(composeMenu===made)composeMenu=null }
        if(composeMenu==null && made!=null)composeMenu=made
    }
    /** A group chat's «⋮» - its management (the panel), the sound, «Очистить историю» and leaving. */
    private fun showGroupChatMenu(ticket:String,me:String,current:()->Boolean,group:Long,anchor:android.view.View) {
        if(composeMenu!=null)return
        val screen=activity.resources.displayMetrics.widthPixels
        val at=anchor.takeIf { it.isAttachedToWindow && it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { p ->
            JSONObject().put("x",p[0]).put("y",p[1]+v.height+(4*activity.resources.displayMetrics.density).toInt()).put("w",v.width).put("vw",screen) } }
        if(!submitOperation(Runnable {
            val head=runCatching { gateway.groupView(ticket,group)?.head }.getOrNull()
            val member=head!=null && !head.closed && me in head.members
            val owner=member && head?.owner==me
            val muted=runCatching { (gateway.groupChatMarks(ticket,listOf(group))[group]?.muted ?: 0L).let { it==-1L || it>System.currentTimeMillis() } }.getOrDefault(false)
            linkMain.post {
                if(!current() || composeMenu!=null)return@post
                val items=org.json.JSONArray()
                fun item(ref:String,label:Int,icon:String,danger:Boolean=false)=items.put(JSONObject().put("ref",ref).put("label",activity.getString(label)).put("icon",icon).put("danger",danger))
                item("search",R.string.chat_find,"search")
                item("panel",R.string.chat_menu_manage,"settings")
                item("mute",if(muted)R.string.chat_menu_sound_on else R.string.chat_menu_sound_off,if(muted)"bell" else "bell-off")
                if(member && chatScreen?.ttlAllowed()==true)item("ttl",R.string.ttl_title,"clock")
                // The plan's native gaps: the group's shared pots from the chat itself.
                if(member && Store.testnet(activity))item("pots",R.string.pot_title,"wallet") // the Nile pots: not in Play (К2)
                if(member)item("clear",R.string.chat_menu_clear,"cross")
                when {
                    owner -> item("close",R.string.chat_menu_close_group,"trash",true)
                    member -> item("leave",R.string.chat_menu_leave_delete,"trash",true)
                    else -> item("remove",R.string.chat_menu_delete,"trash",true)
                }
                val source=object:com.skammessenger.chats.ActionMenuSource {
                    override fun mirror(done:(JSONObject?)->Unit)=done(JSONObject().put("label",activity.getString(R.string.chat_menu)).put("items",items).apply { if(at!=null)put("at",at) })
                    override fun tap(ref:String,label:String) {
                        if(!current())return
                        when(ref) {
                            "search" -> chatScreen?.startSearch()
                            "ttl" -> chatScreen?.askTtl()
                            "panel" -> showGroupPanel(ticket,me,current,group)
                            "pots" -> showPots(ticket,me,current,group)
                            "mute" -> nativeMute(ticket,current,"group:$group") { }
                            "clear" -> nativeClear(ticket,current,"group",group.toString(),remove=false)
                            "remove" -> nativeClear(ticket,current,"group",group.toString(),remove=true)
                            "leave" -> leaveAndDelete(ticket,current,group,closing=false)
                            "close" -> leaveAndDelete(ticket,current,group,closing=true)
                        }
                    }
                    override fun dismissed() {}
                    override fun page():IntArray = intArrayOf(0,0,screen)
                }
                var made:com.skammessenger.chats.NativeActionMenu?=null
                made=com.skammessenger.chats.NativeActionMenu.show(activity,source) { if(composeMenu===made)composeMenu=null }
                if(composeMenu==null && made!=null)composeMenu=made
            }
        }))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true)
    }
    /** Each group's administrators' rights as last read from the server (absent: every right). */
    private val groupAdminRights=java.util.concurrent.ConcurrentHashMap<Long,Map<String,Int>>()
    private fun adminRightsOf(p:JSONObject):Map<String,Int> {
        val o=p.optJSONObject("adminRights") ?: return emptyMap()
        return o.keys().asSequence().associateWith { o.optInt(it,com.skammessenger.chats.GroupRights.ALL) and com.skammessenger.chats.GroupRights.ALL }
    }
    /** The group's owner and the administrators holding [right] (the text thread). */
    private fun holders(ticket:String,g:Long,right:Int):Set<String> {
        val h=gateway.groupView(ticket,g)?.head ?: return emptySet()
        val rights=groupAdminRights[g]
        return (listOf(h.owner)+h.admins).filter { com.skammessenger.chats.GroupRights.may(it,h.owner,h.admins,rights,right) }.toSet()
    }
    /** A group left ([closing]: closed by its owner) and its chat deleted from this phone, after one question. */
    private fun leaveAndDelete(ticket:String,current:()->Boolean,group:Long,closing:Boolean) {
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val d=android.app.AlertDialog.Builder(activity)
            .setTitle(if(closing)R.string.panel_close_title else R.string.chat_menu_leave_title)
            .setMessage(if(closing)R.string.chat_menu_close_text else R.string.chat_menu_leave_text)
            .setNegativeButton(activity.getString(R.string.group_new_cancel),null)
            .setPositiveButton(if(closing)R.string.chat_menu_close_group else R.string.chat_menu_leave_delete) { _,_ ->
                submitOperation(Runnable {
                    val r=runCatching { demand(current(),VaultError.LOCKED)
                        if(closing)gateway.closeGroup(ticket,group) else gateway.leaveGroup(ticket,group) }
                    linkMain.post {
                        if(!current())return@post
                        if(r.isFailure) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true);return@post }
                        clearNow(ticket,current,group,group.toString(),remove=true)
                    }
                })
            }.create()
        com.skammessenger.ScreenCapturePolicy.follow(activity,d.window);joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
    }
    private fun showCreateGroup(ticket:String,me:String,current:()->Boolean) {
        createGroup?.close();createGroup=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        fun <T> onOps(body:()->T):T { val task=java.util.concurrent.FutureTask(body);demand(submitOperation(task),VaultError.UNAVAILABLE)
            return try { task.get(30,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        fun <T> onOpsFirst(body:()->T):T { val task=java.util.concurrent.FutureTask(body);demand(submitFirst(task),VaultError.UNAVAILABLE)
            return try { task.get(30,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        val source=object:com.skammessenger.chats.CreateGroupSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-new-group").apply { isDaemon=true }.start();return true }
            // As the page: this account's contacts and the people it has chats with, by the name this phone shows.
            // One operations task per page (review 2026-10-21): the text thread's sends and receipts go on between them.
            override fun people():List<com.skammessenger.chats.Invitee> {
                val names=LinkedHashMap<String,String>()
                var after:String?=null;var pages=0
                do { val next=onOps { demand(current(),VaultError.LOCKED);val page=gateway.contacts(ticket,after,100)
                        for(c in page.contacts) if(c.added && c.peer!=me)names[c.peer]=c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else c.peer.take(8)+"…" }
                        page.nextRecordId }
                    after=next } while(after!=null && ++pages<64)
                after=null;pages=0
                do { val next=onOps { demand(current(),VaultError.LOCKED);val page=gateway.chats(ticket,after,100)
                        for(c in page.chats) if(c.peer!=me && c.peer !in names) {
                            val k=runCatching { gateway.contact(ticket,c.peer,false) }.getOrNull()
                            names[c.peer]=(k?.nickname?.ifEmpty { k.name } ?: "").ifEmpty { if(k?.handle.isNullOrEmpty())c.peer.take(8)+"…" else "@"+k!!.handle } }
                        page.nextRecordId }
                    after=next } while(after!=null && ++pages<64)
                // A deleted account is offered to no new group.
                val gone=deletedNow(ticket,me,names.keys)
                return names.entries.filter { it.key !in gone }.map { com.skammessenger.chats.Invitee(it.key,it.value) }.sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale("ru"))) { it.name })
            }
            // The person waits on these - ahead of the queued
            // background work (the list's passes, the intake), as an opening chat's reads.
            override fun create(requestId:String,name:String):Long = onOpsFirst { demand(current(),VaultError.LOCKED);gateway.createGroup(ticket,requestId,name).group }
            override fun invite(group:Long,account:String) { onOpsFirst { demand(current(),VaultError.LOCKED);gateway.inviteToGroup(ticket,group,account) } }
            // No page: the new group's chat opens natively, as the page then did.
            override fun created(group:Long) { if(!current())return;if(session!=null)mountNativeChat(ticket,me,current,group=group) }
            override fun photo(account:String)=runCatching { onOps { gateway.profilePhotoBytes(ticket,account) } }.getOrNull()
        }
        var made:com.skammessenger.chats.NativeCreateGroup?=null
        made=com.skammessenger.chats.NativeCreateGroup.show(owner,source) { if(createGroup===made)createGroup=null }
        createGroup=made
        nativeCallScreen?.raise();banner?.raise()
    }
    private var findUser:com.skammessenger.chats.NativeFindUser?=null
    /** Main: [text] holds an invite link to this account's server - «Вступить в группу?», then the request (GroupLinkLane.join):
     * the group appears once its owner's phone adds this account; the page accepts that invitation as one this account asked
     * for (groupRequested). True when [text] was such a link. */
    private fun openGroupLink(ticket:String,me:String,current:()->Boolean,text:String):Boolean {
        if(!current())return false
        val server=runCatching { gateway.scope(ticket).server }.getOrNull() ?: return false
        val token=com.skammessenger.chats.GroupLinkFormat.token(text,server) ?: return false
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.join_title)).setMessage(activity.getString(R.string.join_text))
            .setNegativeButton(activity.getString(R.string.group_new_cancel),null)
            .setPositiveButton(activity.getString(R.string.join_go)) { _,_ ->
                Thread({
                    val r=runCatching { groupLinkLane(ticket,me,current).join(token) }
                    linkMain.post {
                        if(!current())return@post
                        val words=r.fold({ (group,status) ->
                            if(status=="member") { mountNativeChat(ticket,me,current,group=group);R.string.join_member }
                            else { if(session!=null)keepGroupRequested(ticket,current,group);R.string.join_sent }
                        },{ e -> when((e as? com.skammessenger.chats.GroupLinkRefusal)?.code) {
                            null -> R.string.join_failed;"Too many requests" -> R.string.join_many;else -> R.string.join_unavailable } })
                        com.skammessenger.chats.AppNotice.show(activity,activity.getString(words),long=true)
                    }
                },"skam-group-join").apply { isDaemon=true }.start()
            }.create()
        joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
        return true
    }
    private var joinDialog:android.app.AlertDialog?=null
    private var notificationsScreen:com.skammessenger.chats.NativeNotificationsScreen?=null
    /** Main thread: Android's question for showing notifications (13+), or the app's notification settings when it will not be
     * asked (below 13, or refused for good); [done] true granted, false refused, null sent to the settings. */
    /** Android 13+: the system's own question, once on this phone (review 2026-10-26: never its settings page by itself, never
     * at every opening). Below 13 nothing is asked. */
    private fun askNotificationsOnce() {
        if(android.os.Build.VERSION.SDK_INT<33 || notificationsPermitted())return
        val prefs=context.getSharedPreferences("skam_notifications",android.content.Context.MODE_PRIVATE)
        if(prefs.getBoolean("asked",false))return
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        prefs.edit().putBoolean("asked",true).apply()
        SystemPickerHandoff.begin(this@NativeTextPlugin,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
            launcher=owner.activityResultRegistry.register("skam-notifications-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { _ -> ending.end();launcher?.unregister() }
            try { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch(_:Throwable) { ending.end();launcher.unregister() }
        }
    }
    /** Whether a closed SKAM can be woken by push for [account] here: Firebase is in this build and the account holds the
     * phone's push route (registered with a Firebase token) - else the always-on connection is what brings messages. */
    private fun pushPossible(account:String):Boolean = runCatching {
        com.google.firebase.FirebaseApp.getApps(context).isNotEmpty() && NativePushNames.route(context,account)!=null
    }.getOrDefault(false)
    private fun requestNotificationPermission(done:(Boolean?)->Unit) {
        if(notificationsPermitted()) { done(true);return }
        val owner=activity as? androidx.activity.ComponentActivity
        if(owner==null) { done(false);return }
        val settings={ runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,activity.packageName).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
        // Below Android 13 there is no question to ask: notifications turned off are turned on in the settings.
        if(android.os.Build.VERSION.SDK_INT<33) { settings();done(null);return }
        SystemPickerHandoff.begin(this@NativeTextPlugin,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
            launcher=owner.activityResultRegistry.register("skam-notifications-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
                ending.end();launcher?.unregister()
                if(!ok && !owner.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)) { settings();done(null) }
                // Granted, yet the app's notifications are off in Android (review 2026-10-23): its settings open, nothing is said.
                else if(ok && !notificationsPermitted()) { settings();done(null) }
                else done(notificationsPermitted())
            }
            try { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch(_:Throwable) { ending.end();launcher.unregister();done(notificationsPermitted()) }
        }
    }
    private fun notificationsPermitted()=androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (android.os.Build.VERSION.SDK_INT<33 || androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.POST_NOTIFICATIONS)==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
    /** Main thread: Settings → «Уведомления» natively (chats/NativeNotificationsScreen). */
    private fun showNotifications(ticket:String,current:()->Boolean) {
        notificationsScreen?.close();notificationsScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.NotificationsSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-notif-settings").apply { isDaemon=true }.start();return true }
            override fun state():com.skammessenger.chats.NotificationsState {
                val ui=com.skammessenger.chats.AccountUiSettings.of(onOperations { demand(current(),VaultError.LOCKED);gateway.uiSettingsText(ticket) })
                // Review 2026-10-26: push is on by itself now - whether it works here decides the always-on connection's row.
                val push=runCatching { onOperations { gateway.pushChoice(ticket).on } }.getOrNull()?.let { it && pushPossible(gateway.scope(ticket).account) }
                return com.skammessenger.chats.NotificationsState(notificationsPermitted(),push,KeepAlive.enabled(context),ui.showContent(),
                    ui.messageSound(),ui.callSound(),ui.snoozeUntil())
            }
            override fun requestPermission(done:(Boolean?)->Unit)=requestNotificationPermission(done)
            override fun setPush(on:Boolean) { onOperations { demand(current(),VaultError.LOCKED);gateway.setPushChoice(ticket,on) } }
            override fun setKeepAlive(on:Boolean):Boolean { KeepAlive.set(context,on);return KeepAlive.enabled(context) }
            override fun setChoice(name:String,on:Boolean) {
                if(!current() || name !in setOf("showContent","msgSound","callSound"))return
                // Kept here (the page's notifications.js saveNotifSettings shape); the preview key follows the text choice.
                writeAccountSetting(ticket,current,"sm_notif_settings",{ ok -> if(ok && name=="showContent" && current())
                    submitOperation(Runnable { if(current())runCatching { gateway.pushSettingsChanged(ticket) } }) }) { old ->
                    com.skammessenger.chats.AccountUiSettings.notificationChoice(old,name,on) }
            }
            // As the page's applySnoozeChoice: on, a number of minutes from now, or until turned on (-1).
            override fun setSnooze(value:String) {
                if(!current() || value !in setOf("on","60","480","1440","-1"))return
                val until=when(value) { "on" -> null;"-1" -> -1L;else -> System.currentTimeMillis()+value.toLong()*60_000L }
                writeAccountSetting(ticket,current,"sm_snooze_until") { until?.toString() ?: "null" }
            }
        }
        var made:com.skammessenger.chats.NativeNotificationsScreen?=null
        made=com.skammessenger.chats.NativeNotificationsScreen.show(owner,source) { if(notificationsScreen===made)notificationsScreen=null }
        notificationsScreen=made;raiseOverCovers()
    }
    private var languageDialog:android.app.AlertDialog?=null
    /** Main thread: Settings → «Язык» natively: one list of every language (UI audit F-21: no page for one row). */
    /** The page's languages (i18n.js LANGUAGES), for «Язык» with no page («Без WebView»). */
    internal val appLanguages=listOf("ru" to "Русский","en" to "English","uk" to "Українська","be" to "Беларуская","bg" to "Български",
        "bs" to "Bosanski","ca" to "Català","cs" to "Čeština","da" to "Dansk","de" to "Deutsch","et" to "Eesti","es" to "Español",
        "fr" to "Français","hr" to "Hrvatski","it" to "Italiano","lv" to "Latviešu","lt" to "Lietuvių","hu" to "Magyar","mk" to "Македонски",
        "nl" to "Nederlands","nb" to "Norsk","pl" to "Polski","pt" to "Português","ro" to "Română","sq" to "Shqip","sk" to "Slovenčina",
        "sl" to "Slovenščina","sr" to "Српски","fi" to "Suomi","sv" to "Svenska").filter { AppLanguage.russian || it.first!="ru" }
    private fun pickLanguage(current:()->Boolean) {
        // With no page the app's own language is chosen here (the page keeps its own choice for its next start); SKAM starts
        // again in it, as the page reloads in its new language (every screen drawn anew).
        if(session!=null) {
            val now=runCatching { activity.resources.configuration.locales[0].language }.getOrDefault("en")
            showLanguages(appLanguages.map { it.first },appLanguages.map { it.second },now,current) { code ->
                if(code==now)return@showLanguages
                // The activity
                // takes the locale itself (configChanges), so the screens are drawn anew in it, as a theme change does.
                languagePickedAt=android.os.SystemClock.elapsedRealtime()
                AppLanguage.apply(activity,code)
                linkMain.postDelayed({ if(current())relanguage(current) else restartApp() },250) }
            return
        }
        Unit // (the page's list went with the page)
    }
    /** Main: «Язык» as a list with [now] ticked; [chosen] gets the code picked. */
    private fun showLanguages(codes:List<String>,labels:List<String>,now:String,current:()->Boolean,chosen:(String)->Unit) {
        val ui=com.skammessenger.wallet.WalletUi(activity)
        languageDialog?.dismiss()
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.settings_language))
            .setSingleChoiceItems(labels.toTypedArray(),codes.indexOf(now)) { dialog,i -> dialog.dismiss();if(current())chosen(codes[i]) }.create()
        d.setOnDismissListener { if(languageDialog===d)languageDialog=null }
        languageDialog=d;ui.showSteady(d)
        // The list opens at its top when the chosen language is among the first ones (2026-11-19: English chosen, the list
        // scrolled so that «Русский» above it was out of sight); a language far down is still scrolled to.
        val at=codes.indexOf(now)
        if(at in 0..7)d.listView?.post { runCatching { d.listView?.setSelection(0) } }
    }
    /** Main: what must stay over a settings cover just mounted (a sheet, the minimised call, the banner). */
    private fun raiseOverCovers() { nativeCallScreen?.raise();banner?.raise() }
    private fun closeSettingsCovers() {
        notificationsScreen?.close();notificationsScreen=null;dataScreen?.close();dataScreen=null;privacyScreen?.close();privacyScreen=null
        aboutScreen?.close();aboutScreen=null;helpScreen?.close();helpScreen=null;backupScreen?.close();backupScreen=null;appearanceScreen?.close();appearanceScreen=null;adminScreen?.close();adminScreen=null;spacesScreen?.close();spacesScreen=null;financeScreen?.close();financeScreen=null;securityScreen?.close();securityScreen=null;languageDialog?.dismiss();languageDialog=null;potsScreen?.close();potsScreen=null
    }
    /** Main: a question for the page's ASK table: with no page nobody answers, [done] gets null (it waited up to 10 s for
     * that before, TECH-AUDIT-2026-11-24). Only the «no native session» branches ask. */
    @Suppress("UNUSED_PARAMETER")
    private fun pageAsk(name:String,arg:Any?,current:()->Boolean,limitMs:Long=20_000,done:(JSONObject?)->Unit) { linkMain.post { done(null) } }
    private var securityScreen:com.skammessenger.chats.NativeSecurityScreen?=null
    private var securityWarmAt=0L
    /** Main, no page: what guards the account - the code, the fingerprint, auto-lock, hiding - is read while «Настройки» is shown,
     * so «Безопасность» opens with it at once and reads it again behind. Kept in memory only (NativeSecurityScreen, dropped
     * with the lock): a hidden account leaves no mark on the disk. */
    private fun warmSecurity(ticket:String,current:()->Boolean) {
        val ns=session ?: return;val main=activity as? MainActivity ?: return
        if(securityScreen!=null || (securityWarming && android.os.SystemClock.elapsedRealtime()-securityWarmAt<15_000L))return
        val account=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val now=android.os.SystemClock.elapsedRealtime()
        if(com.skammessenger.chats.NativeSecurityScreen.known(account) && now-securityWarmAt<60_000)return
        // The five reads (roomForAccount ~1 s of the shared lane) went
        // out at every showing, three batches for three quick looks. Now one at a time, and only once «Настройки» has stood
        // shown a moment - a quick look at it asks nothing.
        securityWarming=true;securityWarmAt=now
        linkMain.postDelayed({
            if(!current() || securityScreen!=null || settingsHome?.tabOn()!=true) { securityWarming=false;return@postDelayed }
            securityWarmAt=android.os.SystemClock.elapsedRealtime()
            NoPageSecurity(main,ns,::restartSession).facts { r -> securityWarming=false
                if(!current() || securityScreen!=null)return@facts
                r.optJSONObject("v")?.takeIf { r.optBoolean("ok") }?.let { com.skammessenger.chats.NativeSecurityScreen.keep(account,it) } }
        },1_500L) // «a moment»: longer than a quick look, shorter than reaching for «Безопасность»
    }
    /** A security prefetch is out (Main). */
    private var securityWarming=false
    /** Main thread: Settings → «Безопасность» natively (chats/NativeSecurityScreen); the codes, hiding, sign-out and deletion
     * are the page's flows, the phones of the account native. */
    /** The «Безопасность» source; «Приватность» drives its hiding and screenshot rows with the same one.
     * [up]: the screen asking is still open. */
    private fun securitySource(ticket:String,current:()->Boolean,up:()->Boolean):com.skammessenger.chats.SecuritySource {
        fun <T> onOps(body:()->T):T { val task=java.util.concurrent.FutureTask { demand(current(),VaultError.LOCKED);body() }
            demand(submitOperation(task),VaultError.UNAVAILABLE)
            try { return task.get(60,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        val account=runCatching { gateway.scope(ticket).account }.getOrNull().orEmpty()
        // No page: the facts, the auto-lock and the code flows natively (NoPageSecurity).
        val noPage=session?.let { ns -> (activity as? MainActivity)?.let { NoPageSecurity(it,ns,::restartSession) } }
        return object:com.skammessenger.chats.SecuritySource {
            override val me=account
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-security-settings").apply { isDaemon=true }.start();return true }
            override fun away(months:Int?):Int?=runCatching {
                demand(current(),VaultError.LOCKED)
                val r=net().requestNative(account,if(months==null)JSONObject().put("t","get_account_away") else JSONObject().put("t","set_account_away").put("months",months))
                r.optInt("months",0).takeIf { it==1 || it==3 || it==6 }
            }.getOrNull()
            // Polled only while this screen is up (review 2026-10-21).
            override fun ask(name:String,arg:Any?,done:(JSONObject?)->Unit) {
                // The switch reads and writes the vault off Main.
                if(name=="fastIntake" || name=="setFastIntake") {
                    Thread({ val r=runCatching { fastIntake(ticket,account,name,arg) }.getOrElse { JSONObject().put("ok",false) }
                        activity.runOnUiThread { done(r) } },"skam-fast-intake").apply { isDaemon=true }.start()
                    return
                }
                // No page: only an account without a code starts so - its facts are fixed (native-security.js
                // securityFacts for a device account), and the app-wide screenshot switch is the native policy's own.
                if(noPage!=null) { when(name) { "securityFacts" -> noPage.facts(done);"setAutoLock" -> noPage.setAutoLock(arg,done);else -> done(securityNoPage(name,arg)) };return }
                if(session!=null) { done(securityNoPage(name,arg));return }
                pageAsk(name,arg,{ current() && up() },done=done)
            }
            override fun action(name:String) {
                if(!current())return
                // «Выйти из аккаунта?» asked natively (the page's sheet came through the mirror); the page signs out after it.
                if(name=="logout")return // No sign-out any more.
                // No page: «Удалить аккаунт» opens its own native screen (its one confirmation), as safety.js
                // prepareDeleteAccount did for a V2 account - only on the line.
                val ns=session
                // «Выйти на этом телефоне» - the native erase screen (its own confirmation), this phone only.
                if(ns!=null && name=="erase") {
                    ns.entryDirect("signOutHere",{ p,c,t -> p.signOutHereDirect(c,t) }) { r -> r.onFailure { toastNoPage(R.string.no_page_sign_out_failed) } };return
                }
                if(ns!=null && name=="delete") {
                    if(!NetPlugin.signedIn()) { toastNoPage(R.string.no_page_offline);return }
                    ns.entryDirect("deleteAccount",{ p,c,t -> p.deleteAccountDirect(c,t) }) { r -> r.onFailure { toastNoPage(R.string.no_page_delete_failed) } };return
                }
                if(noPage!=null) { noPage.action(name);return }
            }
            override fun phones()=onOps { gateway.ownDevices(ticket).map { com.skammessenger.chats.OwnPhone(it.device,it.active,it.thisDevice,it.issued?.toEpochMilli()) } }
            override fun revoke(device:String) { onOps { gateway.revokeDevice(ticket,device) } }
            override fun link() { if(current())startLink(ticket,current) }
            override fun showPhrase()=openRecoveryPhrase(current)
        }
    }
    private fun showSecurity(ticket:String,current:()->Boolean,devicesOnly:Boolean=false) {
        securityScreen?.close();securityScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=securitySource(ticket,current) { securityScreen!=null }
        var made:com.skammessenger.chats.NativeSecurityScreen?=null
        made=com.skammessenger.chats.NativeSecurityScreen.show(owner,source,{ if(securityScreen===made)securityScreen=null },devicesOnly)
        securityScreen=made;raiseOverCovers()
    }
    /** Main, no page: a PIN turned on or off or a changed code ended the entry - its screens go and the session starts again,
     * which asks the new way in (the page's showAppLockOverlay). */
    private fun restartSession() {
        val s=session ?: return;val a=activity as? MainActivity ?: return
        securityScreen?.close();securityScreen=null
        runCatching { closeAccountScreens() }
        s.ticket?.let { t -> if(runCatching { gateway.replyCurrent(t) }.getOrDefault(false))runCatching { dispose(gateway.cancel(t)) } }
        s.close();session=NativeSession(a,this).also { it.start() }
    }
    /** Main, no page: the wallet opens only with a SKAM PIN - the PIN's own flow is offered here
     * (NoPageSecurity, the page's enablePin for the wallet); SKAM then opens with the new PIN, and the wallet with it next time. */
    private fun walletNeedsPin(current:()->Boolean) {
        val s=session ?: return;val a=activity as? MainActivity ?: return
        android.app.AlertDialog.Builder(activity).setTitle(R.string.nps_wallet_pin_title).setMessage(R.string.nps_wallet_pin_text)
            .setPositiveButton(R.string.nps_wallet_pin_go) { _,_ -> if(current() && session===s)
                NoPageSecurity(a,s,::restartSession) { on -> if(on)NativeSession.walletNext=s.me }.action("entry:pin") }
            .setNegativeButton(android.R.string.cancel,null).show()
    }
    /** Main, no page: the recovery phrase shows only with a SKAM PIN - its flow is offered as for the wallet;
     * SKAM then opens with the new PIN and the words open by themselves (NativeSession.phraseNext). */
    private fun phraseNeedsPin(current:()->Boolean) {
        val s=session ?: return;val a=activity as? MainActivity ?: return
        android.app.AlertDialog.Builder(activity).setTitle(R.string.nps_wallet_pin_title).setMessage(R.string.nps_phrase_pin_text)
            .setPositiveButton(R.string.nps_wallet_pin_go) { _,_ -> if(current() && session===s)
                NoPageSecurity(a,s,::restartSession) { on -> if(on)NativeSession.phraseNext=s.me }.action("entry:pin") }
            .setNegativeButton(android.R.string.cancel,null).show()
    }
    /** The switch's state, or its change - off drops the vault's
     * background opener at once and the server's intake key for this phone; on seals a new window (its key is registered
     * by intakeSealed). Off Main; {ok, v}. */
    private fun fastIntake(ticket:String,me:String,name:String,arg:Any?):JSONObject {
        val store=vault ?: return JSONObject().put("ok",false)
        if(name=="fastIntake")return JSONObject().put("ok",true).put("v",JSONObject().put("on",store.backgroundIntakeOn()))
        val on=arg==true
        val device=onOperations { gateway.withCapturedSlot(ticket) { slot,_,_ ->
            slot.history.setBackgroundIntake(slot.session,slot.account,on)
            slot.history.namespaceDmState(slot.session,slot.account,slot.openHistoryNamespace()).transaction {
                enrollment()?.let { r -> try { r.deviceId } finally { r.deviceSigningSecret.fill(0) } }
            }
        } }
        if(!on && device!=null)runCatching { net().requestNative(me,JSONObject().put("t","drop_intake_key").put("device",device)) }
        return JSONObject().put("ok",true).put("v",true)
    }
    /** Main, no page: «Безопасность»'s other asks (the screenshots switch; {ok, v} as the page's ASK answered). */
    private fun securityNoPage(name:String,arg:Any?):JSONObject = when(name) {
        "securityFacts" -> JSONObject().put("ok",true).put("v",JSONObject().put("device",true).put("kind","pin").put("kindLabel",activity.getString(R.string.sec_entry_pin))
            .put("finger",false).put("autoLock",JSONObject.NULL).put("hideable",false).put("hidden",false).put("choices",org.json.JSONArray()))
        "screenshots" -> JSONObject().put("ok",true).put("v",JSONObject().put("on",ScreenCapturePolicy.allowed(activity)))
        "setScreenshots" -> runCatching { ScreenCapturePolicy.setAllowed(activity,arg==true);ScreenCapturePolicy.apply(activity)
            JSONObject().put("ok",true).put("v",true) }.getOrElse { JSONObject().put("ok",false) }
        else -> JSONObject().put("ok",false) // an account without a code has no auto-lock choice
    }
    // ---- The account moved to a new phone by its QR (history/DeviceLink). This phone is the OLD one. ----
    private var linkConfirm:com.skammessenger.history.NativeIdentityBackupScreen?=null
    private var linkScanner:com.skammessenger.chats.NativeQrScanner?=null
    @Volatile private var linkOld:com.skammessenger.history.DeviceLink.OldPhone?=null
    /** The message id of the session under way: a waiting code of any other session is over (a lock or a closed app ended it). */
    @Volatile private var linkOldId:String?=null
    private var systemChat:com.skammessenger.chats.NativeSystemChatScreen?=null
    /** «S.K.A.M — system»'s messages of the open account as last read or written (ticket to them), for the list and the chat. */
    @Volatile private var systemKept:Pair<String,List<com.skammessenger.chats.SystemChat.Message>>?=null
    @Volatile private var systemReadAt=0L
    /** The operations thread: the messages kept in the vault (and remembered for the chat's Main reads), read again at most
     * every 10 s (the list asks every 2 s; a change here updates the copy at once). A waiting code whose session is not this
     * one's is over: it is dropped from the vault then (review 2026-11-03: a lock mid-session left its digits kept). */
    private fun systemMessages(ticket:String):List<com.skammessenger.chats.SystemChat.Message> {
        val now=android.os.SystemClock.elapsedRealtime()
        val kept=systemKept?.takeIf { it.first==ticket && now-systemReadAt<10_000 }?.second
        val list=kept ?: com.skammessenger.chats.SystemChat.of(runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).opt(com.skammessenger.chats.SystemChat.SETTING) } }.getOrNull()).also { systemReadAt=now }
        val live=linkOldId
        if(list.any { it.state==com.skammessenger.chats.SystemChat.State.WAITING && it.id!=live }) {
            runCatching { changeSystem(ticket) { all -> all.map { if(it.state==com.skammessenger.chats.SystemChat.State.WAITING && it.id!=live)it.copy(code=null,state=com.skammessenger.chats.SystemChat.State.ENDED) else it } } }
                .onFailure { systemKept=ticket to list.map { if(it.state==com.skammessenger.chats.SystemChat.State.WAITING && it.id!=live)it.copy(code=null,state=com.skammessenger.chats.SystemChat.State.ENDED) else it } }
            return systemKept?.second.orEmpty()
        }
        systemKept=ticket to list
        return list
    }
    /** The operations thread: [change] applied to the kept messages and written back (codes past their time dropped). */
    private fun changeSystem(ticket:String,change:(List<com.skammessenger.chats.SystemChat.Message>)->List<com.skammessenger.chats.SystemChat.Message>) {
        val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
        val next=com.skammessenger.chats.SystemChat.current(change(com.skammessenger.chats.SystemChat.of(all.opt(com.skammessenger.chats.SystemChat.SETTING))),System.currentTimeMillis())
        if(next.isEmpty())all.remove(com.skammessenger.chats.SystemChat.SETTING) else all.put(com.skammessenger.chats.SystemChat.SETTING,com.skammessenger.chats.SystemChat.json(next))
        gateway.putUiSettings(ticket,all.toString());settingsCache=null
        systemKept=ticket to next
    }
    /** Main: the chat opened (its messages from memory; the list and a session keep them current). */
    /** Two panes (chats/TwoPane): one screen at a time on the right - a chat, the official channel or the system chat;
     * the one there goes when another opens. One pane: nothing (each is over the list and the next over it). */
    private fun closeRightPane(keepChat:Boolean=false) {
        if(com.skammessenger.chats.TwoPane.listWidth(activity)<=0)return
        if(!keepChat) { chatScreen?.let { c -> com.skammessenger.chats.Motion.instantly { c.close() } };chatScreen=null }
        officialScreen?.close();officialScreen=null;systemChat?.close();systemChat=null
    }
    private fun openSystemChat(ticket:String,current:()->Boolean) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        if(!current())return
        systemChat?.close();systemChat=null;closeRightPane()
        var made:com.skammessenger.chats.NativeSystemChatScreen?=null
        made=com.skammessenger.chats.NativeSystemChatScreen.show(owner,{ systemKept?.takeIf { it.first==ticket }?.second.orEmpty() }) { if(systemChat===made)systemChat=null }
        systemChat=made
    }
    /** Main, Settings → Безопасность → Устройства → «Подключить телефон по QR»: the account's PIN (or the phone's screen lock,
     * or its key password), as for the recovery phrase; then the camera; one transfer at a time. */
    private fun startLink(ticket:String,current:()->Boolean) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        // One transfer at a time: while one waits for its code, the tap shows where that code is (it did nothing before).
        if(current() && linkOld!=null && linkConfirm==null && linkScanner==null) { openSystemChat(ticket,current);return }
        if(!current() || linkConfirm!=null || linkScanner!=null || linkOld!=null)return
        // The pad of the account's own code (review 2026-11-03: a pattern account met a PIN pad it could not switch).
        linkMain.post { submitOperation(Runnable {
            val kind=com.skammessenger.history.NativeCodePad.Kind.PIN // (the pad offers the pattern too)
            val facts=runCatching {
                demand(current(),VaultError.LOCKED)
                val (device,identity)=gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.deviceAccount() to slot.identity }
                Triple(device,identity,gateway.scope(ticket))
            }.getOrNull() ?: return@Runnable
            linkMain.post {
                if(!current() || linkConfirm!=null || linkScanner!=null || linkOld!=null)return@post
                val (device,identity,scope)=facts
                val read={ gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.backupDeviceRecovery() } }
                var made:com.skammessenger.history.NativeIdentityBackupScreen?=null
                made=com.skammessenger.history.NativeIdentityBackupScreen.show(owner,kind,
                    { code -> gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.backupSelectedRecovery(code) } },
                    { revoked -> identity.onRevoked(revoked) },current,
                    // An account without a SKAM code links a phone
                    // without the phone's own lock prompt too, as setting a PIN does (2026-10-18); a PIN account still asks its PIN.
                    if(device)com.skammessenger.history.NativeIdentityBackupScreen.Device({ done -> done(true) },read,null) else null,
                    link={ seed -> linkScan(ticket,current,scope.server,scope.account,seed) },
                    linkText=if(device)R.string.sec_link to R.string.link_open_intro else null) { if(linkConfirm===made)linkConfirm=null }
                linkConfirm=made
            }
        }) }
    }
    /** Main: the camera (its permission asked first), then the session with the new phone's QR. [seed] is ours: wiped on
     * every way that does not hand it to the session. */
    private fun linkScan(ticket:String,current:()->Boolean,server:String,account:String,seed:ByteArray) {
        val owner=activity as? androidx.activity.ComponentActivity ?: run { seed.fill(0);return }
        if(!current() || linkScanner!=null || linkOld!=null) { seed.fill(0);return }
        val open={
            var made:com.skammessenger.chats.NativeQrScanner?=null
            made=com.skammessenger.chats.NativeQrScanner.show(owner,activity.getString(R.string.link_scan_title),
                activity.getString(R.string.link_scan_intro,activity.getString(R.string.entry2_have),activity.getString(R.string.entry2_ret_link)),
                activity.getString(R.string.link_scan_wrong),{ com.skammessenger.history.DeviceLink.parse(it)!=null }) { text ->
                if(linkScanner===made)linkScanner=null
                val offer=text?.let { com.skammessenger.history.DeviceLink.parse(it) }
                if(offer==null || !current()) seed.fill(0) else linkBegin(ticket,current,server,account,offer,seed)
            }
            if(made==null)seed.fill(0) else linkScanner=made
        }
        if(androidx.core.content.ContextCompat.checkSelfPermission(activity,android.Manifest.permission.CAMERA)==android.content.pm.PackageManager.PERMISSION_GRANTED) { open();return }
        SystemPickerHandoff.begin(this,owner) { ending ->
            var ask:androidx.activity.result.ActivityResultLauncher<String>?=null
            ask=owner.activityResultRegistry.register("skam-link-camera-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
                ending.end();ask?.unregister()
                if(granted && current())open() else {
                    seed.fill(0)
                    if(!granted)com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.link_camera_needed),long=true)
                }
            }
            try { ask.launch(android.Manifest.permission.CAMERA) } catch(_:Throwable) { ending.end();ask.unregister();seed.fill(0) }
        }
    }
    /** Main: the session (the hello written, the code made) on a thread of its own for at most its 5 minutes; the code goes to
     * «S.K.A.M — system» (unread in the chat list); the outcome replaces it there. A lock cancels the session. */
    private fun linkBegin(ticket:String,current:()->Boolean,server:String,account:String,offer:com.skammessenger.history.DeviceLink.Offer,seed:ByteArray) {
        val name=runCatching { com.skammessenger.history.NativeSignedOut.card(context,account)?.name }.getOrNull().orEmpty()
        // The recent texts go with the account (LinkHistory), prepared once the right code came.
        val session=try { com.skammessenger.history.DeviceLink.OldPhone(com.skammessenger.history.DeviceLinkSodium,
            com.skammessenger.history.DeviceLinkHttp(server),offer,seed,name,{ System.currentTimeMillis() }) { if(current())linkHistory(ticket) else null } } catch(_:Throwable) { seed.fill(0);return }
        linkOld=session;linkOldId=offer.sid.take(16)
        Thread({
            try {
                val code=runCatching { session.start() }.getOrNull()
                if(code==null) { linkMain.post { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.link_failed),long=true) };return@Thread }
                val now=System.currentTimeMillis();val id=offer.sid.take(16)
                if(current())runCatching { onOperations { changeSystem(ticket) { com.skammessenger.chats.SystemChat.added(it,com.skammessenger.chats.SystemChat.Message(id,now,code,now+com.skammessenger.history.DeviceLink.TTL_MS,com.skammessenger.chats.SystemChat.State.WAITING)) };tellSystemCode(ticket,account,current) } }
                // The code arrives in the chat list
                // as a message does (unread there); nothing opens by itself. Told as a message is (tellSystemCode).
                while(!com.skammessenger.history.DeviceLink.isFinal(session.stage)) {
                    if(!current()) { runCatching { session.cancel() };break }
                    runCatching { session.poll() }
                    if(!com.skammessenger.history.DeviceLink.isFinal(session.stage))Thread.sleep(com.skammessenger.history.DeviceLink.POLL_MS)
                }
                val state=when(session.stage) { com.skammessenger.history.DeviceLink.Stage.DONE -> com.skammessenger.chats.SystemChat.State.DONE;com.skammessenger.history.DeviceLink.Stage.WRONG_LAST -> com.skammessenger.chats.SystemChat.State.REFUSED;else -> com.skammessenger.chats.SystemChat.State.ENDED }
                if(current())runCatching { onOperations { changeSystem(ticket) { com.skammessenger.chats.SystemChat.ended(it,id,state) } } }
            } catch(_:InterruptedException) { runCatching { session.cancel() }
            } finally { session.close();if(linkOld===session) { linkOld=null;linkOldId=null } }
        },"skam-device-link").apply { isDaemon=true }.start()
    }
    /** Operations thread: the code for a new phone is in «S.K.A.M — system». Told as a message is - SKAM's message tone and the banner when SKAM is in front (a tap opens
     * the chat), a notice in the shade when it is not; never the code itself. The person asked for it: «Не беспокоить» and a
     * tone turned off only keep it quiet. */
    private fun tellSystemCode(ticket:String,me:String,current:()->Boolean,preview:Int=R.string.system_preview_code) {
        if(!current())return
        val ui=com.skammessenger.chats.AccountUiSettings.of(accountSettings(ticket)?.toString())
        val snooze=ui.snoozeUntil();val quiet=snooze!=null && (snooze==-1L || snooze>System.currentTimeMillis())
        val sound=ui.messageSound() && !quiet
        val name=com.skammessenger.chats.SystemChat.NAME;val text=activity.getString(preview)
        linkMain.post {
            if(!current())return@post
            if(MainActivity.isInForeground()) { if(sound)MessageSound.play(context)
                if(!chatListInView(ticket))showDirectBanner(ticket,me,current,name,text,com.skammessenger.chats.SystemChat.KEY) }
            else runCatching {
                if(androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled())
                    context.getSystemService(android.app.NotificationManager::class.java)?.notify("skam-system-code",1,NativePushWake.notification(context,name to text,silent=!sound))
            }
        }
    }
    /** This account's rows of the last [LinkHistory.DAYS] days - direct chats and
     * groups, as kept, no files - one line each, gzipped, sealed by a one-time key and uploaded as a file; the reference for the
     * new phone. The link's own thread. Null when there is nothing or it failed (the account still goes). */
    private fun linkHistory(ticket:String):String? {
        val since=System.currentTimeMillis()-com.skammessenger.history.LinkHistory.DAYS*86_400_000L
        val lines=ArrayList<String>()
        // The groups' name documents and the contacts: always all of them, ahead of the rows.
        val extras=ArrayList<String>();val known=LinkedHashSet<Long>()
        fun take(page:com.skammessenger.history.HistoryPage) {
            try { for(m in page.messages) if(m.timestamp>=since)lines.add(com.skammessenger.history.LinkHistory.line(m)) }
            finally { page.messages.forEach { it.wipe() } }
        }
        var after:String?=null;var pages=0
        do {
            val chats=onOperations { gateway.chats(ticket,after,100) }
            for(c in chats.chats) if(c.lastTimestamp>=since) { var seq=0L;var guard=0
                while(guard++<2000) { val p=onOperations { gateway.page(ticket,c.peer,seq,100) };val next=p.nextSequence;take(p);seq=next ?: break } }
            after=chats.nextRecordId
        } while(after!=null && ++pages<200)
        after=null;pages=0
        do {
            val groups=onOperations { gateway.groupChats(ticket,after,100) }.first
            groups.chats.forEach { known.add(it.group) }
            for(g in groups.chats) if(g.lastTimestamp>=since) { var seq=0L;var guard=0
                while(guard++<2000) { val p=onOperations { gateway.groupPage(ticket,g.group,seq,100) };val next=p.nextSequence;take(p);seq=next ?: break } }
            after=groups.nextRecordId
        } while(after!=null && ++pages<200)
        // Each group's name document (the new phone keeps it only when its own pinned head names it): the groups with texts and
        // those with none yet, as the group list shows them.
        runCatching { onOperations { gateway.groupList(ticket) } }.getOrNull()?.forEach { known.add(it.group) }
        for(g in known.take(500)) runCatching { onOperations { gateway.groupInfoDocument(ticket,g) } }.getOrNull()?.let { d ->
            try { extras.add(com.skammessenger.history.LinkHistory.infoLine(g,d)) } finally { d.fill(0) } }
        // The contacts this account added, with the names it gave them.
        after=null;pages=0
        do {
            val book=onOperations { gateway.contacts(ticket,after,100) }
            for(c in book.contacts) if(c.added && extras.size<1500)extras.add(com.skammessenger.history.LinkHistory.contactLine(c.peer,c.nickname))
            after=book.nextRecordId
        } while(after!=null && ++pages<50)
        if(lines.isEmpty() && extras.isEmpty())return null
        // The newest rows when there are too many.
        val kept=if(lines.size>com.skammessenger.history.LinkHistory.MAX_ROWS)lines.takeLast(com.skammessenger.history.LinkHistory.MAX_ROWS) else lines
        val zipped=java.io.ByteArrayOutputStream().also { out -> java.util.zip.GZIPOutputStream(out).use { gz ->
            for(l in extras+kept) { gz.write(l.toByteArray(Charsets.UTF_8));gz.write(10) } } }.toByteArray()
        val count=kept.size;lines.clear();extras.clear()
        // The size the server sees says little of how much was written: the length, the gzip, then zeros to the next 256 KiB.
        val block=256*1024;val total=((4+zipped.size+block-1)/block)*block
        val padded=ByteArray(total).also { p -> java.nio.ByteBuffer.wrap(p).putInt(zipped.size);System.arraycopy(zipped,0,p,4,zipped.size) }
        zipped.fill(0)
        val (key,box)=try { com.skammessenger.chats.ChatMedia.seal(padded) } finally { padded.fill(0) }
        val server=gateway.scope(ticket).server
        val token=onOperations { gateway.mediaToken(ticket) }.first
        val id=com.skammessenger.chats.ChatMedia.upload(server,token,box,"file")
        return JSONObject().put("id",id).put("key",key).put("n",count).toString()
    }
    /** The groups' name documents from a QR transfer (LinkHistory): each is kept once this phone's own signed head of that group
     * names it; one whose head has not come yet is tried again (10 s, 30 s, 1.5 and 3 min). Its own thread; wipes [infos]. */
    private fun linkGroupInfos(ticket:String,infos:List<com.skammessenger.history.LinkHistory.Info>) {
        var waiting=infos
        try {
            for(pause in longArrayOf(0L,10_000L,20_000L,60_000L,90_000L)) {
                if(pause>0)Thread.sleep(pause)
                if(waiting.isEmpty() || chatListTicket!=ticket)break
                val named=waiting.filter { i -> runCatching { onOperations { gateway.importGroupInfo(ticket,i.group,i.document) } }.getOrDefault(false) }
                if(named.isNotEmpty())linkMain.post { if(chatListTicket==ticket)named.forEach { i -> chatList?.forget("group:"+i.group) } }
                // Still waiting: no document held here yet (one held already, or another one named by the head, ends it).
                waiting=waiting.filter { i -> i !in named && runCatching { onOperations { gateway.groupInfoDocument(ticket,i.group) } }.getOrNull()
                    .let { held -> held?.fill(0);held==null } }
                android.util.Log.w("SKAM","link history: "+named.size+" group names, "+waiting.size+" waiting")
            }
        } catch(_:Throwable) {} finally { infos.forEach { it.document.fill(0) } }
    }
    /** The new phone, once the account's chats show after a QR transfer, fetches the old phone's
     * recent texts and writes this account's own rows; the chats it filled count as read. Off Main; once. */
    private fun importLinkedHistory(ticket:String) {
        val ref=com.skammessenger.history.LinkHistory.take() ?: return
        Thread({
            val rows=ArrayList<com.skammessenger.history.HistoryImportRow>()
            val infos=ArrayList<com.skammessenger.history.LinkHistory.Info>();val contacts=ArrayList<com.skammessenger.history.LinkHistory.Contact>()
            try {
                val o=JSONObject(ref);val server=gateway.scope(ticket).server
                val token=onOperations { gateway.mediaToken(ticket) }.first
                val plain=com.skammessenger.chats.ChatMedia.bytes(server,token,o.getString("id"),o.getString("key")) ?: return@Thread
                val length=if(plain.size>=4)java.nio.ByteBuffer.wrap(plain).int else -1
                if(length<=0 || length>plain.size-4) { plain.fill(0);return@Thread }
                try { java.util.zip.GZIPInputStream(java.io.ByteArrayInputStream(plain,4,length)).bufferedReader(Charsets.UTF_8).useLines { seq ->
                    for(line in seq) { if(rows.size>=com.skammessenger.history.LinkHistory.MAX_ROWS)break
                        val extra=com.skammessenger.history.LinkHistory.extra(line)
                        when(extra) { is com.skammessenger.history.LinkHistory.Info -> if(infos.size<500)infos.add(extra)
                            is com.skammessenger.history.LinkHistory.Contact -> if(contacts.size<1000)contacts.add(extra)
                            else -> com.skammessenger.history.LinkHistory.row(line)?.let { rows.add(it) } } } } } finally { plain.fill(0) }
                if(chatListTicket!=ticket)return@Thread
                // The groups' names and photos first (the list shows them), then the contacts: each added again with its name.
                // A group whose signed head has not come yet takes its document on a later pass (10 s, 30 s, 1.5 and 3 min).
                val waiting=infos.map { com.skammessenger.history.LinkHistory.Info(it.group,it.document.copyOf()) }
                Thread({ linkGroupInfos(ticket,waiting) },"skam-link-names").apply { isDaemon=true }.start()
                for(c in contacts) runCatching {
                    // As «Добавить в контакты» does (the server's permission, then the local row); one already added or waiting stays.
                    val before=onOperations { gateway.contactPermission(ticket,c.peer) }
                    if(before.work?.stage!="PENDING" && before.contact?.added!=true)
                        onOperations { gateway.chooseContact(ticket,c.peer,before.contact?.revision ?: 0L,true) }
                    val now=onOperations { gateway.contact(ticket,c.peer) }
                    if(now!=null && now.added && c.nickname.isNotBlank() && now.nickname.isBlank())
                        onOperations { gateway.contactNickname(ticket,c.peer,now.revision,c.nickname) }
                }
                if(rows.isEmpty())return@Thread
                val (added,newest)=onOperations { gateway.importHistory(ticket,rows) }
                // What came over is not new here: each chat counts as read up to its newest row.
                for((chat,at) in newest) runCatching { onOperations {
                    if(chat.startsWith("dm:"))gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.SEEN,chat.removePrefix("dm:"),at)
                    else chat.removePrefix("group:").toLongOrNull()?.let { g -> gateway.setGroupChatMark(ticket,g,NativeHistoryStore.ChatMark.SEEN,at) } } }
                android.util.Log.w("SKAM","link history: "+added+" of "+rows.size+" rows")
                linkMain.post { if(chatListTicket==ticket) { newest.keys.forEach { k -> chatList?.forget(k) }
                    if(added>0)com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.link_history_done,added)) } }
            } catch(e:Throwable) { android.util.Log.w("SKAM","link history: "+e.javaClass.simpleName)
            } finally { rows.forEach { it.wipe() };infos.forEach { it.document.fill(0) } }
        },"skam-link-history").apply { isDaemon=true }.start()
    }
    /** A lock: the transfer's screens go, its session ends (the new phone hears «cancelled»), nothing of it stays in memory. */
    private fun closeDeviceLink() {
        linkConfirm?.close();linkConfirm=null
        linkScanner?.close();linkScanner=null
        systemChat?.close();systemChat=null
        linkOld?.let { s -> Thread { runCatching { s.cancel() } }.start() }
        systemKept=null;systemReadAt=0L
    }
    // ---- «S.K.A.M — official», SKAM's channel; its posts from the server only (official_posts). ----
    /** The server's posts as last read (the raw answer, both languages): the same for every account, so kept apart from
     * any account - in memory and in the app's own files (public news, nothing of an account). */
    @Volatile private var officialRaw:org.json.JSONArray?=null
    private val officialFile get()=java.io.File(context.filesDir,"official-posts.json")
    private fun officialLang()=runCatching { activity.resources.configuration.locales[0].language }.getOrDefault("en")
    /** The text thread: the posts in the app's language (the kept copy read once from the file). */
    private fun officialPostsNow():List<com.skammessenger.chats.OfficialChannel.Post> {
        val raw=officialRaw ?: runCatching { org.json.JSONArray(officialFile.readText()) }.getOrNull()?.also { officialRaw=it }
        return com.skammessenger.chats.OfficialChannel.posts(raw,officialLang())
    }
    /** Off Main: the posts asked of the server (at the chat list's mount, then every 15 min while it is up; every 10 s while
     * the line is not signed in yet); kept when they change. Nothing of the account is sent but the request itself. [done] on
     * Main: whether the server answered. */
    private fun refreshOfficial(ticket:String,me:String,done:(Boolean)->Unit) {
        Thread({
            val answer=runCatching { net().requestNative(me,JSONObject().put("t","official_posts")) }.getOrNull()
            val posts=answer?.optJSONArray("posts")
            if(posts!=null && chatListTicket==ticket && !destroyed.get() && posts.toString()!=officialRaw?.toString()) {
                officialRaw=posts;runCatching { officialFile.writeText(posts.toString()) } }
            // The member count, and this account's place in the channel as the server keeps it.
            if(answer!=null && chatListTicket==ticket && !destroyed.get()) {
                (answer.opt("members") as? Number)?.toInt()?.takeIf { it>=0 }?.let { officialMembers=it }
                // Every post's reactions and this account's own.
                answer.optJSONObject("reactions")?.let { all -> officialReactions=all.keys().asSequence().associateWith { post -> officialCounts(all.optJSONObject(post)) } }
                answer.optJSONObject("mine")?.let { mine -> officialMine=mine.keys().asSequence().associateWith { mine.optString(it) }.filterValues { it.isNotEmpty() } }
                answer.optJSONObject("me")?.let { keepOfficialMe(ticket,it) }
            }
            linkMain.post { officialScreen?.refresh();done(posts!=null) }
        },"skam-official").apply { isDaemon=true }.start()
    }
    /** The channel's member count as the server said it last (-1: not yet). Every account's, nothing of any one. */
    @Volatile private var officialMembers=-1
    /** Each post's reactions ({emoji: count}) and this account's own, as the server said them last. */
    @Volatile private var officialReactions:Map<String,Map<String,Int>> = emptyMap()
    @Volatile private var officialMine:Map<String,String> = emptyMap()
    private fun officialCounts(o:JSONObject?):Map<String,Int> = o?.keys()?.asSequence()?.mapNotNull { e -> (o.opt(e) as? Number)?.toInt()?.takeIf { it>0 }?.let { e to it } }?.toMap().orEmpty()
    /** The server's word on this account in the channel ({left, notify}) kept in its vault settings (the list reads it there);
     * [then] on Main once kept (or not). */
    private fun keepOfficialMe(ticket:String,me:JSONObject,then:(()->Unit)?=null) {
        val queued=submitOperation(Runnable {
            runCatching {
                if(chatListTicket!=ticket || destroyed.get())return@runCatching
                val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
                val was=com.skammessenger.chats.OfficialChannel.of(all.opt(com.skammessenger.chats.OfficialChannel.SETTING))
                val next=com.skammessenger.chats.OfficialChannel.withServer(was,me)
                if(next!=was) { all.put(com.skammessenger.chats.OfficialChannel.SETTING,com.skammessenger.chats.OfficialChannel.json(next))
                    gateway.putUiSettings(ticket,all.toString());settingsCache=null }
                officialKept=ticket to next;officialReadAt=android.os.SystemClock.elapsedRealtime()
            }
            linkMain.post { officialScreen?.refresh();then?.invoke() }
        })
        if(!queued)linkMain.post { then?.invoke() }
    }
    /** The channel's screen: this account's place in it, its member count, and the steps it asks of the server. */
    private fun officialSource(ticket:String,me:String,current:()->Boolean)=object:com.skammessenger.chats.ChannelSource {
        override fun alive()=current()
        override fun state()=officialKept?.takeIf { it.first==ticket }?.second ?: com.skammessenger.chats.OfficialChannel.State()
        override fun members()=officialMembers
        override fun reactions(post:String)=officialReactions[post].orEmpty()
        override fun mine(post:String)=officialMine[post]
        override fun react(post:String,emoji:String,done:(Boolean)->Unit) {
            val ask=JSONObject().put("t","official_react").put("post",post).put("emoji",emoji)
            Thread({
                val answer=runCatching { demand(current(),VaultError.LOCKED);net().requestNative(me,ask) }.getOrNull()
                val counts=answer?.optJSONObject("reactions")
                if(counts!=null && current()) {
                    officialReactions=officialReactions+(post to officialCounts(counts))
                    officialMine=if(emoji.isEmpty())officialMine-post else officialMine+(post to emoji)
                }
                linkMain.post { done(counts!=null) }
            },"skam-official").apply { isDaemon=true }.start()
        }
        override fun change(left:Boolean?,notify:Boolean?,done:(Boolean)->Unit) {
            val ask=JSONObject().put("t","official_member");left?.let { ask.put("left",it) };notify?.let { ask.put("notify",it) }
            Thread({
                val answer=runCatching { demand(current(),VaultError.LOCKED);net().requestNative(me,ask) }.getOrNull()
                val ok=answer!=null && answer.opt("left") is Boolean && answer.opt("notify") is Boolean
                if(ok && current()) {
                    (answer!!.opt("members") as? Number)?.toInt()?.takeIf { it>=0 }?.let { officialMembers=it }
                    keepOfficialMe(ticket,answer) { done(true) }
                } else linkMain.post { done(false) }
            },"skam-official").apply { isDaemon=true }.start()
        }
    }
    private var officialTicket:Pair<String,String>?=null
    private val officialTick:Runnable=object:Runnable { override fun run() {
        val (ticket,me)=officialTicket ?: return
        if(chatListTicket!=ticket || destroyed.get())return
        val tick=this
        refreshOfficial(ticket,me) { ok -> if(chatListTicket==ticket && !destroyed.get()) { linkMain.removeCallbacks(tick);linkMain.postDelayed(tick,if(ok)15*60_000L else 10_000L) } }
    } }
    private var officialScreen:com.skammessenger.chats.NativeChannelScreen?=null
    private var officialOpening=false
    /** The open account's state of the channel as last read or written (ticket to it), for the list. */
    @Volatile private var officialKept:Pair<String,com.skammessenger.chats.OfficialChannel.State>?=null
    @Volatile private var officialReadAt=0L
    /** The operations thread: the state kept in the vault, read again at most every 10 s (the list asks every 2 s; opening
     * the channel updates the copy at once). */
    private fun officialState(ticket:String):com.skammessenger.chats.OfficialChannel.State {
        val now=android.os.SystemClock.elapsedRealtime()
        officialKept?.takeIf { it.first==ticket && now-officialReadAt<10_000 }?.let { return it.second }
        val state=com.skammessenger.chats.OfficialChannel.of(runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).opt(com.skammessenger.chats.OfficialChannel.SETTING) } }.getOrNull())
        officialKept=ticket to state;officialReadAt=now
        return state
    }
    /** Main: the channel opened. On the operations thread its posts are marked read and its show played (in the vault);
     * then it is shown, with the show if this was the account's first entry. A vault that cannot be read: shown, no show. */
    private fun openOfficialChannel(ticket:String,me:String,current:()->Boolean) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        if(!current() || officialOpening)return
        officialOpening=true
        val queued=submitOperation(Runnable {
            var play=false
            val shownPosts=officialPostsNow()
            runCatching {
                val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
                val was=com.skammessenger.chats.OfficialChannel.of(all.opt(com.skammessenger.chats.OfficialChannel.SETTING))
                val next=com.skammessenger.chats.OfficialChannel.opened(was,officialPostsNow())
                if(next!=was) { all.put(com.skammessenger.chats.OfficialChannel.SETTING,com.skammessenger.chats.OfficialChannel.json(next))
                    gateway.putUiSettings(ticket,all.toString());settingsCache=null }
                officialKept=ticket to next;officialReadAt=android.os.SystemClock.elapsedRealtime()
                play=!was.played // only once it is kept as played: a failed write never plays it twice
            }
            linkMain.post {
                officialOpening=false
                if(!current())return@post
                officialScreen?.close();officialScreen=null;closeRightPane()
                var made:com.skammessenger.chats.NativeChannelScreen?=null
                made=com.skammessenger.chats.NativeChannelScreen.show(owner,play,shownPosts,officialSource(ticket,me,current)) { if(officialScreen===made)officialScreen=null }
                officialScreen=made
            }
        })
        if(!queued)officialOpening=false
    }
    private var financeScreen:com.skammessenger.chats.NativeFinanceScreen?=null
    /** A native wallet entry under way (one at a time; its own steps keep it). Review 2026-10-25: each attempt has its number,
     * so a late answer of an older one (before a lock) never ends a newer one. */
    private var walletOpening=false
    private var walletAttempt=0
    /** The wallet's own PIN pad (never the lock screen's [unlockPad]); a lock closes it. */
    private var walletPad:com.skammessenger.history.NativeUnlockPad?=null
    private fun endWalletEntry() { walletOpening=false;walletAttempt++;walletPad?.close();walletPad=null }
    /** The wallet opened natively, as screens.js openWallet did -
     * WalletPlugin's own entry through a native call made for the open account (NativeWalletCall: the account captured here,
     * never the page's word), the SKAM PIN on the native pad or this account's own SKAM fingerprint when it asks, and what its
     * window answers. Without a SKAM PIN the page's own PIN setup runs, then the wallet, as before. [catalogue]: the wallets'
     * page (its two arrows); [payout]: a «Пространства» payout SKAM planned ({space, token}). Main thread. */
    private fun openWalletNatively(ticket:String,me:String,current:()->Boolean,catalogue:Boolean=false,payout:JSObject?=null,phraseSaved:Boolean=false,
                                   checked:Boolean=false,fromPhrase:Boolean=false) {
        // A build without the wallet has no transfers, gifts or pots either (Store.wallet: a Play build can leave it out); every way in stops here.
        if(!Store.wallet(activity))return
        if(!current())return
        // A tap while the last visit still closes says so.
        if(walletOpening) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.wallet_still_closing));return }
        // An account that keeps its 12 words and is still without a wallet gets it
        // from the same words - never a phrase of its own. Decided by the account's vault (second security review), not a mark.
        if(!checked && payout==null && !catalogue) {
            walletOpening=true;val asked=++walletAttempt
            Thread({
                val state=runCatching { withWalletSlot { slot -> demand(slot.account.account==me,VaultError.WRONG_SCOPE)
                    slot.requireWalletOwner();Triple(slot.deviceAccount(),slot.walletPresent(),slot.phraseKept()) } }
                linkMain.post {
                    if(asked!=walletAttempt)return@post
                    walletOpening=false
                    if(!current())return@post
                    // Review 2026-11-22: unknown is never «no wallet» nor «make a random one» - nothing opens, and it says so.
                    val (device,present,kept)=state.getOrNull() ?: run { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.wallet_open_failed));return@post }
                    // A wallet there opens; an account without a code is asked for its PIN first (the vault keeps a wallet only
                    // under one), and the next opening makes the wallet from the words. An account that keeps no phrase (made by
                    // a test build before the phrase had its own record) goes the way an older account does.
                    if(present || device || !kept)openWalletNatively(ticket,me,current,catalogue,payout,phraseSaved,checked=true)
                    else walletFromPhrase(ticket,me,current)
                }
            },"skam-wallet-twelve").apply { isDaemon=true }.start()
            return
        }
        walletOpening=true;val attempt=++walletAttempt
        val queued=submitOperation(Runnable {
            // [phraseSaved]: the wallet said so a moment ago (the page's save of it may still be on its way).
            val kept=runCatching { com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).raw("sm_wallet_phrase")=="1" }.getOrDefault(false)
            // The phone's own mark too (NativePhraseReminder.walletWritten); a setting lost then is written again.
            val here=runCatching { NativePhraseReminder.walletWrittenHere(context,me) ||
                (NativePhraseReminder.phraseWallet(context,me) && NativePhraseReminder.accountWritten(context,me)) }.getOrDefault(false)
            val phrase=phraseSaved || kept || here
            linkMain.post {
                if(here && !kept)saveWalletPhrase(ticket,current,0)
                if(attempt!=walletAttempt)return@post
                walletOpening=false
                if(current())walletOpenStep(ticket,me,current,JSObject().put("skin","tone").put("theme","dark").put("codeKind","pin")
                    .put("phraseSaved",phrase).apply { if(catalogue)put("catalogue",true);if(payout!=null)put("payout",payout);if(fromPhrase)put("fromPhrase",true) })
            }
        })
        if(!queued)walletOpening=false
    }
    /** The wallet of an account made from 12 words comes from those words.
     * The account's own code (or the phone's screen lock), as for its recovery phrase, opens its phrase once; the words go to
     * the wallet process's creation visit (NativeWalletPhraseHandoff), which makes the wallet from them by the wallets' standard
     * (the same addresses in Trust or MetaMask), seals and keeps it as a wallet made with «Создать кошелёк». Main thread. */
    private var walletPhraseScreen:com.skammessenger.history.NativeIdentityBackupScreen?=null
    private fun walletFromPhrase(ticket:String,me:String,current:()->Boolean) {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        if(!current() || walletPhraseScreen!=null)return
        linkMain.post { submitOperation(Runnable {
            val kind=com.skammessenger.history.NativeCodePad.Kind.PIN // (the pad offers the pattern too)
            val facts=runCatching {
                demand(current(),VaultError.LOCKED)
                gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.deviceAccount() to slot.identity }
            }.getOrNull() ?: return@Runnable
            linkMain.post {
                if(!current() || walletPhraseScreen!=null)return@post
                val (device,identity)=facts
                // The wallet and the words need a SKAM PIN - an account without one is offered it first.
                if(device) { walletNeedsPin(current);return@post }
                var made:com.skammessenger.history.NativeIdentityBackupScreen?=null
                made=com.skammessenger.history.NativeIdentityBackupScreen.show(owner,kind,
                    { code -> gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.backupSelectedRecovery(code) } },
                    { revoked -> identity.onRevoked(revoked) },current,null,
                    // The words go to the wallet process's creation visit once; the wallet is made there (second security review).
                    link={ bytes -> val kept=bytes.size==NativePhraseSeed.ENTROPY
                        try { if(kept)com.skammessenger.history.NativeWalletPhraseHandoff.put(me,bytes) } finally { bytes.fill(0) }
                        if(kept && current())openWalletNatively(ticket,me,current,checked=true,fromPhrase=true) },twelve=true,
                    linkText=R.string.wallet_phrase_make_t to null) { if(walletPhraseScreen===made)walletPhraseScreen=null }
                walletPhraseScreen=made
            }
        }) }
    }
    /** One try of WalletPlugin.open with [options] (with the code's handle or the fingerprint, when given). Main thread. */
    private fun walletOpenStep(ticket:String,me:String,current:()->Boolean,options:JSObject) {
        // A code typed for a try that does not happen is wiped at once (review 2026-10-25), never left for its 5 minutes.
        val drop={ options.optString("codeHandle").takeIf { it.isNotEmpty() }?.let { com.skammessenger.history.NativeTypedCode.take(it)?.fill('\u0000') };Unit }
        if(!current() || walletOpening) { drop();return }
        val wallet=runCatching { module(WalletPlugin::class.java) }.getOrNull()
        val identity=runCatching { crypto().nativeIdentitySession() }.getOrNull()
        if(wallet==null || identity==null || identity.account!=me) { drop()
            com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.wallet_open_failed));return }
        walletOpening=true;val attempt=++walletAttempt
        // The options for a next try never carry this try's code or fingerprint.
        val next=JSObject(options.toString());next.remove("codeHandle");next.remove("finger")
        val fingerTried=options.optBoolean("finger")
        val answered:(JSObject?,String?,String?)->Unit = { data,message,code ->
            if(attempt==walletAttempt) {
                walletOpening=false
                if(current()) {
                    if(data!=null)afterWalletNatively(ticket,me,current,next,data)
                    else walletRefused(ticket,me,current,next,fingerTried,message,code)
                }
                if(!walletOpening)dropWalletCover() // No next wallet window: the chain ends (watchWalletCover).
            }
        }
        watchWalletCover()
        wallet.nativeCall(NativeWalletCall("open",JSObject(options.toString()),identity,answered))
    }
    private fun walletRefused(ticket:String,me:String,current:()->Boolean,options:JSObject,fingerTried:Boolean,message:String?,code:String?) {
        val toast={ text:String -> com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.wallet.WalletWords.shown(activity,text)) }
        when(code) {
            // This account's SKAM fingerprint first (as the page's sheet did), the PIN on the pad when it is declined.
            "CODE_OR_FINGER" -> if(fingerTried)walletCode(ticket,me,current,options,null)
                else walletOpenStep(ticket,me,current,JSObject(options.toString()).put("finger",true))
            "CODE_REQUIRED" -> walletCode(ticket,me,current,options,null)
            "WRONG_CODE" -> walletCode(ticket,me,current,options,activity.getString(R.string.wallet_wrong_code))
            "BACKOFF" -> toast(message ?: activity.getString(R.string.wallet_open_failed))
            // No SKAM PIN, no wallet: the page's own PIN setup opens the wallet once it is made.
            // No page: the PIN is offered natively; the wallet opens with it after the new opening.
            "PIN_REQUIRED" -> if(session!=null)walletNeedsPin(current)
            "NO_SCREEN_LOCK" -> {
                val wallet=runCatching { module(WalletPlugin::class.java) }.getOrNull()
                android.app.AlertDialog.Builder(activity).setTitle(R.string.wallet_no_lock_title).setMessage(message)
                    .setPositiveButton(R.string.wallet_no_lock_settings) { _,_ ->
                        val identity=runCatching { crypto().nativeIdentitySession() }.getOrNull()
                        if(wallet!=null && identity!=null && identity.account==me)
                            wallet.nativeCall(NativeWalletCall("openSecuritySettings",JSObject(),identity) { _,m,_ -> if(m!=null)toast(m) })
                    }.setNegativeButton(R.string.wallet_later,null).show()
            }
            // The fingerprint's prompt closed: the PIN instead; a cancelled wallet window says nothing.
            "CANCELLED" -> if(fingerTried)walletCode(ticket,me,current,options,null)
            else -> toast(message ?: activity.getString(R.string.wallet_open_failed))
        }
    }
    /** The SKAM PIN on the native pad (only its one-time handle goes to the wallet, as the page's collectCode did). */
    private fun walletCode(ticket:String,me:String,current:()->Boolean,options:JSObject,error:String?) {
        if(!current() || walletOpening)return
        walletPad?.close();walletPad=null
        val pad=com.skammessenger.history.NativeUnlockPad(activity,false);walletPad=pad
        val title=activity.getString(if(options.optBoolean("catalogue"))R.string.wallet_catalogue_title else R.string.wallet_code_title)
        // The instruction as the pad's quiet note; only a refusal is red (UI audit 2026-10-31: «Введите ПИН-код SKAM» read as an error).
        pad.show(error,{ code ->
            if(walletPad===pad)walletPad=null
            if(!current() || walletOpening) { code.fill('\u0000') }
            else walletOpenStep(ticket,me,current,JSObject(options.toString()).put("codeHandle",com.skammessenger.history.NativeTypedCode.put(code)))
        },{ if(walletPad===pad)walletPad=null },title,if(error==null)activity.getString(R.string.wallet_code_message) else null)
    }
    /** A native screen's Wallet call for the open account [me] (NativeWalletCall: the account captured here); false when it
     * cannot be made (no wallet plugin, another account open). Main thread. */
    private fun nativeWallet(method:String,data:JSObject,me:String,done:(JSObject?,String?,String?)->Unit):Boolean {
        val wallet=runCatching { module(WalletPlugin::class.java) }.getOrNull() ?: return false
        val identity=runCatching { crypto().nativeIdentitySession() }.getOrNull()?.takeIf { it.account==me } ?: return false
        wallet.nativeCall(NativeWalletCall(method,data,identity,done));return true
    }
    private fun walletSkin()=JSObject().put("skin","tone").put("theme","dark").put("codeKind","pin")
    /** A gift natively (gifts.js sendGift did it from the page): the addresses the recipient's own
     * card gave this phone, then WalletPlugin's own gift window through a native call for this account (it checks the card's
     * signature again and names the recipient from this account's own contacts). Main thread. */
    private fun sendGiftNatively(ticket:String,me:String,current:()->Boolean,peer:String) {
        if(!Store.wallet(activity))return
        val toast={ id:Int -> com.skammessenger.chats.AppNotice.show(activity,activity.getString(id),long=true) }
        if(!current() || peer==me)return
        val queued=submitOperation(Runnable {
            val card=runCatching { gateway.giftProfiles(ticket,listOf(peer))[peer] }.getOrNull()
            val accepts=card!=null && runCatching { com.skammessenger.wallet.WalletGiftProfile.validate(card.payload,peer).getJSONObject("assets").length()>0 }.getOrDefault(false)
            linkMain.post {
                if(!current())return@post
                if(card==null || !accepts) { toast(R.string.gift_not_accepted);return@post }
                // A blocked person gets no gift (the page's canCommunicate).
                val giftFacts:((Boolean,Boolean)->Unit)->Unit = { k -> if(session!=null)peerFacts(ticket,peer,k)
                    else linkMain.post { k(false,false) } }
                giftFacts { _,blocked ->
                    if(!current())return@giftFacts
                    if(blocked) { toast(R.string.gift_unavailable);return@giftFacts }
                    val made=nativeWallet("sendGift",walletSkin().put("peer",peer).put("payload",card.payload).put("sig",card.sig),me) { _,message,_ ->
                        if(message!=null && current())com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.wallet.WalletWords.shown(activity,message),long=true) }
                    if(!made)toast(R.string.gift_open_failed)
                }
            }
        })
        if(!queued)toast(R.string.gift_open_failed)
    }
    /** «Подарки» in «Кошельки и подарки» natively (gifts.js configureGifts): this account's own
     * card's addresses into the wallet's own window, and the new card it signs back into this account's card on this phone
     * (only added contacts get it, in the encrypted card); no address chosen turns gifts off. Main thread. */
    private fun configureGiftsNatively(ticket:String,me:String,current:()->Boolean) {
        if(!Store.wallet(activity))return
        val toast={ id:Int -> com.skammessenger.chats.AppNotice.show(activity,activity.getString(id),long=true) }
        if(!current())return
        val queued=submitOperation(Runnable {
            val card=runCatching { gateway.giftProfiles(ticket,listOf(me))[me] }.getOrNull()
            linkMain.post {
                if(!current())return@post
                val data=walletSkin().apply { card?.let { put("payload",it.payload).put("sig",it.sig) } }
                val made=nativeWallet("giftSettings",data,me) { result,message,_ ->
                    if(!current())return@nativeWallet
                    if(result==null) { com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.wallet.WalletWords.shown(activity,message) ?: activity.getString(R.string.gift_open_failed),long=true);return@nativeWallet }
                    val payload=result.optString("payload");val sig=result.optString("sig")
                    if(result.optBoolean("cancelled") || payload.isEmpty() || sig.isEmpty())return@nativeWallet
                    val kept=submitOperation(Runnable {
                        val saved=runCatching { demand(current(),VaultError.LOCKED);gateway.setOwnGift(ticket,com.skammessenger.ratchet.GiftProfile(payload,sig)) }.isSuccess
                        val accepts=runCatching { com.skammessenger.wallet.WalletGiftProfile.validate(payload,me).getJSONObject("assets").length()>0 }.getOrDefault(false)
                        linkMain.post {
                            if(!current())return@post
                            if(!saved) { toast(R.string.gift_save_failed);return@post }
                            toast(if(accepts)R.string.gift_saved else R.string.gift_off)
                        }
                    })
                    if(!kept)toast(R.string.gift_save_failed)
                }
                if(!made)toast(R.string.gift_open_failed)
            }
        })
        if(!queued)toast(R.string.gift_open_failed)
    }
    /** What the wallet's window answered (screens.js afterWallet): the phrase written down is kept in the account's settings;
     * its padlock locked it - back to the chats; its two arrows - the wallets' page; a new wallet - it opens at once; «Общие
     * кассы» - the pots. */
    /** The wallet's windows run in their own processes and every next
     * one (another wallet, «My wallets», Trust Wallet's page and back) comes through SKAM's own window, whose chats showed for
     * a moment. While a wallet visit is in flight that window carries the wallet's background: put on when it stops (never
     * in sight), taken off when the visit's answer ends the chain (a plain close, a lock, a refusal), when it shows again
     * with no visit in flight, at a lock, or after 20 s on screen whatever happens. A wait longer than a moment shows a
     * spinner. Main thread. */
    private var walletCover:android.view.View?=null
    private var walletCoverWatch:androidx.lifecycle.LifecycleEventObserver?=null
    private val walletCoverTimeout=Runnable { dropWalletCover() }
    private val walletCoverSpin=Runnable { (walletCover as? android.view.ViewGroup)?.getChildAt(0)?.visibility=android.view.View.VISIBLE }
    private fun watchWalletCover() {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        if(walletCoverWatch!=null)return
        val watch=androidx.lifecycle.LifecycleEventObserver { _,event -> when(event) {
            androidx.lifecycle.Lifecycle.Event.ON_STOP -> { linkMain.removeCallbacks(walletCoverTimeout);linkMain.removeCallbacks(walletCoverSpin)
                if(walletOpening)showWalletCover() }
            androidx.lifecycle.Lifecycle.Event.ON_RESUME -> if(walletCover!=null) {
                if(!walletOpening)dropWalletCover()
                else { linkMain.postDelayed(walletCoverTimeout,20_000);linkMain.postDelayed(walletCoverSpin,700) } }
            else -> {}
        } }
        walletCoverWatch=watch;owner.lifecycle.addObserver(watch)
    }
    private fun showWalletCover() {
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val root=owner.window?.decorView as? android.view.ViewGroup ?: return
        if(walletCover!=null || destroyed.get())return
        val cover=android.widget.FrameLayout(owner).apply { background=com.skammessenger.wallet.WalletUi(owner).background();isClickable=true }
        cover.addView(android.widget.ProgressBar(owner).apply { visibility=android.view.View.INVISIBLE },
            android.widget.FrameLayout.LayoutParams(-2,-2,android.view.Gravity.CENTER))
        root.addView(cover,android.view.ViewGroup.LayoutParams(-1,-1));walletCover=cover
    }
    private fun dropWalletCover() {
        linkMain.removeCallbacks(walletCoverTimeout);linkMain.removeCallbacks(walletCoverSpin)
        val cover=walletCover ?: return
        walletCover=null;(cover.parent as? android.view.ViewGroup)?.removeView(cover)
    }
    private fun afterWalletNatively(ticket:String,me:String,current:()->Boolean,options:JSObject,result:JSObject) {
        val phrase=result.optBoolean("phraseSaved")
        if(phrase) { runCatching { NativePhraseReminder.walletWritten(context,me) };saveWalletPhrase(ticket,current,0) }
        result.optJSONObject("autoGift")?.let { autoGift(ticket,me,current,it) }
        when {
            result.optBoolean("locked") -> { closeSettingsCovers();session?.showTab("chats") }
            result.optBoolean("switch") -> openWalletNatively(ticket,me,current,catalogue=true,phraseSaved=phrase)
            // A wallet made from the account's 12 words - one phrase for both from now on; it opens as usual.
            result.optBoolean("created") && options.optBoolean("fromPhrase") -> {
                runCatching { NativePhraseReminder.markPhraseWallet(context,me) };openWalletNatively(ticket,me,current,checked=true) }
            result.optBoolean("created") -> {
                walletOpenStep(ticket,me,current,JSObject(options.toString()).also { it.remove("catalogue");it.remove("payout")
                if(phrase)it.put("phraseSaved",true) }) }
            // Back from the external wallet's page: «My wallets» again, the wallet still open (no PIN).
            result.optBoolean("catalogue") -> openWalletNatively(ticket,me,current,catalogue=true)
            result.optBoolean("sharedPots") -> showPots(ticket,me,current,null)
        }
    }
    /** «Фраза записана» into the account's settings, tried again a few times - the wallet opening again at
     * once holds the vault, and a write refused then was lost without a word (the wallet asked for the check again). */
    private fun saveWalletPhrase(ticket:String,current:()->Boolean,tries:Int) {
        writeAccountSetting(ticket,current,"sm_wallet_phrase",done={ ok ->
            if(ok)return@writeAccountSetting
            if(tries<6 && current())linkMain.postDelayed({ if(current())saveWalletPhrase(ticket,current,tries+1) },1500L*(tries+1))
            else android.util.Log.w("SKAM","wallet phrase mark not saved")
        }) { "1" }
    }
    /** A new SKAM wallet takes gifts in USDT TRC-20 at once - its signed card ([card], from the wallet's
     * answer) becomes this account's own when it has none yet (a choice made before is never replaced). */
    private fun autoGift(ticket:String,me:String,current:()->Boolean,card:JSONObject) {
        val payload=card.optString("payload");val sig=card.optString("sig")
        if(payload.isEmpty() || sig.isEmpty())return
        submitOperation(Runnable {
            if(!current())return@Runnable
            // Review 2026-10-26: only an account without any card yet - one turned off on purpose (no addresses) or one this
            // build cannot read stays as it is.
            val own=runCatching { gateway.giftProfiles(ticket,listOf(me)) }.getOrNull() ?: return@Runnable
            if(own[me]!=null)return@Runnable
            val saved=runCatching { gateway.setOwnGift(ticket,com.skammessenger.ratchet.GiftProfile(payload,sig)) }.isSuccess
            if(saved)linkMain.post { if(current()) { com.skammessenger.chats.AppNotice.show(activity,R.string.gift_auto_on,long=true) } }
        })
    }
    /** Main thread: Settings → «Кошельки и подарки» natively (chats/NativeFinanceScreen); its rows open the flows they did. */
    private fun showFinance(ticket:String,me:String,current:()->Boolean) {
        if(!Store.wallet(activity))return
        financeScreen?.close();financeScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.FinanceSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-finance").apply { isDaemon=true }.start();return true }
            override fun open(what:String) { if(!current())return
                if(what=="pots") { showPots(ticket,me,current,null);return }
                if(what=="wallet") { openWalletNatively(ticket,me,current);return }
                if(what=="gifts")configureGiftsNatively(ticket,me,current) }
        }
        var made:com.skammessenger.chats.NativeFinanceScreen?=null
        made=com.skammessenger.chats.NativeFinanceScreen.show(owner,source) { if(financeScreen===made)financeScreen=null }
        financeScreen=made;raiseOverCovers()
    }
    // ---------- shared pots natively ----------
    private var potsScreen:com.skammessenger.chats.NativePotsScreen?=null
    /** Main: the pots of [group] (null: every group). The groups' history is read by the pots' engine (on its thread); a step
     * of the wallet (a vote, a payout, a new pot) goes to the page, whose typed wallet route opens the wallet's own screen. */
    private fun showPots(ticket:String,me:String,current:()->Boolean,group:Long?) {
        if(!Store.testnet(activity))return // the Nile pots: not in Play (К2), whatever asks
        potsScreen?.close();potsScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        // Review 2026-10-25: only with the native pots engine on for this account (the page started it, its switch allows
        // it); otherwise the page's own pots pages, so never two paths sending or finalizing.
        val engine=potEngine?.takeIf { it.ticket==ticket } ?: run {
            return }
        fun pot(hash:String,g:Long)=engine.ledger.pots().firstOrNull { it.hash==hash && it.config.optLong("groupId")==g }
        fun payloads(p:com.skammessenger.wallet.LedgerPot)=org.json.JSONArray().also { a -> engine.ledger.bundle(p,null).forEach { a.put(it.payload) } }
        fun membersOf(p:com.skammessenger.wallet.LedgerPot)=p.config.optJSONArray("members")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val source=object:com.skammessenger.chats.PotsSource {
            override val me=me
            override fun alive()=current() && potEngine===engine
            override fun run(task:Runnable)=runCatching { engine.thread.execute(task) }.isSuccess
            override fun pots(group:Long?)=engine.fresh(group).filter { me in membersOf(it) }.map { p ->
                val g=p.config.optLong("groupId")
                com.skammessenger.chats.PotItem(p.hash,g,p.config.optString("name"),p.config.optInt("threshold"),membersOf(p),
                    runCatching { onOperations { gateway.groupView(ticket,g)?.info?.name } }.getOrNull() ?: activity.getString(R.string.chats_group))
            }
            override fun snapshot(hash:String,group:Long)=pot(hash,group)?.let { com.skammessenger.wallet.PotBridgePolicy.snapshot(payloads(it)) }
            override fun chain(hash:String,group:Long)=pot(hash,group)?.let { com.skammessenger.wallet.PotBridgePolicy.chainStatus(payloads(it)) }
            override fun pendingDelivery(hash:String):Int {
                val pending=runCatching { com.skammessenger.wallet.WalletPotsV2.pendingIfConfigured(this@NativeTextPlugin,activity.applicationContext,me) }.getOrNull() ?: return 0
                return (0 until pending.length()).count { i -> runCatching { JSONObject(pending.getJSONObject(i).getString("payload")).optString("configHash")==hash }.getOrDefault(false) }
            }
            override fun names(group:Long,accounts:List<String>)=onOperations { accounts.associateWith { a ->
                if(a==me)activity.getString(R.string.chats_you) else knownContact(ticket,a)?.let { c -> c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" } }
                    .orEmpty().ifEmpty { a.take(9)+"…" } } }
            override fun labels(group:Long,members:List<String>):Map<String,String> {
                val cards=runCatching { onOperations { gateway.giftProfiles(ticket,members) } }.getOrNull() ?: return emptyMap()
                val names=names(group,members);val owners=HashMap<String,String?>()
                for((peer,card) in cards) { card ?: continue
                    val address=runCatching { com.skammessenger.wallet.WalletGiftProfile.validate(card.payload,peer).getJSONObject("assets").optString("USDT_TRON","") }.getOrDefault("")
                    // An address two members both name names nobody.
                    if(address.isNotEmpty())owners[address]=if(owners.containsKey(address))null else peer }
                return owners.mapNotNull { (address,peer) -> peer?.let { address to (names[it] ?: it.take(9)+"…") } }.toMap()
            }
            override fun groupMembers(group:Long)=runCatching { onOperations { gateway.groupView(ticket,group)?.head } }.getOrNull()
                ?.takeIf { !it.closed && me in it.members }?.members
            override fun restore(done:(Result<Pair<String,Long>>)->Unit) {
                if(!current())return
                val started=pickChatFile { uri ->
                    if(uri==null || !current())return@pickChatFile
                    val accepted=run(Runnable {
                        val r=runCatching {
                            val text=activity.contentResolver.openInputStream(uri)?.use { input ->
                                val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(64*1024)
                                while(true) { val n=input.read(buffer);if(n<0)break;out.write(buffer,0,n)
                                    require(out.size()<=5_000_000) { activity.getString(R.string.pot_restore_bad) } }
                                String(out.toByteArray(),Charsets.UTF_8) }
                                ?: throw IllegalArgumentException(activity.getString(R.string.pot_restore_bad))
                            val data=runCatching { JSONObject(text) }.getOrNull()
                            val events=data?.optJSONArray("events")
                            require(data?.optString("format")=="skam-pot-public-v1" && events!=null && events.length() in 1..10_000) { activity.getString(R.string.pot_restore_bad) }
                            // The whole copy is checked on a ledger of its own before any event reaches this one.
                            val check=com.skammessenger.wallet.PotLedger { message,sig,key -> runCatching { com.skammessenger.ratchet.DeviceIdentity.verifyExact(message,sig,key) }.getOrDefault(false) }
                            val texts=ArrayList<Triple<String,String,Long>>()
                            for(i in 0 until events.length()) {
                                val e=events.getJSONObject(i);val payload=JSONObject(e.getString("payload"))
                                val t=com.skammessenger.wallet.PotLedger.MARK+JSONObject().put("payload",e.getString("payload")).put("sig",e.getString("sig"))
                                check.ingest(t,payload.getString("actor"),payload.getLong("groupId"));texts.add(Triple(t,payload.getString("actor"),payload.getLong("groupId")))
                            }
                            val pot=check.pots().firstOrNull { me in membersOf(it) } ?: throw IllegalArgumentException(activity.getString(R.string.pot_not_member))
                            com.skammessenger.wallet.PotBridgePolicy.snapshot(org.json.JSONArray().also { a -> check.bundle(pot,null).forEach { a.put(it.payload) } })
                            for((t,actor,g) in texts)runCatching { engine.ledger.ingest(t,actor,g) }
                            pot.hash to pot.config.optLong("groupId")
                        }
                        linkMain.post { if(current())done(r) }
                    })
                    if(!accepted)done(Result.failure(IllegalStateException(activity.getString(R.string.pot_failed))))
                }
                if(!started)done(Result.failure(IllegalStateException(activity.getString(R.string.pot_failed))))
            }
            /** The wallet's pot step natively (pots.js action did it from the page): the pot's
             * bundle for it, the members' own signed payout cards for a payout or a vote, WalletPlugin's own pot window through a
             * native call for this account (it checks every signature and names the recipients from this account's contacts
             * itself); the approved event goes into the ledger and out to the group with the engine's next pass. */
            override fun act(action:String,hash:String?,group:Long,txID:String?,config:JSONObject?) {
                if(!current())return
                val failed={ text:String? -> com.skammessenger.chats.AppNotice.show(activity,com.skammessenger.wallet.WalletWords.shown(activity,text) ?: activity.getString(R.string.pot_failed)) }
                val accepted=run(Runnable {
                    val prepared=runCatching {
                        val p=hash?.let { pot(it,group) }
                        // A new pot is this account's own, for this group (the page checked the same).
                        if(config!=null)require(p==null && config.optLong("groupId")==group && config.optString("creator")==me)
                        else require(p!=null)
                        val bundle=p?.let { engine.ledger.bundle(it,txID) }.orEmpty()
                        val events=org.json.JSONArray().also { a -> bundle.forEach { e -> a.put(JSONObject().put("payload",e.payload).put("sig",e.sig)) } }
                        val recipients=org.json.JSONArray()
                        if(p!=null && action in setOf("propose","sign")) {
                            val cards=onOperations { gateway.giftProfiles(ticket,membersOf(p)) }
                            for((peer,card) in cards) if(card!=null)recipients.put(JSONObject().put("peer",peer).put("label","").put("payload",card.payload).put("sig",card.sig))
                        }
                        val lang=runCatching { com.skammessenger.chats.AccountUiSettings.of(onOperations { gateway.uiSettingsText(ticket) }).raw("sm_lang") }.getOrNull()
                            ?.takeIf { it=="ru" || it=="en" }?.takeIf { it=="en" || AppLanguage.russian }
                            ?: activity.resources.configuration.locales[0].language.takeIf { it=="en" || !AppLanguage.russian }?.let { "en" } ?: "ru"
                        JSObject().put("action",action).put("recipients",recipients).put("events",events).put("config",config?.toString() ?: "{}")
                            .put("txID",txID ?: "").put("skin","tone").put("theme","dark").put("lang",lang).put("codeKind","pin")
                    }
                    linkMain.post {
                        if(!current())return@post
                        val data=prepared.getOrNull()
                        val wallet=runCatching { module(WalletPlugin::class.java) }.getOrNull()
                        val identity=runCatching { crypto().nativeIdentitySession() }.getOrNull()
                        if(data==null || data.toString().length>380_000 || wallet==null || identity==null || identity.account!=me) { failed(null);return@post }
                        wallet.nativeCall(NativeWalletCall("potAction",data,identity) { result,message,_ ->
                            if(!current())return@NativeWalletCall
                            if(result==null) { failed(message);return@NativeWalletCall }
                            val payload=result.optString("payload");val sig=result.optString("sig")
                            if(payload.isEmpty() || sig.isEmpty())return@NativeWalletCall // the window was closed: nothing approved
                            // A stopped engine: the approved event waits in the wallet's journal for the next one.
                            if(potEngine!==engine)return@NativeWalletCall
                            runCatching { engine.thread.execute {
                                runCatching { engine.ledger.ingest(com.skammessenger.wallet.PotLedger.MARK+JSONObject().put("payload",payload).put("sig",sig),me,
                                    JSONObject(payload).optLong("groupId")) }
                                engine.kick()
                            } }
                        })
                    }
                })
                if(!accepted)failed(null)
            }
        }
        var made:com.skammessenger.chats.NativePotsScreen?=null
        made=com.skammessenger.chats.NativePotsScreen.show(owner,source,group) { if(potsScreen===made)potsScreen=null }
        potsScreen=made;raiseOverCovers()
    }
    private var spacesScreen:com.skammessenger.chats.NativeSpacesScreen?=null
    /** Whether [spacesScreen] is the tab bar's «Пространства» (the bar over its list) rather than Settings' section. */
    private var spacesTab=false
    /** Main thread: Settings → «Пространства» natively (chats/NativeSpacesScreen) over the same native calls the page made;
     * a voice channel is still the page's. Also the tab bar's own tab ([tab]): its list under the bar. */
    private fun showSpaces(ticket:String,current:()->Boolean,tab:Boolean=false) {
        spacesScreen?.close();spacesScreen=null;spacesTab=tab;if(!tab)tabBar?.lit(null)
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val account=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        // The cause, not its wrapper, is what the screen shows (review 2026-10-21); a slow queue gets two minutes.
        fun <T> onOps(body:()->T):T { val task=java.util.concurrent.FutureTask { demand(current(),VaultError.LOCKED);body() }
            demand(submitOperation(task),VaultError.UNAVAILABLE)
            try { return task.get(120,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        /** A read the screen waits for: ahead of the queued background work, as the open chat's. */
        fun <T> onOpsFirst(body:()->T):T { val task=java.util.concurrent.FutureTask { demand(current(),VaultError.LOCKED);body() }
            demand(submitFirst(task),VaultError.UNAVAILABLE)
            try { return task.get(120,java.util.concurrent.TimeUnit.SECONDS) } catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e } }
        fun shown(pk:String):String {
            // This account's own name (its photo's letter; 2026-11-19 the members list drew «В» from «Вы»).
            if(pk==account)runCatching { ownFacts(account)?.first }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            val c=runCatching { knownContact(ticket,pk) }.getOrNull()
            return c?.nickname?.ifEmpty { c.name }?.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }?.ifEmpty { null } ?: (pk.take(8)+"…") }
        fun nonce()=com.skammessenger.ratchet.DmV2Wire.base64Url(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) })
        val source=object:com.skammessenger.chats.SpacesSource {
            override val me=account
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-spaces").apply { isDaemon=true }.start();return true }
            override fun manifests()=onOps { gateway.spaceDocuments(ticket).mapNotNull { runCatching { com.skammessenger.spaces.SpaceManifestWire.decode(it.first) }.getOrNull() } }
            override fun people():List<com.skammessenger.chats.Invitee> {
                val names=LinkedHashMap<String,String>()
                var after:String?=null;var pages=0
                do { val next=onOps { val page=gateway.contacts(ticket,after,100)
                        for(c in page.contacts) if(c.added && c.peer!=account)names[c.peer]=c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else c.peer.take(8)+"…" }
                        page.nextRecordId }
                    after=next } while(after!=null && ++pages<64)
                // A deleted account is offered to no space.
                val gone=deletedNow(ticket,account,names.keys);gone.forEach { names.remove(it) }
                return names.entries.map { com.skammessenger.chats.Invitee(it.key,it.value) }.sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale("ru"))) { it.name })
            }
            override fun name(account:String)=onOps { shown(account) }
            override fun overview()=onOpsFirst {
                val all=gateway.spaceDocuments(ticket).mapNotNull { runCatching { com.skammessenger.spaces.SpaceManifestWire.decode(it.first) }.getOrNull() }
                    .filter { it.owner==account || account in it.members }
                val names=all.flatMap { listOf(it.owner)+it.members.keys }.toSet().associateWith { shown(it) }
                Triple(all,names,all.flatMap { m -> m.channels.map { it.group } }.associateWith { g -> runCatching { gateway.groupView(ticket,g)?.head?.owner }.getOrNull() })
            }
            override fun newSpaceId()=nonce()
            override fun createGroup(name:String)=onOps { gateway.createGroup(ticket,nonce(),name).group }
            override fun publish(draft:JSONObject):Int {
                val space=draft.getString("space")
                val previous=onOps { ownSpaceManifest(ticket,account,space) }
                // Each channel's group holds who sees it by the draft (each role's word, not only the
                // channel's «only these roles»): the missing are invited first (spaces.js invitePlan) so that the document
                // reaches them by the general channels; the ones the space put there who no longer see it go after.
                val parts=onOps { spaceDraftParts(draft) }
                val probe=com.skammessenger.spaces.SpaceManifest(com.skammessenger.spaces.SpaceManifest.VERSION,"",space,account,1,null,"-",
                    parts.roles,parts.channels,parts.members,1,parts.categories)
                val leave=ArrayList<Pair<Long,String>>()
                for(c in probe.channels) {
                    val roster=runCatching { onOps { gateway.groupView(ticket,c.group)?.head?.members?.toSet() } }.getOrNull() ?: continue
                    val (invite,remove)=probe.rosterPlan(c,roster)
                    for(m in invite)runCatching { onOps { gateway.inviteToGroup(ticket,c.group,m) } }
                    // The document is the channels' rule (review 2026-10-25): whoever it does not seat goes, a removal that failed too.
                    for(m in remove) if(m!=account)leave.add(c.group to m)
                }
                val refused=onOps { publishSpaceDraft(ticket,JSONObject(draft.toString()).put("ticket",ticket)) }.optInt("refused")
                for((g,m) in leave)runCatching { onOps { gateway.changeGroupRoster(ticket,g,"remove",m) } }
                // The roles' rights onto the channels' groups (what did not go through now is made again next time).
                rightsLeft=runCatching { onOps { ownSpaceManifest(ticket,account,space) }?.let { applySpaceRights(ticket,account,previous,it) } ?: 0 }.getOrDefault(1)
                return refused
            }
            @Volatile private var rightsLeft=0
            override fun rightsLeft()=rightsLeft
            override fun openChat(peer:String) { if(current())mountNativeChat(ticket,account,current,peer=peer) }
            override fun atRoot(root:Boolean) { if(!tab || !current())return
                if(root) { tabBar?.lit("spaces");tabBar?.raise() } else spacesScreen?.let { s -> tabBar?.lit("spaces");s.raise() } }
            override fun groupOwner(group:Long)=onOps { gateway.groupView(ticket,group)?.head?.owner }
            override fun openGroup(group:Long) { if(current())mountNativeChat(ticket,account,current,group=group) }
            override fun joinVoice(space:String,group:Long) { if(!current())return
                if(session==null)return
                // No page: who the channel is open to from the space documents, then the native channel and its sheet.
                Thread({ val found=runCatching { onOps { spaceVoiceAudience(ticket,group) } }.getOrNull()
                    linkMain.post { if(!current())return@post
                        if(found==null)return@post toastNoPage(R.string.no_page_voice_failed)
                        voiceAudience[group]=found.second
                        runCatching { voiceChannel(ticket,account).joinChannel(group,found.first,callController(ticket,account).call!=null);showVoiceSheet(ticket,account) }
                            .onFailure { toastNoPage(R.string.no_page_voice_failed) } } },"skam-space-voice").apply { isDaemon=true }.start() }
            override fun book(space:String)=onOps { gateway.payrollBook(ticket,space)?.let { JSONObject(it) } }
            override fun setTerms(space:String,terms:JSONObject,sales:JSONObject) { onOps {
                val t=terms.keys().asSequence().associateWith { r -> val x=terms.getJSONObject(r)
                    com.skammessenger.spaces.PayrollBook.Terms(x.getLong("salary"),x.getLong("share").also { demand(it in 0..10_000,VaultError.INVALID) }.toInt()) }
                val s=sales.keys().asSequence().associateWith { p -> val m=sales.getJSONObject(p);m.keys().asSequence().associateWith { m.getLong(it) } }
                gateway.putPayrollTerms(ticket,space,t,s) } }
            override fun checkPayouts(space:String):Int {
                val r=onOps { val text=gateway.payrollBook(ticket,space) ?: return@onOps emptyList<com.skammessenger.spaces.PayoutJournal.Entry>()
                    com.skammessenger.spaces.PayrollWire.decode(text).second.toCheck().filter { it.tx!=null }.takeLast(20).asReversed() }
                if(r.isEmpty())return 0
                val key="$account/$space";val now=android.os.SystemClock.elapsedRealtime()
                val start=synchronized(payoutChecks) { val last=payoutChecks[key];if(last!=null && now-last<60_000L)false else { payoutChecks[key]=now;true } }
                if(!start)return 0
                payoutChecker.execute { checkOnChain(account,space,r) }
                return r.size
            }
            override fun preparePayout(space:String,period:String,members:List<String>)=onOps {
                preparePayoutFor(ticket,JSONObject().put("ticket",ticket).put("space",space).put("period",period).put("members",org.json.JSONArray(members)).put("extra",org.json.JSONArray())) }
            override fun otherPhones()=onOps { gateway.ownDevices(ticket).count { it.active && !it.thisDevice } }
            // The planned payout through the wallet opened natively (spaces.js payPlanned).
            override fun pay(space:String,token:String) { linkMain.post { if(current())openWalletNatively(ticket,account,current,payout=JSObject().put("space",space).put("token",token)) } }
            override fun resend() { runCatching { onOps { gateway.resendOwnSpaces(ticket) } } }
        }
        var made:com.skammessenger.chats.NativeSpacesScreen?=null
        made=com.skammessenger.chats.NativeSpacesScreen.show(owner,source,tab) { if(spacesScreen===made || spacesScreen==null) { spacesScreen=null;if(spacesTab)tabBar?.lit(null);spacesTab=false } }
        spacesScreen=made;raiseOverCovers()
        if(tab) { tabBar?.lit("spaces");tabBar?.raise() }
    }
    private var adminScreen:com.skammessenger.chats.NativeAdminScreen?=null
    /** Main thread: Settings → «Жалобы» / «Заблокированные» / «Администраторы» natively (chats/NativeAdminScreen). */
    private fun showAdmin(ticket:String,current:()->Boolean,kind:String) {
        adminScreen?.close();adminScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val source=object:com.skammessenger.chats.AdminSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-admin").apply { isDaemon=true }.start();return true }
            override fun request(payload:JSONObject):JSONObject { demand(current(),VaultError.LOCKED);return net().requestNative(me,payload) }
            override fun openPerson(peer:String) { if(current())showContactCard(ticket,current,peer) }
            override fun changed() {}
        }
        var made:com.skammessenger.chats.NativeAdminScreen?=null
        made=com.skammessenger.chats.NativeAdminScreen.show(owner,source,kind) { if(adminScreen===made)adminScreen=null }
        adminScreen=made;raiseOverCovers()
    }
    private var appearanceScreen:com.skammessenger.chats.NativeAppearanceScreen?=null
    /** Main thread: Settings → «Оформление чатов» natively (chats/NativeAppearanceScreen); the look is the page's to keep. */
    private fun showAppearance(current:()->Boolean) {
        appearanceScreen?.close();appearanceScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        fun ask(script:String,done:(String?)->Unit) { if(!current()) { done(null);return };linkMain.post { done(null) } }
        val source=object:com.skammessenger.chats.AppearanceSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-appearance").apply { isDaemon=true }.start();return true }
            // With no page («Без WebView») the look is kept natively (chats/ChatLook); with the page, the page
            // keeps it and each read of it is kept natively too.
            override fun state(done:(JSONObject?)->Unit) {
                if(session!=null) { done(if(current())com.skammessenger.chats.ChatLook.state(context) else null);return }
                ask("appearance()") { r -> val st=runCatching { JSONObject(r ?: "") }.getOrNull();com.skammessenger.chats.ChatLook.keepFromPage(com.skammessenger.chats.ChatLook.prefs(context),st);done(st) } }
            override fun change(change:JSONObject,done:(Boolean)->Unit) {
                if(session!=null) { done(current() && com.skammessenger.chats.ChatLook.change(com.skammessenger.chats.ChatLook.prefs(context),change));return }
                ask("setAppearance($change)") { r -> done(r=="true") } }
            override fun reset(done:(Boolean)->Unit) {
                if(session!=null) { done(current() && com.skammessenger.chats.ChatLook.reset(com.skammessenger.chats.ChatLook.prefs(context)));return }
                ask("resetAppearance()") { r -> done(r=="true") } }
            override fun undo(done:(Boolean)->Unit) {
                if(session!=null) { done(current() && com.skammessenger.chats.ChatLook.undo(com.skammessenger.chats.ChatLook.prefs(context)));return }
                ask("undoAppearance()") { r -> done(r=="true") } }
            override fun pickPhoto() { if(current())pickWallpaper(current) }
            override fun themeChosen() { if(current())retheme(current) }
        }
        var made:com.skammessenger.chats.NativeAppearanceScreen?=null
        made=com.skammessenger.chats.NativeAppearanceScreen.show(owner,source) { if(appearanceScreen===made)appearanceScreen=null }
        appearanceScreen=made;raiseOverCovers()
    }
    /** The theme just chosen (SkamTheme.choose made it this run's) on the screens at once, with no restart and no code to enter
     * again - the controls' colours and the bars, the chat list drawn again in place (its reading goes on), the tab bar, the
     * «Настройки» home and «Оформление чатов» made again; «Контакты» and «Аккаунт» are made again when next shown, and every
     * screen opened later is made in it. With no tab screens of an account (never so from «Оформление чатов») SKAM starts
     * again as before. Main. */
    /** Main: the language just chosen on the screens at once - no restart, no code to type again. The chat list draws its rows again; the tabs, «Настройки» and the account's page are made anew. */
    private fun relanguage(current:()->Boolean) {
        val ticket=settingsTicket;val me=settingsMe
        if(ticket==null || me==null || !current()) { restartApp();return }
        com.skammessenger.chats.Motion.instantly {
            chatList?.takeIf { chatListTicket==ticket }?.retheme()
            contactsList?.close();contactsList=null
            accountPage?.close();accountPage=null;accountTicket=null
            settingsHome?.close();settingsHome=null;settingsTicket=null
            tabBar?.close();tabBar=null
            showSettingsHome(ticket,me,current,true,tabBottom)
            showTabBar(ticket,me,current,true)
        }
        tabBar?.setUnread(unreadFor(ticket).values.sum())
    }
    private fun retheme(current:()->Boolean) {
        val ticket=settingsTicket;val me=settingsMe
        if(ticket==null || me==null || !current()) { restartApp();return }
        // The old colours flow into the new ones (chats/ThemeFade).
        com.skammessenger.chats.ThemeFade.over(activity) { if(current() && settingsTicket==ticket)rethemeNow(ticket,me,current) else restartApp() }
    }
    private fun rethemeNow(ticket:String,me:String,current:()->Boolean) {
        runCatching { activity.theme.applyStyle(com.skammessenger.chats.SkamTheme.controls(activity),true) }
        runCatching { com.skammessenger.wallet.WalletUi(activity).styleSystemBars(activity.window) }
        runCatching { (activity as? MainActivity)?.groundChanged() }
        com.skammessenger.chats.Motion.instantly {
            chatList?.takeIf { chatListTicket==ticket }?.retheme()
            contactsList?.close();contactsList=null
            accountPage?.close();accountPage=null;accountTicket=null
            appearanceScreen?.close();appearanceScreen=null
            settingsHome?.close();settingsHome=null;settingsTicket=null
            tabBar?.close();tabBar=null
            showSettingsHome(ticket,me,current,true,tabBottom)
            showTabBar(ticket,me,current,true)
            showAppearance(current)
        }
        tabBar?.setUnread(unreadFor(ticket).values.sum())
    }
    private var backupScreen:com.skammessenger.chats.NativeBackupScreen?=null
    /** Main thread: Settings → «Резервная копия» natively (chats/NativeBackupScreen); its rows open the secure windows through
     * the page's own calls (showRecoveryPhrase, showBackupString), as its rows did. */
    private fun showBackup(current:()->Boolean) {
        backupScreen?.close();backupScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.BackupSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-backup-settings").apply { isDaemon=true }.start();return true }
            // With no page the session's own entry shows them; whether a code is on
            // is the vault's own answer (an account with a PIN starts without the page too).
            override fun withoutCode(done:(Boolean?)->Unit) {
                session?.let { s -> done(s.ticket?.let { t -> runCatching { !gateway.pinEnabled(t) }.getOrNull() });return }
                linkMain.post { done(null) } }
            override fun showPhrase()=openRecoveryPhrase(current)
            override fun showBackupString() {
                if(!current())return
                val s=session
                if(s!=null) { s.entryDirect("showBackupString",{ p,c,t -> p.showBackupStringDirect(c,t) }) { r -> r.onFailure { toastNoPage(R.string.no_page_copy_failed) } };return }
            }
        }
        var made:com.skammessenger.chats.NativeBackupScreen?=null
        made=com.skammessenger.chats.NativeBackupScreen.show(owner,source) { if(backupScreen===made)backupScreen=null }
        backupScreen=made;raiseOverCovers()
    }
    /** Main: the recovery phrase's own secure window (its PIN first) - «Резервная копия» in «Безопасность». */
    private fun openRecoveryPhrase(current:()->Boolean) {
        if(!current())return
        val s=session ?: return
        s.entryDirect("showRecoveryPhrase",{ p,c,t -> p.showRecoveryPhraseDirect(c,t,com.skammessenger.history.NativeCodePad.Kind.PIN,false) }) { r -> r.onFailure { toastNoPage(R.string.no_page_phrase_failed) } }
    }
    /** A short word for a step a native screen took with no page and that failed (its screen stays). */
    private fun toastNoPage(text:Int) { runCatching { com.skammessenger.chats.AppNotice.show(activity,text) } }
    /** The build a report names (report.js BUILD_STAMP's place): the version and its code. */
    private fun reportBuild()=runCatching { activity.packageManager.getPackageInfo(activity.packageName,0)
        .let { "${it.versionName} (${com.skammessenger.updates.UpdateEngine.code(it)})" } }.getOrDefault("?").take(40)
    /** A key (43 letters of base64url) as a short print (report.js sanitize): the same peer seen again, never who. */
    private fun reportMask(text:String)=Regex("[A-Za-z0-9_-]{43}").replace(text) { "«ключ:"+it.value.take(6)+"»" }
    /** Off Main, no page: a problem report as report.js buildReport made it - the build, the phone, the screen,
     * the time zone, the line, the call, the person's words, then this app's own log (its SKAM lines: kinds and durations, keys
     * masked). The person sees all of it before it goes. */
    private fun nativeReportText(note:String):String {
        val offset=java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())/3_600_000.0
        val dm=activity.resources.displayMetrics
        val head=mutableListOf("сборка: "+reportBuild(),"среда: приложение Android, без страницы",
            "система: Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}), ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            "экран: ${dm.widthPixels}x${dm.heightPixels}",
            "время в журнале: местное для устройства, сдвиг от всемирного "+(if(offset>=0)"+" else "")+(if(offset%1.0==0.0)offset.toInt().toString() else offset.toString())+" ч",
            "связь: "+(if(NetPlugin.signedIn())"есть" else "нет"),"звонок: "+(if(nativeCalls!=null)"логика звонков включена" else "нет"))
        if(note.isNotBlank())head.add("что случилось (со слов человека): "+reportMask(note.trim().take(2000)))
        val log=runCatching { val p=Runtime.getRuntime().exec(arrayOf("logcat","-d","-t","400","-v","time","SKAM:W","SKAM-Call:I","AndroidRuntime:E","*:S"))
            try { p.inputStream.bufferedReader().readText() } finally { p.destroy() } }.getOrDefault("")
        // Whole lines only (2026-11-19: the kept tail began mid-line, «ming: slow task…»).
        val body=reportMask(log).let { all -> if(all.length<=15_000)all else all.takeLast(15_000).substringAfter('\n') }
        return (head.joinToString("\n")+"\n\n--- журнал ---\n"+body).take(19_500)
    }
    private var helpScreen:com.skammessenger.chats.NativeHelpScreen?=null
    /** Report results the page has told (id → true / false / error text), read by [showHelp]'s send. */
    private var reportSeq=0
    /** Main thread: Settings → «Помощь» natively (chats/NativeHelpScreen); the report is built and sent by the page. */
    private fun showHelp(ticket:String,current:()->Boolean) {
        helpScreen?.close();helpScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.HelpSource {
            override fun alive()=current()
            // The page made native, step 1c: read and kept here (report.js autoSend: on only for "1"); the page's copy follows.
            override fun errorReports(done:(Boolean?)->Unit) {
                if(!current()) { done(null);return }
                val queued=submitOperation(Runnable {
                    val on=runCatching { demand(current(),VaultError.LOCKED)
                        com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).raw("sm_error_reports")=="1" }.getOrNull()
                    linkMain.post { done(on) } })
                if(!queued)linkMain.post { done(null) }
            }
            override fun setErrorReports(on:Boolean,done:(Boolean?)->Unit) {
                if(!current()) { done(null);return }
                writeAccountSetting(ticket,current,"sm_error_reports",{ ok -> done(if(ok)on else null) }) { if(on)"1" else "0" }
            }
            override fun errorReportsData(done:(String?)->Unit) {
                if(!current()) { done(null);return }
                if(session!=null) { done(activity.getString(R.string.no_page_report_data));return } // No page: the same list.
                linkMain.post { done(null) }
            }
            override fun run(task:Runnable):Boolean { Thread(task,"skam-help").apply { isDaemon=true }.start();return true }
            override fun report(note:String,done:(String?)->Unit) {
                if(!current()) { done(null);return }
                // No page: the report is made here, the same head as report.js buildReport.
                if(session!=null) { Thread({ val t=runCatching { nativeReportText(note) }.getOrNull();linkMain.post { done(t) } },"skam-report").apply { isDaemon=true }.start();return }
                linkMain.post { done(null) }
            }
            override fun send(note:String,done:(Any?)->Unit) {
                if(!current()) { done(null);return }
                val me=session?.me
                if(session!=null) {
                    if(me==null) { done(false);return }
                    Thread({ val ok=runCatching { demand(current(),VaultError.LOCKED)
                        net().requestNative(me,JSONObject().put("t","send_report").put("kind","manual").put("build",reportBuild()).put("text",nativeReportText(note)))!=null }.getOrDefault(false)
                        linkMain.post { done(ok) } },"skam-report").apply { isDaemon=true }.start()
                    return
                }
                val id=++reportSeq
                val started=android.os.SystemClock.elapsedRealtime()
                val poll=object:Runnable { override fun run() {
                    if(!current()) { done(null);return }
                    linkMain.post { done(false) }
                } }
                linkMain.postDelayed(poll,400)
            }
        }
        var made:com.skammessenger.chats.NativeHelpScreen?=null
        made=com.skammessenger.chats.NativeHelpScreen.show(owner,source) { if(helpScreen===made)helpScreen=null }
        helpScreen=made;raiseOverCovers()
    }
    private var aboutScreen:com.skammessenger.chats.NativeAboutScreen?=null
    /** Main thread: Settings → «О приложении» natively (chats/NativeAboutScreen). The build stamp is the page's, read first. */
    private fun showAbout(current:()->Boolean) {
        aboutScreen?.close();aboutScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        linkMain.post {
            if(!current() || aboutScreen!=null)return@post
            val stamp=""
            val info=runCatching { activity.packageManager.getPackageInfo(activity.packageName,0) }.getOrNull()
            val version=listOfNotNull(info?.let { "${it.versionName} (${com.skammessenger.updates.UpdateEngine.code(it)})" },stamp.takeIf { it.isNotBlank() }).joinToString(" · ")
            val engine=if(BuildConfig.QA_BUILD || Store.play(activity))null else runCatching { com.skammessenger.updates.UpdateEngine.get(activity) }.getOrNull()
            val source=object:com.skammessenger.chats.AboutSource {
                override fun alive()=current()
                override fun run(task:Runnable):Boolean { Thread(task,"skam-about").apply { isDaemon=true }.start();return true }
                override fun version()=version
                override fun nativeCalls(done:(Boolean?)->Unit) {
                    // The switch is the page's: with no page («Без WebView») it cannot be read or set, so it is not shown.
                    if(!BuildConfig.QA_BUILD || session!=null) { done(null);return }
                    linkMain.post { done(false) }
                }
                override fun setNativeCalls(on:Boolean,done:(Boolean)->Unit) {
                    if(!current()) { done(false);return }
                    linkMain.post { done(false) }
                }
                override val updates:com.skammessenger.chats.AboutSource.Updates?=engine?.let { e -> object:com.skammessenger.chats.AboutSource.Updates {
                    private var listener:((com.skammessenger.updates.UpdateState)->Unit)?=null
                    override fun watch(changed:(com.skammessenger.chats.UpdateView)->Unit) {
                        unwatch()
                        val l:(com.skammessenger.updates.UpdateState)->Unit={ s -> changed(com.skammessenger.chats.UpdateView(s.phase,e.installed.versionName ?: "",
                            s.update?.versionName,s.update?.size ?: 0L,s.downloaded,s.error?.name)) }
                        listener=l;e.subscribe(l)
                    }
                    override fun unwatch() { listener?.let { e.unsubscribe(it) };listener=null }
                    override fun check() { e.check(true) }
                    override fun install() {
                        if(e.state.update==null || !current())return
                        runCatching { activity.startActivity(android.content.Intent(activity,com.skammessenger.updates.UpdateActivity::class.java)) }
                    }
                } }
            }
            var made:com.skammessenger.chats.NativeAboutScreen?=null
            made=com.skammessenger.chats.NativeAboutScreen.show(owner,source) { if(aboutScreen===made)aboutScreen=null }
            aboutScreen=made;raiseOverCovers()
        }
    }
    private var privacyScreen:com.skammessenger.chats.NativePrivacyScreen?=null
    /** Main thread: Settings → «Приватность» natively (chats/NativePrivacyScreen). */
    private fun showPrivacy(ticket:String,current:()->Boolean,photoOnly:Boolean=false) {
        privacyScreen?.close();privacyScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val source=object:com.skammessenger.chats.PrivacySource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-privacy-settings").apply { isDaemon=true }.start();return true }
            override fun receipts():Boolean=onOperations { demand(current(),VaultError.LOCKED)
                com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).sendReceipts() }
            override fun setReceipts(on:Boolean) { if(current())writeAccountSetting(ticket,current,"sm_send_receipts") { if(on)"true" else "false" } }
            // The page made native, step 1b: read and kept here by the page's own rules (group-join.js); its copy follows.
            override fun groupJoin(done:(String?)->Unit) {
                val queued=submitOperation(Runnable {
                    val mode=runCatching { demand(current(),VaultError.LOCKED)
                        com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).groupJoin() }.getOrNull()
                    linkMain.post { done(mode) } })
                if(!queued)linkMain.post { done(null) }
            }
            override fun setGroupJoin(mode:String,done:(Boolean)->Unit) {
                if(!current() || mode !in setOf("auto","contacts","invite")) { done(false);return }
                writeAccountSetting(ticket,current,"sm_group_join",done) { old ->
                    com.skammessenger.chats.AccountUiSettings.groupJoinChoice(old,mode,System.currentTimeMillis()) }
            }
            override fun presenceWho():String? {
                demand(current(),VaultError.LOCKED)
                return runCatching { net().requestNative(me,JSONObject().put("t","presence_settings_get_v1")).optString("who") }.getOrNull()?.takeIf { it=="all" || it=="contacts" || it=="nobody" }
            }
            override fun setPresenceWho(who:String) {
                demand(current(),VaultError.LOCKED)
                val kept=net().requestNative(me,JSONObject().put("t","presence_settings_set_v1").put("who",who)).optString("who")
                demand(kept==who,VaultError.UNAVAILABLE)
            }
            override fun incoming():com.skammessenger.chats.IncomingPolicy? {
                demand(current(),VaultError.LOCKED)
                return com.skammessenger.chats.IncomingPolicy.parse(net().requestNative(me,JSONObject().put("t","privacy_state")))?.also { applyIncoming(ticket,current,it) }
            }
            override fun setIncoming(messages:String,media:String,voice:String):com.skammessenger.chats.IncomingPolicy {
                demand(current(),VaultError.LOCKED)
                val r=net().requestNative(me,JSONObject().put("t","set_privacy").put("policy",JSONObject().put("messages",messages).put("media",media).put("voice",voice)))
                return com.skammessenger.chats.IncomingPolicy.parse(r)?.also { applyIncoming(ticket,current,it) } ?: throw IllegalStateException("privacy")
            }
            override fun blocked():List<Pair<String,String>>? {
                demand(current(),VaultError.LOCKED)
                val a=net().requestNative(me,JSONObject().put("t","safety_state")).optJSONArray("blocked") ?: return null
                val peers=(0 until minOf(a.length(),5000)).mapNotNull { (a.opt(it) as? String)?.takeIf { p -> Regex("^[A-Za-z0-9_-]{43}$").matches(p) } }
                return onOperations { demand(current(),VaultError.LOCKED);peers.map { p ->
                    val c=runCatching { gateway.contact(ticket,p) }.getOrNull()
                    p to (c?.nickname?.takeIf { it.isNotBlank() } ?: c?.name?.takeIf { it.isNotBlank() } ?: c?.handle?.takeIf { it.isNotBlank() }?.let { "@$it" } ?: (p.take(10)+"…"))
                } }
            }
            override fun unblock(peer:String) { demand(current(),VaultError.LOCKED)
                net().requestNative(me,JSONObject().put("t","set_block").put("peer",peer).put("blocked",false))
                linkMain.postDelayed({ if(current())contactCard?.refresh() },800) }
            // The photo removed natively (native-profile-photos.js removeNativeProfilePhoto): a card
            // without a photo goes to this account's contacts and other phones; the page's shown copy goes with it.
            override fun removePhoto()=removeOwnPhoto(ticket,current)
            override fun photoAudience():Pair<Int,List<String>> = onOperations { demand(current(),VaultError.LOCKED)
                gateway.photoAudience(ticket).let { it.mode to it.except } }
            override fun setPhotoAudience(mode:Int,except:List<String>) { onOperations { demand(current(),VaultError.LOCKED)
                gateway.setPhotoAudience(ticket,com.skammessenger.history.PhotoAudience(mode,except)) } }
            override fun photoPeople():List<Pair<String,String>> = onOperations { demand(current(),VaultError.LOCKED)
                gateway.photoPeople(ticket).map { p -> val c=runCatching { gateway.contact(ticket,p) }.getOrNull()
                    p to (c?.nickname?.takeIf { it.isNotBlank() } ?: c?.name?.takeIf { it.isNotBlank() } ?: c?.handle?.takeIf { it.isNotBlank() }?.let { "@$it" } ?: (p.take(10)+"…")) } }
        }
        var made:com.skammessenger.chats.NativePrivacyScreen?=null
        made=com.skammessenger.chats.NativePrivacyScreen.show(owner,source,{ if(privacyScreen===made)privacyScreen=null },photoOnly,
            if(photoOnly)null else securitySource(ticket,current) { privacyScreen!=null })
        privacyScreen=made;raiseOverCovers()
    }
    /** The photo removed natively (native-profile-photos.js removeNativeProfilePhoto): a card
     * without a photo goes to this account's contacts and other phones; the page's shown copy goes with it. */
    private fun removeOwnPhoto(ticket:String,current:()->Boolean) {
        if(!current())return
        val toast={ text:String -> com.skammessenger.chats.AppNotice.show(activity,text) }
        val queued=submitOperation(Runnable {
            val done=runCatching { demand(current(),VaultError.LOCKED);gateway.setOwnProfile(ticket,null) }.isSuccess
            linkMain.post {
                if(!current())return@post
                if(done) { toast(activity.getString(R.string.photo_removed)) }
                else toast(activity.getString(R.string.photo_remove_failed))
            }
        })
        if(!queued)toast(activity.getString(R.string.photo_remove_failed))
    }
    private var photoDialog:android.app.Dialog?=null
    /** «Убрать фото?» natively, then [removeOwnPhoto]. Main thread. */
    private fun confirmOwnPhotoRemoval(ticket:String,current:()->Boolean) {
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.privacy_photo_remove_title))
            .setMessage(activity.getString(R.string.privacy_photo_remove_text)).setNegativeButton(activity.getString(R.string.notif_cancel),null)
            .setPositiveButton(activity.getString(R.string.privacy_photo_remove)) { _,_ -> if(current())removeOwnPhoto(ticket,current) }.create()
        photoDialog?.dismiss();photoDialog=d;ui.showSteady(d)
    }
    /** «Фото профиля»: from the gallery or the camera, natively. Main thread. */
    private fun photoSourceSheet(current:()->Boolean,chosen:(String)->Unit) {
        photoDialog?.dismiss()
        photoDialog=com.skammessenger.chats.NativeChoiceSheet.show(activity,activity.getString(R.string.privacy_photos),null,listOf(
            activity.getString(R.string.frames_photo_gallery) to { if(current())chosen("gallery") },
            activity.getString(R.string.frames_photo_camera) to { if(current())chosen("camera") }),activity.getString(R.string.notif_cancel))
    }
    /** The page made native, step 1: one of the open account's settings written to its vault
     * here - read, changed by [change] (the old raw value, or null) and kept by the page's own rules (AccountUiSettings.changed:
     * only that key, everything else in the vault as it was) on the operations thread, never on Main - then the page's working
     * copy follows without saving it back (account-settings.js applyNativeSetting). [done] on Main: whether it was kept. Each
     * setting has this one writer now. */
    /** No page: what group-join.js kept of a link's join request - this account's wish, accepted whatever
     * the join mode while it waits (7 days; the newest 100). */
    private fun keepGroupRequested(ticket:String,current:()->Boolean,group:Long) {
        writeAccountSetting(ticket,current,"sm_group_requested") { old ->
            val now=System.currentTimeMillis();val all=runCatching { JSONObject(old ?: "{}") }.getOrNull() ?: JSONObject()
            val kept=all.keys().asSequence().mapNotNull { k -> val at=all.optLong(k,-1L)
                if(Regex("[1-9][0-9]{0,15}").matches(k) && k!=group.toString() && at>now-7*86_400_000L && at<=now+300_000L)k to at else null }.toMutableList()
            kept.add(group.toString() to now)
            JSONObject().apply { for((k,at) in kept.takeLast(100))put(k,at) }.toString()
        }
    }
    /** No page: who added this account to [group] and when (group-join.js rememberAddedBy; the group's chat says it), newest 200. */
    private fun keepAddedBy(ticket:String,current:()->Boolean,group:Long,by:String,at:Long) {
        writeAccountSetting(ticket,current,"sm_group_added_by") { old ->
            val all=runCatching { JSONObject(old ?: "{}") }.getOrNull() ?: JSONObject()
            all.remove(group.toString());all.put(group.toString(),JSONObject().put("by",by).put("at",at))
            val keys=all.keys().asSequence().toList();for(k in keys.take(maxOf(0,keys.size-200)))all.remove(k)
            all.toString()
        }
    }
    private fun writeAccountSetting(ticket:String,current:()->Boolean,key:String,done:(Boolean)->Unit={},change:(String?)->String?) {
        var value:String?=null
        val queued=submitOperation(Runnable {
            val ok=current() && runCatching {
                val text=gateway.uiSettingsText(ticket)
                value=change(com.skammessenger.chats.AccountUiSettings.of(text).raw(key))
                val next=com.skammessenger.chats.AccountUiSettings.changed(text,key,value) ?: return@runCatching false
                gateway.putUiSettings(ticket,next);settingsCache=null
                synchronized(nativeWrites) { nativeWrites[key]=ticket to value };true
            }.getOrDefault(false)
            linkMain.post {
                done(ok)
            }
        })
        if(!queued)linkMain.post { done(false) }
    }
    /** The look last written to the account's settings, when, and the
     * write waiting its turn - at most one write every 10 s, the newest rows always written. Main thread. */
    private var pinLookText:String?=null
    private var pinLookAt=0L
    private var pinLookWrite:Runnable?=null
    /** The look kept in the account's settings as the code's opening read it (its rows, its time), or null. */
    @Volatile private var pinLookStored:Triple<String,String,Long>?=null // the entry's ticket, the rows, their time
    private fun keepPinLook(ticket:String,current:()->Boolean,rows:List<com.skammessenger.chats.ChatRow>) {
        val text=com.skammessenger.chats.StartSnapshot.rowsJson(rows).toString()
        if(text==pinLookText)return
        pinLookText=text
        // The look the
        // code's opening read (showPinLook) is written again only when it changed or is a day old.
        pinLookStored?.let { (t,kept,at) -> if(t==ticket && kept==text && System.currentTimeMillis()-at in 0L until 86_400_000L)return }
        pinLookWrite?.let { linkMain.removeCallbacks(it) }
        val write=Runnable {
            pinLookWrite=null;pinLookAt=android.os.SystemClock.elapsedRealtime()
            submitOperation(Runnable {
                if(!current())return@Runnable
                runCatching {
                    // Only beside the page's own settings (a new account's first write stays the page's).
                    val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: return@runCatching
                    all.put(com.skammessenger.chats.StartSnapshot.PIN_SETTING,com.skammessenger.chats.StartSnapshot.pinLook(org.json.JSONArray(text)))
                    gateway.putUiSettings(ticket,all.toString());settingsCache=null
                    pinLookStored=Triple(ticket,text,System.currentTimeMillis())
                }
            })
        }
        pinLookWrite=write
        linkMain.postDelayed(write,maxOf(0L,10_000L-(android.os.SystemClock.elapsedRealtime()-pinLookAt)))
    }
    /** Operations thread, right after a code opened the account of [ticket] (before the page's next calls): its kept look
     * (StartSnapshot.PIN_SETTING) drawn at once - on a start only (no list or chat of this run up yet), never with the phone
     * locked. Only that account's own code reaches it (a hidden account never keeps one; one kept before it was hidden is
     * still its own, shown only after its own code). */
    private fun showPinLook(ticket:String,expectedPage:Long) {
        val settings=runCatching { gateway.openedUiSettingsText(ticket) }
            .onFailure { android.util.Log.w("SKAM","timing: pin look unread "+it.javaClass.simpleName) }.getOrNull()
        pinLookStored=runCatching { JSONObject(settings ?: "").optJSONObject(com.skammessenger.chats.StartSnapshot.PIN_SETTING)
            ?.let { o -> o.optJSONArray("rows")?.toString()?.let { Triple(ticket,it,o.optLong("at")) } } }.getOrNull()
        val rows=runCatching { com.skammessenger.chats.StartSnapshot.pinLookRows(settings) }.getOrNull()
        // S5 security review 2026-11-09: no row count - a hidden account's empty look would tell it apart in the log.
        android.util.Log.w("SKAM","timing: pin look read")
        if(rows==null)return
        activity.runOnUiThread {
            if(destroyed.get() || activity.isFinishing || pageEpoch.get()!=expectedPage)return@runOnUiThread
            if(chatList!=null || com.skammessenger.chats.NativeChatScreen.Open.count>0)return@runOnUiThread
            val power=context.getSystemService(android.os.PowerManager::class.java)
            val keyguard=context.getSystemService(android.app.KeyguardManager::class.java)
            if(power?.isInteractive!=true || keyguard?.isKeyguardLocked==true)return@runOnUiThread
            com.skammessenger.chats.StartSnapshot.show(activity,rows)
        }
    }
    private var dataScreen:com.skammessenger.chats.NativeDataScreen?=null
    /** The battery reached the eco threshold while SKAM is in front and signed in - the bottom offer, once per
     * fall to it (EcoMode.offerDue); «Включить» turns the eco mode on at once and ticks its automatic switch. Main thread. */
    private var ecoOffer:com.skammessenger.chats.EcoOffer?=null
    private fun ecoOfferIfDue() {
        if(ecoOffer?.shown()==false)ecoOffer=null // Taken off the screen without an answer.
        if(destroyed.get() || ecoOffer!=null)return
        val a=activity as? MainActivity ?: return
        if(a.isFinishing || !a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))return
        if(session?.ticket==null || !com.skammessenger.chats.EcoMode.offerDue(a))return
        com.skammessenger.chats.EcoMode.markOffered(a)
        ecoOffer=com.skammessenger.chats.EcoOffer.show(a,com.skammessenger.chats.EcoMode.level) { enable ->
            ecoOffer=null
            if(enable && !destroyed.get()) { com.skammessenger.chats.EcoMode.accept(a)
                com.skammessenger.chats.AppNotice.show(a,R.string.settings_eco_on) }
        }
    }
    /** Main thread: Settings → «Данные и память» natively (chats/NativeDataScreen). */
    private fun showData(ticket:String,current:()->Boolean) {
        dataScreen?.close();dataScreen=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        val source=object:com.skammessenger.chats.DataSource {
            override fun alive()=current()
            override fun run(task:Runnable):Boolean { Thread(task,"skam-data-settings").apply { isDaemon=true }.start();return true }
            override fun usage()=onOperations { demand(current(),VaultError.LOCKED);gateway.keptMediaUsage(ticket) }
            override fun keep():Boolean=onOperations { demand(current(),VaultError.LOCKED)
                com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).keepMedia() }
            override fun setKeep(on:Boolean) { if(!current())return;val value=if(on)"1" else "0"
                // The page's older copy never comes back over it, even before the write's turn (review 2026-11-03).
                chatKeepMedia=on;synchronized(nativeWrites) { nativeWrites["sm_keep_media"]=ticket to value }
                writeAccountSetting(ticket,current,"sm_keep_media") { value } }
            override fun autoDownload():Boolean=onOperations { demand(current(),VaultError.LOCKED)
                com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).autoMedia() }
            override fun setAutoDownload(on:Boolean) { if(!current())return;writeAccountSetting(ticket,current,"sm_auto_media") { if(on)"1" else "0" } }
            override fun clear():Int { val n=onOperations { demand(current(),VaultError.LOCKED);gateway.clearKeptMedia(ticket) }
                return n }
        }
        var made:com.skammessenger.chats.NativeDataScreen?=null
        made=com.skammessenger.chats.NativeDataScreen.show(owner,source) { if(dataScreen===made)dataScreen=null }
        dataScreen=made;raiseOverCovers()
    }
    /** Main thread: «Найти пользователя» natively (chats/NativeFindUser): a nickname through the server's find_by_handle on this
     * account's own line (as the page asked it), an ID through the contact lookup; «Написать» opens the native chat, «В
     * контакты» is the contact permission exchange (as the contact card's). */
    private fun showFindUser(ticket:String,me:String,current:()->Boolean) {
        findUser?.close();findUser=null
        val owner=activity as? androidx.activity.ComponentActivity ?: return
        fun <T> onOps(body:()->T):T { val task=java.util.concurrent.FutureTask(body);demand(submitOperation(task),VaultError.UNAVAILABLE);return task.get(20,java.util.concurrent.TimeUnit.SECONDS) }
        fun say(id:Int)=com.skammessenger.chats.FindRefusal(activity.getString(id))
        val source=object:com.skammessenger.chats.FindUserSource {
            override val me=me
            override fun alive()=current()
            override fun groupLink(input:String)=openGroupLink(ticket,me,current,input)
            // The lookup waits on the network: its own thread, never the text thread's queue.
            override fun run(task:Runnable):Boolean { Thread(task,"skam-find-user").apply { isDaemon=true }.start();return true }
            override fun find(input:String):com.skammessenger.chats.FoundUser {
                demand(current(),VaultError.LOCKED)
                var handle=com.skammessenger.chats.NativeFindUser.handleOf(input)
                var account=input.trim();var foundName=""
                // A short SKAM ID (K7M2QX, any case) is looked up first; not found, it may still be a handle.
                val code=input.trim().removePrefix("#").removePrefix("@").replace(Regex("[\\s-]"),"").uppercase().takeIf { SHORT_ID.matches(it) }
                if(code!=null) {
                    val reply=try { net().requestNative(me,JSONObject().put("t","find_by_short_id").put("code",code)) } catch(_:Throwable) { null }
                    val user=reply?.optJSONObject("user")
                    if(user!=null) { account=user.optString("pubkey");foundName=user.optString("name");handle=null
                        if(account==me)throw say(R.string.find_self_id) }
                    else if(handle==null)throw say(if(reply==null)R.string.find_offline else R.string.find_not_found)
                }
                if(handle!=null && account==input.trim()) {
                    val reply=try { net().requestNative(me,JSONObject().put("t","find_by_handle").put("handle",handle)) } catch(_:Throwable) { throw say(R.string.find_offline) }
                    val user=reply.optJSONObject("user") ?: throw say(R.string.find_handle_none)
                    account=user.optString("pubkey");foundName=user.optString("name")
                    if(account==me)throw say(R.string.find_self_handle)
                }
                if(account==me)throw say(R.string.find_self_id)
                if(!Regex("^[A-Za-z0-9_-]{43}$").matches(account))throw say(if(handle!=null)R.string.find_failed else R.string.find_bad)
                // No 32-byte key ends with another last character: such an ID belongs to no one (contacts.js).
                if(!Regex("[AEIMQUYcgkosw048]$").containsMatchIn(account))throw say(R.string.find_not_found)
                // As contacts.js: the lookup's answer decides; only when it could not be asked, the server's name for the handle
                // stands (with this phone's own row for whether the person is a contact already).
                var asked=true
                val c=try { onOps { gateway.contact(ticket,account,true) } } catch(_:Throwable) {
                    if(handle==null)throw say(R.string.find_offline)
                    asked=false;runCatching { onOps { gateway.contact(ticket,account,false) } }.getOrNull()
                }
                if(c==null && asked)throw say(if(handle!=null)R.string.find_handle_none else R.string.find_not_found)
                demand(current(),VaultError.LOCKED)
                return com.skammessenger.chats.FoundUser(account,(c?.nickname?.ifEmpty { c.name } ?: "").ifEmpty { foundName },
                    (c?.handle ?: "").ifEmpty { handle.orEmpty() },c?.added==true,c?.revision ?: 0L)
            }
            // As contacts.js chooseNativeContact: the permission read first (a pending exchange is said, not started again), its
            // own revision used; a failure after the exchange was staged is the pending exchange it is.
            override fun add(user:com.skammessenger.chats.FoundUser):String = onOps {
                demand(current(),VaultError.LOCKED)
                val before=gateway.contactPermission(ticket,user.account)
                if(before.work?.stage=="PENDING")return@onOps "pending"
                if(before.contact?.added==true)return@onOps "applied"
                try {
                    val view=gateway.chooseContact(ticket,user.account,before.contact?.revision ?: 0L,true)
                    view.work?.stage?.lowercase(java.util.Locale.ROOT) ?: if(view.contact?.added==true)"applied" else "conflict"
                } catch(error:Throwable) {
                    if(runCatching { gateway.contactPermission(ticket,user.account).work?.stage }.getOrNull()=="PENDING")"pending" else throw error
                }
            }
            override fun write(account:String) { if(current()) { mountNativeChat(ticket,me,current,peer=account);session?.showTab("chats") } }
            override fun ownShortId()=ownShortId(me)
            override fun ownHandle(done:(String)->Unit) { val own=ownFacts(me)
                if(own!=null)done(own.second) else linkMain.post { done("") } }
            override fun photo(account:String)=runCatching { onOps { gateway.profilePhotoBytes(ticket,account) } }.getOrNull()
            override val canScan get()=true
            override fun scan(done:(String?)->Unit)=scanContactQr(owner,current,done)
        }
        var made:com.skammessenger.chats.NativeFindUser?=null
        made=com.skammessenger.chats.NativeFindUser.show(owner,source) { if(findUser===made)findUser=null }
        findUser=made
        nativeCallScreen?.raise();banner?.raise()
    }
    /** Main: the camera, its permission asked first, reading a SKAM
     * profile's or a group's QR code (NativeFindUser.scanned); [done] has the code's text, or null when it closed without one.
     * The handle closes the camera, a permission still being asked included. */
    private fun scanContactQr(owner:androidx.activity.ComponentActivity,current:()->Boolean,done:(String?)->Unit):java.io.Closeable=
        scanQr(owner,current,activity.getString(R.string.find_scan_title),activity.getString(R.string.find_scan_note),
            activity.getString(R.string.find_scan_wrong),{ com.skammessenger.chats.NativeFindUser.scanned(it)!=null },done)
    /** The camera on a QR code ([accept] says which), the permission asked first; [done] with its text, or null. */
    private fun scanQr(owner:androidx.activity.ComponentActivity,current:()->Boolean,title:String,note:String,wrong:String,
                       accept:(String)->Boolean,done:(String?)->Unit):java.io.Closeable {
        var ended=false
        var scanner:com.skammessenger.chats.NativeQrScanner?=null
        val finish={ text:String? -> if(!ended) { ended=true;done(text) } }
        val handle=java.io.Closeable { if(!ended) { ended=true;scanner?.close();scanner=null } }
        val open={
            if(!ended && current()) {
                scanner=com.skammessenger.chats.NativeQrScanner.show(owner,title,note,wrong,accept) { text -> scanner=null;finish(text) }
                if(scanner==null)finish(null)
            } else finish(null)
        }
        if(androidx.core.content.ContextCompat.checkSelfPermission(activity,android.Manifest.permission.CAMERA)==android.content.pm.PackageManager.PERMISSION_GRANTED) { open();return handle }
        SystemPickerHandoff.begin(this,owner) { ending ->
            var ask:androidx.activity.result.ActivityResultLauncher<String>?=null
            ask=owner.activityResultRegistry.register("skam-find-camera-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
                ending.end();ask?.unregister()
                if(granted)open() else {
                    finish(null)
                    com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.link_camera_needed),long=true)
                }
            }
            try { ask.launch(android.Manifest.permission.CAMERA) } catch(_:Throwable) { ending.end();ask.unregister();finish(null) }
        }
        return handle
    }
    private var contactCard:com.skammessenger.chats.NativeContactCard?=null
    /** Main thread: [peer]'s profile natively over its chat (chats/NativeContactCard). */
    /** «Заблокировать» / «Разблокировать» natively (the page's safety.js toggleBlock): the server's blocked list says which,
     * the person confirms, set_block; the server tells this account's connections (the page and the native call logic hear
     * safety_changed) and both sides' direct channels close. Main. */
    private fun nativeBlock(ticket:String,current:()->Boolean,peer:String) {
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val ui=com.skammessenger.wallet.WalletUi(activity)
        Thread({
            val now=runCatching { net().requestNative(me,JSONObject().put("t","safety_state")).optJSONArray("blocked") }.getOrNull()
            linkMain.post {
                if(!current())return@post
                if(now==null) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.safety_offline),long=true);return@post }
                val blocked=(0 until now.length()).none { now.optString(it)==peer }
                val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(if(blocked)R.string.safety_block_title else R.string.safety_unblock_title))
                    .setMessage(activity.getString(if(blocked)R.string.safety_block_text else R.string.safety_unblock_text))
                    .setNegativeButton(activity.getString(R.string.group_new_cancel),null)
                    .setPositiveButton(activity.getString(if(blocked)R.string.contact_block else R.string.contact_unblock)) { _,_ ->
                        Thread({
                            val r=runCatching { demand(current(),VaultError.LOCKED);net().requestNative(me,JSONObject().put("t","set_block").put("peer",peer).put("blocked",blocked)) }
                            // A contact blocked takes nothing from this
                            // phone over the direct link either - the kept answer about it becomes «nothing» (asked again once unblocked).
                            if(blocked && r.isSuccess)runCatching { gateway.putLinkPermit(ticket,peer,0) }
                            // The kept list follows at once (safety_changed comes a moment later), so the open chat's bar does too.
                            if(r.isSuccess && nativeCallsMe==me)nativeBlocked?.let { set -> nativeBlocked=if(blocked)set+peer else set-peer }
                            linkMain.post {
                                if(!current())return@post
                                if(r.isSuccess)chatScreen?.writeAgain()
                                com.skammessenger.chats.AppNotice.show(activity,r.fold({ activity.getString(if(blocked)R.string.safety_blocked else R.string.safety_unblocked) },
                                    { it.message ?: activity.getString(R.string.safety_offline) }),long=true)
                                // The page applies the server's new list a moment later: the card reads it then.
                                linkMain.postDelayed({ if(current())contactCard?.refresh() },800)
                            }
                        },"skam-block").apply { isDaemon=true }.start()
                    }.create()
                joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
            }
        },"skam-block").apply { isDaemon=true }.start()
    }
    /** «Очистить историю» / «Удалить чат» natively (chatlist.js clearNativeChat): this phone's own cleared mark in the vault,
     * never sent. The mark is the newest message time the chat holds (a peer's clock behind this phone's must not hide its next
     * messages), bounded 5 minutes ahead; the whole history read first, this phone's clock the floor when that read fails. A
     * group's mark tells a removal (odd) from a clearing (even); a group is removed only once this account cannot write in it. */
    private fun nativeClear(ticket:String,current:()->Boolean,type:String,id:String,remove:Boolean) {
        val group=if(type=="group")id.toLongOrNull() ?: return else null
        // The words name the chat: read on the vault's lane first, then asked on Main.
        if(!submitOperation(Runnable {
            val facts=runCatching { if(group!=null)(gateway.groupView(ticket,group)?.info?.name.orEmpty() to false)
                else if(isSelf(ticket,id))(activity.getString(R.string.saved_title) to true)
                else gateway.contact(ticket,id,false).let { c -> (c?.let { it.nickname.ifEmpty { it.name }.ifEmpty { if(it.handle.isNotEmpty())"@"+it.handle else "" } }.orEmpty()) to (c?.added==true) } }
                .getOrDefault("" to false)
            val moderator=group!=null && !remove && runCatching { val h=gateway.groupView(ticket,group)?.head;val me=gateway.scope(ticket).account
                h!=null && !h.closed && me in h.members && com.skammessenger.chats.GroupRights.may(me,h.owner,h.admins,groupAdminRights[group],com.skammessenger.chats.GroupRights.CLEAR) }.getOrDefault(false)
            linkMain.post { if(current())askClear(ticket,current,group,id,facts.first,facts.second,remove,moderator) }
        }))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true)
    }
    private fun peerOf(key:String)=key.startsWith("dm:")
    private fun askClear(ticket:String,current:()->Boolean,group:Long?,id:String,title:String,contact:Boolean,remove:Boolean,moderator:Boolean=false) {
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val (head,text,yes)=when {
            remove && group!=null -> Triple(activity.getString(R.string.clear_group_title,title.ifEmpty { activity.getString(R.string.chats_group) }),
                activity.getString(R.string.clear_group_text),activity.getString(R.string.clear_group_yes))
            remove -> Triple(activity.getString(R.string.delete_chat_title,title.ifEmpty { activity.getString(R.string.chats_no_name) }),
                activity.getString(if(contact)R.string.delete_chat_text else R.string.delete_chat_text_no_contact),
                activity.getString(R.string.delete_chat_yes))
            else -> Triple(activity.getString(R.string.clear_chat_title),activity.getString(R.string.clear_chat_text),activity.getString(R.string.clear_chat_yes))
        }
        val forAll=if(moderator)android.widget.CheckBox(activity).apply { setText(activity.getString(R.string.clear_for_all));setTextColor(ui.ink);textSize=15f
            buttonTintList=android.content.res.ColorStateList.valueOf(ui.accent) } else null
        val d=android.app.AlertDialog.Builder(activity).setTitle(head).setMessage(text).setNegativeButton(activity.getString(R.string.group_new_cancel),null)
            .setPositiveButton(yes) { _,_ -> if(forAll?.isChecked==true && group!=null)clearForAll(ticket,current,group) else clearNow(ticket,current,group,id,remove) }
            .apply { if(forAll!=null)setView(android.widget.FrameLayout(activity).apply { setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0);addView(forAll) }) }.create()
        // 2026-11-19: «Удалить для всех участников» ticked, the words no longer say «на этом устройстве».
        if(!remove)forAll?.setOnCheckedChangeListener { _,on -> d.setMessage(if(on)activity.getString(R.string.clear_chat_text_all) else text) }
        joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
    }
    /** The chosen direct chats deleted from this phone with one
     * question (groups are left or closed one by one, from their own menu). */
    private fun deletePickedChats(ticket:String,current:()->Boolean,keys:List<String>,done:()->Unit) {
        val peers=keys.filter { it.startsWith("dm:") }.map { it.removePrefix("dm:") }
        if(peers.isEmpty())return done()
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.chats_delete_picked,peers.size))
            .setMessage(activity.getString(R.string.delete_chat_text_no_contact))
            .setNegativeButton(activity.getString(R.string.group_new_cancel),null)
            .setPositiveButton(activity.getString(R.string.delete_chat_yes)) { _,_ -> for(p in peers)clearNow(ticket,current,null,p,remove=true);done() }.create()
        joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
    }
    /** A group's owner or administrator clears it for everyone - a «clear» to the members, then here. */
    private fun clearForAll(ticket:String,current:()->Boolean,group:Long) {
        submitOperation(Runnable {
            val r=runCatching {
                demand(current(),VaultError.LOCKED)
                val logical=android.util.Base64.encodeToString(ByteArray(16).also { java.security.SecureRandom().nextBytes(it) },
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                val now=System.currentTimeMillis()
                val draft=NativeDmBridgeWire.groupMessageDraft(JSONObject().put("ticket",ticket).put("group",group).put("logicalId",logical)
                    .put("revision",0).put("createdAt",now).put("content",JSONObject().put("type","clear").put("before",now)))
                NativeDmBridgeWire.groupSent(ticket,logical,gateway.sendGroup(ticket,draft)).optString("status")!="refused"
            }
            linkMain.post {
                if(!current())return@post
                if(r.getOrDefault(false))clearNow(ticket,current,group,group.toString(),remove=false)
                else com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true)
            }
        })
    }
    /** The chat cleared ([remove]: deleted) on this phone up to its newest message. */
    private fun clearNow(ticket:String,current:()->Boolean,group:Long?,id:String,remove:Boolean) {
                submitOperation(Runnable {
                    val r=runCatching {
                        demand(current(),VaultError.LOCKED)
                        if(group!=null && remove) { val h=gateway.groupView(ticket,group)?.head
                            demand(h==null || h.closed || gateway.scope(ticket).account !in h.members,VaultError.INVALID) }
                        var newest=0L;var whole=true;var after=0L
                        try {
                            for(pages in 0 until 50) {
                                val page=if(group!=null)NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),group,gateway.groupPage(ticket,group,after,100))
                                    else NativeDmBridgeWire.page(ticket,gateway.scope(ticket),id,gateway.page(ticket,id,after,100))
                                val m=page.optJSONArray("messages") ?: break
                                for(i in 0 until m.length())newest=maxOf(newest,m.optJSONObject(i)?.optLong("ts") ?: 0L)
                                val next=page.opt("nextSequence")
                                if(next is Number && m.length()>0)after=next.toLong() else break
                                if(pages==49)whole=false
                            }
                        } catch(_:Throwable) { whole=false }
                        val now=System.currentTimeMillis()
                        var at=maxOf(if(whole)0L else now,minOf(newest,now+300_000))
                        if(group!=null)at+=if(remove)1-(at%2) else at%2
                        if(group!=null)gateway.setGroupChatMark(ticket,group,NativeHistoryStore.ChatMark.CLEARED,at)
                        else gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.CLEARED,id,at)
                        at
                    }
                    linkMain.post {
                        if(!current())return@post
                        r.onSuccess { at ->
                            val key=(if(group!=null)"group:" else "dm:")+id
                            if(chatScreenKey==key)chatScreen?.clearedChanged()
                            if(remove) { if(peerOf(key)) { contactCard?.close();contactCard=null }
                                if(chatScreenKey==key) { chatScreen?.close();chatScreen=null } }
                        }.onFailure { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.clear_failed),long=true) }
                    }
                })
    }
    /** A group's photo natively (native-group-info.js editNativeGroupPhoto + native-group-photos.js saveNativeGroupPhoto): the
     * system picker, the native crop (a 512 x 512 JPEG), sealed with a new key and uploaded as the group's photo (the one the
     * current document names kept until the new one is named), the signed document naming it (the owner or an administrator;
     * the name stays the document's), then this phone's vault copy. Main. */
    private fun nativeGroupPhoto(ticket:String,current:()->Boolean,g:Long) {
        fun fail() { if(current())com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.group_photo_failed),long=true) }
        pickChatPhoto { uri ->
            if(uri==null || !current())return@pickChatPhoto
            Thread({
                val bitmap=runCatching {
                    val bytes=activity.contentResolver.openInputStream(uri)?.use { input ->
                        val out=java.io.ByteArrayOutputStream();val buf=ByteArray(8192)
                        while(true) { val n=input.read(buf);if(n<0)break;require(out.size()+n<=16*1024*1024);out.write(buf,0,n) }
                        out.toByteArray() } ?: throw IllegalArgumentException()
                    NativeAvatarCrop.decode(bytes) ?: throw IllegalArgumentException()
                }.getOrNull()
                linkMain.post {
                    if(!current()) { bitmap?.recycle();return@post }
                    if(bitmap==null) { fail();return@post }
                    // The activity going away meanwhile: no crop (a dialog on it would crash; review 2026-10-21).
                    if(activity.isFinishing || activity.isDestroyed) { bitmap.recycle();return@post }
                    try { NativeAvatarCrop.show(activity,bitmap,activity.getString(R.string.group_photo_note)) { jpeg ->
                        if(jpeg==null || !current())return@show
                        Thread({
                            val r=runCatching {
                                // A detailed photo at the crop's quality can pass the server's 100 KB: made smaller step by step.
                                val bytes=fitJpeg(jpeg,com.skammessenger.ratchet.GroupRosterV2Wire.MAX_PHOTO_BYTES.toInt())
                                try {
                                require(bytes.size.toLong() in 1..com.skammessenger.ratchet.GroupRosterV2Wire.MAX_PHOTO_BYTES)
                                val keep=onOperations { demand(current(),VaultError.LOCKED);gateway.groupView(ticket,g)?.info?.photo?.id }
                                val (key,box)=com.skammessenger.chats.ChatMedia.seal(bytes)
                                val server=gateway.scope(ticket).server
                                fun token()=onOperations { gateway.mediaToken(ticket) }.first
                                val extra="&group=$g"+(keep?.let { "&keep=$it" } ?: "")
                                val id=try { com.skammessenger.chats.ChatMedia.upload(server,token(),box,"group-photo",extra) }
                                    catch(_:com.skammessenger.chats.ChatMedia.Expired) { com.skammessenger.chats.ChatMedia.upload(server,token(),box,"group-photo",extra) }
                                demand(Regex("^[A-Za-z0-9_-]{43}$").matches(id),VaultError.INVALID)
                                val photo=com.skammessenger.ratchet.GroupPhoto(id,key,"image/jpeg",512,512,bytes.size.toLong())
                                onOperations { demand(current(),VaultError.LOCKED);gateway.setGroupInfo(ticket,g,null,photo,false)
                                    val copy=bytes.copyOf();try { runCatching { gateway.putGroupPhoto(ticket,g,id,copy) } } finally { copy.fill(0) } }
                                } finally { if(bytes!==jpeg)bytes.fill(0) }
                            }
                            jpeg.fill(0)
                            linkMain.post {
                                if(!current())return@post
                                if(r.isSuccess) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.group_photo_done)) }
                                else fail()
                            }
                        },"skam-group-photo").apply { isDaemon=true }.start()
                    } } catch(_:Exception) { if(!bitmap.isRecycled)bitmap.recycle();fail() }
                }
            },"skam-group-photo").apply { isDaemon=true }.start()
        }
    }
    /** The page made native, step 3a: this account's own photo natively (screens.js pf-avatar-edit +
     * native-profile-photos.js saveNativeProfilePhoto), as [nativeGroupPhoto]: the gallery or the camera ([source]), the native
     * crop (a 512 x 512 JPEG), sealed with a new key and uploaded as the profile photo (the one the current card names kept until
     * the new card goes), the card naming it to this account's contacts and other phones, then the vault copy; the page's copy
     * follows. Main. */
    private fun nativeOwnPhoto(ticket:String,me:String,current:()->Boolean,source:String) {
        // One change at a time (review 2026-11-03: a slower earlier upload could name its photo after a later one).
        if(ownPhotoBusy)return
        ownPhotoBusy=true
        val done={ linkMain.post { ownPhotoBusy=false } }
        fun fail() { if(current())com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.chats_photo_failed),long=true) }
        val picked:(android.net.Uri?)->Unit = picked@{ uri ->
            if(uri==null) { done();return@picked }
            // The camera's full-size shot (its EXIF place too) goes as soon as it is read, on every path (review 2026-11-03).
            val dropShot={ if(source=="camera")runCatching { activity.contentResolver.delete(uri,null,null) } }
            if(!current()) { dropShot();done();return@picked }
            Thread({
                val bitmap=try { runCatching {
                    val bytes=activity.contentResolver.openInputStream(uri)?.use { input ->
                        val out=java.io.ByteArrayOutputStream();val buf=ByteArray(8192)
                        while(true) { val n=input.read(buf);if(n<0)break;require(out.size()+n<=16*1024*1024);out.write(buf,0,n) }
                        out.toByteArray() } ?: throw IllegalArgumentException()
                    NativeAvatarCrop.decode(bytes) ?: throw IllegalArgumentException()
                }.getOrNull() } finally { dropShot() }
                linkMain.post {
                    if(!current()) { bitmap?.recycle();ownPhotoBusy=false;return@post }
                    if(bitmap==null) { fail();ownPhotoBusy=false;return@post }
                    if(activity.isFinishing || activity.isDestroyed) { bitmap.recycle();ownPhotoBusy=false;return@post }
                    try { NativeAvatarCrop.show(activity,bitmap,activity.getString(R.string.profile_photo_note)) { jpeg ->
                        if(jpeg==null || !current()) { jpeg?.fill(0);ownPhotoBusy=false;return@show }
                        Thread({
                            val r=runCatching {
                                // The server keeps a profile photo up to 100 KB (media.js uploadProfilePhoto).
                                val bytes=fitJpeg(jpeg,100*1024)
                                try {
                                    require(bytes.size in 1..100*1024)
                                    val keep=onOperations { demand(current(),VaultError.LOCKED);gateway.profilePhotos(ticket,listOf(me))[me]?.id }
                                    val (key,box)=com.skammessenger.chats.ChatMedia.seal(bytes)
                                    val server=gateway.scope(ticket).server
                                    fun token()=onOperations { gateway.mediaToken(ticket) }.first
                                    val extra=keep?.let { "&keep=$it" } ?: ""
                                    val id=try { com.skammessenger.chats.ChatMedia.upload(server,token(),box,"profile-photo",extra) }
                                        catch(_:com.skammessenger.chats.ChatMedia.Expired) { com.skammessenger.chats.ChatMedia.upload(server,token(),box,"profile-photo",extra) }
                                    demand(Regex("^[A-Za-z0-9_-]{43}$").matches(id),VaultError.INVALID)
                                    val photo=com.skammessenger.ratchet.GroupPhoto(id,key,"image/jpeg",512,512,bytes.size.toLong())
                                    onOperations { demand(current(),VaultError.LOCKED);gateway.setOwnProfile(ticket,photo)
                                        val copy=bytes.copyOf();try { runCatching { gateway.putProfilePhotoBytes(ticket,me,id,copy) } } finally { copy.fill(0) } }
                                } finally { if(bytes!==jpeg)bytes.fill(0) }
                            }
                            jpeg.fill(0)
                            linkMain.post {
                                ownPhotoBusy=false
                                if(!current())return@post
                                if(r.isSuccess) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.profile_photo_done)) }
                                // The server's own reason when it gave one (photos off, the day's limit), as the page showed it.
                                else (r.exceptionOrNull() as? com.skammessenger.chats.ChatMedia.Refused)?.message?.takeIf { it.isNotBlank() }
                                    ?.let { com.skammessenger.chats.AppNotice.show(activity,it.take(200),long=true) } ?: fail()
                            }
                        },"skam-own-photo").apply { isDaemon=true }.start()
                    } } catch(_:Exception) { if(!bitmap.isRecycled)bitmap.recycle();ownPhotoBusy=false;fail() }
                }
            },"skam-own-photo").apply { isDaemon=true }.start()
        }
        if(!(if(source=="camera")takeChatPhoto(picked) else pickChatPhoto(picked))) { ownPhotoBusy=false;fail() }
    }
    /** An own photo change on its way ([nativeOwnPhoto]). Main. */
    private var ownPhotoBusy=false
    /** [jpeg] itself when it fits [max] bytes, else the same picture again at a lower JPEG quality until it does (or the lowest). */
    private fun fitJpeg(jpeg:ByteArray,max:Int):ByteArray {
        if(jpeg.size<=max)return jpeg
        val bitmap=android.graphics.BitmapFactory.decodeByteArray(jpeg,0,jpeg.size) ?: return jpeg
        try {
            for(q in intArrayOf(85,78,70,62,55,45)) {
                val out=java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,q,it) }.toByteArray()
                if(out.size<=max || q==45)return out
            }
            return jpeg
        } finally { bitmap.recycle() }
    }
    /** A group's screenshot choice natively (screen-capture.js openNativeChatCapture): «Как в приложении», «Разрешить» or
     * «Запретить», kept as the chat's vault mark; the page then applies the window's protection as before (syncScreenCapture). */
    private fun nativeCapture(ticket:String,current:()->Boolean,g:Long) {
        if(!submitOperation(Runnable {
            val now=runCatching { gateway.groupChatMarks(ticket,listOf(g))[g]?.capture ?: 0L }.getOrNull()
            // The
            // owner and the administrators set the group's own rule; a member sees it, and keeps a choice of their own only
            // while the group allows screenshots.
            val me=runCatching { gateway.scope(ticket).account }.getOrNull()
            val head=runCatching { gateway.groupView(ticket,g)?.head }.getOrNull()
            val manager=me!=null && head!=null && !head.closed && me in head.members && (head.owner==me || me in head.admins)
            val blocked=if(me==null)null else runCatching { net().requestNative(me,JSONObject().put("t","get_group_permissions_v2").put("group",g)).optBoolean("captureBlocked",false) }.getOrNull()
            linkMain.post {
                if(!current())return@post
                if(manager) { groupCaptureRule(ticket,current,g,me!!,blocked);return@post }
                if(blocked==true) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_group_denied),long=true);return@post }
                if(now==null) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_failed),long=true);return@post }
                val ui=com.skammessenger.wallet.WalletUi(activity)
                val labels=arrayOf(activity.getString(R.string.capture_inherit),activity.getString(R.string.capture_allow),activity.getString(R.string.capture_deny))
                val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.capture_title)).setSingleChoiceItems(labels,now.toInt().coerceIn(0,2)) { dlg,i ->
                    dlg.dismiss()
                    submitOperation(Runnable {
                        val r=runCatching { demand(current(),VaultError.LOCKED);gateway.setGroupChatMark(ticket,g,NativeHistoryStore.ChatMark.CAPTURE,i.toLong()) }
                        linkMain.post { if(!current())return@post
                            if(r.isSuccess && session!=null && chatScreenKey=="group:$g" && chatScreen!=null)chatCaptureFollow(ticket,"group:$g")
                            else com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_failed),long=true) }
                    })
                }.create()
                joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
            }
        }))com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_failed),long=true)
    }
    /** Main: the group's own screenshot rule, for its owner or an administrator - allowed, or forbidden to every member. */
    private fun groupCaptureRule(ticket:String,current:()->Boolean,g:Long,me:String,blocked:Boolean?) {
        if(blocked==null) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_failed),long=true);return }
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val labels=arrayOf(activity.getString(R.string.capture_allow),activity.getString(R.string.capture_group_deny))
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.capture_group_title)).setSingleChoiceItems(labels,if(blocked)1 else 0) { dlg,i ->
            dlg.dismiss()
            if((i==1)==blocked)return@setSingleChoiceItems
            submitOperation(Runnable {
                val r=runCatching { demand(current(),VaultError.LOCKED)
                    val reply=net().requestNative(me,JSONObject().put("t","set_group_capture_v2").put("group",g).put("blocked",i==1))
                    demand(reply.optString("t")=="group_capture_set_v2",VaultError.UNAVAILABLE) }
                linkMain.post { if(!current())return@post
                    if(r.isFailure)com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.capture_failed),long=true)
                    else chatScreen?.recheckWrite() }
            })
        }.create()
        joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
    }
    /** A chat's sound natively (notifications.js openMuteSheet): the same five choices, kept in the account's vault (the
     * chat's mark) and told to the page (its S.muted). [key]: "dm:<peer>" or "group:<id>". Main. */
    private fun nativeMute(ticket:String,current:()->Boolean,key:String,done:()->Unit)=nativeMute(ticket,current,listOf(key),done)
    /** The sound of [keys] (one chat, or the chats chosen in the list): off for a while or for good, or on again. */
    private fun nativeMute(ticket:String,current:()->Boolean,keys:List<String>,done:()->Unit) {
        if(keys.isEmpty())return done()
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val choices=listOf(R.string.mute_on to 0L,R.string.mute_hour to 60L,R.string.mute_8h to 480L,R.string.mute_day to 1440L,R.string.mute_forever to -1L)
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.mute_title)).setItems(choices.map { activity.getString(it.first) }.toTypedArray()) { _,i ->
            val minutes=choices[i].second
            val until=when { minutes==0L -> 0L;minutes<0 -> -1L;else -> System.currentTimeMillis()+minutes*60_000 }
            submitOperation(Runnable {
                val r=runCatching { demand(current(),VaultError.LOCKED)
                    for(key in keys) {
                        if(key.startsWith("dm:"))gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.MUTED,key.removePrefix("dm:"),until)
                        else gateway.setGroupChatMark(ticket,key.removePrefix("group:").toLong(),NativeHistoryStore.ChatMark.MUTED,until) } }
                linkMain.post {
                    if(!current())return@post
                    if(r.isSuccess) { done() }
                    else com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.mute_failed),long=true)
                }
            })
        }.create()
        joinDialog?.dismiss();joinDialog=d;ui.showSteady(d)
    }
    /** Whether [account] is a contact of this account (a failed read counts as one: no warning
     * from the network then). Text thread. */
    private fun fraudContact(ticket:String,account:String)=runCatching { gateway.contact(ticket,account,false)?.added==true }.getOrDefault(true)
    /** The people this account said are no fraud («Это не мошенничество»), kept in its vault settings ("af_trusted"). */
    private fun fraudTrustedOf(ticket:String):Set<String> = runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).optJSONArray("af_trusted") }
        ?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.optString(it) } } }.getOrNull() ?: emptySet()
    private fun keepFraudTrusted(ticket:String,account:String) {
        // On the operations thread, as every other settings write (read, change, put back: one at a time).
        submitOperation { runCatching {
            val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
            val list=(all.optJSONArray("af_trusted")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList())
            if(account !in list) { all.put("af_trusted",org.json.JSONArray((list+account).takeLast(5000)));gateway.putUiSettings(ticket,all.toString());settingsCache=null }
        } }
    }
    /** «Пожаловаться» natively: a reason, sent as report_abuse with the two accounts only. Main. */
    private fun nativeReport(ticket:String,current:()->Boolean,peer:String,reason:String="spam") {
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val ui=com.skammessenger.wallet.WalletUi(activity)
        val reasons=listOf("spam" to R.string.report_spam,"harassment" to R.string.report_harassment,"impersonation" to R.string.report_impersonation,
            "fraud" to R.string.report_fraud,"child-safety" to R.string.report_child,"illegal-content" to R.string.report_illegal,"other" to R.string.report_other)
        // A report from a message's fraud warning opens with «Мошенничество» chosen.
        var chosen=reasons.indexOfFirst { it.first==reason }.coerceAtLeast(0)
        val box=android.widget.LinearLayout(activity).apply { orientation=android.widget.LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0) }
        val group=android.widget.RadioGroup(activity)
        reasons.forEachIndexed { i,(_,label) -> group.addView(android.widget.RadioButton(activity).apply { id=android.view.View.generateViewId();text=activity.getString(label);setTextColor(ui.ink);isChecked=i==chosen
            setOnClickListener { chosen=i } }) }
        box.addView(group)
        // As Signal's: the reason and the two accounts, nothing of the chat - no description, no messages.
        box.addView(ui.text(activity.getString(R.string.report_note),13f,secondary=true).apply { setPadding(0,ui.dp(8),0,ui.dp(4)) })
        val scroll=android.widget.ScrollView(activity).apply { addView(box) }
        val d=android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.report_title)).setView(scroll)
            .setNegativeButton(activity.getString(R.string.group_new_cancel),null).setPositiveButton(activity.getString(R.string.report_send),null).create()
        d.setOnShowListener {
            ui.styleDialog(d.window)
            val send=d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            send.setOnClickListener {
                send.isEnabled=false
                // Sending is the consent the server asks for: nothing but the reason goes.
                val payload=JSONObject().put("t","report_abuse").put("subject",peer).put("reason",reasons[chosen].first).put("consent",true)
                Thread({
                    val r=runCatching { demand(current(),VaultError.LOCKED);net().requestNative(me,payload) }
                    linkMain.post {
                        if(!current())return@post
                        r.onSuccess { reply -> d.dismiss()
                            com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.report_received),long=true) } // «Жалоба отправлена», no id.
                         .onFailure { e -> send.isEnabled=true
                            com.skammessenger.chats.AppNotice.show(activity,e.message ?: activity.getString(R.string.safety_offline),long=true) }
                    }
                },"skam-report").apply { isDaemon=true }.start()
            }
        }
        joinDialog?.dismiss();joinDialog=d;d.show()
    }
    /** When each added contact's handle was last read from its card (a contact's name stays as it was kept: askName is
     * for others only). */
    private val handlesAsked=java.util.concurrent.ConcurrentHashMap<String,Long>()
    /** An added contact's card reads the person's
     * handle again (at most once a minute) and shows a new one; the name kept for the contact stays. Operations thread. */
    private fun freshHandle(ticket:String,current:()->Boolean,peer:String,shown:String) {
        val key="$ticket|$peer";val now=System.currentTimeMillis()
        if(now-(handlesAsked[key] ?: 0L)<60_000L)return
        handlesAsked[key]=now
        submitOperation(Runnable { if(!current())return@Runnable
            val fresh=runCatching { gateway.contact(ticket,peer,true,keepName=true) }.getOrNull() ?: return@Runnable
            if(fresh.handle!=shown)linkMain.post { if(current())contactCard?.refresh() } })
    }
    private fun showContactCard(ticket:String,current:()->Boolean,peer:String,onWrite:()->Unit={}) {
        if(!current())return
        contactCard?.close();contactCard=null;contactWrite=onWrite
        val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        val q=JSONObject.quote(peer)
        val source=object:com.skammessenger.chats.ContactCardSource {
            override val peer=peer
            override fun alive()=current()
            override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
            override fun run(task:Runnable)=submitOperation(task)
            override fun contact()=gateway.contact(ticket,peer,false)?.also { c -> if(c.added)freshHandle(ticket,current,peer,c.handle) }?.let { c ->
                com.skammessenger.chats.CardContact(c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }.ifEmpty { null },
                    c.name,c.handle,c.nickname,c.added,c.revision) }
            override fun work()=gateway.contactPermission(ticket,peer).work?.takeIf { it.stage!="APPLIED" }?.let { it.stage.lowercase(java.util.Locale.ROOT) to it.choice.allowed }
            override fun verified()=peer in gateway.verifiedPeers(ticket)
            override fun setVerified(verified:Boolean) { gateway.setVerified(ticket,peer,verified) }
            override fun photo()=if(photoHidden(ticket,peer))null else peerPhoto(ticket,current,peer)
            override fun choose(added:Boolean,revision:Long):String {
                val view=try { gateway.chooseContact(ticket,peer,revision,added) }
                    catch(error:Throwable) { return lasting(checkPeer(ticket,me,peer))?.takeIf { added } ?: throw error }
                // Taken off the contacts, the person shows their own card's name again (asked at once).
                if(!added && view.contact?.added==false)runCatching { gateway.contact(ticket,peer,true) }
                return view.work?.stage?.lowercase(java.util.Locale.ROOT) ?: if(view.contact?.added==added)"applied" else "conflict"
            }
            override fun state():String? { askDeleted(ticket,me,listOf(peer));return lasting(checkPeer(ticket,me,peer) ?: peerState(ticket,peer)) }
            // The way as this phone keeps it for the send queue: «Авто» only when chosen; none is «Только интернет».
            override fun link()=when(gateway.linkModes(ticket,listOf(peer))[peer] ?: 0L) { 4L->com.skammessenger.chats.LinkMode.AUTO.code
                2L->com.skammessenger.chats.LinkMode.BLUETOOTH.code;3L->com.skammessenger.chats.LinkMode.WIFI.code;else->com.skammessenger.chats.LinkMode.INTERNET.code }
            override fun askNearby(done:(Boolean)->Unit)=askNearbyPermission { ok -> if(ok)linkAuto();done(ok) }
            override fun setLink(code:Long)=chooseLinkWay(ticket,peer,code)
            override fun me()=me
            override fun pairInPerson(secret:ByteArray,done:(Boolean)->Unit)=askNearbyPermission { ok ->
                if(ok && current()) { com.skammessenger.link.LinkSession.pairWith(peer,secret);linkAuto() };done(ok && current()) }
            override fun scanPair(done:(String?)->Unit):java.io.Closeable? {
                val owner=activity as? androidx.activity.ComponentActivity ?: return null
                return scanQr(owner,current,activity.getString(R.string.conn_qr_scan_title),activity.getString(R.string.conn_qr_scan_note),
                    activity.getString(R.string.conn_qr_scan_wrong),{ com.skammessenger.chats.PairCode.parse(it)!=null },done)
            }
            override fun nickname(revision:Long,nickname:String) { gateway.contactNickname(ticket,peer,revision,nickname) }
            override fun facts(done:(Boolean,Boolean)->Unit) {
                if(session!=null) { peerFacts(ticket,peer,done);return } // No page: the vault's own answers.
                linkMain.post { done(false,false) } }
            override fun page(action:String) {
                // Block and report natively, with the page's words and consent.
                if(action=="block") { nativeBlock(ticket,current,peer);return }
                if(action=="report") { nativeReport(ticket,current,peer);return }
                if(action=="mute") { nativeMute(ticket,current,"dm:$peer") { contactCard?.refresh() };return }
                if(action=="clear") { nativeClear(ticket,current,"dm",peer,remove=false);return }
                if(action=="delete") { nativeClear(ticket,current,"dm",peer,remove=true);return }
                if(action=="media") { showDmMedia(ticket,current,peer);return }
                // «Отправить подарок» natively.
                if(action=="gift") { val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return;sendGiftNatively(ticket,me,current,peer);return }
            }
            override fun call() { val me=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return;callPeer(ticket,me,peer) }
            // 2026-11-19 (emulators): a contact renamed on its card kept its old name in the open chat's header.
            override fun changed() { if(chatScreenKey=="dm:$peer")chatScreen?.headerChanged() }
        }
        var made:com.skammessenger.chats.NativeContactCard?=null
        made=com.skammessenger.chats.NativeContactCard.show(activity,source,onWrite=onWrite) { if(contactCard===made)contactCard=null }
        contactCard=made
        nativeCallScreen?.raise();banner?.raise()
    }
    /** A value from the page's native-chats helpers (JSON as evaluateJavascript gives it), null when there is none. Main. */
    /** The look a chat takes: the page's, or with no page («Без WebView») the one kept natively (chats/ChatLook). */
    private fun chatLookNow(done:(JSONObject?)->Unit) {
        if(session!=null) { done(com.skammessenger.chats.ChatLook.chatLook(com.skammessenger.chats.ChatLook.prefs(context)));return }
        linkMain.post { runCatching { com.skammessenger.chats.ChatLook.keepFromChat(com.skammessenger.chats.ChatLook.prefs(context),null) };done(null) }
    }
    /** There is no page to ask - every question of it has no answer (later,
     * on Main, as the page's answer came). */
    @Suppress("UNUSED_PARAMETER")
    private var contactsList:com.skammessenger.chats.NativeContactsScreen?=null
    private var contactsTicket:String?=null
    /** Main thread: the native contacts shown or hidden over the page's «Контакты». */
    private fun showContacts(ticket:String,me:String,current:()->Boolean,shown:Boolean,bottom:Float) {
        val open=contactsList
        if(open!=null && contactsTicket==ticket) { open.setShown(shown,bottom);return }
        if(!shown)return
        open?.close();contactsList=null
        val source=object:com.skammessenger.chats.ContactsSource {
            override val me=me
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            override fun contacts():List<Triple<String,String?,String>> {
                val out=ArrayList<Triple<String,String?,String>>();var after:String?=null;var pages=0
                do {
                    val page=gateway.contacts(ticket,after,100)
                    for(c in page.contacts) if(c.added)out.add(Triple(c.peer,c.nickname.ifEmpty { c.name }.ifEmpty { null },c.handle))
                    after=page.nextRecordId
                } while(after!=null && ++pages<128)
                // A deleted account is «Удалённый аккаунт» here too, without its photo.
                knownGone(ticket,out.map { it.first });askDeleted(ticket,me,out.map { it.first })
                return out.map { c -> if(peerState(ticket,c.first)=="deleted")Triple(c.first,activity.getString(R.string.peer_deleted_name),"") else c }
            }
            override fun photoIds(peers:List<String>)=gateway.profilePhotos(ticket,peers).mapValues { if(photoHidden(ticket,it.key))null else it.value?.id }
            override fun photo(peer:String)=if(photoHidden(ticket,peer))null else peerPhoto(ticket,current,peer)
            // «Контакты»
            // stay under the chat, scrolled where they were, and Back comes to them.
            override fun openChat(peer:String) { if(current())mountNativeChat(ticket,me,current,peer=peer) }
            // «Найти пользователя» natively, with its own lookup.
            override fun add() { if(current())showFindUser(ticket,me,current) }
            override fun openCalls() { if(current())showCallHistory(ticket,me,current) }
            override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
        }
        var made:com.skammessenger.chats.NativeContactsScreen?=null
        made=com.skammessenger.chats.NativeContactsScreen.show(activity,source,bottom) { if(contactsList===made) { contactsList=null;contactsTicket=null } }
        contactsList=made;contactsTicket=ticket
        tabBar?.raise();notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();chatScreen?.raise();groupPanel?.raise();contactCard?.raise();findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise()
    }
    /** Main thread: avatar frames and «Админ» chips of [keys] - natively (chats/NativeFrames, the WebView plan's step 6) when
     * the server's sign-in gave this account's frame, otherwise from the page (avatar-frame-choice.js nativeFrames).
     * sm_native_frames "0" keeps the page's. */
    private fun pageFrames(ticket:String,current:()->Boolean,keys:List<String>,done:(JSONObject?)->Unit) {
        if(!current()) { done(null);return }
        val me=runCatching { gateway.scope(ticket).account }.getOrNull()
        val own=runCatching { net().lastFrames }.getOrNull()?.takeIf { it.first==me }
        if(me!=null && own!=null && PageFlags.get("sm_native_frames")!="0") {
            done(com.skammessenger.chats.NativeFrames.answer(me,own.second,keys) { list ->
                if(!current())null else runCatching { net().requestNative(me,JSONObject().put("t","lookup_users").put("pubkeys",org.json.JSONArray(list)).put("frames",true)) }.getOrNull() })
            return
        }
        linkMain.post { done(null) }
    }
    /** No page to tell. */
    @Suppress("UNUSED_PARAMETER")
    /** What the page's trusted address stood for in the checks: the app itself is the only caller now. */
    private fun appTrusted()=!destroyed.get()
    /** The page's language (its own choice, or the phone's at a first start) becomes the native screens' too. */
    // S23 2.0.363: the first list showing came before the account's own settings were in the page, so a passing language
    // ("en") became the app's. Only a settled language is taken (account-settings.js loaded), once per opened account;
    // until then asked again a few times. (A locale change no longer recreates the activity: layoutDirection is handled.)
    private var languageSyncedFor:String?=null
    private var languageAsking=false
    /** Links without the internet: the open account as the direct link sees it (LinkHost) -
     * its contacts, its pair keys, its operations thread - and the link key halves this phone owes its contacts sent. */
    private var linkHostFor:String?=null
    /** The first time a contact is reached directly, a short word on what the link and its line in the shade
     * are for (once on this phone). */
    private var linkExplainWatch:()->Unit={}
    private fun explainLinkOnce() {
        val prefs=context.getSharedPreferences("skam-link",android.content.Context.MODE_PRIVATE)
        if(prefs.getBoolean("explained",false) || linkPaused || destroyed.get())return
        if(com.skammessenger.link.LinkCourier.near.isEmpty())return
        prefs.edit().putBoolean("explained",true).apply()
        linkExplainWatch();linkExplainWatch={}
        val d=android.app.AlertDialog.Builder(activity).setTitle(R.string.link_first_title).setMessage(R.string.link_first_text)
            .setPositiveButton(R.string.link_first_ok,null).create()
        d.show();com.skammessenger.wallet.WalletUi(activity).styleDialog(d.window)
    }
    /** The activity is paused: the link waits for it to come back (it runs only with SKAM in front, for now). */
    @Volatile private var linkPaused=false
    /** Links without the internet: the link runs while this account is open with SKAM in front, «Устройства поблизости» is
     * granted and this phone holds a pair key with some contact; it stops in the background and at the lock. Main. */
    private fun linkAuto() {
        if(!com.skammessenger.chats.LinkMode.offered(context) || linkHostFor==null || linkPaused || destroyed.get())return
        if(com.skammessenger.link.LinkSession.running || !com.skammessenger.link.NearbyLink.permitted(context))return
        val source=com.skammessenger.link.LinkHost.source ?: return
        source.run(Runnable {
            val paired=linkWanted(source)
            if(paired)activity.runOnUiThread {
                if(com.skammessenger.link.LinkHost.source===source && !linkPaused && !destroyed.get() && !com.skammessenger.link.LinkSession.running) {
                    android.util.Log.i("SKAMLINK","link on");com.skammessenger.link.LinkSession.start(context) }
            }
        })
    }
    /** Links without the internet: [peer]'s way chosen ([code]: LinkMode's - the card's sheet or an accepted invitation). The
     * vault keeps it for the send queue (4 «Авто», 2 Bluetooth, 3 Wi-Fi, 0 none); a direct way tells this phone's pair key half
     * with the way (the other side is asked, or answers when it chose one too); «Только интернет» forgets the half. Text thread. */
    private fun chooseLinkWay(ticket:String,peer:String,code:Long,kept:(()->Unit)?=null) {
        gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.LINK,peer,code)
        val vault=when(code) { com.skammessenger.chats.LinkMode.AUTO.code->4L;com.skammessenger.chats.LinkMode.BLUETOOTH.code->2L
            com.skammessenger.chats.LinkMode.WIFI.code->3L;else->0L }
        gateway.putLinkMode(ticket,peer,vault)
        com.skammessenger.link.LinkSession.allow(peer,vault.takeIf { it!=0L })
        if(vault==0L) {
            linkTellPeers.remove(peer)
            runCatching { gateway.forgetLink(ticket,peer) }.onSuccess { android.util.Log.i("SKAMLINK","pair forgotten") }
            linkReconsider()
            return
        }
        kept?.invoke()
        // Told again by the link's tick until it went (no server now: once it is back). A half the contact sent first is
        // answered the same way.
        linkTellPeers.add(peer)
        runCatching { gateway.tellLinks(ticket,listOf(peer),wake=true) }
            .onSuccess { android.util.Log.i("SKAMLINK","told $it halves");if(it>0)linkTellPeers.remove(peer) }
            .onFailure { android.util.Log.i("SKAMLINK","tell failed: ${it.javaClass.simpleName}") }
        activity.runOnUiThread { linkAuto() }
    }
    /** Links without the internet (stage 1 step 4): attachments sent over the direct link wait here for the server; every 15 s
     * while an account is open and SKAM is in front, once the server is back, each is uploaded (the server names it by its
     * content, the same id the message carries) and leaves the queue. */
    @Volatile private var linkUploadsWaiting=true
    /** Pair key halves that could not go (no server at the time): an answer owed, a direct way chosen. */
    @Volatile private var linkAnswerAgain=false
    private val linkTellPeers:MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val linkUploading=AtomicBoolean(false)
    private val linkUploadTick=object:Runnable { override fun run() {
        val ticket=linkHostFor ?: return
        if(!linkPaused && !destroyed.get()) {
            uploadLinked(ticket)
            if((linkAnswerAgain || linkTellPeers.isNotEmpty()) && runCatching { net().online() }.getOrDefault(false))submitOperation {
                if(linkAnswerAgain)com.skammessenger.link.LinkHost.source?.answerOwed()
                val peers=linkTellPeers.toList().take(20)
                if(peers.isNotEmpty())runCatching { gateway.tellLinks(ticket,peers,wake=true) }.onSuccess { linkTellPeers.removeAll(peers.toSet()) }
            }
            // What the paired contacts take from this account, asked again about every 4 minutes while the server is there.
            val now=android.os.SystemClock.elapsedRealtime()
            if(now-linkPermitsAt>240_000L && runCatching { net().online() }.getOrDefault(false)) { linkPermitsAt=now;submitServerAsk { refreshLinkPermits(ticket,false) } }
        }
        activity.window?.decorView?.postDelayed(this,15_000)
    } }
    /** Boxes the direct link refused to hand over (media id -> the refusal): the message made from them is refused with it. */
    private val linkRefusals=java.util.concurrent.ConcurrentHashMap<String,String>()
    /** A pair key or a way changed: the contacts paired now with nothing kept about them are asked (2 s after the last change). */
    private val linkPermitsMissing=Runnable { val t=linkHostFor ?: return@Runnable
        if(runCatching { net().online() }.getOrDefault(false))submitServerAsk { refreshLinkPermits(t,true) } }
    /** The server is back (a reconnection, also the first one after the account opened - often a moment after the link's
     * host was made, offline then): the paired contacts are asked, unless they were less than a minute ago. */
    private val linkPermitsOnline=Runnable { val t=linkHostFor ?: return@Runnable
        val now=android.os.SystemClock.elapsedRealtime()
        if(now-linkPermitsAt>60_000L && runCatching { net().online() }.getOrDefault(false)) { linkPermitsAt=now;submitServerAsk { refreshLinkPermits(t,false) } } }
    /** When the paired contacts' answers were last asked (elapsed ms; 0: not yet in this run), and the turn through them. */
    @Volatile private var linkPermitsAt=0L
    private var linkPermitsTurn=0
    /**
     * What each contact with a pair key takes from this account
     * (privacy_check), kept for the direct link. [missing]: only those with nothing kept yet (a pair just made); otherwise the
     * next 20 of them in turn. A refusal (a block, a ban, a deleted account) keeps «nothing». Operations thread; the server needed.
     */
    private fun refreshLinkPermits(ticket:String,missing:Boolean) { runCatching {
        if(!net().online())return@runCatching
        val me=gateway.scope(ticket).account
        val keys=gateway.linkKeys(ticket,linkPeers(ticket));val paired=keys.keys.map { it.first }.distinct();keys.values.forEach { it.fill(0) }
        if(paired.isEmpty())return@runCatching
        val due=if(missing)paired.filter { runCatching { gateway.linkPermit(ticket,it) }.getOrNull()==null }.take(20)
            else { val from=(linkPermitsTurn++*20)%paired.size;(paired.drop(from)+paired.take(from)).take(20) }
        for(peer in due) {
            val answer=runCatching { net().requestNative(me,JSONObject().put("t","privacy_check").put("peer",peer)).optJSONObject("allowed") }
            answer.getOrNull()?.let { runCatching { gateway.putLinkPermit(ticket,peer,permitBits(it)) } }
            val failure=answer.exceptionOrNull()
            if(failure is com.skammessenger.ratchet.DmV2Refusal)runCatching { gateway.putLinkPermit(ticket,peer,0) }
            // No answer (the server gone or silent): the rest waits for the next turn instead of holding the operations thread.
            else if(failure!=null)break
        }
        if(due.isNotEmpty())android.util.Log.i("SKAMLINK","permits asked: ${due.size}")
    } }
    private fun uploadLinked(ticket:String) {
        if(!linkUploadsWaiting || !runCatching { net().online() }.getOrDefault(false) || !linkUploading.compareAndSet(false,true))return
        Thread({
            try {
                fun <T> onText(block:()->T):T? { val task=java.util.concurrent.FutureTask(block)
                    return if(submitOperation(task))runCatching { task.get(30,java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() else null }
                val list=onText { gateway.linkUploads(ticket) } ?: return@Thread
                if(list.isEmpty()) { linkUploadsWaiting=false;return@Thread }
                val server=onText { gateway.scope(ticket).server }.orEmpty();if(server.isEmpty())return@Thread
                for((id,kind) in list) {
                    val box=onText { keptMediaBox(ticket,id) }
                    if(box==null) { onText { gateway.dropLinkUpload(ticket,id) };continue }
                    try {
                        val token=onText { gateway.mediaToken(ticket).first } ?: return@Thread
                        val got=runCatching { com.skammessenger.chats.ChatMedia.upload(server,token,box,kind) }.getOrNull() ?: return@Thread
                        android.util.Log.i("SKAMLINK",if(got==id)"uploaded after the link: $id" else "uploaded under another id: $id -> $got")
                        onText { gateway.dropLinkUpload(ticket,id) }
                    } finally { box.fill(0) }
                }
            } finally { linkUploading.set(false) }
        },"skam-link-uploads").apply { isDaemon=true }.start()
    }
    /** The link off: in the background ([forget] false) or for good with the account ([forget]: its source too). Main. */
    /** Off Main: whether the link has anyone to reach - a contact with a direct way chosen (Bluetooth, Wi-Fi or «Авто») and
     * a pair key with it. */
    private fun linkWanted(source:com.skammessenger.link.LinkHost.Source):Boolean {
        // A code shown or scanned in person is being looked for.
        if(com.skammessenger.link.LinkSession.pairingActive())return true
        // 2026-11-26 (emulator 2.6 s, S23 ~1 s right after every sign-in): the kept list of chosen ways, not every contact's and
        // every chat's way read again.
        val chosen=runCatching { source.chosen()?.let { c -> source.modes(c).keys } ?: source.modes(source.peers()).keys }.getOrDefault(emptySet())
        if(chosen.isEmpty())return false
        val keys=runCatching { source.keys(chosen.toList()) }.getOrDefault(emptyMap())
        val any=keys.keys.any { it.first in chosen };keys.values.forEach { it.fill(0) }
        // A half told and not answered yet - the answer may come over the link, without the server.
        return any || runCatching { source.waiting(chosen.toList()) }.getOrDefault(false)
    }
    /** The last contact with a direct way went back to «Только интернет» - the link and its foreground
     * service (the shade's «Связь без интернета») stop. Off Main. */
    private fun linkReconsider() {
        val source=com.skammessenger.link.LinkHost.source ?: return
        if(linkWanted(source))return
        activity.runOnUiThread {
            if(com.skammessenger.link.LinkHost.source!==source)return@runOnUiThread
            com.skammessenger.link.LinkService.stop(context)
            if(com.skammessenger.link.LinkSession.running)runCatching { android.util.Log.i("SKAMLINK","link off: no direct way chosen");com.skammessenger.link.LinkSession.stop(context) }
        }
    }
    /** The link's account source this window put up (LinkHost is one for the process). */
    private var linkSourceMine:com.skammessenger.link.LinkHost.Source?=null
    private fun linkOff(forget:Boolean) {
        // Phones 2026-11-26 (Fold5: SKAM's window made again - a fold, a second start): the old window, paused and then gone,
        // turned off the link the new one runs, 30 s later. A window ends only the link of the source it put up itself.
        val current=com.skammessenger.link.LinkHost.source
        val owner=current==null || current===linkSourceMine
        if(forget) { linkHostFor=null;linkSourceMine=null;unwatchLinkNetwork();linkExplainWatch();linkExplainWatch={}
            if(owner) { com.skammessenger.link.LinkHost.source=null;com.skammessenger.link.LinkHost.onChange=null;com.skammessenger.link.LinkService.stop(context) } }
        if(owner && com.skammessenger.link.LinkSession.running)runCatching { android.util.Log.i("SKAMLINK","link off");com.skammessenger.link.LinkSession.stop(context) }
    }
    /** An account id (32 bytes, base64url) as the link records take it (NativeLinkModes): other chat peers are passed over. */
    private val LINK_PEER=Regex("[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]")
    private fun linkPeers(ticket:String):List<String> {
        val out=LinkedHashSet<String>();var after:String?=null;var pages=0
        do { val page=gateway.contacts(ticket,after,100);for(c in page.contacts) if(c.added)out.add(c.peer);after=page.nextRecordId } while(after!=null && ++pages<20)
        // A chat whose direct way this phone's person chose
        // (in the card, or by «Подключить») is reached directly too - that choice is the consent.
        val chatted=ArrayList<String>();after=null;pages=0
        do { val page=gateway.chats(ticket,after,100);for(c in page.chats) if(c.peer !in out && LINK_PEER.matches(c.peer))chatted.add(c.peer);after=page.nextRecordId } while(after!=null && ++pages<20)
        if(chatted.isNotEmpty())runCatching { gateway.linkModes(ticket,chatted) }.getOrNull()?.forEach { (peer,code) -> if(code in 2L..4L)out.add(peer) }
        return out.toList()
    }
    private fun linkHost(ticket:String) {
        if(!com.skammessenger.chats.LinkMode.offered(context) || linkHostFor==ticket)return
        linkHostFor=ticket
        com.skammessenger.link.LinkHost.source=object:com.skammessenger.link.LinkHost.Source {
            override fun peers()=if(runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false))linkPeers(ticket) else emptyList()
            override fun keys(peers:List<String>)=gateway.linkKeys(ticket,peers)
            // The kept list of chosen ways; the first time made from every contact's and chat's way (linkPeers), once.
            override fun chosen()=if(!runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false))emptyList()
                else gateway.linkChosen(ticket) ?: gateway.makeLinkChosen(ticket,linkPeers(ticket))
            override fun answers(peers:List<String>,role:Int,transcript:ByteArray)=gateway.linkAnswers(ticket,peers,role,transcript)
            override fun takeAnswers(peers:List<String>,role:Int,transcript:ByteArray,entries:List<ByteArray>)=gateway.takeLinkAnswers(ticket,peers,role,transcript,entries)
            override fun waiting(peers:List<String>)=gateway.linksWaiting(ticket,peers)
            override fun self()=gateway.linkSelf(ticket)
            // The pair kept with its way, as the card's choice would keep it.
            override fun keepPair(peer:String,device:String,mine:ByteArray,theirs:ByteArray) {
                val way=gateway.keepLinkPair(ticket,peer,device,mine,theirs)
                gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.LINK,peer,way)
                com.skammessenger.link.LinkSession.allow(peer,way)
            }
            // A contact's packet carries a box for the server; this account hands it over.
            override fun gateSeal(plain:ByteArray)=com.skammessenger.link.RelayGate.seal(plain)
            override fun gateway(sealed:ByteArray):String? {
                if(!runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false))return null
                val me=gateway.scope(ticket).account
                val box=java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sealed)
                // Review 2026-11-27: only the box's own refusals drop it; the carrier's limit, the server's state or the line: later.
                return runCatching { net().requestNative(me,JSONObject().put("t","relay_dm_v2").put("sealed",box)) }.fold(
                    { r -> if(r.optString("t")=="dm_v2_relayed")(if(r.optBoolean("duplicate"))"duplicate" else "ok") else null },
                    { e -> if(e is com.skammessenger.ratchet.DmV2Refusal && (e.message=="Relay refused" || e.message=="Invalid relay"))"refused" else null })
            }
            override fun online()=runCatching { net().online() }.getOrDefault(false)
            override fun runAsk(task:Runnable)=submitServerAsk(task)
            override fun run(task:Runnable)=submitOperation(task)
            // Only the contacts this phone's person chose a direct way for.
            override fun modes(peers:List<String>):Map<String,Long> = gateway.linkModes(ticket,peers).filterValues { it in 2L..4L }
            fun allowed(peers:List<String>)=modes(peers).keys
            // The contact is reachable now: the queued copies go over the link, and the send queue is woken - a message written
            // with neither the server nor the contact nearby is prepared now (from the devices kept here) and goes too.
            override fun flush(account:String) { val n=gateway.offerLinkedTo(ticket,account);if(n>0)android.util.Log.i("SKAMLINK","flushed $n")
                runCatching { gateway.linkDelivered(ticket) } }
            override fun relayPending() { val queued=relayOutbox(ticket);val n=gateway.offerRelayed(ticket)
                if(queued+n>0)android.util.Log.i("SKAMLINK","offered to carry: $n, prepared from the queue: $queued") }
            override fun delivered() { gateway.linkDelivered(ticket);com.skammessenger.history.NativeChange.bump() }
            override fun workers()=gateway.workersText(ticket)
            override fun keepBox(account:String,id:String,kind:String,box:ByteArray) {
                // This phone decides what it takes - a blocked account's box, or a photo, file or voice
                // message this account does not take from that one, is not kept (a modified sender's app cannot push it in).
                if(linkRefuses(ticket,account,if(kind=="voice")"voice" else "media"))throw IllegalStateException("refused by this account's choice")
                keepMediaBox(ticket,id,kind,box);com.skammessenger.chats.ChatMedia.arrived.add(id)
                if(com.skammessenger.chats.ChatMedia.arrived.size>256)com.skammessenger.chats.ChatMedia.arrived.clear()
                com.skammessenger.history.NativeChange.bump() }
            override fun receive(account:String,device:String,envelopeText:String,sig:String):String {
                // A blocked account, or one this account takes no messages from, is refused here - not
                // kept and not acknowledged; its copy goes through the server later, which refuses it as well.
                if(linkRefuses(ticket,account,"message"))throw IllegalStateException("refused by this account's choice")
                val (id,fresh)=gateway.receiveLinked(ticket,account,device,envelopeText,sig)
                if(fresh) { com.skammessenger.history.NativeChange.bump()
                    // SKAM out of sight: no server means no push, so the chat's notice comes from here (a muted chat stays quiet).
                    if(!MainActivity.isInForeground()) runCatching {
                        val muted=(gateway.chatMarks(ticket,listOf(account),listOf(NativeHistoryStore.ChatMark.MUTED))[NativeHistoryStore.ChatMark.MUTED]?.get(account) ?: 0L)
                            .let { it==-1L || it>System.currentTimeMillis() }
                        if(!muted) {
                            val name=gateway.contact(ticket,account,false)?.let { c ->
                                c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }.ifEmpty { null } }
                            NativePushWake.linkNotice(context,account,name,noticeAccount?.account)
                        }
                    }.onFailure { android.util.Log.i("SKAMLINK","notice failed: ${it.javaClass.simpleName}") }
                }
                return id
            }
            // What this account takes from [account], told to its phone over the link.
            override fun permitsFor(account:String):Int? = linkPermitsFor(ticket,account)
            override fun keepPermits(account:String,bits:Int) { gateway.putLinkPermit(ticket,account,bits) }
            // Offline stage 2b: a group envelope from a member's device nearby, kept with every check the
            // server's copy gets (a blocked account's is not taken: it comes through the server, as before).
            override fun receiveGroup(account:String,device:String,envelopeText:String,sig:String):String {
                if(blockedHere(ticket,account))return ""
                val (id,fresh)=gateway.receiveLinkedGroup(ticket,account,device,envelopeText,sig)
                if(fresh)com.skammessenger.history.NativeChange.bump()
                return id
            }
            override fun callSignal(account:String,box:ByteArray) {
                val me=nativeCallsMe ?: return
                if(linkHostFor!=ticket || runCatching { gateway.scope(ticket).account }.getOrNull()!=me)return
                val o=runCatching { JSONObject(String(box,Charsets.UTF_8)) }.getOrNull() ?: return
                val ct=o.opt("ciphertext") as? String ?: return;val nonce=o.opt("nonce") as? String ?: return
                tapSignal(me,JSObject().put("from",account).put("payload",JSONObject().put("ciphertext",ct).put("nonce",nonce)))
            }
            // Only contacts whose way allows the direct link are answered («Только интернет» keeps the pair unmade).
            override fun answerOwed() { runCatching { val owed=gateway.linksOwed(ticket,linkPeers(ticket)).let { o -> if(o.isEmpty())o else allowed(o).let { a -> o.filter { it in a } } }
                // Still owed after this call (no server now): the link's tick asks again once it is back.
                linkAnswerAgain=owed.isNotEmpty()
                if(owed.isEmpty())0 else gateway.tellLinks(ticket,owed).also { if(it>=owed.size)linkAnswerAgain=false } }
                .onSuccess { if(it>0)android.util.Log.i("SKAMLINK","answered $it halves") }.onFailure { android.util.Log.i("SKAMLINK","owed halves: ${it.javaClass.simpleName}") } }
        }
        linkSourceMine=com.skammessenger.link.LinkHost.source
        // 4 s after the sign-in; the halves owed wait that long, nothing else does.
        linkMain.postDelayed({ submitOperation { com.skammessenger.link.LinkHost.source?.answerOwed() } },4_000)
        // What each contact with a pair key takes from this account, while the server can be reached (for the link later); again
        // by the link's tick about every 4 minutes (linkUploadTick), and soon for a pair made meanwhile (onChange).
        linkPermitsAt=0L;linkPermitsTurn=0
        if(runCatching { net().online() }.getOrDefault(false)) { linkPermitsAt=android.os.SystemClock.elapsedRealtime();submitServerAsk { refreshLinkPermits(ticket,false) } }
        com.skammessenger.link.LinkHost.onChange={ linkAuto();com.skammessenger.link.LinkCourier.changed()
            linkMain.removeCallbacks(linkPermitsMissing);linkMain.postDelayed(linkPermitsMissing,2_000) }
        linkExplainWatch();linkExplainWatch=com.skammessenger.link.LinkCourier.watch { activity.runOnUiThread { explainLinkOnce() } }
        linkAuto()
        linkUploadsWaiting=true
        activity.window?.decorView?.let { it.removeCallbacks(linkUploadTick);it.post(linkUploadTick) }
    }
    /** An account whose words were not marked written («Слова записаны»)
     * is asked a moment after its chats show - not at its creation (the page offers the phrase then). Each run counts one
     * opening, and only every 20th asks. */
    private val phraseReminded=HashSet<String>()
    private fun remindPhrase(ticket:String) {
        val account=runCatching { gateway.scope(ticket).account }.getOrNull() ?: return
        if(!phraseReminded.add(account) || !NativePhraseReminder.due(context,account))return
        askPhrase(ticket,3000,0)
    }
    /** The reminder [delay] ms on, over the chat list only: while a chat is open or waits to open (one tapped at the start
     * opened under it, emulator 2026-11-03) or the kept start look is up, again 2 s later, for a minute at most. */
    private fun askPhrase(ticket:String,delay:Long,tries:Int) {
        linkMain.postDelayed({
            if(destroyed.get() || recoveryScreen!=null || !runCatching { gateway.replyCurrent(ticket) }.getOrDefault(false))return@postDelayed
            if(com.skammessenger.chats.NativeChatScreen.Open.count>0 || com.skammessenger.chats.StartSnapshot.showing
                || com.skammessenger.chats.StartSnapshot.tapPending) {
                if(tries<30)askPhrase(ticket,2000,tries+1);return@postDelayed }
            runCatching { com.skammessenger.chats.NativeChoiceSheet.show(activity,activity.getString(R.string.phrase_remind_title),
                activity.getString(R.string.phrase_remind_text),listOf(activity.getString(R.string.phrase_remind_show) to {
                    // With no page («Без WebView»): the session's own entry shows it.
                    val ns=session
                    if(ns!=null)ns.entryDirect("showRecoveryPhrase",{ p,c,t -> p.showRecoveryPhraseDirect(c,t,com.skammessenger.history.NativeCodePad.Kind.PIN,true) }) { r -> r.onFailure { toastNoPage(R.string.no_page_phrase_failed) } }
                    }),
                activity.getString(R.string.phrase_remind_later)) }
        },delay)
    }
    private fun syncLanguage(ticket:String,tries:Int=0) {
        if(languageSyncedFor==ticket || languageAsking || destroyed.get())return
        languageAsking=true
        Unit // (the page's list went with the page)
    }
    /** Main thread: the native chat list shown or hidden (made the first time), the page's pass or the native start's (S1). */
    private fun showChatList(ticket:String,me:String,current:()->Boolean,shown:Boolean,bottom:Float) {
        val open=chatList
        // Back to the list (from the privacy settings, maybe): the incoming choice is read again (10 s apart at most).
        if(shown)readIncoming(ticket,me,current)
        if(open!=null && chatListTicket==ticket) open.setShown(shown,bottom)
        else if(shown) {
            open?.close();chatList=null
            // The look is kept for the next start only for the phone's own account without a code.
            val keepLook=java.util.concurrent.atomic.AtomicReference<String?>(null)
            // An account with a code (never a hidden one) keeps it in its own encrypted settings.
            val keepPinLook=java.util.concurrent.atomic.AtomicBoolean(false)
            submitOperation(Runnable { keepLook.set(runCatching { gateway.withCapturedSlot(ticket) { slot,_,_ ->
                keepPinLook.set(!slot.deviceAccount() && !slot.hidden())
                if(slot.deviceAccount() && !slot.hidden())slot.deviceRecordAlias() else null } }.getOrNull()) })
            armInviteRule(ticket,me)
            armGroupLinks(ticket,me,current)
            val source=object:com.skammessenger.chats.ChatListSource {
                override val me=me
                // The top chats' first look in the background, one after another.
                override fun prewarm(keys:List<String>,again:Boolean) {
                    for(k in keys) { if(!current())return
                        if(k.startsWith("dm:"))mountNativeChat(ticket,me,current,peer=k.removePrefix("dm:"),prewarm=true,again=again)
                        else k.removePrefix("group:").toLongOrNull()?.let { g -> mountNativeChat(ticket,me,current,group=g,prewarm=true,again=again) } }
                }
                override fun startLookDevice()=keepLook.get()
                override fun keepStartLook(rows:List<com.skammessenger.chats.ChatRow>) { if(keepPinLook.get())keepPinLook(ticket,current,rows) }
                override fun alive()=current()
                override fun run(task:Runnable)=submitOperation(task)
                override fun chats(after:String?)=NativeDmBridgeWire.chats(ticket,gateway.chats(ticket,after,100))
                override fun groupChats(after:String?)=gateway.groupChats(ticket,after,100).let { (page,views) -> NativeDmBridgeWire.groupChats(ticket,page,views) }
                override fun heads(peers:List<String>)=NativeDmBridgeWire.chats(ticket,gateway.chatHeads(ticket,peers))
                override fun groupHeads(groups:List<Long>)=gateway.groupHeads(ticket,groups).let { (page,views) -> NativeDmBridgeWire.groupChats(ticket,page,views) }
                override fun touched()=com.skammessenger.history.ChatTouches.take()
                override fun invites(peer:String,messages:org.json.JSONArray)=acceptInvites(ticket,me,current,peer,messages)
                override fun notify(key:String,title:String,text:String,mention:Boolean)=notifyIncoming(ticket,me,current,key,title,text,mention)
                override fun unread(total:Int) { if(current())tabBar?.setUnread(total) }
                override fun unreadByChat(counts:Map<String,Int>) { if(current())chatUnread=ticket to counts }
                override fun accepts(peer:String,kind:String)=acceptsIncoming(ticket,me,peer,kind)
                override fun acceptsVersion()=incomingVersion(ticket)
                override fun incomingPolicy()=incomingFor(ticket)
                override fun yieldToTaps()=com.skammessenger.history.NativeStallWatch.yieldFirst(operations)
                override fun online()=runCatching { net().online() }.getOrDefault(true)
                // Groups whose head is gone (left) are not read again on every pass (review 2026-10-21).
                private val headless=HashSet<Long>()
                override fun pinnedGroups(listed:Set<Long>)=JSONObject().put("groups",org.json.JSONArray().also { out ->
                    for(e in gateway.groupList(ticket)) { if(e.group in listed || e.group in headless)continue
                        val view=gateway.groupView(ticket,e.group)
                        if(view==null) { headless.add(e.group);continue }
                        out.put(JSONObject().put("group",e.group).put("pinnedAt",e.pinnedAt).put("view",NativeDmBridgeWire.groupView(view))) } })
                override fun tails(peers:List<String>,limit:Int)=gateway.tails(ticket,peers,limit).let { pages ->
                    try { NativeDmBridgeWire.tails(ticket,gateway.scope(ticket),peers,pages) } finally { pages.forEach { p -> p.messages.forEach { it.wipe() } } } }
                override fun groupTails(groups:List<Long>,limit:Int)=NativeDmBridgeWire.groupTails(ticket,gateway.scope(ticket),groups,gateway.groupTails(ticket,groups,limit))
                override fun marks(peers:List<String>)=NativeDmBridgeWire.marks(ticket,gateway.chatMarks(ticket,peers,NativeDmBridgeWire.MARK_KINDS))
                override fun queued(quick:Boolean)=gateway.queueSummary(ticket,quick)
                override fun groupMarks(groups:List<Long>)=NativeDmBridgeWire.groupMarks(ticket,gateway.groupChatMarks(ticket,groups))
                override fun page(peer:String?,group:Long?,after:Long,limit:Int)=if(peer!=null)NativeDmBridgeWire.page(ticket,gateway.scope(ticket),peer,gateway.page(ticket,peer,after,limit))
                    else NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),group ?: throw VaultException(VaultError.INVALID),gateway.groupPage(ticket,group,after,limit))
                override fun name(peer:String):String? {
                    if(peer==me)return activity.getString(R.string.saved_title) // «Избранное», the chat with oneself
                    return shownName(peer,gateway.contact(ticket,peer,false))
                }
                override fun names(peers:List<String>):Map<String,String?> {
                    val cards=peers.filter { it!=me }.let { if(it.isEmpty())emptyMap() else gateway.contactsOf(ticket,it) }
                    return peers.associateWith { p -> if(p==me)activity.getString(R.string.saved_title) else shownName(p,cards[p]) }
                }
                private fun shownName(peer:String,contact:com.skammessenger.history.NativeContact?):String? {
                    val known=contact?.let { c ->
                        c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }.ifEmpty { null } }
                    // A contact keeps the name it was added with; someone who is no contact gets the name
                    // of their own card again now and then (askName: a person at most every 5 minutes, 4 at a time).
                    if(contact==null || known==null || (!contact.added && contact.nickname.isEmpty()))askName(ticket,current,peer)
                    return known
                }
                override fun deleted(peers:List<String>):Set<String> {
                    knownGone(ticket,peers);askDeleted(ticket,me,peers)
                    return peers.filterTo(HashSet()) { peerState(ticket,it)=="deleted" }
                }
                override fun photoIds(peers:List<String>)=gateway.profilePhotos(ticket,peers).mapValues { it.value?.id }
                    .let { m -> if(me in peers)m+(me to "saved") else m }
                override fun photo(peer:String?,group:Long?):ByteArray? {
                    if(peer==me)return savedPhoto()
                    if(peer!=null) { val kept=gateway.profilePhotoBytes(ticket,peer);if(kept==null)fetchProfilePhoto(ticket,current,peer);return kept }
                    if(group==null)return null
                    val kept=gateway.groupPhoto(ticket,group)
                    if(kept==null)fetchGroupPhoto(ticket,current,group)
                    return kept
                }
                override fun openChat(peer:String) { if(current())mountNativeChat(ticket,me,current,peer=peer) }
                override fun openGroup(group:Long) { if(current())mountNativeChat(ticket,me,current,group=group) }
                override fun focusMessage(id:String) { if(current())chatScreen?.focus(id) }
                override fun openKey()=chatScreenKey?.takeIf { chatScreen!=null }
                    ?: if(officialScreen!=null)com.skammessenger.chats.OfficialChannel.KEY else if(systemChat!=null)com.skammessenger.chats.SystemChat.KEY else null
                override fun compose(anchor:android.view.View?) { if(current())showComposeMenu(ticket,me,current,anchor) }
                override fun findPerson() { if(current() && composeMenu==null)showFindUser(ticket,me,current) }
                // «S.K.A.M — system» while it has a message.
                override fun systemChat()=systemMessages(ticket)
                override fun openSystem() { if(current())openSystemChat(ticket,current) }
                // «S.K.A.M — official», SKAM's channel.
                override fun officialChannel()=officialState(ticket)
                override fun officialPosts()=officialPostsNow()
                override fun openOfficial() { if(current())openOfficialChannel(ticket,me,current) }
                override fun lock() { if(!current())return
                    // No page: the padlock ends the entry and the native start asks the code again.
                    if(session!=null) { restartSession();return }
                    if(earlyWaiting()) { if("lock()" !in earlyTaps)earlyTaps.add("lock()") } }
                override fun canLock()=gateway.pinEnabled(ticket)
                override fun hold(key:String,muted:Boolean,anchor:android.view.View) { if(current())showChatMenu(ticket,current,key,muted,anchor) }
                override fun holdRow(row:com.skammessenger.chats.ChatRow,archived:Boolean,anchor:android.view.View,changed:()->Unit) {
                    if(current())showChatMenu(ticket,current,row.key,row.muted,anchor,ChatMenuExtras(row.pinned,archived,row.unread>0,row.newest,changed)) }
                override fun organize()=chatOrg(ticket).toJson()
                override fun organizeChat(key:String,action:String,done:()->Unit)=organizeChat(ticket,current,key,action,done)
                // The chosen chats at once.
                override fun markRead(key:String,newest:Long,done:()->Unit)=markChatRead(ticket,current,key,newest,done)
                override fun mute(keys:List<String>,done:()->Unit)=nativeMute(ticket,current,keys,done)
                override fun deleteChats(keys:List<String>,done:()->Unit)=deletePickedChats(ticket,current,keys,done)
                override fun hidden(key:String)=gateway.hiddenMessages(ticket,key)
                override fun loadLines()=gateway.listLines(ticket)
                override fun saveLines(bytes:ByteArray?)=gateway.putListLines(ticket,bytes)
                override fun decisions(group:Long)=gateway.moderationDecisions(ticket,"group:$group")
                override fun linesJournal() = runCatching { gateway.chatLinesJournal(ticket) }.getOrNull()
                override fun keptLines(keys:List<String>)=gateway.chatLines(ticket,keys)
                override fun putLine(key:String,line:com.skammessenger.chats.ChatSummary.Line,seen:Long,cleared:Long,expected:Long,volatile:Boolean,policy:String) {
                    runCatching { gateway.putChatLine(ticket,key,line,seen,cleared,expected,volatile,policy) } }
                override fun putLines(puts:List<com.skammessenger.chats.LinePut>) { runCatching { gateway.putChatLines(ticket,puts) } }
                override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
            }
            var made:com.skammessenger.chats.NativeChatListScreen?=null
            made=com.skammessenger.chats.NativeChatListScreen.show(activity,source,bottom) { if(chatList===made) { chatList=null;chatListTicket=null;closeNotices();tabBack?.remove();tabBack=null } }
            chatList=made;chatListTicket=ticket
            watchTabBack(ticket,me,current)
            openNotices(ticket,me,current)
            pumpOutbox(ticket)
            linkMain.removeCallbacks(permissionTick);linkMain.post(permissionTick)
            watchModeration(ticket,me)
            // «S.K.A.M — official»'s posts from the server, now and every 15 min.
            officialTicket=ticket to me;linkMain.removeCallbacks(officialTick);linkMain.post(officialTick)
            // A frame paid but not delivered yet, once the account is signed in (deliverFramePurchases).
            linkMain.postDelayed({ if(chatListTicket==ticket)deliverFramePurchases() },8_000)
            // Right after a QR transfer, the old phone's recent texts (LinkHistory).
            linkMain.postDelayed({ if(chatListTicket==ticket)importLinkedHistory(ticket) },3_000)
            tabBar?.raise();notificationsScreen?.raise();dataScreen?.raise();privacyScreen?.raise();aboutScreen?.raise();helpScreen?.raise();backupScreen?.raise();appearanceScreen?.raise();adminScreen?.raise();spacesScreen?.raise();financeScreen?.raise();securityScreen?.raise();chatScreen?.raise();groupPanel?.raise();contactCard?.raise();findUser?.raise();createGroup?.raise();nativeCallScreen?.raise();banner?.raise()
        }
    }
    /** NativeSession's tab shown or hidden (TECH-AUDIT-2026-11-24 D, owner's pick «JSON-провод по частям»): what its
     * showNativeChatList call did - the language, the phrase reminder, the link host, the calls' marks, the tab bar's room,
     * the early list taken - without the JSON, the method looked up by name and the calls' own worker (a tab switch made
     * three such calls). The account's id is read on the tab lane (a vault read), in order with the other tabs' calls; the
     * screen is shown on Main. Main thread; [done] on Main: shown, or false when the account is no longer open. */
    internal fun showTabScreen(ticket:String,tab:String,shown:Boolean,bottom:Float,done:(Boolean)->Unit) {
        require(tab=="chats" || tab=="contacts" || tab=="settings" || tab=="tabs")
        val room=bottom.coerceIn(0f,0.4f)
        syncLanguage(ticket);remindPhrase(ticket);linkHost(ticket)
        markCallsOnce(ticket)
        if(shown && tab!="tabs")tabBottom=room
        if(shown && tab=="chats" && room>0f)NativeTabsLayout.keep(context,pageAnchor(),null,room)
        pageTookList(pageEpoch.get())
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage && gateway.replyCurrent(ticket) }
        val queued=submitTabCall(Runnable {
            val me=runCatching { if(current())gateway.scope(ticket).account else null }.getOrNull()
            linkMain.post {
                if(me==null || !current() || !appTrusted()) { done(false);return@post }
                val show={ when(tab) {
                    "tabs" -> showTabBar(ticket,me,current,shown)
                    "settings" -> showSettingsHome(ticket,me,current,shown,room)
                    "contacts" -> showContacts(ticket,me,current,shown,room)
                    else -> showChatList(ticket,me,current,shown,room)
                } }
                // «Профиль» and the tabs after it switch at once, as tabs.
                val toProfile=shown && tab=="settings" && profileNext
                if(shown && tab!="tabs")profileNext=false
                val fromProfile=shown && tab!="tabs" && !toProfile && accountPage?.onTop()==true && accountTicket==ticket
                when {
                    toProfile -> com.skammessenger.chats.Motion.instantly { show();openProfileTab(ticket,me,current) }
                    fromProfile -> com.skammessenger.chats.Motion.instantly { show();showAccountPage(ticket,me,current,false,room) }
                    else -> show()
                }
                done(true)
            }
        })
        if(!queued)done(false)
    }
    /** The native chat's «+»: the system photo picker under the picker handoff, through the activity's result registry. Main thread. */
    private var chatPhotoPicks=0
    /** «Оформление чатов» drawn natively: its wallpaper photo picked here (the page's file picker needs a tap on the page) and
     * made as the page makes it - at most 1280 px on the long side over #20232b, JPEG 76 - then handed to the page, which
     * keeps it as its own (an open V2 account: in its vault). Over 20 MB, or not a picture: nothing. */
    private fun pickWallpaper(current:()->Boolean) {
        pickChatPhoto { uri ->
            if(uri==null || !current())return@pickChatPhoto
            // Its own thread: a large picture never holds up the message work (the text executor).
            Thread({
                val url=runCatching { wallpaperDataUrl(uri) }.getOrNull()
                activity.runOnUiThread {
                    if(!current())return@runOnUiThread
                    if(url==null) { com.skammessenger.chats.AppNotice.show(activity,activity.getString(R.string.chats_wallpaper_failed),long=true);return@runOnUiThread }
                    // The native «Оформление чатов» reads it again once the page kept it (a large photo takes a moment).
                    for(ms in listOf(500L,1500L,3500L))linkMain.postDelayed({ appearanceScreen?.refresh() },ms)
                }
            },"skam-wallpaper").apply { isDaemon=true }.start()
        }
    }
    private fun wallpaperDataUrl(uri:android.net.Uri):String? {
        val resolver=activity.contentResolver
        // The size first (over 20 MB: nothing), then the picture's own size from its header: over 50 megapixels is refused
        // before anything is decoded (a small file can claim a huge picture).
        val size=runCatching { resolver.openAssetFileDescriptor(uri,"r")?.use { it.length } }.getOrNull() ?: -1L
        if(size>20L*1024*1024)return null
        val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
        resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it,null,bounds) } ?: return null
        if(bounds.outWidth<=0 || bounds.outHeight<=0 || bounds.outWidth.toLong()*bounds.outHeight>50_000_000L)return null
        var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/(sample*2)>=1280)sample*=2
        val raw=resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it,null,android.graphics.BitmapFactory.Options().apply { inSampleSize=sample }) } ?: return null
        // Upright as the camera meant it (the page's own picker shows it so): the EXIF orientation applied.
        val turn=runCatching { resolver.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,android.media.ExifInterface.ORIENTATION_NORMAL) } }.getOrNull()
        val matrix=android.graphics.Matrix()
        when(turn) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f,1f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f,-1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f);matrix.postScale(-1f,1f) }
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f);matrix.postScale(-1f,1f) }
        }
        val decoded=if(matrix.isIdentity)raw else runCatching { android.graphics.Bitmap.createBitmap(raw,0,0,raw.width,raw.height,matrix,true) }.getOrElse { raw.recycle();return null }
        if(decoded!==raw)raw.recycle()
        val ratio=minOf(1f,1280f/maxOf(decoded.width,decoded.height))
        val w=maxOf(1,Math.round(decoded.width*ratio));val h=maxOf(1,Math.round(decoded.height*ratio))
        val canvas=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            android.graphics.Canvas(canvas).apply { drawColor(0xFF20232B.toInt());drawBitmap(decoded,null,android.graphics.Rect(0,0,w,h),android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)) }
            val jpeg=java.io.ByteArrayOutputStream().also { canvas.compress(android.graphics.Bitmap.CompressFormat.JPEG,76,it) }.toByteArray()
            val url="data:image/jpeg;base64,"+android.util.Base64.encodeToString(jpeg,android.util.Base64.NO_WRAP)
            return url.takeIf { it.length<1500000 }
        } finally { decoded.recycle();canvas.recycle() }
    }
    private fun pickChatPhoto(picked:(android.net.Uri?)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest>?=null
            launcher=owner.activityResultRegistry.register("skam-chat-photo-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()) { uri ->
                ending.end();launcher?.unregister();picked(uri)
            }
            try { launcher.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch(_:Throwable) { ending.end();launcher.unregister();picked(null) }
        }
        return true
    }
    /** The native chat's «Фото» for an album: the system photo picker for up to [max] photos under the picker handoff. Main. */
    private fun pickChatPhotos(max:Int,picked:(List<android.net.Uri>)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<androidx.activity.result.PickVisualMediaRequest>?=null
            launcher=owner.activityResultRegistry.register("skam-chat-photos-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(max.coerceIn(2,10))) { uris ->
                ending.end();launcher?.unregister();picked(uris.orEmpty().take(max))
            }
            try { launcher.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch(_:Throwable) { ending.end();launcher.unregister();picked(emptyList()) }
        }
        return true
    }
    /** The native chat's «Файл»: the system document picker (any file) under the picker handoff. Main thread. */
    private fun pickChatFile(picked:(android.net.Uri?)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<Array<String>>?=null
            launcher=owner.activityResultRegistry.register("skam-chat-doc-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
                ending.end();launcher?.unregister();picked(uri)
            }
            try { launcher.launch(arrayOf("*/*")) } catch(_:Throwable) { ending.end();launcher.unregister();picked(null) }
        }
        return true
    }
    /** Links without the internet: «Устройства поблизости» (NearbyLink.permissions) asked under the picker handoff (no lock while
     * the system asks). [done] on Main: all granted. */
    private fun askNearbyPermission(done:(Boolean)->Unit) {
        val needed=com.skammessenger.link.NearbyLink.permissions().filter {
            androidx.core.content.ContextCompat.checkSelfPermission(activity,it)!=android.content.pm.PackageManager.PERMISSION_GRANTED }
        if(needed.isEmpty()) { done(true);return }
        val owner=activity as? androidx.activity.ComponentActivity ?: run { done(false);return }
        SystemPickerHandoff.begin(this,owner) { ending ->
            var ask:androidx.activity.result.ActivityResultLauncher<Array<String>>?=null
            ask=owner.activityResultRegistry.register("skam-nearby-ask-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) { result ->
                ending.end();ask?.unregister();done(result.isNotEmpty() && result.values.all { it })
            }
            try { ask.launch(needed.toTypedArray()) } catch(_:Throwable) { ending.end();ask.unregister();done(false) }
        }
    }
    /** The native chat's «Камера»: the camera permission (asked when missing), then the system camera writing into this
     * app's cache (the chat reads the photo and removes the file). Under the picker handoff. Main thread. */
    private fun takeChatPhoto(picked:(android.net.Uri?)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            val dir=java.io.File(activity.cacheDir,"camera").apply { mkdirs();listFiles()?.forEach { it.delete() } }
            val file=java.io.File(dir,"shot-"+System.currentTimeMillis()+".jpg")
            val uri=try { androidx.core.content.FileProvider.getUriForFile(activity,activity.packageName+".fileprovider",file) }
                catch(_:Throwable) { ending.end();picked(null);return@begin }
            fun shoot() {
                var launcher:androidx.activity.result.ActivityResultLauncher<android.net.Uri>?=null
                launcher=owner.activityResultRegistry.register("skam-chat-camera-"+(++chatPhotoPicks),
                    androidx.activity.result.contract.ActivityResultContracts.TakePicture()) { ok ->
                    ending.end();launcher?.unregister()
                    if(ok && file.length()>0)picked(uri) else { file.delete();picked(null) }
                }
                try { launcher.launch(uri) } catch(_:Throwable) { ending.end();launcher.unregister();file.delete();picked(null) }
            }
            if(androidx.core.content.ContextCompat.checkSelfPermission(activity,android.Manifest.permission.CAMERA)==android.content.pm.PackageManager.PERMISSION_GRANTED)shoot()
            else {
                var ask:androidx.activity.result.ActivityResultLauncher<String>?=null
                ask=owner.activityResultRegistry.register("skam-chat-camera-ask-"+(++chatPhotoPicks),
                    androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
                    ask?.unregister()
                    if(granted)shoot() else { ending.end();picked(null) }
                }
                try { ask.launch(android.Manifest.permission.CAMERA) } catch(_:Throwable) { ending.end();ask.unregister();picked(null) }
            }
        }
        return true
    }
    /** The page's «keep attachments» (sm_keep_media), told with every native chat open and list show. */
    @Volatile private var chatKeepMedia=true
    /** The page's copy, sent with every list and chat, is older than a «keep attachments» chosen natively until a page snapshot
     * carried it ([nativeWrites]; review 2026-11-03). */
    private fun noteKeepMedia(data:org.json.JSONObject) { (data.opt("keep") as? Boolean)?.let { keep ->
        if(synchronized(nativeWrites) { nativeWrites["sm_keep_media"]?.first==data.optString("ticket") })return
        chatKeepMedia=keep } }
    /** The kept encrypted box of [id] (all its chunks) or null. Text thread. */
    private fun keptMediaBox(ticket:String,id:String):ByteArray? {
        var out:ByteArray?=null;var offset=0
        while(true) {
            // Nothing kept (or it went between two chunks): null, and a half-read box is wiped.
            val (size,chunk)=gateway.keptMediaChunk(ticket,id,offset) ?: run { out?.fill(0);return null }
            try {
                if(size<41 || size>12*1024*1024 || chunk.isEmpty() || offset+chunk.size>size || (out!=null && out.size!=size)) { out?.fill(0);return null }
                val buf=out ?: ByteArray(size).also { out=it }
                System.arraycopy(chunk,0,buf,offset,chunk.size);offset+=chunk.size
                if(offset==size)return buf
            } finally { chunk.fill(0) }
        }
    }
    /** Keeps [box] in 1 MiB chunks as the page's keepMedia does. Text thread. */
    private fun keepMediaBox(ticket:String,id:String,kind:String,box:ByteArray) {
        if(kind !in setOf("photo","voice","gif","file") || box.size<41 || box.size>12*1024*1024)return
        var offset=0
        while(offset<box.size) {
            val end=minOf(box.size,offset+1024*1024)
            val chunk=box.copyOfRange(offset,end)
            try { gateway.keepMediaChunk(ticket,id,kind,box.size,offset,chunk) } finally { chunk.fill(0) }
            offset=end
        }
    }
    /** The native chat's microphone permission (the system dialog, under the picker handoff). Main thread. */
    private fun requestChatMic(done:(Boolean)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
            launcher=owner.activityResultRegistry.register("skam-chat-mic-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
                ending.end();launcher?.unregister();done(ok)
            }
            try { launcher.launch(android.Manifest.permission.RECORD_AUDIO) } catch(_:Throwable) { ending.end();launcher.unregister();done(false) }
        }
        return true
    }
    /** The native chat's file: the system «save as» under the same picker handoff. Main thread. */
    private fun saveChatFile(name:String,mime:String,picked:(android.net.Uri?)->Unit):Boolean {
        val owner=activity as? androidx.activity.ComponentActivity ?: return false
        SystemPickerHandoff.begin(this,owner) { ending ->
            var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
            launcher=owner.activityResultRegistry.register("skam-chat-file-"+(++chatPhotoPicks),
                androidx.activity.result.contract.ActivityResultContracts.CreateDocument(mime)) { uri ->
                ending.end();launcher?.unregister();picked(uri)
            }
            try { launcher.launch(name) } catch(_:Throwable) { ending.end();launcher.unregister();picked(null) }
        }
        return true
    }
    /** The native chat reads and sends through the ticket's gateway on the one text thread; [current] is its liveness (the
     * same predicate as the native screens opened from the page: no destroy, the same page, the ticket's binding open). */
    /** A person this phone knows nothing about yet (a group
     * member who is not a contact) is looked up once per run - name and handle go to the contact book, never the address
     * book. Off the main thread (the lookup is a server request). */
    /** ticket/peer -> when the lookup may run again: never after an answer, a minute after a failure (still offline at start). */
    private val lookedUp=java.util.concurrent.ConcurrentHashMap<String,Long>()
    /** Whether [peer] is this ticket's own account («Избранное»: the contact store refuses it, review 2026-11-23). */
    private fun isSelf(ticket:String,peer:String)=runCatching { gateway.scope(ticket).account==peer }.getOrDefault(false)
    private fun knownContact(ticket:String,peer:String):com.skammessenger.history.NativeContact? {
        if(isSelf(ticket,peer))return null
        val c=gateway.contact(ticket,peer,false)
        if(c!=null && (c.nickname.isNotEmpty() || c.name.isNotEmpty() || c.handle.isNotEmpty()))return c
        if(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())return c
        val key=ticket+"/"+peer;val now=System.currentTimeMillis()
        if((lookedUp[key] ?: 0L)>now)return c
        lookedUp[key]=Long.MAX_VALUE
        val found=runCatching { gateway.contact(ticket,peer,true) }
        if(found.isFailure)lookedUp[key]=now+60_000L
        return found.getOrNull() ?: c
    }
    private fun contactLabel(ticket:String,peer:String)=if(isSelf(ticket,peer))activity.getString(R.string.saved_title) else knownContact(ticket,peer)?.let { c ->
        c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }.ifEmpty { null } }
    /** «typing…» from the network for one open native chat; the returned function stops hearing it. */
    private fun hearTypingOf(listener:(String,Long?,String?)->Unit):()->Unit {
        val net=runCatching { net() }.getOrNull() ?: return {}
        net.typingListener=listener
        return { if(net.typingListener===listener)net.typingListener=null }
    }
    /** Main: a profile link's code looked up in «Найти пользователя» (as a /u/# link opening the app does). */
    private fun openProfileLink(ticket:String,me:String,current:()->Boolean,code:String):Boolean {
        if(!current())return false
        linkMain.post { if(!current())return@post;showFindUser(ticket,me,current);findUser?.prefill(code) }
        return true
    }
    /** Off Main: this account's contacts as «Контакт» offers them, by name (not itself, not a deleted account). */
    private fun shareTargets(ticket:String,me:String):List<Pair<String,String>> {
        val out=ArrayList<Pair<String,String>>()
        var after:String?=null
        do {
            val page=gateway.contacts(ticket,after,100)
            // The «Контакты» tab's people (added ones), as that tab reads them.
            for(c in page.contacts) if(c.added && c.peer!=me) {
                val label=c.nickname.ifEmpty { c.name }.ifEmpty { if(c.handle.isNotEmpty())"@"+c.handle else "" }
                if(label.isNotEmpty())out.add("dm:"+c.peer to label)
            }
            after=page.nextRecordId
        } while(after!=null && out.size<2000)
        val gone=deletedNow(ticket,me,out.map { it.first.removePrefix("dm:") })
        return out.filter { it.first.removePrefix("dm:") !in gone }.sortedBy { it.second.lowercase() }
    }
    /** Off Main: [account]'s name as this account knows it and its profile link (its short SKAM ID, else its @handle, from the
     * server), or null when it has neither. */
    private fun shareLink(ticket:String,me:String,account:String):Pair<String,String>? {
        val name=contactLabel(ticket,account) ?: return null
        val user=runCatching { net().requestNative(me,JSONObject().put("t","lookup_users").put("pubkeys",org.json.JSONArray().put(account)).put("shortIds",true)) }.getOrNull()
            ?.optJSONArray("users")?.optJSONObject(0)?.takeIf { it.optString("pubkey")==account }
        val short=user?.takeIf { !it.isNull("shortId") }?.optString("shortId")
        val handle=user?.takeIf { !it.isNull("handle") }?.optString("handle") ?: knownContact(ticket,account)?.handle
        val link=com.skammessenger.chats.ProfileLink.of(short,handle) ?: return null
        return name to link
    }
    /** The chats a message can be forwarded to (the first 200 of each kind, newest first), with their titles. */
    private fun forwardTargets(ticket:String,me:String):List<Pair<String,String>> {
        val out=ArrayList<Triple<String,String,Long>>()
        val chats=gateway.chats(ticket,null,100).chats
        // A deleted account is not a place to forward to.
        val gone=deletedNow(ticket,me,chats.map { it.peer })
        for(c in chats) if(c.peer !in gone)out.add(Triple("dm:"+c.peer,contactLabel(ticket,c.peer) ?: activity.getString(R.string.chats_no_name),c.lastTimestamp))
        val (groups,views)=gateway.groupChats(ticket,null,100)
        for(g in groups.chats) {
            val v=views[g.group] ?: continue
            if(v.head.closed)continue
            val title=v.info?.name?.takeIf { it.isNotBlank() } ?: v.head.members.filter { it!=me }.take(3).joinToString(", ") { contactLabel(ticket,it) ?: "…" }
            out.add(Triple("group:"+g.group,title.ifEmpty { activity.getString(R.string.chats_group) },g.lastTimestamp))
        }
        // The groups with no texts yet too, last.
        val listed=groups.chats.map { it.group }.toSet()
        for(e in runCatching { gateway.groupList(ticket) }.getOrDefault(emptyList())) if(e.group !in listed) {
            val v=runCatching { gateway.groupView(ticket,e.group) }.getOrNull() ?: continue
            if(v.head.closed || me !in v.head.members)continue
            val title=v.info?.name?.takeIf { it.isNotBlank() } ?: v.head.members.filter { it!=me }.take(3).joinToString(", ") { contactLabel(ticket,it) ?: "…" }
            out.add(Triple("group:"+e.group,title.ifEmpty { activity.getString(R.string.chats_group) },0L))
        }
        return out.sortedByDescending { it.third }.map { it.first to it.second }
    }
    /** Read markers told so far, by ticket and peer (only forward; a failed send is tried again by the next look). */
    private val readSent=java.util.concurrent.ConcurrentHashMap<String,Long>()
    // A direct chat's person as the server
    // knows it - "deleted" (no such account: lookup_users leaves it out, privacy_check «Получатель не найден») or "blocked"
    // (SKAM's administration blocked it: privacy_check refuses with its words). "$ticket|$peer" -> state; none: active or unknown.
    private val peerStates=java.util.concurrent.ConcurrentHashMap<String,String>()
    private val peerStatesAsked=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private val peerStatesAsking=java.util.concurrent.atomic.AtomicBoolean(false)
    private fun peerState(ticket:String,peer:String):String? = peerStates["$ticket|$peer"]
    /** A direct chat's name: «Удалённый аккаунт» for a deleted account (as Telegram), otherwise the contact's. */
    private fun peerLabel(ticket:String,peer:String)=
        if(peerState(ticket,peer)=="deleted")activity.getString(R.string.peer_deleted_name) else contactLabel(ticket,peer)
    /** Any thread: those of [peers] not looked up for 5 minutes, in one lookup_users on a thread of its own (one at a time): a
     * missing one is deleted, a found one no longer. A failed look is tried again a minute later. */
    private fun askDeleted(ticket:String,me:String,peers:Collection<String>) {
        val now=System.currentTimeMillis()
        val due=peers.filter { it!=me && now-(peerStatesAsked["$ticket|$it"] ?: 0L)>300_000L }.distinct().take(500)
        if(due.isEmpty() || !peerStatesAsking.compareAndSet(false,true))return
        due.forEach { peerStatesAsked["$ticket|$it"]=now }
        Thread({ try {
            val users=net().requestNative(me,JSONObject().put("t","lookup_users").put("pubkeys",org.json.JSONArray(due))).optJSONArray("users")
                ?: throw IllegalStateException("no users")
            val found=(0 until users.length()).mapNotNull { users.optJSONObject(it)?.optString("pubkey") }.toSet()
            for(p in due) { val k="$ticket|$p";if(p !in found) { if(peerStates.put(k,"deleted")!="deleted")rememberGone(ticket,p,true) }
                else if(peerStates.remove(k,"deleted"))rememberGone(ticket,p,false) }
        } catch(_:Throwable) { due.forEach { peerStatesAsked["$ticket|$it"]=now-240_000L } }
        finally { peerStatesAsking.set(false) } },"skam-peer-states").apply { isDaemon=true }.start()
    }
    /** The deleted ones this phone found before, from the vault (ChatMark.GONE), are known at once. Off Main (the vault). */
    private fun knownGone(ticket:String,peers:Collection<String>) {
        val unknown=peers.filter { !peerStates.containsKey("$ticket|$it") && !peerStatesAsked.containsKey("$ticket|$it|gone") }.distinct()
        for(chunk in unknown.chunked(100)) {
            val gone=runCatching { gateway.chatMarks(ticket,chunk,listOf(NativeHistoryStore.ChatMark.GONE))[NativeHistoryStore.ChatMark.GONE] }.getOrNull() ?: continue
            for(p in chunk) { peerStatesAsked["$ticket|$p|gone"]=1L;if((gone[p] ?: 0L)==1L)peerStates.putIfAbsent("$ticket|$p","deleted") }
        }
    }
    /** [peer]'s deletion found ([gone]) or undone, kept in the vault for the next start (knownGone). */
    private fun rememberGone(ticket:String,peer:String,gone:Boolean) {
        submitOperation(Runnable { runCatching { gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.GONE,peer,if(gone)1L else 0L) } })
    }
    /** Off Main: which of [peers] are deleted accounts, for the lists a person is picked from.
     * Those not looked up for 5 minutes are looked up now, in one lookup_users of at most 4 s; no answer leaves them as known. */
    private fun deletedNow(ticket:String,me:String,peers:Collection<String>):Set<String> {
        knownGone(ticket,peers)
        val now=System.currentTimeMillis()
        val due=peers.filter { it!=me && now-(peerStatesAsked["$ticket|$it"] ?: 0L)>300_000L }.distinct().take(500)
        if(due.isNotEmpty()) {
            val look=java.util.concurrent.FutureTask {
                net().requestNative(me,JSONObject().put("t","lookup_users").put("pubkeys",org.json.JSONArray(due))).optJSONArray("users") }
            Thread(look,"skam-peer-states-now").apply { isDaemon=true }.start()
            runCatching { look.get(4,java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()?.let { users ->
                val found=(0 until users.length()).mapNotNull { users.optJSONObject(it)?.optString("pubkey") }.toSet()
                for(p in due) { val k="$ticket|$p";peerStatesAsked[k]=now
                    if(p !in found) { if(peerStates.put(k,"deleted")!="deleted")rememberGone(ticket,p,true) }
                    else if(peerStates.remove(k,"deleted"))rememberGone(ticket,p,false) }
            }
        }
        return peers.filterTo(HashSet()) { peerState(ticket,it)=="deleted" }
    }
    /** Off Main (it asks the server): [peer]'s state now, by privacy_check's answer - read at most every 30 s. */
    private fun checkPeer(ticket:String,me:String,peer:String):String? {
        val k="$ticket|$peer";val now=System.currentTimeMillis()
        if(now-(peerStatesAsked["$k|check"] ?: 0L)<30_000L)return peerStates[k]
        peerStatesAsked["$k|check"]=now
        try { val answer=net().requestNative(me,JSONObject().put("t","privacy_check").put("peer",peer))
            if(peerStates.remove(k)=="deleted")rememberGone(ticket,peer,false)
            // The same answer kept for the direct link (what this contact takes from this account).
            answer.optJSONObject("allowed")?.let { a -> val bits=permitBits(a);submitOperation(Runnable { runCatching { gateway.putLinkPermit(ticket,peer,bits) } }) }
            // 2026-11-19 (emulators): a person who takes no messages from this account («Никто», or mutual contacts only) - a
            // text to them waited with its clock for good and nobody said why. Said in place of the composer; the waiting ones
            // show as not delivered.
            if(answer.optJSONObject("allowed")?.optBoolean("message",true)==false)peerStates[k]="closed" }
        catch(error:com.skammessenger.ratchet.DmV2Refusal) {
            submitOperation(Runnable { runCatching { gateway.putLinkPermit(ticket,peer,0) } })
            when(error.message) { "Получатель не найден" -> { if(peerStates.put(k,"deleted")!="deleted")rememberGone(ticket,peer,true) }"Аккаунт заблокирован администрацией SKAM" /* server/moderation.js SUSPENDED */ -> peerStates[k]="blocked"
                // One of the two blocked the other (server/index.js hasBlock); not this account by its own list:
                // the person blocked it - «Заблокирован», no photo, nothing to send (the server refuses all of it anyway).
                "Interaction unavailable" -> if(blockedByMe(me,peer))peerStates.remove(k) else peerStates[k]="blockedMe" } }
        catch(_:Throwable) { peerStatesAsked.remove("$k|check") } // no line: asked again next time
        return peerStates[k]
    }
    /** Off Main: whether this account blocked [peer] - the kept list when known, else the server's (unknown: no). */
    private fun iBlocked(me:String,peer:String):Boolean = nativeBlocked?.takeIf { nativeCallsMe==me }?.let { peer in it }
        ?: runCatching { blockedOf(net().requestNative(me,JSONObject().put("t","safety_state")))?.contains(peer) }.getOrNull() ?: false
    /** Off Main: whether this account's own block list names [peer] (unknown: yes, so «blocked you» is never said wrongly). */
    private fun blockedByMe(me:String,peer:String):Boolean = runCatching {
        val a=net().requestNative(me,JSONObject().put("t","safety_state")).optJSONArray("blocked") ?: return@runCatching true
        (0 until a.length()).any { a.optString(it)==peer } }.getOrDefault(true)
    /** Why nothing can be written to [state]'s person, or null. */
    private fun peerWriteBlock(state:String?)=when(state) {
        "deleted" -> activity.getString(R.string.peer_deleted_write);"blocked" -> activity.getString(R.string.peer_blocked_write)
        "blockedMe" -> activity.getString(R.string.peer_blocked_you);"closed" -> activity.getString(R.string.peer_closed_write);else -> null }
    /** A person whose photo is not shown: deleted, or one who blocked this account. */
    /** A person's state that closes the card's ways (deleted, blocked): «closed» (takes no messages from this account now) is
     * not one - adding the contact, a call and the rest stay (with mutual contacts only, adding is the way to write). */
    private fun lasting(state:String?)=state?.takeIf { it!="closed" }
    private fun photoHidden(ticket:String,peer:String)=peerState(ticket,peer).let { it=="deleted" || it=="blockedMe" }
    /** Group photos being fetched or that failed lately (id → when): a failure waits 5 minutes before the next try. */
    private val groupPhotoTries=java.util.concurrent.ConcurrentHashMap<String,Long>()
    /** A group's photo this phone has no copy of (native-group-photos.js syncNativeGroupPhotos, natively): the one its pinned
     * document names is downloaded off the vault's lane (members only, the server checks), opened with the document's key,
     * checked - a 512 x 512 JPEG of exactly the named size - and kept in the vault; the list shows it on its next pass.
     * Operations thread (it starts the download and returns). */
    /** When each group's or person's photo was last looked into (not more than once a minute: the list asks every 2 s). */
    private val photoLooked=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private fun looked(key:String):Boolean { val now=System.currentTimeMillis();val last=photoLooked[key]
        if(last!=null && now-last<60_000L)return true;photoLooked[key]=now;return false }
    private fun fetchGroupPhoto(ticket:String,current:()->Boolean,group:Long) {
        if(looked("$ticket|g:$group"))return
        val photo=runCatching { gateway.groupView(ticket,group)?.info?.photo }.getOrNull() ?: return
        fetchSealedPhoto(ticket,current,photo) { bytes -> gateway.putGroupPhoto(ticket,group,photo.id,bytes) }
    }
    /** A person's photo this phone has no copy of (native-profile-photos.js syncNativeProfilePhotos, natively): the one their
     * newest card names, downloaded (any signed-in account may fetch the ciphertext; its key came end to end in the card),
     * opened, checked as a 512 x 512 JPEG of the named size and kept in the vault; a failure waits 5 minutes. Operations thread. */
    private fun fetchProfilePhoto(ticket:String,current:()->Boolean,peer:String) {
        if(looked("$ticket|p:$peer"))return
        val photo=runCatching { gateway.profilePhotos(ticket,listOf(peer))[peer] }.getOrNull() ?: return
        fetchSealedPhoto(ticket,current,photo) { bytes -> gateway.putProfilePhotoBytes(ticket,peer,photo.id,bytes) }
    }
    /** The WebView plan's step 3: a person's kept photo, and when there is none the one their newest card
     * names is fetched for the next read - the contacts, a contact's card and a chat's header, not only the chat list (the
     * page's syncNativeProfilePhotos did it for the rest). Callers keep hidden ones (deleted, blocked) out first. */
    private fun peerPhoto(ticket:String,current:()->Boolean,peer:String):ByteArray? {
        val kept=gateway.profilePhotoBytes(ticket,peer)
        if(kept==null) { val last=photoLooked["$ticket|p:$peer"]
            if(last==null || System.currentTimeMillis()-last>=60_000L)submitOperation(Runnable { if(current())fetchProfilePhoto(ticket,current,peer) }) }
        return kept
    }
    /** At most four photo downloads at once (a contacts list of people without a copy started a thread each). */
    private val photoGets=java.util.concurrent.ThreadPoolExecutor(4,4,30L,java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.LinkedBlockingQueue()) { r ->
        Thread(r,"skam-photo-get").apply { isDaemon=true } }.apply { allowCoreThreadTimeOut(true) }
    /** Downloads, opens and checks [photo] off the vault's lane, then [keep]s a copy on the operations thread. */
    private fun fetchSealedPhoto(ticket:String,current:()->Boolean,photo:com.skammessenger.ratchet.GroupPhoto,keep:(ByteArray)->Unit) {
        val key="$ticket|${photo.id}";val now=System.currentTimeMillis()
        val last=groupPhotoTries[key];if(last!=null && now-last<300_000L)return
        groupPhotoTries[key]=now
        val server=gateway.scope(ticket).server
        val get=Runnable {
            val ok=runCatching {
                fun token()=onOperations { demand(current(),VaultError.LOCKED);gateway.mediaToken(ticket) }.first
                // Exactly the named size, sealed (24-byte nonce, 16-byte tag): nothing larger is read (review 2026-10-21).
                val max=photo.bytes+40
                val bytes=try { try { com.skammessenger.chats.ChatMedia.bytes(server,token(),photo.id,photo.key,max) }
                    catch(_:com.skammessenger.chats.ChatMedia.Expired) { com.skammessenger.chats.ChatMedia.bytes(server,token(),photo.id,photo.key,max) } }
                    finally { com.skammessenger.chats.ChatMedia.forget() } // point 34: this account's connection goes with it
                    ?: throw IllegalStateException("photo does not open")
                try {
                    require(bytes.size.toLong()==photo.bytes && bytes.size>3 && bytes[0]==0xFF.toByte() && bytes[1]==0xD8.toByte() && bytes[2]==0xFF.toByte())
                    val bounds=android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds=true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
                    require(bounds.outWidth==512 && bounds.outHeight==512 && bounds.outMimeType=="image/jpeg")
                    // Kept on the vault's lane; the copy is wiped once that write is done (review 2026-10-21), never before.
                    val copy=bytes.copyOf()
                    if(!submitOperation(Runnable { try { if(current())keep(copy) } finally { copy.fill(0) } }))copy.fill(0)
                } finally { bytes.fill(0) }
            }.isSuccess
            if(ok)groupPhotoTries.remove(key)
        }
        try { photoGets.execute(get) } catch(_:java.util.concurrent.RejectedExecutionException) { groupPhotoTries.remove(key) }
    }
    /** This account's incoming choice (IncomingPolicy), by ticket: the server's privacy_state, kept in the vault settings
     * under "nk_privacy" so it holds offline too. */
    @Volatile private var incoming:Pair<String,com.skammessenger.chats.IncomingPolicy>?=null
    /** Operations thread: the choice for [ticket] - the one read, else the kept one, else none (nothing but text is taken then,
     * as the page before its policy came). */
    /** None kept either, recently (ticket → when): not looked for in the vault again for 5 s (review 2026-10-21). */
    @Volatile private var incomingMiss:Pair<String,Long>?=null
    private fun incomingFor(ticket:String):com.skammessenger.chats.IncomingPolicy? {
        incoming?.takeIf { it.first==ticket }?.let { return it.second }
        val now=android.os.SystemClock.elapsedRealtime()
        incomingMiss?.let { (t,at) -> if(t==ticket && now-at<5_000L)return null }
        val kept=runCatching { gateway.uiSettingsText(ticket)?.let { JSONObject(it).optJSONObject("nk_privacy") } }.getOrNull()
        return com.skammessenger.chats.IncomingPolicy.parse(kept)?.also { incoming=ticket to it } ?: run { incomingMiss=ticket to now;null }
    }
    /** What the list folds its direct lines under: the choice itself (none known: "-"). */
    private fun incomingVersion(ticket:String)=incomingFor(ticket)?.toJson()?.toString()?.hashCode()?.toString() ?: "-"
    /** The server told the new choice (privacy_changed: this account's change, or a mutual contact gained or lost). */
    private fun applyIncoming(ticket:String,current:()->Boolean,p:com.skammessenger.chats.IncomingPolicy) {
        if(!current())return
        incoming=ticket to p;incomingMiss=null
        com.skammessenger.link.LinkSession.republishPermits()
        submitOperation(Runnable { if(current())runCatching {
            val all=gateway.uiSettingsText(ticket)?.let { JSONObject(it) } ?: JSONObject()
            val text=p.toJson()
            if(all.optJSONObject("nk_privacy")?.toString()!=text.toString()) { all.put("nk_privacy",text);gateway.putUiSettings(ticket,all.toString());settingsCache=null }
        } })
    }
    private fun acceptsIncoming(ticket:String,me:String,peer:String,kind:String)=peer==me || incomingFor(ticket)?.accepts(peer,kind)==true
    /** The server's privacy_state read again (the list's mount, every 4 minutes) and kept. Off Main. */
    /** The last read of each account's choice (ticket → when): 10 s apart at most; a failed read takes no turn. */
    private val incomingReadAt=java.util.concurrent.ConcurrentHashMap<String,Long>()
    private fun readIncoming(ticket:String,me:String,current:()->Boolean) {
        val now=android.os.SystemClock.elapsedRealtime();val last=incomingReadAt[ticket]
        if(last!=null && now-last<10_000L)return
        incomingReadAt[ticket]=now
        Thread({
            val p=runCatching { com.skammessenger.chats.IncomingPolicy.parse(net().requestNative(me,JSONObject().put("t","privacy_state"))) }.getOrNull()
            if(p==null) { incomingReadAt.remove(ticket);return@Thread }
            applyIncoming(ticket,current,p)
        },"skam-privacy").apply { isDaemon=true }.start()
    }
    /** Names asked of the server lately (account|peer → when). */
    private val namesAsked=java.util.concurrent.ConcurrentHashMap<String,Long>()
    /** People whose card waits for the next ask, by ticket, with that opening's check; one drain runs at a time. */
    private val namesWanted=LinkedHashMap<String,Pair<()->Boolean,LinkedHashSet<String>>>()
    @Volatile private var namesDraining=false
    /** A person this account has no name for (contacts.js loadContactName / waitNativeNames, natively): their card is asked
     * of the server once in 5 minutes; the list shows the name on a later pass. Every one wanted
     * waits in a queue and up to 100 go in one lookup_users. Operations thread. */
    private fun askName(ticket:String,current:()->Boolean,peer:String) {
        val key="$ticket|$peer";val now=System.currentTimeMillis()
        val last=namesAsked[key];if(last!=null && now-last<300_000L)return
        namesAsked[key]=now
        val start=synchronized(namesWanted) {
            namesWanted.getOrPut(ticket) { current to LinkedHashSet() }.second.add(peer)
            (!namesDraining).also { if(it)namesDraining=true }
        }
        // The card is the server's - its round trip waits on its own
        // thread, never on the text lane the taps' reads go through.
        if(start && !submitServerAsk(Runnable { drainNames() }))synchronized(namesWanted) { namesDraining=false }
    }
    private fun drainNames() {
        while(true) {
            val (ticket,current,batch)=synchronized(namesWanted) {
                val first=namesWanted.entries.firstOrNull() ?: run { namesDraining=false;return }
                val (check,wanted)=first.value
                val taken=wanted.take(com.skammessenger.ratchet.NetDmV2Transport.LOOKUP_BATCH)
                wanted.removeAll(taken.toSet());if(wanted.isEmpty())namesWanted.remove(first.key)
                Triple(first.key,check,taken)
            }
            if(batch.isEmpty() || !runCatching { current() }.getOrDefault(false))continue
            val asked=System.nanoTime()
            // What the list shows now: only a chat whose name or handle the answer changes is named to it again (2026-11-27,
            // emulator: 384 names in one go made the list fold all 390 lines again).
            val before=runCatching { gateway.contactsOf(ticket,batch) }.getOrNull()
            val cards=runCatching { gateway.refreshContacts(ticket,batch) }
            if(BuildConfig.QA_BUILD)android.util.Log.w("SKAM","names: ${batch.size} asked, ${cards.getOrNull()?.count { it.value!=null } ?: -1} known, ${(System.nanoTime()-asked)/1_000_000} ms")
            for(peer in batch) {
                val key="$ticket|$peer"
                // 2026-11-24 (emulator: a restart in the middle of a flood left four senders «Имя загружается…» for five minutes):
                // an ask that failed - the line not up yet at a start - comes again in 30 s, not after the 5 minutes of an answer.
                if(cards.isFailure) { namesAsked[key]=System.currentTimeMillis()-270_000L;continue }
                val c=cards.getOrNull()?.get(peer)
                // Answered without a name: the server has no such account any more - not asked again this opening (the page's absent).
                if(c?.let { it.nickname.isNotEmpty() || it.name.isNotEmpty() || it.handle.isNotEmpty() }!=true)namesAsked[key]=Long.MAX_VALUE/4
                // QA 2026-11-26 (emulator: a pinned chat and the archive said «Имя загружается…» for minutes after a start): the name
                // came - its chat is named to the list, which reads that row again instead of waiting for a message in it.
                else if(before==null || before[peer]?.let { it.name==c.name && it.handle==c.handle && it.nickname==c.nickname }!=true) {
                    com.skammessenger.history.ChatTouches.touch("dm:$peer");com.skammessenger.history.NativeChange.bump("dm:$peer") }
            }
        }
    }
    /** Invitations tried once per account opening (a refusal leaves the card to accept by hand, as the page did). */
    private val invitesTried=java.util.Collections.synchronizedSet(HashSet<String>())
    /** Group invitations natively (native-group-invite.js autoAcceptNativeInvites): in the stored rows of the direct chat
     * with [peer], an invitation from the peer that is not deleted and adds this account by itself (GroupJoin: the join mode,
     * a group asked for by a link, contacts, never dated ahead) is accepted once, unless this account is in the group already
     * or accepted it before; the page learns who added the account (its chat says so) and that the request is answered.
     * The server refuses one between accounts where either blocked the other. Operations thread. */
    private fun acceptInvites(ticket:String,me:String,current:()->Boolean,peer:String,rows:org.json.JSONArray) {
        if(peer==me || !current())return
        // The first row of each message only (the page's fold; review 2026-10-21): a second stored copy under the same id is
        // never what is decided on.
        val seenIds=HashSet<String>()
        val list=(0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { it.optString("kind")=="deleted" || seenIds.add(it.optString("id")) }
        val deleted=list.filter { it.optString("kind")=="deleted" }.map { it.optString("id") }.toSet()
        val invites=list.filter { it.optString("kind")=="group-invite" && it.optString("sender")==peer && it.optString("id") !in deleted && it.optLong("group")>0 &&
            Regex("^[A-Za-z0-9_-]{22}$").matches(it.optString("invitationId")) }
        if(invites.isEmpty())return
        val raw=runCatching { gateway.uiSettingsText(ticket) }.getOrElse { return }
        val settings=raw?.let { runCatching { JSONObject(it) }.getOrElse { return } }
        // The account's own choice comes from its vault: unreadable, nothing joins by itself; none saved yet (an older account
        // whose page has not copied its choice in), only a group asked for by a link (review 2026-10-21).
        val mode=if(settings==null)com.skammessenger.chats.GroupJoin.Mode("invite",0) else com.skammessenger.chats.GroupJoin.mode(settings)
        val now=System.currentTimeMillis()
        val contact=runCatching { gateway.contact(ticket,peer,false)?.added==true }.getOrDefault(false)
        for(r in invites) {
            if(!current())return
            val group=r.optLong("group");val inv=r.optString("invitationId");val ts=r.optLong("ts")
            val asked=com.skammessenger.chats.GroupJoin.requestedAt(settings,group,now)
            if(!com.skammessenger.chats.GroupJoin.acceptsAutomatically(mode,asked,ts,now,contact))continue
            if(!invitesTried.add("$ticket|$inv"))continue
            if(runCatching { gateway.groupView(ticket,group)?.head?.members?.contains(me)==true }.getOrDefault(false))continue
            if(runCatching { gateway.groupInvitation(ticket,group,inv) }.getOrNull()!=null)continue
            if(runCatching { gateway.acceptGroupInvitation(ticket,peer,r.optString("id"),group to inv) }.isSuccess.also { ok ->
                    if(BuildConfig.QA_BUILD)runCatching { android.util.Log.w("SKAM","invites: accepted "+ok) } })
                linkMain.post { if(!current())return@post
                    if(session!=null)keepAddedBy(ticket,current,group,peer,ts) }
        }
    }
    /** The names handed to the phone's notifications last, by ticket (sent again only when they change). */
    @Volatile private var pushNamesSent:Pair<String,String>?=null
    /** The phone's notification names natively (native-push-names.js syncNativePushNames did it from the page): the display
     * names of this account's contacts and of the people it has a chat with, and of its V2 groups with a name, at most 2000,
     * control characters taken out and 64 characters at most; kept by native only for the phone's notification account.
     * Operations thread. */
    private fun pushNamesPass(ticket:String,current:()->Boolean) {
        if(pushNamesBusy)return
        pushNamesBusy=true
        try { pushNamesPeople(ticket,current) } catch(error:Throwable) { pushNamesBusy=false;throw error }
    }
    /** A pass of [pushNamesPass] under way: its slices are queued on the lane (a later timer tick waits for it to end). */
    @Volatile private var pushNamesBusy=false
    private fun pushNamesPeople(ticket:String,current:()->Boolean) {
        val people=LinkedHashSet<String>()
        var after:String?=null;var pages=0
        do { val page=gateway.contacts(ticket,after,100);page.contacts.filter { it.added }.forEach { people.add(it.peer) };after=page.nextRecordId } while(after!=null && ++pages<64)
        after=null;pages=0
        do { val page=gateway.chats(ticket,after,100);page.chats.forEach { people.add(it.peer) };after=page.nextRecordId } while(after!=null && ++pages<64)
        // The members of this account's groups too.
        val groups=runCatching { gateway.groupList(ticket) }.getOrDefault(emptyList())
        for(e in groups) runCatching { gateway.groupView(ticket,e.group)?.head?.members }.getOrNull()?.forEach { people.add(it) }
        pushNamesSlice(ticket,current,people.toList(),0,LinkedHashMap())
    }
    private fun pushNamesClean(s:String?)=s.orEmpty().replace(Regex("[\u0000-\u001f\u007f-\u009f]"),"").trim().take(64).trim()
    /** [PUSH_NAMES_SLICE] people a task (each a vault read, a stranger also a server lookup): the next slice goes to the back
     * of the lane, so a chat opening or the list's pass meanwhile runs between them. */
    private fun pushNamesSlice(ticket:String,current:()->Boolean,people:List<String>,from:Int,names:LinkedHashMap<String,String>) {
        try {
            if(!current()) { pushNamesBusy=false;return }
            val end=minOf(people.size,from+PUSH_NAMES_SLICE)
            for(i in from until end) { if(names.size>=com.skammessenger.NativePushNames.MAX_NAMES)break
                val p=people[i];val name=pushNamesClean(runCatching { contactLabel(ticket,p) }.getOrNull())
                if(name.isNotEmpty() && com.skammessenger.NativePushNames.validName(p,name))names[p]=name }
            if(end<people.size && names.size<com.skammessenger.NativePushNames.MAX_NAMES) {
                if(!submitOperation(Runnable { runCatching { pushNamesSlice(ticket,current,people,end,names) } }))pushNamesBusy=false
                return
            }
            pushNamesSend(ticket,names)
        } catch(error:Throwable) { pushNamesBusy=false;throw error }
        pushNamesBusy=false
    }
    private fun pushNamesSend(ticket:String,names:LinkedHashMap<String,String>) {
        val clean={ s:String? -> pushNamesClean(s) }
        for(e in gateway.groupList(ticket)) { if(names.size>=com.skammessenger.NativePushNames.MAX_NAMES)break
            val name=clean(runCatching { gateway.groupView(ticket,e.group)?.info?.name }.getOrNull())
            if(name.isNotEmpty() && com.skammessenger.NativePushNames.validName("g:${e.group}",name))names["g:${e.group}"]=name }
        val text=JSONObject(names as Map<*,*>).toString()
        if(pushNamesSent?.let { it.first==ticket && it.second==text }==true)return
        if(gateway.setPushNames(ticket,names))pushNamesSent=ticket to text
    }
    /** The read marker of a direct chat open natively (messages.js markNativeRead did it for the page's chat): the peer's
     * messages up to [at] are read - only when this account's «Отметки о прочтении» are on (sm_send_receipts, on by
     * default), only forward, and never more than 5 minutes ahead of this phone (the peer chooses its message times).
     * Sent as an ordinary content message of type "read" through the outbox. Operations thread. */
    private fun sendRead(ticket:String,peer:String,at:Long) { runCatching { sendReadOrFail(ticket,peer,at) } }
    /** [sendRead] that throws what stopped it (a notice's «Прочитано» brings the line up and tries again on a transport failure,
     * as its «Ответить» does: S23 + Fold5 2026-11-19, in the background the marker was lost and the sender never saw it read). */
    private fun sendReadOrFail(ticket:String,peer:String,at:Long) {
        if(at<=0)return
        val key="$ticket|$peer"
        // Once per newest peer message (review 2026-10-21): a message dated ahead must not send a growing marker every second.
        if(at<=(readSent[key] ?: 0L))return
        // Always sent.
        val upTo=minOf(at,System.currentTimeMillis()+300_000L)
        readSent[key]=at
        try {
            gateway.prepareMessage(ticket,NativeDmBridgeWire.messageDraft(JSONObject().put("ticket",ticket).put("peer",peer)
                .put("logicalId",com.skammessenger.chats.NativeChatScreen.logicalId()).put("revision",0).put("createdAt",System.currentTimeMillis())
                .put("content",JSONObject().put("type","read").put("upTo",upTo))))
        } catch(error:Exception) { if(readSent[key]==at)readSent.remove(key);throw error }
    }
    /** A message notice's photo, «Ответить» and «Прочитано» for [me] while its chats
     * are shown here, i.e. open and unlocked; the list closing or a lock ends it (UnlockedNotices, NoticeActionReceiver). */
    private var noticeAccount:UnlockedNotices.Account?=null
    private fun closeNotices() { noticeAccount?.let { UnlockedNotices.close(it) };noticeAccount=null }
    /** Until when a notice's reply lets the line come up in the background (attemptReconnect). */
    @Volatile private var noticeWakeUntil=0L
    /** Off Main and off the operations thread: the line up for a notice's reply - one attempt allowed in the background, waited
     * for up to [waitMs]; true when it is up. */
    private fun lineForNotice(waitMs:Long):Boolean {
        noticeWakeUntil=System.currentTimeMillis()+45_000L
        linkMain.post { if(reconnect?.lost==true)scheduleReconnect(true) }
        val until=System.currentTimeMillis()+waitMs
        while(System.currentTimeMillis()<until) {
            val p=reconnect
            if(p==null || (!p.lost && !p.busy))return p!=null
            Thread.sleep(500)
        }
        return false
    }
    /** [body] on the operations thread within [ms]; on time out it never runs late (review 2026-11-03: a send given up on
     * must not go after the person was told it failed). Off the operations thread. */
    private fun <T> onOperationsWithin(ms:Long,body:()->T):T {
        val task=java.util.concurrent.FutureTask(body);demand(submitOperation(task),VaultError.UNAVAILABLE)
        return try { task.get(maxOf(1L,ms),java.util.concurrent.TimeUnit.MILLISECONDS) }
            catch(e:java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            catch(e:java.util.concurrent.TimeoutException) { task.cancel(false);throw e }
    }
    private fun openNotices(ticket:String,me:String,current:()->Boolean) {
        closeNotices()
        val made=object:UnlockedNotices.Account {
            override val account=me
            override fun alive()=current() && chatListTicket==ticket
            override fun avatar(peer:String)=chatList?.avatarFor(peer)
            // As the chat's own composer: a text into the direct chat's queue, or into the group (a group may refuse it). In the
            // background the line is often down (the reconnect waits for the app): it comes up for the reply, then it is tried
            // once more (emulator 2026-11-03: DmV2TransportFailure). All of it within 8 s: a notice's receiver has about 10.
            override fun reply(chat:String,text:String):Boolean {
                val deadline=System.currentTimeMillis()+8_000L
                fun left()=deadline-System.currentTimeMillis()
                val id=com.skammessenger.chats.NativeChatScreen.logicalId();val at=System.currentTimeMillis()
                val first=runCatching { send(chat,text,id,at,left()) }
                if(first.isSuccess)return first.getOrThrow()
                if(first.exceptionOrNull() !is com.skammessenger.ratchet.DmV2TransportFailure || left()<3_000L || !lineForNotice(left()-2_500L))
                    throw first.exceptionOrNull()!!
                return send(chat,text,id,at,left())
            }
            private fun send(chat:String,text:String,id:String,at:Long,within:Long):Boolean = onOperationsWithin(within) {
                demand(current(),VaultError.LOCKED)
                val content=JSONObject().put("type","text").put("text",text)
                if(chat.startsWith("d:")) {
                    gateway.prepareMessage(ticket,NativeDmBridgeWire.messageDraft(JSONObject().put("ticket",ticket).put("peer",chat.removePrefix("d:"))
                        .put("logicalId",id).put("revision",0).put("createdAt",at).put("content",content)));true
                } else {
                    val sent=NativeDmBridgeWire.groupSent(ticket,id,gateway.sendGroup(ticket,NativeDmBridgeWire.groupMessageDraft(JSONObject()
                        .put("ticket",ticket).put("group",chat.removePrefix("g:").toLong()).put("logicalId",id).put("revision",0).put("createdAt",at).put("content",content))))
                    sent.optString("status")!="refused"
                }
            }.also { if(it)NativeChange.bump() }
            // As the open chat does when it is seen: the mark here, and a direct chat's peer told (sendRead). In the background the
            // line is often down: as «Ответить», it comes up and the marker is tried once more, all within 8 s.
            override fun read(chat:String):Boolean {
                val deadline=System.currentTimeMillis()+8_000L
                fun left()=deadline-System.currentTimeMillis()
                val at=System.currentTimeMillis()
                val peer=chat.takeIf { it.startsWith("d:") }?.removePrefix("d:")
                val marked=onOperationsWithin(left()) {
                    demand(current(),VaultError.LOCKED)
                    if(peer!=null)gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.SEEN,peer,at)
                    else gateway.setGroupChatMark(ticket,chat.removePrefix("g:").toLong(),NativeHistoryStore.ChatMark.SEEN,at)
                    true
                }
                NativeChange.bump()
                if(peer!=null) {
                    val first=runCatching { onOperationsWithin(left()) { demand(current(),VaultError.LOCKED);sendReadOrFail(ticket,peer,at) } }
                    if(first.exceptionOrNull() is com.skammessenger.ratchet.DmV2TransportFailure && left()>=3_000L && lineForNotice(left()-2_500L))
                        runCatching { onOperationsWithin(left()) { demand(current(),VaultError.LOCKED);sendReadOrFail(ticket,peer,at) } }
                            .onFailure { android.util.Log.w("SKAM","notice action read: marker not sent: "+it.javaClass.simpleName) }
                    else first.onFailure { android.util.Log.w("SKAM","notice action read: marker not sent: "+it.javaClass.simpleName) }
                }
                return marked
            }
        }
        noticeAccount=made;UnlockedNotices.open=made
    }
    /** Off Main (it asks the server): a new photo, file or voice message to [peer] - the refusal when [peer] does not take
     * that kind from [me] now, or null (messages.js requireIncomingPermission: the server cannot see the kind inside an
     * end-to-end message, so it is asked first). The chat says why (privacy_media / privacy_voice / privacy_offline / privacy_gone). */
    private fun mediaRefusal(me:String,peer:String,media:JSONObject?,ticket:String?=null):String? {
        if(peer==me)return null // «Избранное»: one's own photos and voice notes need no one's leave
        val kind=if(media?.optString("kind")=="voice")"voice" else "media"
        val allowed=runCatching { net().requestNative(me,JSONObject().put("t","privacy_check").put("peer",peer)).optJSONObject("allowed") }
        if(allowed.isFailure) {
            val failure=allowed.exceptionOrNull()
            if((failure?.message ?: "")=="Получатель не найден") { if(ticket!=null)runCatching { gateway.putLinkPermit(ticket,peer,0) };return "privacy_gone" }
            // The server answered with a refusal - a block either
            // way, the administration's ban - so nothing goes, and the kept answer becomes «nothing». Only an unknown outcome (no
            // server, no answer in time) lets the last kept answer decide, with the contact nearby.
            if(failure is com.skammessenger.ratchet.DmV2Refusal) {
                if(ticket!=null)runCatching { gateway.putLinkPermit(ticket,peer,0) }
                return "privacy_$kind"
            }
            // Links without the internet: no server, the contact nearby - the server's last answer about it decides; none known,
            // nothing goes (its choice is never guessed).
            if(ticket!=null && com.skammessenger.link.LinkCourier.reachable(peer)) {
                val bits=runCatching { gateway.linkPermit(ticket,peer) }.getOrNull()
                if(bits!=null)return if(bits and (if(kind=="voice")4 else 2)!=0)null else "privacy_$kind"
            }
            return "privacy_offline"
        }
        val answer=allowed.getOrNull()
        if(ticket!=null && answer!=null)runCatching { gateway.putLinkPermit(ticket,peer,permitBits(answer)) }
        return if(answer?.optBoolean(kind)!=true)"privacy_$kind" else null
    }
    private fun permitBits(allowed:JSONObject)=(if(allowed.optBoolean("message"))1 else 0) or (if(allowed.optBoolean("media"))2 else 0) or
        (if(allowed.optBoolean("voice"))4 else 0)
    /** The server's last answers about a person's photos and voice messages while forwarding ([forwardText]), 15 s each. */
    private val forwardChecks=HashMap<String,Pair<Long,String?>>()
    /** A forward target's photo ("dm:<peer>" or "group:<id>"), as this phone keeps it. */
    private fun forwardPhoto(ticket:String,key:String):ByteArray? = runCatching {
        if(key.startsWith("group:"))gateway.groupPhoto(ticket,key.substringAfter(':').toLong()) else gateway.profilePhotoBytes(ticket,key.substringAfter(':')) }.getOrNull()
    /** The chat picked on the forward page opens in place of the one the messages came from, with them waiting
     * over its field. Main. */
    private fun openForwardChat(ticket:String,me:String,current:()->Boolean,key:String,items:List<com.skammessenger.chats.ForwardItem>) {
        if(!current())return
        if(key.startsWith("dm:"))mountNativeChat(ticket,me,current,peer=key.removePrefix("dm:"))
        else key.removePrefix("group:").toLongOrNull()?.let { mountNativeChat(ticket,me,current,group=it) } ?: return
        chatScreen?.offerForward(items)
    }
    /** One forwarded text: the original author named (inner format 2 forward); a group may refuse it. */
    private fun forwardText(ticket:String,me:String,target:String,text:String,author:String,logicalId:String,createdAt:Long,media:String?=null):String? {
        // A media message goes as its stored descriptor (checked again by the draft's own validation), its caption kept.
        val content=if(media!=null) JSONObject().put("type","media").put("media",JSONObject(media)).put("forward",JSONObject().put("author",author))
            .also { if(text.isNotBlank())it.put("caption",text) }
            else JSONObject().put("type","text").put("text",text).put("forward",JSONObject().put("author",author))
        if(target.startsWith("dm:")) {
            // A forwarded photo, file or voice message asks the recipient's choice as a new one does (review 2026-11-03: the
            // forward went without it, and the recipient's chat only hid it).
            // With its ticket: without the server the kept answer decides as for a new one (it always said «no connection»).
            // One answer of the server per person and kind for a few seconds, not
            // one a message.
            if(media!=null) { val peer=target.removePrefix("dm:");val kind=if(content.optJSONObject("media")?.optString("kind")=="voice")"voice" else "media"
                val key="$me|$peer|$kind";val now=android.os.SystemClock.elapsedRealtime()
                val kept=synchronized(forwardChecks) { forwardChecks[key]?.takeIf { now-it.first<15_000L } }
                val refusal=if(kept!=null)kept.second else mediaRefusal(me,peer,content.optJSONObject("media"),ticket).also { r ->
                    if(r==null || r=="privacy_$kind")synchronized(forwardChecks) { forwardChecks[key]=now to r } }
                refusal?.let { return it } }
            gateway.prepareMessage(ticket,NativeDmBridgeWire.messageDraft(JSONObject().put("ticket",ticket).put("peer",target.removePrefix("dm:"))
                .put("logicalId",logicalId).put("revision",0).put("createdAt",createdAt).put("content",content)));return null
        }
        val g=target.removePrefix("group:").toLong()
        val sent=NativeDmBridgeWire.groupSent(ticket,logicalId,gateway.sendGroup(ticket,NativeDmBridgeWire.groupMessageDraft(JSONObject()
            .put("ticket",ticket).put("group",g).put("logicalId",logicalId).put("revision",0).put("createdAt",createdAt).put("content",content))))
        return if(sent.optString("status")=="refused")sent.optString("refusal").ifEmpty { "refused" } else null
    }
    /** The native chat over the page (Main): the ticket's gateway on the one text thread; [current] is its liveness. A direct
     * chat ([peer]) or a V2 group ([group]). */
    /** The open account's own @handle as the page last told it (ticket, handle). */
    @Volatile private var ownHandle:Pair<String,String>?=null
    /** [prewarm]: the chat's source only, for its first look in the background (NativeChatScreen.prewarm): nothing opened or closed. */
    private fun mountNativeChat(ticket:String,me:String,current:()->Boolean,peer:String?=null,group:Long?=null,prewarm:Boolean=false,again:Boolean=false) {
        if(!prewarm)armInviteRule(ticket,me)
        // A tap on the voice bar opens the chat its voice message is in (as the banner's tap does).
        if(!prewarm)com.skammessenger.chats.VoicePlayback.onOpen={ key -> if(current()) {
            groupPanel?.let { p -> groupPanel=null;p.close() };contactCard?.close();contactCard=null
            if(key.startsWith("dm:"))mountNativeChat(ticket,me,current,peer=key.removePrefix("dm:"))
            else key.removePrefix("group:").toLongOrNull()?.let { mountNativeChat(ticket,me,current,group=it) } } }
        // This account's own @handle (the directory's, known to the page): a group's «@мой_ник» names this account too.
        if(!prewarm && group!=null && ownHandle?.first!=ticket) {
            val own=ownFacts(me)?.second
            if(own!=null) { if(Regex("[A-Za-z0-9_]{5,32}").matches(own))ownHandle=ticket to own }
        }
        if(!prewarm) { com.skammessenger.chats.Motion.instantly { chatScreen?.close() };chatScreen=null;closeRightPane(keepChat=true) } // No gap between the two (review 2026-10-21).
        val res=activity.resources
        val source=if(peer!=null) object:com.skammessenger.chats.ChatSource {
            override fun groupLink(text:String)=openGroupLink(ticket,me,current,text)
            override fun profileLink(code:String)=openProfileLink(ticket,me,current,code)
            override fun contactTargets()=shareTargets(ticket,me)
            override fun contactLink(account:String)=shareLink(ticket,me,account)
            override fun accepts(peer:String,kind:String)=acceptsIncoming(ticket,me,peer,kind)
            override val me=me
            override val peer:String?=peer
            override val menu:((android.view.View)->Unit)? get()={ anchor -> val p=this.peer;if(current() && p!=null)showDmChatMenu(ticket,current,p,anchor,self=p==me) }
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            override fun runFirst(task:Runnable)=submitFirst(task)
            override fun yieldToTaps()=com.skammessenger.history.NativeStallWatch.yieldFirst(operations)
            override fun title()=if(peer==me)activity.getString(R.string.saved_title) else peerLabel(ticket,peer)
            override fun photo()=if(peer==me)savedPhoto() else if(photoHidden(ticket,peer))null else peerPhoto(ticket,current,peer)
            // A deleted account or one SKAM's administration blocked says so in place of the composer.
            override fun writeBlock():String? { youBlocked=false;if(!current() || peer==me)return null // «Избранное»: nothing to ask
                peerWriteBlock(checkPeer(ticket,me,peer))?.let { return it }
                // 2026-11-19: a person this account blocked - said in place of the composer, with «Разблокировать» under it.
                youBlocked=iBlocked(me,peer);return if(youBlocked)activity.getString(R.string.chat_you_blocked) else null }
            @Volatile private var youBlocked=false
            override fun writeAction():Pair<String,()->Unit>? = if(!youBlocked)null else
                activity.getString(R.string.contact_unblock) to { if(current())nativeBlock(ticket,current,peer) }
            override fun pickPhoto(picked:(android.net.Uri?)->Unit)=pickChatPhoto(picked)
            override fun pickPhotos(max:Int,picked:(List<android.net.Uri>)->Unit)=pickChatPhotos(max,picked)
            override fun pickFile(picked:(android.net.Uri?)->Unit)=pickChatFile(picked)
            override fun takePhoto(picked:(android.net.Uri?)->Unit)=takeChatPhoto(picked)
            override fun requestMic(done:(Boolean)->Unit)=requestChatMic(done)
            override fun look(done:(JSONObject?)->Unit)=chatLookNow(done)
            override fun frames(keys:List<String>,done:(JSONObject?)->Unit)=pageFrames(ticket,current,keys,done)
            override fun inviteState(group:Long,invitationId:String):String? {
                if(gateway.groupView(ticket,group)?.head?.members?.contains(me)==true)return "joined"
                val accepted=gateway.groupInvitation(ticket,group,invitationId) ?: return "open"
                return if(accepted.expiresAt>System.currentTimeMillis())"accepted" else "expired"
            }
            override fun acceptInvite(peer:String,id:String) { gateway.acceptGroupInvitation(ticket,peer,id) }
            override fun openGroup(group:Long) { if(current())mountNativeChat(ticket,me,current,group=group) }
            override fun backgroundPhoto():ByteArray? = gateway.uiSettings(ticket).second
            override val call:(()->Unit)? get()=if(peer==me)null else ({ val why=peerWriteBlock(peerState(ticket,peer))
                if(why!=null)com.skammessenger.chats.AppNotice.show(activity,why) else callPeer(ticket,me,peer) })
            // No «Подарок» in the attach sheet of the Google Play build: it has no wallet.
            override val gift:(()->Unit)? get()=if(peer==me || !Store.wallet(activity) || peerState(ticket,peer)=="blockedMe")null else ({ if(current())sendGiftNatively(ticket,me,current,peer) })
            override val profile:(()->Unit)? get()=if(peer==me)null else ({ showContactCard(ticket,current,peer) })
            override fun keptBox(id:String):ByteArray? = keptMediaBox(ticket,id)
            override fun hasKept(id:String)=gateway.hasKeptMedia(ticket,id)
            override val autoMedia:Boolean get()=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).autoMedia()
            override val chatSounds:Boolean get()=chatSoundsOn(ticket,"dm:"+this.peer)
            override fun keepBox(id:String,kind:String,box:ByteArray)=keepMediaBox(ticket,id,kind,box)
            override val keepMedia:Boolean get()=chatKeepMedia
            override fun saveDocument(name:String,mime:String,picked:(android.net.Uri?)->Unit)=saveChatFile(name,mime,picked)
            // chatlist.js renderHeader (tone): «Ожидание сети…» without the line, the verified code, otherwise the encryption.
            override fun subtitle()=if(peer==me)res.getString(R.string.saved_sub)
                else if(peerState(ticket,peer)=="deleted")res.getString(R.string.peer_deleted_sub)
                else if(peerState(ticket,peer)=="blocked")res.getString(R.string.peer_blocked_sub)
                else if(!runCatching { net().online() }.getOrDefault(true))res.getString(R.string.chats_waiting_network)
                else if(runCatching { peer in gateway.verifiedPeers(ticket) }.getOrDefault(false))res.getString(R.string.chats_verified_sub)
                else res.getString(R.string.chats_encrypted)
            override fun otherUnread()=unreadFor(ticket).filterKeys { it!="dm:$peer" }.values.sum()
            // As the page (chatlist.js): shown until the person is a contact; only an exchange under way hides it (review 2026-10-21:
            // a conflict hid it for good, and a person without a row here never had it).
            override fun canAddContact():Boolean {
                if(peer==me || lasting(peerState(ticket,peer))!=null)return false
                val p=gateway.contactPermission(ticket,peer)
                return p.contact?.added!=true && p.work?.stage!="PENDING"
            }
            // As find-user's add and contacts.js chooseNativeContact: the permission first, its own revision (0 without a row), and a
            // failure after the exchange was staged is the pending exchange it is.
            override fun addContact():String {
                val before=gateway.contactPermission(ticket,peer)
                if(before.work?.stage=="PENDING")return "pending"
                if(before.contact?.added==true)return "applied"
                return try {
                    val view=gateway.chooseContact(ticket,peer,before.contact?.revision ?: 0L,true)
                    view.work?.stage?.lowercase(java.util.Locale.ROOT) ?: if(view.contact?.added==true)"applied" else "conflict"
                } catch(error:Throwable) {
                    if(runCatching { gateway.contactPermission(ticket,peer).work?.stage }.getOrNull()=="PENDING")"pending"
                    // A deleted or blocked account says so.
                    else lasting(checkPeer(ticket,me,peer)) ?: throw error
                }
            }
            override fun contactChanged() {}
            override fun isContact(account:String)=fraudContact(ticket,account)
            override fun fraudTrusted()=fraudTrustedOf(ticket)
            override fun trustFraud(account:String)=keepFraudTrusted(ticket,account)
            override val reportFraud:((String)->Unit)? get()={ who -> nativeReport(ticket,current,who,"fraud") }
            override fun page(after:Long,limit:Int)=NativeDmBridgeWire.page(ticket,gateway.scope(ticket),peer,gateway.page(ticket,peer,after,limit))
            override fun tail(limit:Int)=NativeDmBridgeWire.page(ticket,gateway.scope(ticket),peer,gateway.tail(ticket,peer,limit))
            override fun hidden()=gateway.hiddenMessages(ticket,"dm:$peer")
            override fun hide(ids:List<String>)=gateway.hideMessages(ticket,"dm:$peer",ids)
            override fun hiddenChanged() { chatList?.forget("dm:$peer") }
            override fun sendContent(logicalId:String,revision:Long,createdAt:Long,content:JSONObject):String? {
                // A new photo, file or voice message goes only if the peer takes it from this account (messages.js
                // requireIncomingPermission): the server sees no kind inside an end-to-end message, so it is asked first.
                if(revision==0L && content.optString("type")=="media") {
                    // A box the direct link refused (linkBox) is refused here as well, whatever a second check would say now (the
                    // server back meanwhile): it was neither uploaded, kept nor handed over, so the message would point at nothing.
                    val m=content.optJSONObject("media")
                    val ids=if(m?.optString("kind")=="album")m.optJSONArray("items")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("id")?.takeIf { s -> s.isNotEmpty() } } }.orEmpty()
                        else listOfNotNull(m?.optString("id")?.takeIf { it.isNotEmpty() })
                    ids.firstNotNullOfOrNull { linkRefusals[it] }?.let { refusal -> ids.forEach { linkRefusals.remove(it) };return refusal }
                    mediaRefusal(me,peer,m,ticket)?.let { return it }
                }
                // The same validation as a page draft (NativeDmBridgeWire.messageDraft), then the durable queue.
                val draft=NativeDmBridgeWire.messageDraft(JSONObject().put("ticket",ticket).put("peer",peer).put("logicalId",logicalId)
                    .put("revision",revision).put("createdAt",createdAt).put("content",content))
                gateway.prepareMessage(ticket,draft);return null
            }
            // «Избранное»: a message to oneself is kept in this phone's vault the moment it is prepared - nothing waits for a
            // peer (copies for this account's other phones still go as usual).
            override fun delivery(logicalIds:List<String>)=if(peer==me)logicalIds.associateWith { "delivered" }
                else gateway.deliveryStates(ticket,peer,logicalIds)
            override fun outbox()=gateway.outboxRows(ticket)
            override fun outboxPut(id:String,row:String) { NativeDmBridgeWire.outboxRow(JSONObject().put("ticket",ticket).put("id",id).put("row",row));gateway.putOutboxRow(ticket,id,row) }
            override fun outboxRemove(id:String) { gateway.removeOutboxRow(ticket,id) }
            override fun online()=runCatching { net().online() }.getOrDefault(false)
            // Links without the internet: the contact's phone is nearby and identified, so a message can go without the server.
            override fun linked()=com.skammessenger.link.LinkCourier.reachable(peer)
            override fun relayed()=com.skammessenger.link.LinkCourier.relayNow()
            override fun linkInvite()=gateway.linkInvite(ticket,peer)
            override fun declineLink()=gateway.dropLinkInvite(ticket,peer)
            override fun acceptLink(code:Long,done:(Boolean)->Unit)=askNearbyPermission { ok ->
                if(!ok) { done(false);return@askNearbyPermission }
                val accepted=submitOperation {
                    val way=when(code) { 2L->com.skammessenger.chats.LinkMode.BLUETOOTH.code;3L->com.skammessenger.chats.LinkMode.WIFI.code
                        else->com.skammessenger.chats.LinkMode.AUTO.code }
                    // [done] as soon as the way is kept: telling the half waits for the server.
                    var answered=false
                    val result=runCatching { chooseLinkWay(ticket,peer,way) { answered=true;activity.runOnUiThread { done(true) } } }.isSuccess
                    activity.runOnUiThread { linkAuto();if(!answered)done(result) }
                }
                if(!accepted)done(false)
            }
            override fun linkBox(id:String,kind:String,box:ByteArray):Boolean {
                if(!com.skammessenger.link.LinkCourier.reachable(peer) || kind !in com.skammessenger.history.NativeLinkUploads.KINDS)return false
                // The contact's choice first - a refused box never
                // leaves this phone nor waits for the server. Handled all the same: the message made next is refused by the same
                // check, and the chat says why (not «could not send»).
                mediaRefusal(me,peer,JSONObject().put("kind",kind),ticket)?.let { refusal ->
                    if(linkRefusals.size>256)linkRefusals.clear();linkRefusals[id]=refusal;return true }
                keepMediaBox(ticket,id,kind,box);gateway.addLinkUpload(ticket,id,kind);linkUploadsWaiting=true
                com.skammessenger.link.LinkCourier.offerBox(peer,id,kind,box)
                return true
            }
            override fun mediaServer()=gateway.scope(ticket).server
            override fun mediaToken()=gateway.mediaToken(ticket)
            // «Избранное» (the chat with oneself): no «печатает…» to or from this account's own phones.
            override fun typing(kind:String?) { if(peer!=me)sendTyping(me,JSONObject().put("t","typing").put("to",peer).apply { if(kind!=null)put("kind",kind) }) }
            override fun hearTyping(heard:(String,String?)->Unit):()->Unit = hearTypingOf { from,group,kind -> if(group==null && from==peer && peer!=me)heard(from,kind) }
            override fun seen(at:Long) { gateway.setChatMark(ticket,NativeHistoryStore.ChatMark.SEEN,peer,at);sendRead(ticket,peer,at) }
            override fun seenMark()=gateway.chatMarks(ticket,listOf(peer),listOf(NativeHistoryStore.ChatMark.SEEN))[NativeHistoryStore.ChatMark.SEEN]?.get(peer) ?: 0L
            override fun presence():com.skammessenger.chats.ChatPresence? {
                if(!current() || peer==me || !runCatching { net().online() }.getOrDefault(false))return null
                val item=net().requestNative(me,JSONObject().put("t","presence_get_v1").put("peers",org.json.JSONArray().put(peer)),8)
                    .optJSONArray("items")?.optJSONObject(0)?.takeIf { it.optString("peer")==peer } ?: return null
                if(item.optBoolean("hidden"))return com.skammessenger.chats.ChatPresence(false,null,true)
                return com.skammessenger.chats.ChatPresence(item.optBoolean("online"),item.optLong("at",0L).takeIf { it>0 && !item.isNull("at") },false)
            }
            override fun cleared()=gateway.chatMarks(ticket,listOf(peer),listOf(NativeHistoryStore.ChatMark.CLEARED))[NativeHistoryStore.ChatMark.CLEARED]?.get(peer) ?: 0L
            override fun name(account:String)=contactLabel(ticket,account)
            override fun targets()=forwardTargets(ticket,me)
            override fun targetPhoto(key:String)=forwardPhoto(ticket,key)
            override fun openForward(key:String,items:List<com.skammessenger.chats.ForwardItem>)=openForwardChat(ticket,me,current,key,items)
            override fun forward(target:String,text:String,author:String,logicalId:String,createdAt:Long,media:String?)=forwardText(ticket,me,target,text,author,logicalId,createdAt,media)
        } else object:com.skammessenger.chats.ChatSource {
            override fun groupLink(text:String)=openGroupLink(ticket,me,current,text)
            override fun profileLink(code:String)=openProfileLink(ticket,me,current,code)
            override fun contactTargets()=shareTargets(ticket,me)
            override fun contactLink(account:String)=shareLink(ticket,me,account)
            override fun isContact(account:String)=fraudContact(ticket,account)
            override fun fraudTrusted()=fraudTrustedOf(ticket)
            override fun trustFraud(account:String)=keepFraudTrusted(ticket,account)
            override val reportFraud:((String)->Unit)? get()={ who -> nativeReport(ticket,current,who,"fraud") }
            val g=requireNotNull(group)
            private val joinLinks by lazy { groupLinkLane(ticket,me,current) }
            // The owner's requests, an administrator's own waiting list (the panel's).
            override fun joinRequests():Int {
                if(!current())return 0
                val head=runCatching { onOperations { gateway.groupView(ticket,g)?.head } }.getOrNull() ?: return 0
                if(head.closed || me !in head.members)return 0
                return when {
                    head.owner==me -> runCatching { joinLinks.requests(g).size }.getOrDefault(0)
                    me in head.admins -> runCatching { joinLinks.waiting(g).size }.getOrDefault(0)
                    else -> 0
                }
            }
            override fun openJoinRequests() { if(current())showGroupPanel(ticket,me,current,g,start="requests") }
            @Volatile var captureBlocked=false
            override fun captureForced()=captureBlocked
            override fun nadeRules()=com.skammessenger.chats.ChatNades.rules(g)
            private fun nadesOff()=com.skammessenger.chats.ChatNades.keep(g,com.skammessenger.chats.ChatNades.Rules.OFF)
            override fun writeBlock():String? {
                if(!current())return null
                val head=onOperations { gateway.groupView(ticket,g)?.head } ?: return null
                // A closed group (its owner's account deleted) has no composer, only «Эта группа больше недоступна».
                // The server's refusal of a send is kept too (NativeDmMessageFlow: putGroupClosed): closed for this phone at once.
                if(head.closed || runCatching { onOperations { gateway.groupWriteRefusal(ticket,g) } }.getOrNull()=="group_closed") {
                    captureBlocked=false;nadesOff();return activity.getString(R.string.chats_group_unavailable) }
                // Removed from the group (emulators 2026-11-19: the composer stayed and every text came back «!» with no word why):
                // «Вы больше не участник этой группы» in its place.
                if(me !in head.members) { captureBlocked=false;nadesOff();return activity.getString(R.string.chats_group_not_member) }
                // A failed read throws: the chat keeps what it shows (review 2026-10-21: not the composer back on a bad line) -
                // except the server's word that the group is closed or gone, which is the same «больше недоступна».
                val p=try { net().requestNative(me,JSONObject().put("t","get_group_permissions_v2").put("group",g)) }
                    catch(e:com.skammessenger.ratchet.DmV2Refusal) {
                        if(e.message=="group_closed" || e.message=="Group not found") { captureBlocked=false;nadesOff();return activity.getString(R.string.chats_group_unavailable) }
                        throw e }
                // The administrators' rights too: whose removals and clears this phone believes.
                groupAdminRights[g]=adminRightsOf(p)
                // The group's screenshot ban holds for every member, its managers included.
                captureBlocked=p.optBoolean("captureBlocked",false)
                // The group's grenade rules (the chat applies them to every throw it shows).
                com.skammessenger.chats.ChatNades.keep(g,com.skammessenger.chats.ChatNades.Rules.of(p,head.owner,head.admins))
                if(head.owner==me || me in head.admins)return null
                if(!p.optBoolean("membersWrite",true))return activity.getString(R.string.group_write_admins)
                val mine=p.optJSONArray("restricted")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.firstOrNull { it.optString("account")==me } } ?: return null
                if(mine.isNull("until"))return activity.getString(R.string.group_write_restricted)
                val until=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT).format(java.util.Date(mine.optLong("until")))
                return activity.getString(R.string.group_write_restricted_until,until)
            }
            override val me=me
            override val peer:String?=null
            override val avatarId="group:$g"
            // A text
            // the group cannot take now waits in the vault's outbox as a direct one does, and goes when the line is back.
            override fun outbox()=gateway.outboxRows(ticket)
            override fun outboxPut(id:String,row:String) { NativeDmBridgeWire.outboxRow(JSONObject().put("ticket",ticket).put("id",id).put("row",row));gateway.putOutboxRow(ticket,id,row) }
            override fun outboxRemove(id:String) { gateway.removeOutboxRow(ticket,id) }
            override fun online()=runCatching { net().online() }.getOrDefault(false)
            override fun members()=gateway.groupView(ticket,g)?.head?.members.orEmpty().map { account ->
                val c=if(account==me)null else runCatching { gateway.contact(ticket,account,false) }.getOrNull()
                val handle=if(account==me)ownHandle?.takeIf { it.first==ticket }?.second else c?.handle?.takeIf { it.isNotEmpty() }
                com.skammessenger.chats.ChatMentions.Member(account,handle,c?.name?.takeIf { it.isNotEmpty() }) }
            // The group's own panel is the page's (members, sound, name, management): the chat steps aside while it is up.
            // The group's panel natively (chats/NativeGroupPanel).
            override val profile:(()->Unit)? get()={ if(current())showGroupPanel(ticket,me,current,g) }
            override val menu:((android.view.View)->Unit)? get()={ anchor -> if(current())showGroupChatMenu(ticket,me,current,g,anchor) }
            // A tap on an author's name (messages.js .author-profile): their card; «Написать» opens the chat with them.
            override fun openPerson(account:String) { if(current() && account!=me && Regex("[A-Za-z0-9_-]{43}").matches(account))showContactCard(ticket,current,account) { mountNativeChat(ticket,me,current,peer=account) } }
            override fun photo()=gateway.groupPhoto(ticket,g)
            override fun pickPhoto(picked:(android.net.Uri?)->Unit)=pickChatPhoto(picked)
            override fun pickPhotos(max:Int,picked:(List<android.net.Uri>)->Unit)=pickChatPhotos(max,picked)
            override fun pickFile(picked:(android.net.Uri?)->Unit)=pickChatFile(picked)
            override fun takePhoto(picked:(android.net.Uri?)->Unit)=takeChatPhoto(picked)
            override fun saveDocument(name:String,mime:String,picked:(android.net.Uri?)->Unit)=saveChatFile(name,mime,picked)
            override fun requestMic(done:(Boolean)->Unit)=requestChatMic(done)
            override fun look(done:(JSONObject?)->Unit)=chatLookNow(done)
            override fun backgroundPhoto():ByteArray? = gateway.uiSettings(ticket).second
            override fun keptBox(id:String):ByteArray? = keptMediaBox(ticket,id)
            override fun hasKept(id:String)=gateway.hasKeptMedia(ticket,id)
            override val autoMedia:Boolean get()=com.skammessenger.chats.AccountUiSettings.of(gateway.uiSettingsText(ticket)).autoMedia()
            override val chatSounds:Boolean get()=chatSoundsOn(ticket,"group:"+g)
            override fun keepBox(id:String,kind:String,box:ByteArray)=keepMediaBox(ticket,id,kind,box)
            override val keepMedia:Boolean get()=chatKeepMedia
            override fun alive()=current()
            override fun run(task:Runnable)=submitOperation(task)
            override fun runFirst(task:Runnable)=submitFirst(task)
            override fun yieldToTaps()=com.skammessenger.history.NativeStallWatch.yieldFirst(operations)
            override fun title()=gateway.groupView(ticket,g)?.let { v -> v.info?.name?.takeIf { it.isNotBlank() }
                ?: v.head.members.filter { it!=me }.take(3).map { contactLabel(ticket,it) ?: "…" }.joinToString(", ").ifEmpty { null } }
            // How many are in the group, as Telegram's;
            // who they are is in the group's panel.
            override fun subtitle()=gateway.groupView(ticket,g)?.let { v ->
                res.getQuantityString(R.plurals.chats_members,v.head.members.size,v.head.members.size) }
                ?: res.getString(R.string.chats_group)
            override fun otherUnread()=unreadFor(ticket).filterKeys { it!="group:$g" }.values.sum()
            override fun page(after:Long,limit:Int)=NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),g,gateway.groupPage(ticket,g,after,limit))
            override fun tail(limit:Int)=NativeDmBridgeWire.groupPage(ticket,gateway.scope(ticket),g,gateway.groupTail(ticket,g,limit))
            override fun hidden()=gateway.hiddenMessages(ticket,"group:$g")
            override fun hide(ids:List<String>)=gateway.hideMessages(ticket,"group:$g",ids)
            override fun hiddenChanged() { chatList?.forget("group:$g") }
            override fun rightsKnown()=groupAdminRights.containsKey(g)
            override fun decisions()=gateway.moderationDecisions(ticket,"group:$g")
            override fun keepDecisions(decided:Map<String,Boolean>)=gateway.keepModerationDecisions(ticket,"group:$g",decided)
            override fun moderators():Set<String>? = holders(ticket,g,com.skammessenger.chats.GroupRights.DELETE)
            override fun clearers():Set<String>? = holders(ticket,g,com.skammessenger.chats.GroupRights.CLEAR)
            override fun sendContent(logicalId:String,revision:Long,createdAt:Long,content:JSONObject):String? {
                val draft=NativeDmBridgeWire.groupMessageDraft(JSONObject().put("ticket",ticket).put("group",g).put("logicalId",logicalId)
                    .put("revision",revision).put("createdAt",createdAt).put("content",content))
                // No line, or the members' phones not checked yet since the start (that check needs the server): nothing was
                // prepared, the text waits (NativeChatScreen.HELD) and the check runs before it goes.
                val sent=try { NativeDmBridgeWire.groupSent(ticket,logicalId,gateway.sendGroup(ticket,draft)) }
                    catch(_:com.skammessenger.ratchet.DmV2TransportFailure) { return com.skammessenger.chats.NativeChatScreen.HELD }
                    catch(_:com.skammessenger.ratchet.GroupV2ReadRefused) { return com.skammessenger.chats.NativeChatScreen.HELD }
                return if(sent.optString("status")=="refused")sent.optString("refusal").ifEmpty { "refused" } else null
            }
            override fun delivery(logicalIds:List<String>)=gateway.groupDeliveryStates(ticket,g,logicalIds)
            override fun seen(at:Long)=gateway.setGroupChatMark(ticket,g,NativeHistoryStore.ChatMark.SEEN,at)
            override fun seenMark()=gateway.groupChatMarks(ticket,listOf(g))[g]?.seen ?: 0L
            override fun cleared()=gateway.groupChatMarks(ticket,listOf(g))[g]?.cleared ?: 0L
            override fun mediaServer()=gateway.scope(ticket).server
            override fun mediaToken()=gateway.mediaToken(ticket)
            override fun typing(kind:String?)=sendTyping(me,JSONObject().put("t","typing_group_v2").put("group",g).apply { if(kind!=null)put("kind",kind) })
            override fun addedBy():String? {
                val (by,_)=com.skammessenger.chats.GroupJoin.addedBy(accountSettings(ticket),g) ?: return null
                if(by==me)return null
                return activity.getString(R.string.group_added_you,contactLabel(ticket,by) ?: by.take(8)+"…")
            }
            override fun hearTyping(heard:(String,String?)->Unit):()->Unit = hearTypingOf { from,group,kind -> if(group==g && from!=me)heard(from,kind) }
            override fun name(account:String)=contactLabel(ticket,account)
            override fun targets()=forwardTargets(ticket,me)
            override fun targetPhoto(key:String)=forwardPhoto(ticket,key)
            override fun openForward(key:String,items:List<com.skammessenger.chats.ForwardItem>)=openForwardChat(ticket,me,current,key,items)
            override fun forward(target:String,text:String,author:String,logicalId:String,createdAt:Long,media:String?)=forwardText(ticket,me,target,text,author,logicalId,createdAt,media)
        }
        if(prewarm) { val owner=activity as? androidx.activity.ComponentActivity ?: return
            com.skammessenger.chats.NativeChatScreen.prewarm(owner,source,again);return }
        var shown:com.skammessenger.chats.NativeChatScreen?=null
        // The page learns which chat is open natively: no banner and no message sound for that chat while it is on screen.
        val openKey=if(peer!=null)"dm:$peer" else "group:$group"
        // An edit or a deletion
        // is a new revision of a message, which moves neither the chat's count nor its time; leaving the chat folds its line again.
        shown=com.skammessenger.chats.NativeChatScreen.show(activity,source) { chatList?.forget(openKey)
            if(chatScreen===shown) { chatScreen=null;if(session!=null)chatCaptureApply(null) } }
        chatScreen=shown;chatScreenKey=if(peer!=null)"dm:$peer" else "group:$group"
        // No page: this chat's own screenshot choice on the window, as the page's
        // syncScreenCapture set it.
        if(session!=null)chatCaptureFollow(ticket,openKey)
        nativeCallScreen?.raise();banner?.raise()
    }
    /** No page: the open chat's own screenshot choice (its CAPTURE mark: 0 as the app, 1 allowed, 2 refused) read on the
     * operations thread, then on the window while that chat is still the one open. */
    private fun chatCaptureFollow(ticket:String,key:String) {
        submitOperation(Runnable {
            val mark=runCatching { if(key.startsWith("dm:"))gateway.chatMarks(ticket,listOf(key.removePrefix("dm:")),listOf(NativeHistoryStore.ChatMark.CAPTURE))[NativeHistoryStore.ChatMark.CAPTURE]?.get(key.removePrefix("dm:"))
                else key.removePrefix("group:").toLongOrNull()?.let { g -> gateway.groupChatMarks(ticket,listOf(g))[g]?.capture } }.getOrNull() ?: 0L
            linkMain.post { if(chatScreen!=null && chatScreenKey==key)chatCaptureApply(when(mark) { 1L -> true;2L -> false;else -> null }) }
        })
    }
    /** Main: [allowed] for the open chat (null: as the app's own switch). */
    private fun chatCaptureApply(allowed:Boolean?) { runCatching { ScreenCapturePolicy.apply(activity,false,allowed) } }
    private var signInScreen:NativeSignInScreen?=null
    /** The account just opened was signed out of on purpose; the SKAM password (registration's) is asked in a
     * native secure window and checked natively against the account's sealed copy (a counted vault attempt). The reply comes
     * when the window ends: {ticket, signedIn}; true clears the signed-out mark. An account made before the copy was kept
     * has no password to ask: it signs in at once. The window outlives this method, so a fork of the call's Work is held.
     * No sign-out and no SKAM password any more - the window is retired: an old mark is cleared, all pass. */
    private fun typedConfirmSignIn(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"ticket")
        confirmSignInTyped(call,NativeDmBridgeWire.ticket(call.data))
    }
    /** NativeSessionCalls.direct's way in (docs/json-wire-plan-2026-11-24.md): the sign-in confirmed, the ticket in Kotlin. */
    internal fun confirmSignInDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=trusted(call) {
        try { confirmSignInTyped(call,NativeDmBridgeWire.ticketOf(ticket)) } catch(error:Throwable) { reject(call,error) } }
    private fun confirmSignInTyped(call:NativeAccountEntryNativeTextCall,ticket:String) {
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage && gateway.replyCurrent(ticket) }
        val signedAccount=gateway.scope(ticket).account
        // An account its owner never signed out of passes at once, here on Main - no
        // queue behind the text thread's sign-in work (it cost ~200 ms at every start).
        if(NativeSignedOut.card(context,signedAccount)?.signedOut!=true) {
            call.requireWork().reply(Result.success(JSObject().put("ticket",ticket).put("signedIn",true)),current)
            return
        }
        val held=call.requireWork().fork()
        val answered=AtomicBoolean(false)
        val answer={ signedIn:Boolean ->
            if(answered.compareAndSet(false,true)) try {
                if(signedIn)NativeSignedOut.setSignedOut(context,signedAccount,false)
                android.util.Log.w("SKAM","sign in after sign out: "+(if(signedIn)"signed in" else "not signed in"))
                held.postMain({ child -> call.inWork(child) {
                    call.requireWork().reply(Result.success(JSObject().put("ticket",ticket).put("signedIn",signedIn)),current)
                } },{ android.util.Log.w("SKAM","sign in answer dropped: the call is no longer current") })
            } catch(error:Throwable) { android.util.Log.w("SKAM","sign in answer failed: "+error.javaClass.simpleName) } finally { held.close() }
        }
        val state=try { NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
            demand(current(),VaultError.LOCKED)
            // A hidden account signed out before it was refused (signOut) is back in by its own code - it
            // has no password of its own to ask; its card (which showed it on the start page) goes.
            if(gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.hidden() }) { NativeSignedOut.remove(context,signedAccount);answer(true);return@worker }
            // No sign-out and no SKAM password any more - an old «вышел» mark is cleared (answer) and it passes.
            answer(true)
        },{},{ cleanupFailed.set(true) }) } catch(error:Throwable) { held.close();throw error }
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED) { held.close();call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE))) }
    }
    /** The backup string (sealed by that password)
     * is no longer shown - its window would ask a password no one has, each guess a counted vault attempt. */
    /** The start notice shown now (one at a time; a new page closes it). */
    private var noticeDialog:android.app.Dialog?=null
    /** notice {ticket, title, paragraphs:[..], links:[{label,url}], check, buttons:[{id,label,danger,needsCheck}]} → {ticket,
     * button}: the page's terms, suspended or revoked window. Nothing typed in it; a link opens in the in-app document viewer, else the phone's browser (https only). */
    private fun typedNotice(call:NativeAccountEntryNativeTextCall) {
        val d=call.data
        val keys=d.keys().asSequence().toSet()
        demand(keys.all { it in setOf("ticket","title","paragraphs","links","check","buttons") } && "title" in keys && "buttons" in keys,VaultError.INVALID)
        val ticket=NativeDmBridgeWire.ticket(d)
        fun text(v:Any?,max:Int):String { val s=v as? String ?: throw VaultException(VaultError.INVALID);demand(s.isNotBlank() && s.length<=max,VaultError.INVALID);return s }
        fun list(key:String):org.json.JSONArray=if(!d.has(key))org.json.JSONArray() else d.opt(key) as? org.json.JSONArray ?: throw VaultException(VaultError.INVALID)
        val title=text(d.opt("title"),160)
        val paragraphs=list("paragraphs").let { a -> demand(a.length()<=6,VaultError.INVALID);List(a.length()) { text(a.opt(it),1200) } }
        val links=list("links").let { a -> demand(a.length()<=4,VaultError.INVALID);List(a.length()) { i ->
            val o=a.optJSONObject(i) ?: throw VaultException(VaultError.INVALID)
            val url=text(o.opt("url"),300);demand(url.startsWith("https://"),VaultError.INVALID);text(o.opt("label"),80) to url } }
        val check=if(d.has("check"))text(d.opt("check"),300) else null
        // No button: a window that stays until the page goes (the suspended account's, as the page's locked one).
        val buttons=list("buttons").let { a -> demand(a.length() in 0..3,VaultError.INVALID);List(a.length()) { i ->
            val o=a.optJSONObject(i) ?: throw VaultException(VaultError.INVALID)
            val id=text(o.opt("id"),16);demand(Regex("[a-z]{1,16}").matches(id),VaultError.INVALID)
            Triple(id,text(o.opt("label"),40),(o.opt("danger")==true) to (o.opt("needsCheck")==true)) } }
        val expectedPage=pageEpoch.get()
        // Review 2026-11-09: the window is the page's, not the entry's - a lock while a link is read must not leave buttons
        // that do nothing (the answer is only a button id). A ticket that ended before the window is refused at once, so the
        // page shows its own window instead of waiting for an answer that never comes.
        val page={ !destroyed.get() && pageEpoch.get()==expectedPage }
        demand(page() && gateway.replyCurrent(ticket),VaultError.UNAVAILABLE)
        val held=call.requireWork().fork()
        val answered=AtomicBoolean(false)
        val answer={ id:String ->
            if(answered.compareAndSet(false,true)) try {
                held.postMain({ child -> call.inWork(child) { call.requireWork().reply(Result.success(JSObject().put("ticket",ticket).put("button",id)),page) } },
                    { android.util.Log.w("SKAM","notice answer dropped: the call is no longer current") })
            } catch(error:Throwable) { android.util.Log.w("SKAM","notice answer failed: "+error.javaClass.simpleName) } finally { held.close() }
        }
        activity.runOnUiThread {
            if(!page()) { if(answered.compareAndSet(false,true))held.close();return@runOnUiThread }
            noticeDialog?.let { runCatching { it.dismiss() } };noticeDialog=null
            val dialog=NativeNotice.build(activity,title,paragraphs,links,check,
                buttons.map { (id,label,flags) -> NativeNotice.Button(id,label,flags.first,flags.second) }) { d,id ->
                answer(id);if(noticeDialog===d)noticeDialog=null;d.dismiss() }
            // Closed another way (a newer window, a new page, the entry's cancellation): answered "dismissed", so the page's
            // promise ends and the held call is released (review 2026-11-09: a window replaced unanswered kept it forever).
            val cancel=runCatching { held.onCancel { activity.runOnUiThread { runCatching { dialog.dismiss() } } } }.getOrNull()
            dialog.setOnDismissListener { if(noticeDialog===dialog)noticeDialog=null;runCatching { cancel?.close() };answer("dismissed") }
            noticeDialog=dialog;dialog.show()
        }
    }
    private fun typedShowBackupString(call:NativeAccountEntryNativeTextCall) {
        NativeDmBridgeWire.exact(call.data,"ticket")
        throw VaultException(VaultError.PROTECTED)
    }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the backup string is never shown
     * (PROTECTED), as the old way answers. */
    internal fun showBackupStringDirect(call:NativeAccountEntryNativeTextCall,ticket:String)=trusted(call) {
        reject(call,try { NativeDmBridgeWire.ticketOf(ticket);VaultException(VaultError.PROTECTED) } catch(error:Throwable) { error }) }
    /** showRecoveryPhrase: the slot facts off Main (whether it is the device account, its identity's revocation), the screen on
     * Main; every read of the key goes through the ticket's exact captured slot again, so a lock or a newer open ends it. */
    private fun typedShowRecoveryPhrase(call:NativeAccountEntryNativeTextCall) {
        val parsed=try {
            NativeDmBridgeWire.exact(call.data,*listOfNotNull("ticket","kind","offer".takeIf { call.data.has("offer") }).toTypedArray())
            if(call.data.has("offer"))demand(call.data.opt("offer")==true,VaultError.INVALID)
            NativeDmBridgeWire.ticket(call.data) to when(NativeDmBridgeWire.string(call.data,"kind")) {
                "pin"->NativeCodePad.Kind.PIN;"pattern"->NativeCodePad.Kind.PATTERN;else->throw VaultException(VaultError.INVALID) }
        } catch(error:Throwable) { reject(call,error);return }
        showRecoveryPhraseTyped(call,parsed.first,parsed.second,call.data.opt("offer")==true)
    }
    /** NativeSession.entryDirect's way in (docs/json-wire-plan-2026-11-24.md, stage 4b): the recovery phrase shown, the code's
     * kind and the offer in Kotlin; the ticket held to the wire's rule; the queue and the call's Work as before. */
    internal fun showRecoveryPhraseDirect(call:NativeAccountEntryNativeTextCall,ticket:String,kind:NativeCodePad.Kind,offer:Boolean)=trusted(call) {
        val t=try { NativeDmBridgeWire.ticketOf(ticket) } catch(error:Throwable) { reject(call,error);return@trusted }
        showRecoveryPhraseTyped(call,t,kind,offer)
    }
    private fun showRecoveryPhraseTyped(call:NativeAccountEntryNativeTextCall,ticket:String,kind:NativeCodePad.Kind,offer:Boolean) {
        val expectedPage=pageEpoch.get()
        val current={ !destroyed.get() && pageEpoch.get()==expectedPage && gateway.replyCurrent(ticket) }
        val state=NativeAccountEntryNativeTextDispatch.worker(call,::submitOperation,{
            demand(current(),VaultError.LOCKED)
            val (device,identity)=gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.deviceAccount() to slot.identity }
            val account=gateway.scope(ticket).account
            NativeAccountEntryNativeTextDispatch.main(call) {
                demand(current() && appTrusted(),VaultError.LOCKED)
                recoveryScreen?.close();recoveryScreen=null
                // An
                // account without a SKAM PIN shows no words (no fingerprint the person never turned on either) - the PIN is
                // offered first, as for the wallet, and the words open by themselves once SKAM opens with it (phraseOpenNext).
                if(device) { phraseNeedsPin(current);call.requireWork().reply(Result.success(JSObject().put("shown",false)),current) }
                else {
                    var shown:NativeIdentityBackupScreen?=null
                    shown=NativeIdentityBackupScreen.show(activity,kind,
                        { code -> gateway.withCapturedSlot(ticket) { slot,_,_ -> slot.backupSelectedRecovery(code) } },
                        { revoked -> identity.onRevoked(revoked) },current,null,
                        written={ runCatching { NativePhraseReminder.written(context,account) } },offer=offer,
                        twelve=runCatching { NativePhraseReminder.twelve(context,account) }.getOrDefault(false)) { if(recoveryScreen===shown)recoveryScreen=null }
                    recoveryScreen=shown
                    call.requireWork().reply(Result.success(JSObject().put("shown",true)),current)
                }
            }
        },{},{ cleanupFailed.set(true) })
        if(state!=NativeAccountEntryNativeTextDispatch.Submission.ACCEPTED)call.requireWork().reply(Result.failure(VaultException(VaultError.UNAVAILABLE)))
    }
    /** The phone's own screen lock (a fingerprint or the lock screen's PIN, pattern or password) with the words of what it
     * unlocks; Android's prompt, so SKAM never sees the credential. Only the kept-for-reference typedSetPinAfterScreenLock asks
     * it now. */
    private fun confirmScreenLock(subtitle:Int,done:(Boolean)->Unit) {
        activity.runOnUiThread {
            try {
                val keyguard=context.getSystemService(android.app.KeyguardManager::class.java)
                if(keyguard?.isDeviceSecure!=true) { done(true);return@runOnUiThread }
                // Android 7-9 (review 2026-10-26): the screen lock's own confirmation screen; none (null) - nothing to ask.
                if(android.os.Build.VERSION.SDK_INT<29) {
                    @Suppress("DEPRECATION") val intent=keyguard.createConfirmDeviceCredentialIntent(activity.getString(R.string.entry_backup_confirm_title),activity.getString(subtitle))
                    val owner=activity as? androidx.activity.ComponentActivity
                    if(intent==null || owner==null) { done(intent==null);return@runOnUiThread }
                    SystemPickerHandoff.begin(this,owner) { ending ->
                        var launcher:androidx.activity.result.ActivityResultLauncher<android.content.Intent>?=null
                        launcher=owner.activityResultRegistry.register("skam-confirm-lock-"+(++chatPhotoPicks),
                            androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
                            ending.end();launcher?.unregister();done(r.resultCode==android.app.Activity.RESULT_OK) }
                        try { launcher.launch(intent) } catch(_:Throwable) { ending.end();launcher.unregister();done(false) }
                    }
                    return@runOnUiThread
                }
                val builder=android.hardware.biometrics.BiometricPrompt.Builder(activity)
                    .setTitle(activity.getString(R.string.entry_backup_confirm_title))
                    .setSubtitle(activity.getString(subtitle))
                if(android.os.Build.VERSION.SDK_INT>=30) builder.setAllowedAuthenticators(
                    android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                else @Suppress("DEPRECATION") builder.setDeviceCredentialAllowed(true)
                val answered=AtomicBoolean(false)
                builder.build().authenticate(android.os.CancellationSignal(),java.util.concurrent.Executor { activity.runOnUiThread(it) },
                    object:android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result:android.hardware.biometrics.BiometricPrompt.AuthenticationResult) {
                            if(answered.compareAndSet(false,true))done(true)
                        }
                        override fun onAuthenticationError(code:Int,message:CharSequence) { if(answered.compareAndSet(false,true))done(false) }
                    })
            } catch(_:Exception) { done(false) }
        }
    }
    override fun handleOnDestroy() {
        runCatching { session?.close() };session=null
        runCatching { ringNotice=null;SocketCallNotice.hide(context) }
        runCatching { activity.window?.decorView?.removeCallbacks(linkPauseOff);linkOff(true) }
        runCatching { com.skammessenger.chats.VoicePlayback.stop() } // It outlives its chat, not the app.
        runCatching { signalLane.shutdownNow();sendLane.shutdownNow() }
        runCatching { stopReconnect() }
        runCatching { potEngine?.stop();potEngine=null }
        if(!destroyed.compareAndSet(false,true))return
        runCatching { dropEarlyPad();dropNewCodeCarry() }
        recoveryScreen?.close();recoveryScreen=null
        phraseEntryScreen?.close();phraseEntryScreen=null
        deviceLinkScreen?.close();deviceLinkScreen=null
        unlockPad?.close();unlockPad=null
        com.skammessenger.history.NativeTypedCode.drop();com.skammessenger.history.NativeRestorePhrase.drop()
        backupStringScreen?.close();backupStringScreen=null
        com.skammessenger.chats.Motion.instantly {
        chatScreen?.close();chatScreen=null
        chatList?.close();chatList=null;closeNotices()
        contactsList?.close();contactsList=null
        contactCard?.close();contactCard=null
        settingsHome?.close();settingsHome=null;com.skammessenger.chats.NativeSecurityScreen.forget();com.skammessenger.chats.Motion.tabReset();chatUnread=null;ownHandle=null;ownSaved=null;ownFrom=null;modState=null;peerStates.clear();peerStatesAsked.clear();stopReconnect();potEngine?.stop();potEngine=null;runCatching { net().lastAuthed=null;net().lastFrames=null;net().moderationTap=null };com.skammessenger.chats.NativeFrames.forget();com.skammessenger.chats.NativeChatScreen.RowCache.forget();groupAdminRights.clear();potsScreen?.close();potsScreen=null;voiceSheet?.close();voiceSheet=null;voiceShown=null;com.skammessenger.chats.VoicePlayback.stop();com.skammessenger.chats.VoicePlayback.onOpen=null;com.skammessenger.chats.PhotoActions.forget(activity)
        com.skammessenger.chats.InviteVisibility.rule=null;settingsCache=null;disarmGroupLinks();closeNativeCalls();askSheet?.dismiss();askSheet=null;composeMenu?.close();composeMenu=null;banner?.close();banner=null;tabBar?.close();tabBar=null;frameSheet?.close();frameSheet=null;accountPage?.close();accountPage=null;welcomeScreen?.close();welcomeScreen=null;com.skammessenger.NativeAvatarCrop.closeOpen();findUser?.close();findUser=null;notificationsScreen?.close();notificationsScreen=null;dataScreen?.close();dataScreen=null;privacyScreen?.close();privacyScreen=null;aboutScreen?.close();aboutScreen=null;helpScreen?.close();helpScreen=null;backupScreen?.close();backupScreen=null;appearanceScreen?.close();appearanceScreen=null;adminScreen?.close();adminScreen=null;spacesScreen?.close();spacesScreen=null;financeScreen?.close();financeScreen=null;endWalletEntry();securityScreen?.close();securityScreen=null;languageDialog?.dismiss();languageDialog=null;pushDialog?.dismiss();pushDialog=null;createGroup?.close();createGroup=null;groupPanel?.close();groupPanel=null
        }
        pageEpoch.incrementAndGet()
        tabCalls.shutdown();serverAsks.shutdown()
        val captured=gateway.hasCapturedScopes();val detached=gateway.cancelAll()
        if(captured) {
            detached?.close() // Captured Binding is fence/post only.
            if(!NativeAccountEntryHost.submitScopeCleanup(Runnable {
                if(gateway.capturedCleanupReturned()) {
                    if(!submitOperation(Runnable {try {vault?.let { com.skammessenger.history.VaultProcess.release(it) }} finally {vault=null;cleanup.shutdown()}}))cleanupFailed.set(true)
                }else {cleanupFailed.set(true);cleanup.shutdown();PageLoads.keptBorrowed()} // Preserve the uncertain borrowed Store.
                operations.shutdown()
            })) { cleanupFailed.set(true);PageLoads.keptBorrowed() }
        } else {
            dispose(detached)
            operations.execute { try { vault?.let { com.skammessenger.history.VaultProcess.release(it) } } finally { vault=null;cleanup.shutdown() } }
            operations.shutdown()
        }
        super.handleOnDestroy()
    }
}


/** No cancellation-as-return shortcut: a synchronous admitted Call cannot leave
 * queued Store work behind. The caller restores interrupt status after actual
 * task completion and compensates its exact published identity if necessary. */
internal fun <T> awaitOrdinaryIdentityStoreWork(task:java.util.concurrent.FutureTask<T>,
    abandoned:AtomicBoolean):T {
    var interrupted=false
    try {
        while(true) {
            try {
                val result=task.get()
                if(Thread.currentThread().isInterrupted) {abandoned.set(true);interrupted=true}
                demand(!abandoned.get(),VaultError.LOCKED)
                return result
            } catch(_:InterruptedException) {
                abandoned.set(true);interrupted=true
            } catch(error:java.util.concurrent.ExecutionException) {
                throw error.cause ?: error
            }
        }
    } finally {if(interrupted)Thread.currentThread().interrupt()}
}
/** People a task of NativeTextPlugin.pushNamesSlice. */
private const val PUSH_NAMES_SLICE=25
