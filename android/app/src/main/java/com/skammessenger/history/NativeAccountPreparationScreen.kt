package com.skammessenger.history

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.NetPlugin
import com.skammessenger.R
import com.skammessenger.ratchet.DeviceEnrollment
import com.skammessenger.wallet.WalletUi
import java.io.Closeable
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Borrows the entry's exact preparation. Attach/readback is local only; an explicit
 * gesture resumes existing enrollment bytes, never resets a device or enables v2.
 * No slot/code/namespace bridge. */
internal class NativeAccountPreparationScreen private constructor(
    context:Context,private val lifecycle:Lifecycle,
    private val readSnapshot:()->Snapshot,
    private val enroll:((()->Boolean)->NativeAccountPreparation.Status),
    private val accountLabel:(HistoryAccount)->String,
    subscribeOwner:((()->Unit)->Closeable),private val ownerActive:()->Boolean,
    private var onDismiss:(()->Unit)?,
    /** Inside the entry host: registration runs the preparation's native phases instead of [enroll] (Net, Admission and the
     * owning Session on the host's capture). It consumes the preparation, so success ends this entry (the host proves the
     * teardown); a refusal leaves only closing. */
    private val finishNative:((()->Boolean)->Unit)?=null,
    /** A new account's preparation - its progress is the creation's cover, not lines of text. */
    private val creating:Boolean=false,
):Closeable {
    internal data class Snapshot(val status:NativeAccountPreparation.Status)
    private enum class Page { IDLE, READING, STATE, ENROLLING, ERROR, CLOSED }
    private val ui=WalletUi(context)
    private val main=Handler(Looper.getMainLooper())
    private val worker=ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,ArrayBlockingQueue<Runnable>(2))
    private val closed=AtomicBoolean(false)
    private val revoked=AtomicBoolean(false)
    private val foreground=AtomicBoolean(false)
    private var subscription:Closeable?=null
    private var back:OnBackPressedCallback?=null
    private var generation=0L
    private var page=Page.IDLE
    private var snapshot:Snapshot?=null
    private var bound:Pair<HistoryAccount,String>?=null
    private var device:Pair<String,Long>?=null
    private var uncertain=false
    // Google Play removed 2.0.118 (2026-11-18, «Unresponsive UI elements»): its reviewer reached this screen with no link to
    // the server, «Check again» failed again and «Close» brought the same screen back. The error now says when it is the
    // link, retries by itself while it shows, and its close ends SKAM instead of reopening the same step.
    private var offline=false
    // 2026-11-19: the server refuses a build below its minimum («Обновите приложение», CLIENT_UPDATE_REQUIRED); the page said
    // only «Не удалось проверить регистрацию» and tried again every 30 s, which can never pass. Now it says to update.
    private var outdated=false
    private var retryDelay=RETRY_FIRST_MS
    private val content=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(24),ui.dp(20),ui.dp(24)) }
    private val scroll=ScrollView(context).apply {
        isSaveEnabled=false;isFillViewport=true
        if(Build.VERSION.SDK_INT>=26)importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        addView(NativeEntryColumn(context,ui.dp(560),content),ViewGroup.LayoutParams(-1,-2))
    }
    val view=FrameLayout(context).apply { isSaveEnabled=false;isSaveFromParentEnabled=false;setBackground(ui.background()) }
        .also { NativeEntryUi.insetPadding(it,content,ui.dp(20),ui.dp(24),ui.dp(20),ui.dp(24)) }
    private val observer=LifecycleEventObserver { _,event -> when(event) {
        Lifecycle.Event.ON_START -> {
            foreground.set(true)
            if(active()) { view.visibility=View.VISIBLE;if(page==Page.IDLE)read() }
        }
        Lifecycle.Event.ON_STOP -> {
            foreground.set(false);view.visibility=View.INVISIBLE
            close()
        }
        Lifecycle.Event.ON_DESTROY -> close()
        else -> Unit
    } }
    init {
        onUi();demand(lifecycle.currentState!=Lifecycle.State.DESTROYED,VaultError.LOCKED)
        foreground.set(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        render(Page.IDLE)
        view.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view:View)=Unit
            override fun onViewDetachedFromWindow(view:View)=close()
        })
        try {
            subscription=subscribeOwner { revoked.set(true);close() } // Atomic fence + post only.
            lifecycle.addObserver(observer)
            if(visible())read()
        } catch(error:Exception) { close();throw error }
    }
    private fun onUi()=demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
    private fun active()=!closed.get() && !revoked.get() && ownerActive()
    private fun visible()=active() && foreground.get()
    /** No child of its own holds a system prompt (the old wallet's move went 2026-11-28). */
    internal fun holdsCredentialPrompt():Boolean=false
    /** The screen's texts in the interface language (res/values-xx/entry.xml). */
    private fun str(id:Int):String=content.context.getString(id)
    private fun str(id:Int,arg:Any):String=content.context.getString(id,arg)
    private fun line(value:String,heading:Boolean=false) {
        val text=ui.text(value,if(heading)24f else 17f,bold=heading).also { if(heading)NativeEntryUi.heading(it) }
        content.addView(text,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin=ui.dp(16) })
    }
    private fun action(label:String,run:()->Unit) {
        content.addView(ui.button(label) { if(visible())run() },LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(12) })
    }
    private fun render(next:Page) {
        onUi();val moved=page!=next && content.childCount>0;page=next;content.removeAllViews()
        // The first state comes in from the left; the next ones a short way in.
        if(scroll.parent!==view) { view.removeAllViews();view.addView(scroll,FrameLayout.LayoutParams(-1,-1));com.skammessenger.chats.Motion.contentIn(scroll,back=true) }
        else if(moved)com.skammessenger.chats.Motion.contentIn(content)
        // While a new account is made the progress is the creation's picture; text only when there is
        // something to read or tap (an error, a state that needs a tap).
        val progress=creating && finishNative!=null && (next==Page.IDLE || next==Page.READING || next==Page.ENROLLING ||
            (next==Page.STATE && snapshot?.let { autoRegisterNeeded(it) }==true))
        if(progress)NativeCreatingCover.over(view,ui,str(R.string.entry_creating)) else NativeCreatingCover.remove(view)
        line(str(R.string.entry_prep_title),true)
        when(next) {
            Page.IDLE,Page.READING -> line(str(R.string.entry_prep_reading))
            Page.ENROLLING -> line(str(R.string.entry_prep_enrolling))
            Page.STATE -> {
                val saved=requireNotNull(snapshot)
                val label=accountLabel(saved.status.account)
                demand(label.isNotBlank() && label.length<=80,VaultError.INVALID)
                line(str(R.string.entry_prep_account,label))
                if(uncertain)line(str(R.string.entry_prep_uncertain))
                line(when(saved.status.stage) {
                    null -> str(R.string.entry_prep_device_none)
                    DeviceEnrollment.STAGE_CREATED,DeviceEnrollment.STAGE_DEVICE_PUBLISHED -> str(R.string.entry_prep_device_partial)
                    DeviceEnrollment.STAGE_KEYS_PUBLISHED -> str(R.string.entry_prep_device_saved)
                    DeviceEnrollment.STAGE_REVOKED -> str(R.string.entry_prep_device_revoked)
                    else -> throw VaultException(VaultError.CORRUPT)
                })
                val toRegister=saved.status.stage==null || saved.status.stage==DeviceEnrollment.STAGE_CREATED || saved.status.stage==DeviceEnrollment.STAGE_DEVICE_PUBLISHED || (finishNative!=null && saved.status.stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED)
                // Point 70 (2026-10-14): said only while the registration is still to be done, next to its button.
                if(toRegister) {
                    line(str(R.string.entry_prep_v2_off))
                    action(if(saved.status.stage==null)str(R.string.entry_prep_register) else str(R.string.entry_prep_continue),::register)
                }
                action(str(R.string.entry_prep_refresh),::read)
            }
            Page.ERROR -> if(outdated) {
                line(str(R.string.no_page_update_title));line(str(R.string.no_page_update_text))
                if(com.skammessenger.Store.play(content.context))action(str(R.string.no_page_update_play)) {
                    runCatching { content.context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse(com.skammessenger.NativeLegal.PLAY_URL)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            } else {
                line(str(if(offline)R.string.entry_prep_offline else R.string.entry_prep_error))
                action(str(R.string.entry_prep_refresh),::read)
                if(finishNative!=null)scheduleRetry()
            }
            Page.CLOSED -> Unit
        }
        // Closing an unregistered account only led back here: the host can't open it. It ends SKAM; the next start retries.
        if(next==Page.ERROR && finishNative!=null)action(str(R.string.entry_prep_close_app)) { close();(content.context as? android.app.Activity)?.finishAffinity() }
        else action(str(R.string.entry_close),::close)
    }
    /** While the error shows, the registration is tried again by itself (5, 10, 20, then every 30 s); a tap or a page change cancels it. */
    private fun scheduleRetry() {
        val ticket=generation;val delay=retryDelay;retryDelay=minOf(retryDelay*2,RETRY_LAST_MS)
        main.postDelayed({ if(visible() && page==Page.ERROR && generation==ticket)read() },delay)
    }
    private fun accept(saved:Snapshot) {
        val status=saved.status
        val scope=status.account to status.namespace
        demand(bound==null || bound==scope,VaultError.STALE)
        demand(status.stage in setOf(null,DeviceEnrollment.STAGE_CREATED,DeviceEnrollment.STAGE_DEVICE_PUBLISHED,DeviceEnrollment.STAGE_KEYS_PUBLISHED,DeviceEnrollment.STAGE_REVOKED),VaultError.CORRUPT)
        if(status.stage==null)demand(device==null && status.device==null && status.epoch==null,VaultError.CORRUPT)
        else {
            demand(!status.device.isNullOrBlank() && status.epoch!=null && status.epoch>=1,VaultError.CORRUPT)
            val current=status.device!! to status.epoch!!
            demand(device==null || device==current,VaultError.STALE);device=current
        }
        bound=scope;snapshot=saved
    }
    private fun read() {
        onUi();if(!visible() || page==Page.READING || page==Page.ENROLLING)return
        refresh(false)
    }
    private fun autoRegisterNeeded(saved:Snapshot):Boolean {
        val stage=saved.status.stage
        return stage==null || stage==DeviceEnrollment.STAGE_CREATED || stage==DeviceEnrollment.STAGE_DEVICE_PUBLISHED ||
            (finishNative!=null && stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED)
    }
    private fun register() {
        onUi();if(!visible() || page!=Page.STATE)return
        val stage=snapshot?.status?.stage
        if(stage!=null && stage!=DeviceEnrollment.STAGE_CREATED && stage!=DeviceEnrollment.STAGE_DEVICE_PUBLISHED &&
            !(stage==DeviceEnrollment.STAGE_KEYS_PUBLISHED && finishNative!=null))return
        refresh(true)
    }
    private fun refresh(register:Boolean) {
        val ticket=++generation;val expected=bound;outdated=false;render(if(register)Page.ENROLLING else Page.READING)
        try { worker.execute {
            var failed=false
            val native=finishNative
            if(register && native!=null) {
                // The preparation is consumed either way: no readback follows.
                // S23 2026-11-13: a transfer's registration failed here with nothing in the log; its kind is logged now (no data).
                var link=false;var old=false
                val finished=try { demand(visible(),VaultError.LOCKED);native(::visible);true } catch(error:Exception) {
                    link=error is com.skammessenger.ratchet.DmV2TransportFailure
                    old=(error as? NetPlugin.NativeAuthenticationFailure)?.publicCode=="CLIENT_UPDATE_REQUIRED"
                    android.util.Log.w("SKAM","preparation: registration failed: "+error.javaClass.simpleName+" "+((error as? VaultException)?.code ?: "")+
                        // A transport failure carries only its fixed words (or the server's refusal text), never data.
                        ((error as? com.skammessenger.ratchet.DmV2TransportFailure)?.message?.take(80)?.let { " ($it)" } ?: "")+
                        // Where it stopped: the first frames of SKAM's own code (names only).
                        " at "+error.stackTrace.filter { it.className.startsWith("com.skammessenger") }.take(4).joinToString(" < ") { it.className.substringAfterLast('.')+"."+it.methodName+":"+it.lineNumber });false }
                main.post {
                    if(!visible() || generation!=ticket)return@post
                    if(finished)close() else {uncertain=true;offline=link;outdated=old;snapshot=null;render(Page.ERROR)}
                }
                return@execute
            }
            if(register)try {
                demand(visible(),VaultError.LOCKED)
                val result=enroll(::visible)
                demand(expected==null || expected==(result.account to result.namespace),VaultError.STALE)
            } catch(error:Exception) { failed=true
                android.util.Log.w("SKAM","preparation: enrolment failed: "+error.javaClass.simpleName+" "+((error as? VaultException)?.code ?: "")) }
            val result=runCatching { demand(visible(),VaultError.LOCKED);readSnapshot().also { demand(visible(),VaultError.LOCKED) } }
            main.post {
                if(!visible() || generation!=ticket)return@post
                if(register)uncertain=failed
                result.fold({ saved -> try {
                    accept(saved)
                    // «Подготовка аккаунта» has nothing to tap - when the device still needs registering and
                    // the host can run it, register automatically and close on success (the buttons appear only on an error).
                    if(!register && finishNative!=null && autoRegisterNeeded(saved)) { render(Page.STATE);register() } else render(Page.STATE)
                } catch(_:Exception) { snapshot=null;render(Page.ERROR) } },{
                    snapshot=null;render(Page.ERROR)
                })
            }
        } } catch(_:Exception) { snapshot=null;render(Page.ERROR) }
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        main.post {
            generation++;page=Page.CLOSED
            val listener=subscription;subscription=null
            val navigation=back;back=null;val callback=onDismiss;onDismiss=null
            snapshot=null;bound=null;device=null
            listOf<()->Unit>({ main.removeCallbacksAndMessages(null) },{ content.removeAllViews() },{ view.removeAllViews() },
                { lifecycle.removeObserver(observer) },{ listener?.close() },{ navigation?.remove() },
                { worker.shutdown() },{ callback?.invoke() }).forEach { try { it() } catch(_:Throwable) { } }
        }
    }
    companion object {
        private const val RETRY_FIRST_MS=5_000L
        private const val RETRY_LAST_MS=30_000L
        fun attach(activity:ComponentActivity,preparation:NativeAccountPreparation,net:NetPlugin,
                   accountLabel:(HistoryAccount)->String,onDismiss:()->Unit,ownerActive:()->Boolean={true},
                   finishNative:((()->Boolean)->Unit)?=null,creating:Boolean=false):NativeAccountPreparationScreen {
            demand(Looper.myLooper()==Looper.getMainLooper(),VaultError.UNAVAILABLE)
            demand(com.skammessenger.ScreenCapturePolicy.asChosen(activity),VaultError.UNAVAILABLE)
            return NativeAccountPreparationScreen(activity,activity.lifecycle,{
                val before=preparation.status();val after=preparation.status()
                demand(before.account==after.account && before.namespace==after.namespace,VaultError.STALE);Snapshot(after)
            },{ active -> preparation.enroll(net,active) },accountLabel,preparation::onOwnerRevoked,ownerActive,onDismiss,finishNative,creating).also { screen ->
                val callback=object:OnBackPressedCallback(true) { override fun handleOnBackPressed()=screen.close() }
                screen.back=callback
                try { activity.onBackPressedDispatcher.addCallback(activity,callback) }
                catch(error:Exception) { screen.close();throw error }
            }
        }
        internal fun fixture(context:Context,lifecycle:Lifecycle,read:()->Snapshot,
                             enroll:((()->Boolean)->NativeAccountPreparation.Status),
                             label:(HistoryAccount)->String,onDismiss:()->Unit,
                             subscribe:((()->Unit)->Closeable)={ Closeable {} },ownerActive:()->Boolean={true}):NativeAccountPreparationScreen =
            NativeAccountPreparationScreen(context,lifecycle,read,enroll,label,subscribe,ownerActive,onDismiss)
    }
}
