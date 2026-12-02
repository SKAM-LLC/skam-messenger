package com.skammessenger

import com.skammessenger.host.*

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.skammessenger.host.JSObject
import com.skammessenger.host.ModuleCall
import org.json.JSONObject
import com.skammessenger.history.NativeAccountEntryAsyncCalls
import com.skammessenger.history.NativeAccountEntryNativeTextCall
import com.skammessenger.history.NativeAccountEntryNetCall
import com.skammessenger.history.NativeReconnectPolicy
import com.skammessenger.history.NativeSignedOut
import com.skammessenger.history.SignInRefusal
import com.skammessenger.history.VaultError
import com.skammessenger.history.VaultException
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** The app without the page. It was a QA switch while it was
 * built, and a start it could not carry was lent to the page. There is no
 * page any more - [NativeSession] carries every start. */
internal object NativeSessionSwitch {
    @Suppress("UNUSED_PARAMETER")
    fun on(context:Context)=true
    /** The session without the page carries this process's start. */
    fun runs(context:Context)=on(context)
}

/** The tab bar's place and buttons as the page's #bottom-nav draws them, without the page: the no-page session's, and the
 * native start's (S1) until the page answers. Main thread. */
internal object NativeTabsLayout {
    private const val PREFS="skam-tabs-layout"
    /** The window's size in pixels: a kept layout is only for the same one (the Fold5's two screens differ). */
    private fun size(view:android.view.View)="${view.width}x${view.height}"
    /** The page's own tab bar and list bottom, kept for the next native start (S1) on this window size: its place, its
     * buttons' names and the list's bottom share - the page's interface zoom makes them differ from [mirror]'s numbers.
     * Nothing of an account: the names are the app's own words. Written only when they change. */
    fun keep(context:android.content.Context,view:android.view.View?,mirror:JSONObject?,bottom:Float?) {
        val v=view?.takeIf { it.width>0 && it.height>0 } ?: return
        val prefs=context.getSharedPreferences(PREFS,android.content.Context.MODE_PRIVATE)
        val edit=prefs.edit();var changed=false
        if(prefs.getString("size",null)!=size(v)) { edit.clear().putString("size",size(v));changed=true }
        mirror?.let { m -> val kept=JSONObject().put("items",m.optJSONArray("items") ?: org.json.JSONArray()).put("at",m.optJSONObject("at") ?: JSONObject()).toString()
            if(changed || prefs.getString("tabs",null)!=kept) { edit.putString("tabs",kept);changed=true } }
        bottom?.let { b -> if(changed || prefs.getFloat("bottom",-1f)!=b) { edit.putFloat("bottom",b);changed=true } }
        if(changed)edit.apply()
    }
    /** The kept tab bar with [active] lit, for this window size, or null. */
    fun keptMirror(context:android.content.Context,view:android.view.View?,active:String):JSONObject? {
        val v=view?.takeIf { it.width>0 && it.height>0 } ?: return null
        val prefs=context.getSharedPreferences(PREFS,android.content.Context.MODE_PRIVATE)
        if(prefs.getString("size",null)!=size(v))return null
        val kept=runCatching { JSONObject(prefs.getString("tabs",null) ?: return null) }.getOrNull() ?: return null
        if((kept.optJSONArray("items")?.length() ?: 0)==0 || kept.optJSONObject("at")==null)return null
        return kept.put("active",active).put("unread",0)
    }
    /** The kept list bottom share for this window size, or null. */
    fun keptBottom(context:android.content.Context,view:android.view.View?):Float? {
        val v=view?.takeIf { it.width>0 && it.height>0 } ?: return null
        val prefs=context.getSharedPreferences(PREFS,android.content.Context.MODE_PRIVATE)
        if(prefs.getString("size",null)!=size(v))return null
        return prefs.getFloat("bottom",-1f).takeIf { it in 0f..0.4f }
    }
    /** The share of the height the tab bar keeps (BAR_HIGH high, GAP_HIGH above the navigation bar, 6 more). */
    fun bottomShare(activity:android.app.Activity):Float {
        val root=activity.window?.decorView ?: return 0.12f
        val h=root.height.takeIf { it>0 } ?: return 0.12f
        val d=activity.resources.displayMetrics.density
        val inset=androidx.core.view.ViewCompat.getRootWindowInsets(root)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
        return (((if(compact(h/d))BAR_LOW+GAP_LOW+6f else BAR_HIGH+GAP_HIGH+6f)*d+inset)/h).coerceIn(0f,0.4f)
    }
    /** A window this low gets the bar's compact form -
     * lower, nearer the edge, icons only - so the list keeps its rows (the full bar took a quarter of the height). */
    fun compact(heightDp:Float)=heightDp in 1f..479f
    private const val BAR_LOW=50f
    /** The bar about a fifth thinner (64 before) and 4 mm lower (26 above the navigation bar before). */
    private const val BAR_HIGH=51f
    private const val GAP_HIGH=1f
    private const val GAP_LOW=8f
    /** The tab bar as the page's #bottom-nav draws it (native-chat-list.js tabsMirror), for NativeTabBar; [active] lit. */
    fun mirror(activity:android.app.Activity,view:android.view.View?,active:String,wallet:Boolean):JSONObject? {
        val v=view?.takeIf { it.width>0 } ?: return null
        val d=activity.resources.displayMetrics.density
        val vw=v.width/d;val vh=v.height/d
        val insets=androidx.core.view.ViewCompat.getRootWindowInsets(v)
        val inset=(insets?.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0)/d
        // A camera cutout or the navigation buttons on a side (landscape): the bar keeps clear of them, as the list does.
        val sides=insets?.getInsetsIgnoringVisibility(androidx.core.view.WindowInsetsCompat.Type.systemBars() or androidx.core.view.WindowInsetsCompat.Type.displayCutout())
        val left=(sides?.left ?: 0)/d;val right=(sides?.right ?: 0)/d
        val low=compact(vh);val h=if(low)BAR_LOW else BAR_HIGH;val gap=if(low)GAP_LOW else GAP_HIGH
        val items=org.json.JSONArray()
        for((id,label) in listOfNotNull("chats" to R.string.chats_title,"contacts" to R.string.contacts_title,("wallet" to R.string.wa_wallet).takeIf { wallet },"settings" to R.string.settings_title))
            items.put(JSONObject().put("id",id).put("label",activity.getString(label)))
        return JSONObject().put("active",active).put("unread",0).put("items",items)
            .put("at",JSONObject().put("x",20+left).put("y",vh-inset-gap-h).put("w",vw-40-left-right).put("h",h).put("vw",vw)
                .put("left",left).put("compact",low))
    }
}

/** The private modules' calls, made natively: each goes through the same typed route the page's went (the native entry's
 * admission, its Work and the module's own checks) and its answer comes back here.
 * Main thread. */
internal class NativeSessionCalls(private val activity:MainActivity) {
    private val main=Handler(Looper.getMainLooper())
    private val page get()=activity.nativeEntryPage
    private val textCalls by lazy { NativeAccountEntryAsyncCalls<JSObject>(page) }
    private val netCalls by lazy { NativeAccountEntryAsyncCalls<JSObject>(page) }
    private val worker=Executors.newSingleThreadExecutor { r -> Thread(r,"skam-session-calls").apply { isDaemon=true } }
    private var seq=0L

    /** NativeText's [method] named in Kotlin (docs/json-wire-plan-2026-11-24.md): the same call, Work, admission and one
     * answer on Main the old named calls had, without a method looked up by name or a request in JSON - [run] gets the plugin and the
     * call and starts the method itself. [done] once, on Main. */
    fun direct(method:String,run:(NativeTextPlugin,NativeAccountEntryNativeTextCall)->Unit,done:(Result<JSObject>)->Unit) {
        check(Looper.myLooper()==Looper.getMainLooper())
        val once=AtomicBoolean(false)
        val answer={ r:Result<JSObject> -> if(once.compareAndSet(false,true)) {
            if(Looper.myLooper()==Looper.getMainLooper())done(r) else main.post { done(r) } } }
        try {
            val plugin=activity.module(NativeTextPlugin::class.java) ?: throw VaultException(VaultError.UNAVAILABLE)
            val epoch=page.pageEpoch()
            val current={ page.pageEpoch()==epoch }
            val write={ r:Result<JSObject>,completion:com.skammessenger.history.NativeAccountEntryPrivateCalls.Completion ->
                try { answer(r) } finally { completion.finish() } }
            val unanswered={ answer(Result.failure(VaultException(VaultError.UNAVAILABLE))) }
            val c=NativeAccountEntryNativeTextCall.create("skam-native-${++seq}",method,JSObject(),textCalls,current,write,unanswered)
            worker.execute { runOn({ r -> c.invoke(r) },{ c.cancelQueued() },unanswered) { run(plugin,c) } }
        } catch(error:Throwable) { answer(Result.failure(error)) }
    }
    /** Net's [method] named in Kotlin: [direct]'s twin - the same NativeAccountEntryNetCall, Work, admission and one answer
     * on Main, without a method looked up by name or a request in JSON. [done] once, on Main. */
    fun netDirect(method:String,run:(NetPlugin,com.skammessenger.history.NativeAccountEntryNetCall)->Unit,done:(Result<JSObject>)->Unit) {
        check(Looper.myLooper()==Looper.getMainLooper())
        val once=AtomicBoolean(false)
        val answer={ r:Result<JSObject> -> if(once.compareAndSet(false,true)) {
            if(Looper.myLooper()==Looper.getMainLooper())done(r) else main.post { done(r) } } }
        try {
            val plugin=activity.module(NetPlugin::class.java) ?: throw VaultException(VaultError.UNAVAILABLE)
            val epoch=page.pageEpoch()
            val current={ page.pageEpoch()==epoch }
            val write={ r:Result<JSObject>,completion:com.skammessenger.history.NativeAccountEntryPrivateCalls.Completion ->
                try { answer(r) } finally { completion.finish() } }
            val unanswered={ answer(Result.failure(VaultException(VaultError.UNAVAILABLE))) }
            val c=NativeAccountEntryNetCall.create("skam-native-${++seq}",method,JSObject(),netCalls,current,write,unanswered)
            worker.execute { runOn({ r -> c.invoke(r) },{ c.cancelQueued() },unanswered) { run(plugin,c) } }
        } catch(error:Throwable) { answer(Result.failure(error)) }
    }
    /** Net's kept events let go (Net.startEvents named in Kotlin), on this worker after the calls before it. */
    fun startEvents() {
        val net=activity.module(NetPlugin::class.java) ?: return
        // Only for the entry it was asked for (review 2026-11-24): a lock or another open in between and it does not let go.
        val epoch=page.pageEpoch()
        runCatching { worker.execute { if(page.pageEpoch()==epoch)runCatching { net.startEventsDirect() } } }
    }
    /** On the calls' worker (never Main, as Capacitor's own plugin thread): the method under its Work. */
    private fun runOn(invoke:(Runnable)->Boolean,cancel:()->Unit,unanswered:()->Unit,body:()->Unit) {
        val ran=runCatching { invoke(Runnable { body() }) }.getOrDefault(false)
        if(!ran) { runCatching { cancel() };unanswered() }
    }
    fun close() { worker.shutdownNow() }
}

/** The app's start and its account's session without the page: what app.js, connection.js and
 * native-chat-list.js did - the start's route, the open, the sign-in, the tab screens - natively, through the same typed
 * calls the page made. A start it cannot carry is said, and SKAM starts again when the person asks. Main. */
internal class NativeSession(private val activity:MainActivity,private val text:NativeTextPlugin) {
    private val calls=NativeSessionCalls(activity)
    private val main=Handler(Looper.getMainLooper())
    private var closed=false
    /** The open account's entry: its ticket, its account and its server's origin. */
    var ticket:String?=null; private set
    var me:String?=null; private set
    private var server:String?=null
    /** The tab shown now: chats, contacts or settings. */
    var tab="chats"; private set

    companion object {
        /** The preferences that keep whether the card «Вход по отпечатку» was answered on this phone. */
        private const val FINGER_OFFER="skam_finger_offer"
        /** The account that chose the fingerprint with its new PIN («Отпечаток и ПИН-код» from no code): turned on at its own next
         * opening only (review 2026-11-10: kept for whichever account opened next, a hidden account opened by its code got it -
         * and its start then differed, which told it apart). */
        @Volatile var fingerNext:String?=null
        /** The account whose wallet asked for its new PIN: opened next by
         * that person (its PIN or SKAM fingerprint at the start pad), the wallet counts as opened and asks no PIN again. */
        @Volatile var walletNext:String?=null
        /** walletNext's account once it opened by its person: its wallet opens by itself as its tab bar comes. */
        @Volatile var walletOpenNext:String?=null
        /** The account whose recovery phrase asked for its new PIN, and the
         * same account once it opened by its person: its words open by themselves as its tab bar comes. */
        @Volatile var phraseNext:String?=null
        @Volatile var phraseOpenNext:String?=null
    }
    /** This session's account was opened at the start pad by its person (PIN or SKAM fingerprint), not by the device alone. */
    private var openedByPerson=false
    /** The account is open and this session still runs. */
    val live get()=!closed && ticket!=null
    /** A typed call that takes no entry (the code pad, the codes' drop, the status), named in Kotlin (docs/json-wire-plan-2026-11-24.md). */
    fun freeDirect(method:String,run:(NativeTextPlugin,NativeAccountEntryNativeTextCall)->Unit,done:(Result<JSObject>)->Unit)=calls.direct(method,run,done)
    /** A native screen's step on the open entry (docs/json-wire-plan-2026-11-24.md): [start] gets the plugin, the call and this
     * session's ticket and starts the method itself; [done] on Main. */
    fun entryDirect(method:String,start:(NativeTextPlugin,NativeAccountEntryNativeTextCall,String)->Unit,done:(Result<JSObject>)->Unit) {
        val t=ticket ?: run { done(Result.failure(IllegalStateException("no entry")));return }
        calls.direct(method,{ p,c -> start(p,c,t) },done)
    }
    /** The open being asked for at the pad (its request ends with the session if nothing opened). */
    private var requestId:String?=null
    /** The session's own window - the terms, the forced update, the suspended account: one at a time, gone with the session. */
    private var notice:android.app.Dialog?=null
    /** The terms are being asked: the same question is never put over itself. */
    private var termsUp=false
    /** The tabs are shown ([signedIn] ran). A line that closes before that - the terms still up - is only remembered. */
    private var entered=false
    private var lostEarly=false
    /** An account with a code opens with no page too - the app's own pad, its
     * fingerprint prompt and the recovery phrase (OpenSteps, as the native start's), then the same sign-in as the device account. */
    private val steps=OpenSteps(activity,text,calls,object:OpenSteps.Host {
        override fun live()=!closed && ticket==null
        override fun asking(requestId:String) { this@NativeSession.requestId=requestId }
        override fun opened(o:JSONObject,byPerson:Boolean) {
            requestId=null;ticket=o.optString("ticket");me=o.optString("pubkey");server=o.optString("server");openedByPerson=byPerson
            log("opened at the pad");signIn() }
        override fun giveBack(why:String)=this@NativeSession.giveBack(why)
        override fun padCancelled()=this@NativeSession.padCancelled()
    })
    /** A phone with no visible account is this session's too - the welcome, a new account, a
     * restore and «Войти по коду» with no page (NativeSessionWelcome). */
    private val welcome=NativeSessionWelcome(activity,text,calls,object:NativeSessionWelcome.Host {
        override fun live()=!closed && ticket==null
        override fun byCode()=this@NativeSession.byCode()
        override fun giveBack(why:String)=this@NativeSession.giveBack(why)
    })
    /** The native first setup took the page (NativeTextPlugin.cancelForNativeEntry): the welcome's call was heard. */
    fun entryTaken() { if(!closed)welcome.entryTaken() }
    /** The pad this session shows (NativeTextPlugin typedOpenPad routes its keys here, never to a page). */
    val pad=object:NativeTextPlugin.PadOwner {
        override val pageEpoch get()=-1L
        override fun owns(id:String)=!closed && steps.padRequest==id
        override fun padAction(kind:String)=steps.padAction(kind)
    }

    private fun log(line:String) { android.util.Log.w("SKAM","session: $line") }
    /** SKAM in front: resumed, the screen on and not under the lock screen (the vault opens a device only then). */
    private fun inFront():Boolean {
        if(activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))return false
        val power=activity.getSystemService(android.os.PowerManager::class.java)
        val keyguard=activity.getSystemService(android.app.KeyguardManager::class.java)
        return power?.isInteractive==true && keyguard?.isKeyguardLocked!=true
    }
    private var frontWait:androidx.lifecycle.LifecycleEventObserver?=null
    /** [then] once SKAM is back in front (its next resume). S23 2026-11-13: an entry released as SKAM was being left started
     * the session in the background, the vault refused the device open there (LOCKED, «only in front») and the start ended in
     * «Не удалось открыть» - the page used to start only when shown. Main. */
    private fun whenInFront(then:()->Unit) {
        dropOpenWait()
        val wait=androidx.lifecycle.LifecycleEventObserver { _,event ->
            if(event!=androidx.lifecycle.Lifecycle.Event.ON_RESUME)return@LifecycleEventObserver
            frontWait?.let { activity.lifecycle.removeObserver(it) };frontWait=null
            main.post { if(!closed)then() }
        }
        frontWait=wait;activity.lifecycle.addObserver(wait)
    }
    private var unlockWait:android.content.BroadcastReceiver?=null
    /** [then] once the phone is open with SKAM shown again: a resume after a pause (one already under way when this is asked
     * does not count - a lifecycle observer gets the current state at once, which would only ask the locked vault again), or
     * Android's «user present» when the lock goes without SKAM pausing. Whichever comes first, once. Main. */
    private fun whenOpenAgain(then:()->Unit) {
        dropOpenWait()
        var paused=!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        var done=false
        fun fire() { if(done)return;done=true;dropOpenWait();main.post { if(!closed)then() } }
        val wait=androidx.lifecycle.LifecycleEventObserver { _,event ->
            if(event==androidx.lifecycle.Lifecycle.Event.ON_PAUSE)paused=true
            else if(event==androidx.lifecycle.Lifecycle.Event.ON_RESUME && paused)fire()
        }
        val present=object:android.content.BroadcastReceiver() {
            override fun onReceive(context:android.content.Context?,intent:android.content.Intent?) {
                if(activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))fire()
            }
        }
        frontWait=wait;activity.lifecycle.addObserver(wait)
        unlockWait=present
        runCatching { androidx.core.content.ContextCompat.registerReceiver(activity,present,
            android.content.IntentFilter(android.content.Intent.ACTION_USER_PRESENT),androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) }
    }
    private fun dropOpenWait() {
        frontWait?.let { runCatching { activity.lifecycle.removeObserver(it) } };frontWait=null
        unlockWait?.let { runCatching { activity.unregisterReceiver(it) } };unlockWait=null
    }
    private fun nonce()=com.skammessenger.ratchet.DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) })
    private fun code(error:Throwable?)=(error as? VaultException)?.code?.name ?: error?.javaClass?.simpleName ?: "?"
    private fun s(id:Int)=activity.getString(id)
    /** False when the window could not be shown (an activity on its way out): the caller says so instead of waiting for a
     * tap on a window nobody sees (review 2026-11-10). */
    private fun show(d:android.app.Dialog):Boolean { dropNotice();if(runCatching { d.show() }.isFailure)return false;notice=d;return true }
    private fun dropNotice() { notice?.let { runCatching { it.dismiss() } };notice=null;termsUp=false }

    fun start()=start(0)
    private fun start(tries:Int) {
        if(!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { log("start waits for SKAM in front");whenInFront { start() };return }
        log("start")
        calls.direct("capabilities",{ p,c -> p.capabilitiesDirect(c) }) { caps ->
            if(closed)return@direct
            // The page's own route (native-text.js entryRoute): the ordinary path, or the captured one with accounts stored. The
            // ordinary path is off for good (NativeDmBridgeWire.ORDINARY_AVAILABLE), so "available" alone always refused.
            val c=caps.getOrNull()
            // Fold5 2026-11-19: SKAM's window made anew at once (Samsung relaunches an app just updated) asked while the
            // window before still held its session - UNAVAILABLE for a moment, and «Не удалось открыть SKAM» came up. Asked
            // again a few times first.
            if(c==null && (caps.exceptionOrNull() as? VaultException)?.code==VaultError.UNAVAILABLE && tries<6) {
                log("capabilities busy, again");main.postDelayed({ if(!closed)start(tries+1) },400);return@direct }
            // The screen locked with SKAM open, the vault closed with it and the start ran
            // again at once - still locked, so LOCKED, and «Не удалось открыть SKAM» waited on the unlocked phone. A locked
            // phone is no failure: the start waits for SKAM in front on an open phone (a moment's lag after the unlock is
            // asked again a few times).
            if(c==null && (caps.exceptionOrNull() as? VaultException)?.code==VaultError.LOCKED) {
                if(!inFront()) { log("start waits for the phone to open");whenOpenAgain { start() };return@direct }
                if(tries<6) { log("capabilities locked in front, again");main.postDelayed({ if(!closed)start(tries+1) },500);return@direct }
            }
            if(c==null) { giveBack("capabilities "+code(caps.exceptionOrNull()));return@direct }
            // A vault with no account is the welcome's (a new account, a restore).
            status(0,c.optBoolean("available") || c.optBoolean("captured"))
        }
    }
    /** The start's status. A vault with no account gets an empty one - but only after the same read, the same two more tries
     * (app.js startStatus) and the same end when it fails. Review 2026-11-10: a failed read told a hidden account from none -
     * one lent the start to the page, the other opened the welcome. */
    private fun status(tries:Int,stored:Boolean) {
        calls.direct("unlockStatus",{ p,c -> p.unlockStatusDirect(c) }) { r ->
            if(closed)return@direct
            val read=r.getOrNull()
            if(read==null) {
                if(tries<2)main.postDelayed({ if(!closed)status(tries+1,stored) },700) else giveBack("status "+code(r.exceptionOrNull()))
                return@direct
            }
            route(if(stored)read else JSObject().put("device",false).put("accounts",org.json.JSONArray()),stored)
        }
    }
    /** Where the start goes (app.js's routing): the account opened without a code, the one account with a code at the pad, or -
     * with no visible account - the welcome. [stored]: the vault holds an account (the capabilities' route hint). */
    private fun route(status:JSObject,stored:Boolean) {
        val accounts=status.optJSONArray("accounts")?.length() ?: 0
        log("route device=${status.optBoolean("device")} accounts=$accounts signedOut=${status.opt("signedOut")!=null && status.opt("signedOut")!=JSONObject.NULL}")
        val signedOut=status.opt("signedOut")!=null && status.opt("signedOut")!=JSONObject.NULL
        // app.js: several visible accounts, or a card signed out of (an older version's single card is among the cards too), are
        // the accounts' start page.
        val cards=status.optJSONArray("accounts").let { a -> (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) } }
        if(cards.size>=2 || cards.any { it.optBoolean("signedOut") }) { accounts(cards,status);return }
        if(status.optBoolean("device") && accounts<=1 && !signedOut) { openDevice();return }
        if(NativeStartRoute.code(status)) {
            steps.padWait=(status.opt("waitMs") as? Number)?.toLong()?.coerceIn(0L,86_400_000L) ?: 0L
            steps.bioOn=status.optBoolean("biometric");steps.earlyFirst=true // a code typed at the app's start goes on
            if(steps.bioOn)steps.prompt() else steps.pad();return
        }
        // No visible account: the welcome. With [stored] an account is there all the same (a hidden one alone) - the page's
        // besideHidden; nothing of it is logged, and the line above is an empty phone's.
        if(accounts==0 && !signedOut && !status.optBoolean("device")) { welcome.open(stored);return }
        // Review 2026-11-09: «has a code» only where a visible account has one; no visible account (none, or only a hidden one)
        // gets the words of an empty phone, so nothing hints at a hidden account.
        giveBack("route not native yet",if(signedOut)"signed-out" else if(accounts>1)"accounts" else if(accounts==1)"code" else "none")
    }
    /** The accounts on this phone as cards
     * (NativeAccountsStartScreen) - several visible accounts, or one signed out of in an older version. A card opens its account
     * without a code or at the pad (its fingerprint first when on); «Войти по коду» opens the account whose code is typed (a
     * hidden one's too, as on the page). Back from the pad brings the cards again. An account signed out of passes its
     * confirmSignIn before the sign-in (no SKAM password any more: the old mark is cleared). */
    private var picker:java.io.Closeable?=null
    private var pickerState:JSONObject?=null
    private var pickerCards:List<JSONObject> = emptyList()
    private var pickerOpen:(JSONObject)->Unit={}
    /** The account being opened came from the cards: it confirms its sign-in first, and the pad's «Отмена» brings the cards. */
    private var fromCards=false
    /** A card or «Войти по коду» was tapped: nothing else is taken until the cards come back (review 2026-11-12: a slow
     * status read let a second tap start another open). */
    private var pickerBusy=false
    private fun accounts(list:List<JSONObject>,status:JSObject) {
        val shown=list.take(3)
        val cards=org.json.JSONArray()
        for(a in shown)cards.put(JSONObject().put("id",a.optString("id")).put("name",a.optString("name").ifEmpty { "SKAM" })
            .put("handle",a.optString("handle")).put("out",a.optBoolean("signedOut")))
        pickerState=JSONObject().put("screen","accounts").put("add",false).put("byCode",true).put("cards",cards)
        pickerCards=shown
        pickerOpen={ a ->
            fromCards=true;hidePicker()
            // The card's own way in (app.js: card.device ?? (one card && the phone's own)).
            val viaDevice=if(a.has("device"))a.optBoolean("device") else shown.size<2 && status.optBoolean("device")
            if(viaDevice)openDevice() else calls.direct("unlockStatus",{ p,c -> p.unlockStatusDirect(c) }) { r ->
                // The pad's pause and fingerprint read again now: a cancel and a later tap get today's, as «Войти по коду» does.
                if(closed || ticket!=null)return@direct
                val now=r.getOrNull()
                steps.cancelable=true;steps.earlyFirst=false;steps.message=null;steps.deviceWays=false;steps.noFinger=false
                steps.padWait=(now?.opt("waitMs") as? Number)?.toLong()?.coerceIn(0L,86_400_000L) ?: 0L
                steps.bioOn=now?.optBoolean("biometric") ?: false
                if(steps.bioOn)steps.prompt() else steps.pad()
            }
        }
        showPicker()
    }
    private fun showPicker() {
        val state=pickerState ?: return
        if(closed || ticket!=null)return
        picker?.close();pickerBusy=false
        // The start's look under it goes, as under the welcome (the code-less account's kept chat list).
        runCatching { text.sessionWelcomeOpens() }
        // A window that cannot show is never waited for (the welcome's rule): the start goes to the page.
        picker=runCatching { com.skammessenger.history.NativeAccountsStartScreen.show(activity,state,{ kind,data ->
            if(closed || ticket!=null || pickerBusy || codeAsked)return@show
            when(kind) {
                "open" -> pickerCards.getOrNull(data.optInt("index",-1))?.let { pickerBusy=true;pickerOpen(it) }
                "byCode" -> { pickerBusy=true;fromCards=true;hidePicker();byCode() }
            }
        }) { picker=null } }.getOrNull() ?: run { giveBack("accounts window");return }
    }
    private fun hidePicker() { val p=picker;picker=null;runCatching { p?.close() } }
    /** app.js afterUnlock, after the sign-in: an account opened from the cards confirms it (an older version's «вышел» mark
     * cleared). */
    private fun confirmed(then:()->Unit) {
        val t=ticket ?: return
        if(!fromCards) { then();return }
        calls.direct("confirmSignIn",{ p,c -> p.confirmSignInDirect(c,t) }) { r ->
            if(closed || ticket!=t)return@direct
            if(r.getOrNull()?.optBoolean("signedIn")==true)then() else giveBack("confirm sign-in "+code(r.exceptionOrNull()))
        }
    }
    private var codeAsked=false
    private var stepsAsked=false
    /** «Войти по коду» on the welcome: the app's own pad, and the vault
     * picks the account by the code typed. Its pause is read first; «Отмена» brings the welcome again. */
    private fun byCode() {
        if(closed || ticket!=null || codeAsked)return
        codeAsked=true
        calls.direct("unlockStatus",{ p,c -> p.unlockStatusDirect(c) }) { r ->
            codeAsked=false
            if(closed || ticket!=null)return@direct
            welcome.hide();hidePicker()
            steps.cancelable=true;steps.earlyFirst=false;steps.message=null;steps.bioOn=false;steps.deviceWays=false;steps.noFinger=true
            steps.padWait=(r.getOrNull()?.opt("waitMs") as? Number)?.toLong()?.coerceIn(0L,86_400_000L) ?: 0L
            steps.pad()
        }
    }
    private fun padCancelled() {
        if(closed || ticket!=null)return
        val id=requestId;requestId=null;runCatching { text.releaseStartEntry(null,id) };steps.releaseKept(id)
        steps.message=null;steps.cancelable=false;steps.noFinger=false
        if(pickerState!=null) { fromCards=false;showPicker() } else welcome.back()
    }
    private fun openDevice() {
        val openId=nonce()
        calls.direct("openDevice",{ p,c -> p.openDeviceDirect(c,openId) }) { r ->
            if(closed)return@direct
            r.onFailure { e ->
                // Refused only because SKAM is not in front (the vault's rule): tried again when it is.
                if(code(e)=="LOCKED" && !inFront()) { log("device open waits for SKAM in front");whenInFront { openDevice() };return@onFailure }
                giveBack("device open "+code(e)) }.onSuccess { o ->
                if(o.optString("phase")!="pending") { giveBack("device open phase "+o.optString("phase"));return@direct }
                ticket=o.optString("ticket");me=o.optString("pubkey");server=o.optString("server")
                signIn()
            }
        }
    }
    /** connection.js connectAndAuthOwned for a V2 entry: the line without dialing when allowed, otherwise the sign-in. */
    private fun signIn() {
        val t=ticket ?: return
        // A local start that failed once on this phone is not tried again (connection.js; LocalStart).
        if(LocalStart.off(activity)) { dialIn(t);return }
        calls.direct("openLocal",{ p,c -> p.openLocalDirect(c,t) }) { r ->
            if(closed)return@direct
            if(r.getOrNull()?.optBoolean("local")==true) { log("local");authenticate(offline=true,local=true);return@direct }
            dialIn(t)
        }
    }
    /** The server's line and its sign-in. */
    private fun dialIn(t:String) {
            val url=server ?: "" // read here on Main, as the request carried it (review 2026-11-24)
            calls.netDirect("connect",{ p,c -> p.connectDirect(c,url) }) { c ->
                if(closed)return@netDirect
                c.onSuccess { authenticate(offline=false,local=false) }.onFailure { e ->
                    val failure=e as? com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure
                    val code=failure?.code ?: code(e)
                    log("connect refused $code")
                    // No network: the vault opens anyway and the reconnection signs it in later.
                    if(failure?.code=="UNAVAILABLE") { authenticate(offline=true,local=false);return@onFailure }
                    val refusal=NativeReconnectPolicy.classify(code,failure?.publicMessage)
                    if(refusal==SignInRefusal.DELETED) { deletedHere(t,signedIn=false);return@onFailure }
                    // The forced update and the suspended account are said here (connection.js handleNativeLoginRefusal): the
                    // entry ends, nothing of the account opens behind the window, and the window stays.
                    if(say(refusal)) { endUnderNotice(t);return@onFailure }
                    giveBack("connect "+if(refusal==SignInRefusal.RETRY || refusal==SignInRefusal.LOCK)code else refusal.name.lowercase())
                }
            }
    }
    /** connection.js handleNativeLoginRefusal for an account deleted on the server (review 2026-11-13: the page did it). One
     * this phone asked to delete is erased now - its entry, opened without signing in, never signed in again
     * (eraseDeletedAccount; SKAM starts again after it). Otherwise nothing is erased: it is said plainly and the entry ends
     * under the notice. [signedIn]: found by a reconnection, the entry is open already. */
    private fun deletedHere(t:String,signedIn:Boolean) {
        log("account deleted on the server")
        val erase={ calls.direct("eraseDeletedAccount",{ p,c -> p.eraseDeletedDirect(c,t) }) { e -> if(!closed && e.isFailure)sayDeleted(t) } }
        if(signedIn) { erase();return }
        calls.direct("authenticate",{ p,c -> p.authenticateDirect(c,t) }) { a -> if(closed)return@direct;if(a.isSuccess)erase() else sayDeleted(t) }
    }
    /** Another device of the account removed this phone - the account is erased here at once, no screen and no
     * question, and SKAM starts again at its welcome. Only a removal the account's signed list proves comes here
     * (isDeviceRevoked); an unproven refusal is only said. */
    private fun revokedHere(t:String) {
        log("this phone was removed by another device: the account is erased here")
        // The erase restarts SKAM itself (or ends it, if it could not erase); its answer may be refused after the entry it ended
        // closed, so a refusal here is only logged - never «Не удалось открыть» flashing before the welcome.
        calls.direct("eraseRevokedNow",{ p,c -> p.eraseRevokedDirect(c,t) }) { r -> r.onFailure { log("revoked erase answered "+code(it)) } }
    }
    /** The server refuses this phone but nothing proves the removal (review 2026-10-15, M2): said, never an erase offered. */
    private fun sayRevokedUnconfirmed(t:String) {
        val d=NativeNotice.build(activity,s(R.string.no_page_revoked_unconfirmed),emptyList(),emptyList(),null,emptyList()) { _,_ -> }
        if(show(d))endUnderNotice(t) else giveBack("revoked unconfirmed")
    }
    private fun sayDeleted(t:String) {
        val d=NativeNotice.build(activity,s(R.string.no_page_deleted_title),listOf(s(R.string.no_page_deleted_text)),emptyList(),null,emptyList()) { _,_ -> }
        if(show(d))endUnderNotice(t) else giveBack("deleted")
    }
    private fun authenticate(offline:Boolean,local:Boolean) {
        val t=ticket ?: return
        calls.direct("authenticate",{ p,c -> p.authenticateDirect(c,t) }) { r ->
            if(closed)return@direct
            r.onFailure { e ->
                // S23 2026-11-13 (a phone removed from the Fold): «Не удалось открыть» at every start - the page offered the erase.
                if(isDeviceRevoked(e)) { revokedHere(t);return@onFailure }
                if(isDeviceRevokedUnconfirmed(e)) { sayRevokedUnconfirmed(t);return@onFailure }
                if(local)LocalStart.failed(activity);giveBack("authenticate "+code(e)) }.onSuccess {
                // Signed in online: the terms before the app is entered; offline they wait for the first reconnection
                // (connection.js did the same). An account opened from the cards confirms its sign-in first (app.js afterUnlock,
                // after the connection: the vault answers it for a signed-in entry only).
                if(!offline)watchLine(t)
                confirmed { if(offline)signedIn(offline,local) else terms { signedIn(false,local) } }
            }
        }
    }
    /** The terms (legal.js ensureLegalAcceptance and recordLegalAcceptance): asked once per phone and version - never when the
     * page already has the answer - and told to the server after every online sign-in. [then] runs once they are accepted, at
     * once when nothing is asked. The window has no «Отмена»: it stays until accepted, as the forced update's does. Known
     * limit: a server that REQUIRES the terms (policyRequired) refuses what is asked of it before a fresh acceptance arrives;
     * production only records them. */
    private fun terms(tries:Int=0,then:()->Unit) {
        if(closed)return
        if(NativeLegal.accepted(activity)) { tellTerms();then();return }
        // The page's own answer is read at its load: a moment for it, so nobody who accepted on the page is asked again.
        if(PageFlags.readAt==0L && tries<8) { main.postDelayed({ terms(tries+1,then) },300);return }
        if(termsUp)return
        val d=NativeNotice.build(activity,s(R.string.no_page_terms_title),emptyList(),
            listOf(s(R.string.welcome_terms) to NativeLegal.TERMS,s(R.string.welcome_privacy) to NativeLegal.PRIVACY),s(R.string.welcome_consent),
            listOf(NativeNotice.Button("accept",s(R.string.no_page_terms_accept),needsCheck=true))) { dialog,_ ->
            if(closed)return@build
            NativeLegal.accept(activity)
            termsUp=false;if(notice===dialog)notice=null
            runCatching { dialog.dismiss() }
            tellTerms();then()
        }
        if(show(d))termsUp=true else giveBack("terms window")
    }
    /** The acceptance told to the server (accept_policy), off Main; a line that is not signed in tells it at the next sign-in. */
    private fun tellTerms() {
        val owner=me ?: return
        Thread({ runCatching { text.sessionNet().requestNative(owner,JSONObject().put("t","accept_policy").put("version",NativeLegal.VERSION).put("consent",true)) }
            .onFailure { log("terms not told: "+it.javaClass.simpleName) } },"skam-terms").apply { isDaemon=true }.start()
    }
    /** A deletion code the server sent this suspended account before its refusal (server/deletion-requests.js): the
     * account can still delete itself on the site. */
    private fun suspendedDeletionCode():String? {
        val m=runCatching { text.sessionNet().deletionCodeWaiting }.getOrNull() ?: return null
        val code=m.optString("code").takeIf { it.matches(Regex("^[0-9]{6}$")) } ?: return null
        if(m.optLong("until",0L)<=System.currentTimeMillis())return null
        return activity.getString(R.string.system_delete_code,code)
    }
    /** The refusals said in a window that stays (connection.js handleNativeLoginRefusal: app-updates.js showUpdateRequired,
     * showAccountSuspended); true when shown. The forced update only in the Google Play build: the site build's updater is the
     * page's, so its start goes to the page. */
    private fun say(refusal:SignInRefusal):Boolean {
        val d=when {
            refusal==SignInRefusal.UPDATE && Store.play(activity) -> NativeNotice.build(activity,s(R.string.no_page_update_title),
                listOf(s(R.string.no_page_update_text)),listOf(s(R.string.no_page_update_play) to NativeLegal.PLAY_URL),null,emptyList()) { _,_ -> }
            refusal==SignInRefusal.SUSPENDED -> { val why=runCatching { text.sessionNet().restrictionLast }.getOrNull()?.second?.takeIf { it.optString("level")=="full" }
                NativeNotice.build(activity,s(R.string.no_page_suspended_title),
                    listOf(s(R.string.no_page_suspended_text))+com.skammessenger.chats.Restriction.facts(activity,why?.optString("reason")?.takeIf { !why.isNull("reason") && it.isNotEmpty() },
                        why?.optLong("since") ?: 0L,why?.takeIf { !it.isNull("until") }?.optLong("until") ?: 0L)+listOf(s(R.string.no_page_suspended_kept))+listOfNotNull(suspendedDeletionCode()),
                    listOf(s(R.string.restricted_appeal) to com.skammessenger.chats.Restriction.appealUrl(null)),null,emptyList()) { _,_ -> } }
            else -> return false
        }
        return show(d)
    }
    /** The first sign-in was refused under a window that stays: the entry ends and this session does nothing more (the
     * window goes with [close]). */
    private fun endUnderNotice(t:String) {
        closed=true;steps.dropPad();steps.detach();ticket=null
        runCatching { text.sessionNet().closedTap=null }
        runCatching { text.releaseStartEntry(t,null) }
    }
    /** The line closed: the reconnection signs it in again (connection.js onNativeDisconnect → reconnectLoop lost). Watched
     * from the first sign-in on - the terms may be up for a while before the tabs are. */
    private fun watchLine(t:String) {
        runCatching { text.sessionNet().closedTap={ reason -> main.post {
            if(closed || ticket!=t)return@post
            log("line closed: $reason")
            if(!entered) { lostEarly=true;return@post }
            calls.direct("reconnectLoop",{ p,c -> p.reconnectLostDirect(c,t) }) { r -> r.onFailure { log("reconnect "+code(it)) } }
        } } }
    }
    private fun signedIn(offline:Boolean,local:Boolean) {
        val t=ticket ?: return
        log("signed in offline=$offline local=$local")
        entered=true
        // The native call logic carries the calls (calls.js said "hello" when its switch was on): its signals natively. Said BEFORE the server's events start, so a call signal that comes at once (a cold start
        // from a call's push) is never flushed to a page that is not there. Server events are taken natively; the page's queue
        // is not kept waiting for a page that never listens.
        calls.direct("callLogic",{ p,c -> p.callHelloDirect(c,t) }) { r -> r.onFailure { log("calls "+code(it)) }
            if(!closed)calls.startEvents() }
        showTab("chats")
        text.showTabScreen(t,"tabs",true,0f) { }
        // A line opened without dialing, a first sign-in without a network, or a line that closed while the terms were up:
        // the reconnection signs it in (nativeLinkReady).
        if(offline || lostEarly) { lostEarly=false;calls.direct("reconnectLoop",{ p,c -> p.reconnectLostDirect(c,t) }) { r -> r.onFailure { log("reconnect "+code(it)) } } }
        // «Отпечаток и ПИН-код» chosen with no code: the PIN is on now, the fingerprint asks once (setFingerprint after the code).
        if(fingerNext!=null && fingerNext==me) { fingerNext=null;calls.direct("setBiometric",{ p,c -> p.setBiometricDirect(c,t,true) }) { r -> r.onFailure { log("finger "+code(it)) } } }
        // No fingerprint key on a pad while
        // it is off - after a PIN opening the card «Вход по отпечатку» offers it, once on this phone (its answer is kept).
        else if(openedByPerson && !fingerOfferAsked())offerFinger(t)
        // An opening by
        // this account's SKAM PIN or SKAM fingerprint opens its wallet for this run too, as the wallet's own PIN would
        // (WalletOpenGate: until SKAM restarts or the wallet's lock), and its steps within the next minute ask nothing more.
        val who=me
        if(openedByPerson && who!=null) {
            com.skammessenger.wallet.WalletOpenGate.markUnlocked(who);com.skammessenger.wallet.WalletOpenGate.markPresent(who)
            if(walletNext==who)walletOpenNext=who
            if(phraseNext==who)phraseOpenNext=who
        }
        if(walletNext!=null && walletNext==who)walletNext=null
        if(phraseNext!=null && phraseNext==who)phraseNext=null
        // The shared pots' background engine (pots.js initPots) on.
        calls.direct("potsEngine",{ p,c -> p.potsOnDirect(c,t) }) { r -> r.onFailure { log("pots "+code(it)) } }
        watchLine(t)
        // An account made at this phone's welcome with no page: its first steps (the tutorial, the error reports' question,
        // the recovery phrase's offer), as the page's remindAboutBackup.
        if(!stepsAsked && NativeFirstSteps.due(activity)) { stepsAsked=true;NativeFirstSteps.run(activity,text,t,{ !closed && ticket==t },::entryDirect) }
    }
    /** Main: «Вход по отпечатку» offered on the card at the bottom; «Включить» asks the finger once (setBiometric). */
    private fun offerFinger(t:String) {
        val ready=android.os.Build.VERSION.SDK_INT>=30 && runCatching {
            activity.getSystemService(android.hardware.biometrics.BiometricManager::class.java)
                ?.canAuthenticate(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG)==android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
        }.getOrDefault(false)
        if(!ready) { log("finger offer: no fingerprint the prompt can ask on this phone");return }
        // Only for an account whose fingerprint sign-in is off (an opening by the fingerprint, or one already on, gets nothing).
        entryDirect("biometric",{ p,c,tt -> p.biometricDirect(c,tt) }) { state ->
            if(closed || ticket!=t || state.getOrNull()?.optBoolean("enabled")!=false)return@entryDirect
            // The card's title alone, no line under it.
            com.skammessenger.chats.EcoOffer.offer(activity,activity.getString(R.string.biometric_title_enroll),null,"finger offer") { yes ->
                fingerOfferKeep()
                if(!yes || closed || ticket!=t)return@offer
                entryDirect("setBiometric",{ p,c,tt -> p.setBiometricDirect(c,tt,true) }) { r ->
                    r.onSuccess { runCatching { com.skammessenger.chats.AppNotice.show(activity,R.string.nps_finger_on) } }
                        .onFailure { log("finger "+code(it)) } } }
        }
    }
    /** The card was answered on this phone («Включить», «Не сейчас» or left until it went): it does not come again. */
    private fun fingerOfferAsked()=activity.getSharedPreferences(FINGER_OFFER,android.content.Context.MODE_PRIVATE).getBoolean("asked",false)
    private fun fingerOfferKeep()=activity.getSharedPreferences(FINGER_OFFER,android.content.Context.MODE_PRIVATE).edit().putBoolean("asked",true).apply()
    /** One attempt of the reconnection (connection.js nativeReconnectAttempt): {ok, v:{open}} signed in again, {again, code}
     * worth another try, {} when trying ends (the entry ended, or a refusal no attempt can lift). */
    fun reconnectAttempt(done:(JSONObject?)->Unit) {
        val t=ticket
        if(closed || t==null) { done(JSONObject().put("ok",true).put("v",JSONObject().put("stale",true)));return }
        val answer={ v:JSONObject -> done(JSONObject().put("ok",true).put("v",v)) }
        val url=server ?: "" // read here on Main, as the request carried it (review 2026-11-24)
        calls.netDirect("connect",{ p,c -> p.connectDirect(c,url) }) { c ->
            if(closed || ticket!=t) { answer(JSONObject().put("stale",true));return@netDirect }
            c.onFailure { e ->
                val failure=e as? com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure
                val code=failure?.code ?: code(e)
                log("reconnect connect refused $code")
                when(val refusal=NativeReconnectPolicy.classify(code,failure?.publicMessage)) {
                    SignInRefusal.RETRY -> answer(JSONObject().put("open",false).put("again",true).put("code",code))
                    SignInRefusal.LOCK -> answer(JSONObject().put("open",false).put("again",false))
                    // Trying ends (connection.js nativeReconnectFailed): the forced update and the suspended account are
                    // said over the app; an account deleted on the server is erased if this phone asked for it, else said.
                    else -> { answer(JSONObject().put("open",false).put("again",false))
                        if(refusal==SignInRefusal.DELETED)deletedHere(t,signedIn=true) else if(!say(refusal))giveBack("reconnect "+refusal.name.lowercase()) }
                }
            }.onSuccess {
                calls.direct("authenticate",{ p,c -> p.authenticateDirect(c,t) }) { r ->
                    if(closed || ticket!=t) { answer(JSONObject().put("stale",true));return@direct }
                    r.onFailure { e -> log("reconnect authenticate "+code(e));answer(JSONObject().put("open",false).put("again",code(e)!="LOCKED").put("code",code(e))) }
                        .onSuccess { log("reconnected");answer(JSONObject().put("open",true));terms { }
                            // What this phone carries for its contacts goes to the server now (the gateway).
                            com.skammessenger.link.LinkSession.gatewayRetry() }
                }
            }
        }
    }
    fun bottomShare()=NativeTabsLayout.bottomShare(activity)
    fun tabsMirror(view:android.view.View?)=NativeTabsLayout.mirror(activity,view,tab,true)
    /** A tab chosen on the native bar (the page's nav buttons did it): its screen shown, the others hidden. */
    fun showTab(id:String) {
        val t=ticket ?: return
        if(id !in setOf("chats","contacts","settings"))return
        tab=id
        text.tabsChanged() // the bar reads its new tab now, not at its next safety read
        val bottom=Math.round(bottomShare()*1000)/1000.0
        // Straight to the plugin (TECH-AUDIT-2026-11-24 D): no JSON, no method looked up by name, no calls' worker.
        for(other in listOf("chats","contacts","settings").filter { it!=id })text.showTabScreen(t,other,false,bottom.toFloat()) { }
        text.showTabScreen(t,id,true,bottom.toFloat()) { shown -> if(!shown)log("show $id: the account is not open") }
    }
    /** A start this session cannot carry: it ends, and the plugin says so with a retry (NativeTextPlugin.cannotStart). */
    private fun giveBack(why:String,said:String="error:"+why.take(60)) {
        if(closed)return
        closed=true
        endAsking();dropNotice();welcome.close();hidePicker()
        // There is no page to give the start to any more. SKAM says it could
        // not open and starts again only when asked (a restart of its own would only meet the same refusal, again and again).
        log("cannot carry the start: $why (${said.take(60)})")
        main.post { runCatching { text.cannotStart() } }
    }
    fun close() { closed=true;dropOpenWait();endAsking();dropNotice();welcome.close();hidePicker();runCatching { text.sessionNet().closedTap=null };calls.close() }
    /** An open asked for at the pad and never taken ends with the session (its pad, its kept retries). */
    private fun endAsking() {
        steps.dropPad();steps.detach()
        if(ticket==null) { val id=requestId;requestId=null;runCatching { text.releaseStartEntry(null,id) };steps.releaseKept(id) }
    }
}
