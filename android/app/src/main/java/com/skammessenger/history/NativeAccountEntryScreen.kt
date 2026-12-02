package com.skammessenger.history

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.CryptoPlugin
import com.skammessenger.NetPlugin
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Owns one native entry attempt, then its exact preparation and borrowing wallet
 * surface. [creating]: the first start of a code-protected account from the already-unlocked identity (code twice);
 * otherwise an existing one opens by its code. [codeless]: no pad - the
 * first start makes an account without a PIN, or the account without a PIN opens by its device record, submitted at once.
 * Either way the same preparation and consent chain follows. Code/owner never cross JS/Intent; no fallback to create, ordinary traffic,
 * SDK activation or source retirement. Parent mounts [view] in a secure native host.
 * Cooperative gate serializes these entry screens sharing a CryptoPlugin; external
 * native actors must still use exact identity checks and coordinate entry separately.
 * Parent barrier cancellation is sticky and propagated to every borrowing surface;
 * the predicate must be short/thread-safe and must not perform UI, storage or cleanup.
 */
internal class NativeAccountEntryScreen private constructor(
    context:Context,private val lifecycle:Lifecycle,private val gate:Any,
    private val resume:(CharArray)->NativeAccountPreparation,private val unlockWait:()->Long,
    private val mountWallet:(NativeAccountPreparation,()->Unit,()->Boolean)->Surface,
    private var onClosed:(()->Unit)?,private val ownerActive:()->Boolean,
    private val creating:Boolean=false,initialKind:NativeCodePad.Kind=NativeCodePad.Kind.PIN,
    private val codeless:Boolean=false,
):Closeable {
    internal data class Surface(val view:View,val cleanup:()->Unit,val credentialGap:()->Boolean)
    private val ui=WalletUi(context)
    private val main=Handler(Looper.getMainLooper())
    private val worker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(2))
    private val closed=AtomicBoolean(false)
    private val opening=AtomicBoolean(false)
    private val pending=AtomicReference<CharArray?>(null)
    private val preparation=AtomicReference<NativeAccountPreparation?>(null)
    private val subscription=AtomicReference<Closeable?>(null)
    private val token=Any()
    private val leased=AtomicBoolean(false)
    private var surface:Surface?=null
    private var back:OnBackPressedCallback?=null
    private val form=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(24),ui.dp(20),ui.dp(24)) }
    val view=FrameLayout(context).apply { isSaveEnabled=false;isSaveFromParentEnabled=false;setBackground(ui.background());addView(ScrollView(context).apply {
        isFillViewport=true;isSaveEnabled=false;addView(NativeEntryColumn(context,ui.dp(480),form),ViewGroup.LayoutParams(-1,-2))
    },FrameLayout.LayoutParams(-1,-1)) }.also { NativeEntryUi.insetPadding(it,form,ui.dp(20),ui.dp(24),ui.dp(20),ui.dp(24)) }
    /** First start: the new code's first entry, kept only until it is entered again. */
    private var firstCode:CharArray?=null
    private val lead=ui.text("",secondary=true)
    private val message=ui.text("",secondary=true).apply { accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val pad=NativeCodePad(form.context,ui,initialKind,if(creating)str(R.string.entry_next) else str(R.string.entry_open_account),{ restart() }) { chars,kind -> entered(chars,kind) }
        // A new PIN has 4 to 6 digits; an existing one goes at its remembered length. A
        // second account (after hiding) too - the pad never answers by itself at the phone's other code's length.
        .also { if(creating)it.upTo(NativeCodePad.NEW_DIGITS) else it.fixedAny(NativeCodePad.knownLengths(context)) }
    private val cancel=ui.button(str(R.string.entry_cancel)) { wipeInput();view.removeAllViews();close() }
    /** Codeless only: an open without a code that failed may be tried again (a creation never is, as with a code). */
    private val retry=ui.button(str(R.string.entry_retry)) { startCodeless() }.apply { visibility=View.GONE }
    private val observer=LifecycleEventObserver { _,event -> when(event) {
        Lifecycle.Event.ON_STOP -> {
            wipeInput();view.visibility=View.INVISIBLE
            if(!active() || runCatching { surface?.credentialGap?.invoke() }.getOrDefault(false)!=true)close()
        }
        Lifecycle.Event.ON_START -> {
            if(active())view.visibility=View.VISIBLE else close()
        }
        Lifecycle.Event.ON_DESTROY -> close()
        else -> Unit
    } }
    init {
        onUi();demand(lifecycle.currentState!=Lifecycle.State.DESTROYED,VaultError.LOCKED)
        fun row(child:View,gap:Int=16) { form.addView(child,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(gap) }) }
        if(codeless) {
            // No code is asked; the attempt starts as soon as the screen shows.
            row(NativeEntryUi.heading(ui.text(if(creating)str(R.string.entry_create_account) else str(R.string.entry_open_account),24f,true)))
            row(message);row(retry);row(cancel)
            message.text=if(creating)str(R.string.entry_creating) else str(R.string.entry_opening)
            if(creating)NativeCreatingCover.over(view,ui,str(R.string.entry_creating))
            main.post { startCodeless() }
        } else {
            row(NativeEntryUi.heading(ui.text(if(creating)str(R.string.entry_new_code_title) else str(R.string.entry_open_account),24f,true)))
            if(creating)row(ui.text(str(R.string.entry_new_code_note),secondary=true))
            row(lead,8);row(message);row(pad.view);row(cancel)
            showLead()
            NativeCreatingCover.dropWhole() // A code to choose is a question: never under the creation's picture.
        }
        view.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View)=Unit
            override fun onViewDetachedFromWindow(view:View)=close()
        })
        try { lifecycle.addObserver(observer) } catch(error:Exception) {
            close();throw error
        }
    }
    private fun onUi()=demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
    /** The screen's texts in the interface language (res/values-xx/entry.xml). */
    private fun str(id:Int):String=form.context.getString(id)
    private fun str(id:Int,arg:Any):String=form.context.getString(id,arg)
    /** Parent is an atomic native barrier predicate. A throwing predicate is a
     * terminal fence; no exception text, UI or cleanup runs in that predicate. */
    private fun active():Boolean {
        if(closed.get())return false
        if(!runCatching(ownerActive).getOrDefault(false)) { close();return false }
        return !closed.get()
    }
    private fun requireActive() {
        if(!active()) { close();throw VaultException(VaultError.LOCKED) }
    }
    private fun visible()=active() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    /** Main-only host query; parent cancellation always overrides a prompt gap. */
    internal fun holdsCredentialPrompt():Boolean {
        onUi();return active() && runCatching { surface?.credentialGap?.invoke() }.getOrDefault(false)==true
    }
    private fun wipeInput() { pad.reset();firstCode?.fill('\u0000');firstCode=null }
    private val pin get()=pad.kind==NativeCodePad.Kind.PIN
    /** What to do now, for the mode, the step of a first start and the kind of code. */
    private fun showLead() {
        lead.text=when {
            !creating -> if(pin)str(R.string.entry_open_pin) else str(R.string.entry_open_pattern)
            firstCode==null -> if(pin)str(R.string.entry_new_pin) else str(R.string.entry_new_pattern)
            else -> if(pin)str(R.string.entry_repeat_pin) else str(R.string.entry_repeat_pattern)
        }
        pad.label(if(!creating)str(R.string.entry_open_account) else if(firstCode==null)str(R.string.entry_next) else str(R.string.entry_create_account))
    }
    /** The other kind of code was chosen: a first start begins again. */
    private fun restart() { firstCode?.fill('\u0000');firstCode=null;message.text="";showLead() }
    /** Tests only: whether a first start still holds the new code's first entry. */
    internal fun keepsNewCode()=firstCode!=null
    /** A code from the pad (its array is ours). Opening submits it; a first start takes it twice, the same both times.
     * A pattern of fewer than 4 points is no one's code (the app never saves one): refused here, never spent as an attempt. */
    private fun entered(chars:CharArray,kind:NativeCodePad.Kind) {
        onUi()
        if(kind==NativeCodePad.Kind.PATTERN && NativeCodePad.points(chars)<NativeCodePad.MIN_POINTS) {
            chars.fill('\u0000');pad.wrong();message.text=str(R.string.entry_pattern_too_short);return
        }
        if(!creating) { submit(chars);return }
        val first=firstCode
        if(first==null) {
            firstCode=chars;showLead();message.text="" // No short-PIN warning.
            return
        }
        firstCode=null
        val same=first.contentEquals(chars);first.fill('\u0000')
        if(!same) {
            chars.fill('\u0000');pad.wrong();showLead()
            message.text=if(kind==NativeCodePad.Kind.PIN)str(R.string.entry_pins_differ) else str(R.string.entry_patterns_differ)
            return
        }
        submit(chars)
    }
    /** Codeless: one attempt without a code - an empty array, wiped like
     * any input; the native producer derives or reads everything it needs. Not shown yet: the retry waits for the person. */
    private fun startCodeless() {
        onUi();if(!codeless || !active())return
        retry.visibility=View.GONE
        message.text=if(creating)str(R.string.entry_creating) else str(R.string.entry_opening)
        if(!visible()) { NativeCreatingCover.remove(view);retry.visibility=View.VISIBLE;return }
        if(creating)NativeCreatingCover.over(view,ui,str(R.string.entry_creating))
        submit(CharArray(0))
    }
    /** One-shot transfer of the pad's array, never through String/Bundle/log; our pending/worker arrays are wiped. */
    private fun submit(chars:CharArray) {
        onUi();if(!active()) { chars.fill('\u0000');close();return }
        if(!visible() || surface!=null || opening.get()) { chars.fill('\u0000');return }
        if(!EntryGate.acquire(gate,token)) {
            chars.fill('\u0000');showLead() // A first start begins again: its first entry is already gone.
            NativeCreatingCover.remove(view)
            if(codeless)retry.visibility=View.VISIBLE
            message.text=if(creating)str(R.string.entry_create_busy) else str(R.string.entry_open_busy);return
        }
        leased.set(true);opening.set(true);pending.set(chars)
        pad.setEnabled(false);message.text=if(creating)str(R.string.entry_creating) else str(R.string.entry_opening)
        if(creating)NativeCreatingCover.over(view,ui,str(R.string.entry_creating))
        try { worker.execute {
            val value=pending.getAndSet(null)
            var owner:NativeAccountPreparation?=null
            try {
                requireActive();demand(value!=null,VaultError.LOCKED)
                val admitted=resume(value!!);owner=admitted
                requireActive();admitted.status();requireActive()
                preparation.set(admitted)
                subscription.set(admitted.onOwnerRevoked { close() }) // close only CAS + post.
                requireActive()
                main.post {
                    if(!visible()) { close();return@post }
                    try {
                        val child=mountWallet(admitted,::close,::active)
                        if(!active()) {
                            try { child.cleanup() } finally { close() };return@post
                        }
                        surface=child;wipeInput();view.removeAllViews();view.addView(child.view,FrameLayout.LayoutParams(-1,-1))
                        // The account's preparation comes in after the code; a creation's draws the same cover - no move.
                        if(!creating)com.skammessenger.chats.Motion.contentIn(child.view)
                        requireActive();demand(preparation.get()===admitted,VaultError.LOCKED)
                    } catch(_:Exception) { close() }
                }
                owner=null // Exact preparation is now owned by this coordinator.
            } catch(error:Throwable) {
                try { owner?.close() } catch(_:Throwable) { }
                if(preparation.get()===owner)preparation.compareAndSet(owner,null)
                subscription.getAndSet(null)?.let { try { it.close() } catch(_:Exception) { } }
                release()
                val wait=if((error as? VaultException)?.code==VaultError.BACKOFF)runCatching { unlockWait() }.getOrDefault(0L) else 0L
                main.post {
                    if(!visible()) { if(!active())close();return@post }
                    // A refused creation revokes the unlocked identity it started from (NativeAccountSlot.provision), so no retry
                    // here can succeed: the form stays disabled and only «Отмена» remains. The parent unlocks again and, since a
                    // creation may have committed before a late failure, offers the open mode next, never another creation.
                    if(creating) { NativeCreatingCover.remove(view);message.text=str(R.string.entry_create_failed);return@post }
                    // Codeless open: no attempt was counted and no wait applies; the person may try again.
                    if(codeless) { opening.set(false);message.text=str(R.string.entry_device_open_failed);retry.visibility=View.VISIBLE;return@post }
                    opening.set(false);pad.wrong()
                    // Point 70 (2026-10-12): the wait is known, so it is said.
                    message.text=if(wait>0)(if(wait>=60_000)str(R.string.entry_wait_minutes,(wait+59_999)/60_000) else str(R.string.entry_wait_seconds,(wait+999)/1000)) else str(R.string.entry_open_failed)
                    if(wait>0)main.postDelayed({ if(visible() && surface==null)pad.setEnabled(true) },wait)
                    else pad.setEnabled(true)
                }
            } finally { value?.fill('\u0000') }
        } } catch(_:Exception) {
            pending.getAndSet(null)?.fill('\u0000');release();opening.set(false);NativeCreatingCover.remove(view)
            pad.setEnabled(true);showLead();if(codeless)retry.visibility=View.VISIBLE
            message.text=if(creating)str(R.string.entry_create_start_failed) else str(R.string.entry_open_start_failed)
        }
    }
    private fun release() { if(leased.compareAndSet(true,false))EntryGate.release(gate,token) }
    /** Under identity monitors this does only an atomic fence and guaranteed post.
     * UI cleanup and ordered owner disposal occur outside those monitors. */
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        main.post {
            val child=surface;surface=null;val navigation=back;back=null;val callback=onClosed;onClosed=null
            listOf<()->Unit>({ main.removeCallbacksAndMessages(null) },{ wipeInput() },{ view.removeAllViews() },
                { child?.cleanup() },{ lifecycle.removeObserver(observer) },{ navigation?.remove() }).forEach {
                try { it() } catch(_:Throwable) { }
            }
            worker.execute {
                try {
                    pending.getAndSet(null)?.fill('\u0000')
                    subscription.getAndSet(null)?.let { try { it.close() } catch(_:Throwable) { } }
                    preparation.getAndSet(null)?.let { try { it.close() } catch(_:Throwable) { } }
                } finally { release();main.post { try { callback?.invoke() } catch(_:Exception) { } };worker.shutdown() }
            }
        }
    }
    private object EntryGate {
        private val owners=IdentityHashMap<Any,Any>()
        @Synchronized fun acquire(key:Any,token:Any):Boolean {
            if(owners.containsKey(key))return false;owners[key]=token;return true
        }
        @Synchronized fun release(key:Any,token:Any) { if(owners[key]===token)owners.remove(key) }
    }
    companion object {
        /** [kind]: the pad first shown (the kind of the app's lock code where it has one); the other is one tap away. */
        fun attach(activity:ComponentActivity,history:NativeHistoryStore,crypto:CryptoPlugin,net:NetPlugin,
                   accountLabel:(HistoryAccount)->String,ownerActive:()->Boolean,onClosed:()->Unit,
                   kind:NativeCodePad.Kind=NativeCodePad.Kind.PIN):NativeAccountEntryScreen=
            attachWith(activity,history::unlockWait,crypto,net,accountLabel,ownerActive,onClosed,false,kind) { NativeAccountPreparation.resume(history,crypto,it) }
        /** First start of a code-protected account from the identity already unlocked in [crypto] ([account] is it, on its
         * server), at slot position [index]. Choosing that position belongs to the store's owner: a refused
         * creation counts as a code attempt, so positions are never probed.
         * However this screen ends — closed early, failed, or after the preparation — a creation may have committed: the next
         * entry for this identity is [attach] (open by code), never another creation, which would give the same identity a
         * second slot. A failed creation revokes the unlocked identity; the parent must unlock again before anything else. */
        fun attachCreate(activity:ComponentActivity,history:NativeHistoryStore,crypto:CryptoPlugin,net:NetPlugin,index:Int,
                         account:HistoryAccount,accountLabel:(HistoryAccount)->String,ownerActive:()->Boolean,onClosed:()->Unit,
                         kind:NativeCodePad.Kind=NativeCodePad.Kind.PIN):NativeAccountEntryScreen {
            // Wrong values fail now, not after the code was typed twice.
            demand(index in 0 until VaultFormat.SLOTS,VaultError.INVALID)
            demand(crypto.nativeIdentitySession()?.account==account.account,VaultError.WRONG_SCOPE)
            return attachWith(activity,history::unlockWait,crypto,net,accountLabel,ownerActive,onClosed,true,kind) { NativeAccountPreparation.create(history,crypto,index,it,account) }
        }
        /** The same open by code inside the entry host (NativeAccountEntryMount): the slot and the attempts' wait come from the
         * host's native store loan, read off Main on this screen's worker; [ownerActive] is the host's reservation. */
        internal fun attachLoan(activity:ComponentActivity,loan:NativeHistoryStore.EntryBorrow,crypto:CryptoPlugin,net:NetPlugin,
                                accountLabel:(HistoryAccount)->String,ownerActive:()->Boolean,onClosed:()->Unit,
                                kind:NativeCodePad.Kind=NativeCodePad.Kind.PIN,creating:Boolean=false,
                                server:String="https://app.skammessenger.com",beforeCreate:()->Unit={},opened:(NativeAccountPreparation)->Unit,
                                finishNative:(NativeAccountPreparation,()->Boolean)->Unit,device:Boolean=false,adding:Boolean=false):NativeAccountEntryScreen=
            // [opened] hands the preparation (its Slot) to the host's Lease as soon as it exists, before this screen uses it;
            // its registration then runs [finishNative] (the native phases on the host's capture) instead of the old enroll.
            // A first start here makes an account without a PIN, and [device]
            // (the loan's own record, never the page's word) opens such an account; neither shows the pad.
            attachWith(activity,loan::unlockWait,crypto,net,accountLabel,ownerActive,onClosed,creating,kind,finishNative,
                codeless=(creating && !adding) || device) {
                (if(creating) {
                    beforeCreate() // Identity metadata only; never repeat after the original producer's own revoke.
                    // An added account is made with its code (typed twice) beside the ones there.
                    if(adding)NativeAccountPreparation.createFromLoan(loan,crypto,it,server,adding=true)
                    else NativeAccountPreparation.createDeviceFromLoan(loan,crypto,server)
                 } else if(device)NativeAccountPreparation.openDeviceFromLoan(loan,crypto)
                 else NativeAccountPreparation.resumeFromLoan(loan,crypto,it)).also(opened) }
        private fun attachWith(activity:ComponentActivity,unlockWait:()->Long,crypto:CryptoPlugin,net:NetPlugin,
                               accountLabel:(HistoryAccount)->String,ownerActive:()->Boolean,onClosed:()->Unit,creating:Boolean,
                               kind:NativeCodePad.Kind,finishNative:((NativeAccountPreparation,()->Boolean)->Unit)?=null,
                               codeless:Boolean=false,open:(CharArray)->NativeAccountPreparation):NativeAccountEntryScreen {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            // While this chain (the code pad, a pattern being drawn, the preparation, the wallet consent) is mounted the window
            // follows the app-wide screenshot choice only.
            val hold=com.skammessenger.ScreenCapturePolicy.hold(activity)
            try {
                onMainAndSecure(activity)
                demand(runCatching(ownerActive).getOrDefault(false),VaultError.LOCKED)
                return NativeAccountEntryScreen(activity,activity.lifecycle,crypto,open,unlockWait,{ owner,finished,active ->
                        val child=NativeAccountPreparationScreen.attach(activity,owner,net,accountLabel,finished,active,
                            finishNative?.let { native -> { hostActive:()->Boolean -> native(owner,hostActive) } },creating=creating)
                        Surface(child.view,child::close,child::holdsCredentialPrompt)
                    },{ hold.close();onClosed() },ownerActive,creating,kind,codeless).also { screen ->
                    val callback=object:OnBackPressedCallback(true) { override fun handleOnBackPressed()=screen.close() }
                    screen.back=callback
                    try { activity.onBackPressedDispatcher.addCallback(activity,callback) }
                    catch(error:Exception) { screen.close();throw error }
                }
            } catch(error:Exception) { hold.close();throw error }
        }
        private fun onMainAndSecure(activity:ComponentActivity) {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            demand(com.skammessenger.ScreenCapturePolicy.asChosen(activity),VaultError.UNAVAILABLE)
        }
        internal fun fixture(context:Context,lifecycle:Lifecycle,gate:Any,resume:(CharArray)->NativeAccountPreparation,
                             wait:()->Long={0L},mount:(NativeAccountPreparation,()->Unit,()->Boolean)->Surface,
                             onClosed:()->Unit,ownerActive:()->Boolean={true},creating:Boolean=false,
                             kind:NativeCodePad.Kind=NativeCodePad.Kind.PIN):NativeAccountEntryScreen =
            NativeAccountEntryScreen(context,lifecycle,gate,resume,wait,mount,onClosed,ownerActive,creating,kind)
    }
}
