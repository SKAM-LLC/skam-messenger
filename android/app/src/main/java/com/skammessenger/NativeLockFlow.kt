package com.skammessenger

import com.skammessenger.host.*

import android.os.Handler
import android.os.Looper
import com.skammessenger.host.JSObject
import org.json.JSONObject

/** A lock the page asked for (the padlock, or a
 * lock that wants a code) reopens natively. The page closes the entry itself first, as before (its lock waits for the texts
 * just sent), under its own cover; then this flow asks the person on the app's own pad - the code, the fingerprint prompt
 * first when it is on, and on a device account «Открыть без кода» and the recovery phrase (OpenSteps, the start's own ways) -
 * opens the vault through the page's typed calls, signs in (the line without dialing where allowed, else the server's
 * sign-in) and tells the page (__skamNativeLock.reopened), which takes the entry once (NativeTextPlugin adoptReopened) and
 * goes on as after its own code screen. Whatever the flow cannot carry it gives back: the entry ends and the page shows its
 * own code screen (__skamNativeLock.gaveBack). The typed code chooses the account, as on the page's lock (a hidden account's
 * code opens it); nothing here depends on which account was open. Main thread. */
internal class NativeLockFlow(private val activity:MainActivity,private val text:NativeTextPlugin,val epoch:Long,
    private val status:JSONObject,val manual:Boolean,private val ended:(NativeLockFlow,Boolean)->Unit):NativeTextPlugin.PadOwner {
    enum class State { ASKING, SIGNING, READY, GAVE_BACK }
    /** What the page takes: the entry and how it was signed in. */
    class Entry(val ticket:String,val pubkey:String,val server:String,val local:Boolean,val offline:Boolean,val reply:JSONObject?,
        val asked:Boolean)

    private val calls=NativeSessionCalls(activity)
    private val main=Handler(Looper.getMainLooper())
    var state=State.ASKING; private set
    private var closed=false
    private var claimed=false
    private var requestId:String?=null
    private var ticket:String?=null
    private var pubkey="";private var server=""
    private var local=false;private var offline=false;private var reply:JSONObject?=null
    private var askedPerson=false
    /** The local open's sign-in failed: the page stops opening without dialing on this phone (forbidLocalStart). */
    var localFailed=false; private set
    private val steps=OpenSteps(activity,text,calls,object:OpenSteps.Host {
        override fun live()=this@NativeLockFlow.live()
        override fun asking(requestId:String) { this@NativeLockFlow.requestId=requestId }
        override fun opened(o:JSONObject,byPerson:Boolean)=this@NativeLockFlow.opened(o,byPerson)
        override fun giveBack(why:String)=this@NativeLockFlow.giveBack(why)
    })
    override fun owns(id:String)=!closed && steps.padRequest==id
    override fun padAction(kind:String)=steps.padAction(kind)
    override val pageEpoch get()=epoch
    /** Opened and signed in, the page did not take it in 15 s: given back. */
    private val late=Runnable { giveBack("the page did not take it in 15 s") }

    private fun log(line:String) { android.util.Log.w("SKAM","lock flow: $line") }
    private fun live()=!closed && (state==State.ASKING || state==State.SIGNING) && text.startPage()==epoch

    /** The pad (the fingerprint prompt first when it is on and the account has a code); a device account's pad has its ways. */
    fun start() {
        val device=status.optBoolean("device")
        steps.bioOn=status.optBoolean("biometric")
        steps.padWait=(status.opt("waitMs") as? Number)?.toLong()?.coerceIn(0L,86_400_000L) ?: 0L
        steps.deviceWays=device
        log(if(manual)"the padlock" else "a lock with a code")
        if(steps.bioOn && !device && steps.padWait==0L)steps.prompt() else steps.pad()
    }
    private fun opened(o:JSONObject,byPerson:Boolean) {
        if(byPerson)askedPerson=true
        ticket=o.optString("ticket");pubkey=o.optString("pubkey");server=o.optString("server")
        state=State.SIGNING
        StartOwner.lockOpened(activity)
        signIn()
    }
    /** connection.js connectAndAuthOwned's order (as the hybrid start had it): the line without dialing where allowed, else the
     * server's sign-in; without a network the vault opens anyway and the page's reconnection signs it in later. */
    private fun signIn() {
        val t=ticket ?: return
        if(LocalStart.off(activity)) { dial();return }
        calls.direct("openLocal",{ p,c -> p.openLocalDirect(c,t) }) { r ->
            if(!live())return@direct
            r.onFailure { giveBack("local open "+OpenSteps.code(it)) }.onSuccess { o ->
                if(o.optBoolean("local")) { local=true;offline=true;authenticate() } else dial() }
        }
    }
    private fun dial() {
        val url=server // read here on Main, as the request carried it (review 2026-11-24)
        calls.netDirect("connect",{ p,c -> p.connectDirect(c,url) }) { c ->
            if(!live())return@netDirect
            c.onSuccess { reply=JSONObject(it.toString());authenticate() }.onFailure { e ->
                if(OpenSteps.code(e)=="UNAVAILABLE") { offline=true;authenticate() } else refused("connect",e)
            }
        }
    }
    private fun authenticate() {
        val t=ticket ?: return
        calls.direct("authenticate",{ p,c -> p.authenticateDirect(c,t) }) { r ->
            if(!live())return@direct
            r.onFailure { e -> if(local) { localFailed=true;LocalStart.failed(activity) };refused("authenticate",e) }.onSuccess {
                state=State.READY;main.postDelayed(late,15_000)
                text.tellPageLock("reopened()") { there -> if(!there)giveBack("the page has no lock hook") }
            }
        }
    }
    /** A sign-in step refused: the page shows why (its own code screen and windows). The server's word on the account, or a
     * phone removed from it, is no native failure. */
    private fun refused(step:String,e:Throwable) {
        val c=OpenSteps.code(e)
        if(c in setOf("CLIENT_UPDATE_REQUIRED","ACCOUNT_SUSPENDED","AUTH_REJECTED","ACCOUNT_DELETED","DEVICE_REVOKED","DEVICE_REVOKED_UNCONFIRMED"))StartOwner.lockWithdrawn(activity)
        giveBack("$step $c")
    }
    /** The page takes the entry: once, only while ready and still this page's; the device key again (not a person) keeps the
     * foreground check, as at the start. */
    fun claim(current:(String)->Boolean,foreground:()->Boolean):Entry? {
        val t=ticket
        if(closed || claimed || state!=State.READY || t==null || text.startPage()!=epoch || !current(t))return null
        if(!askedPerson && !foreground())return null
        claimed=true;main.removeCallbacks(late);steps.detach()
        StartOwner.lockTaken(activity)
        ended(this,true)
        return Entry(t,pubkey,server,local,offline,reply,askedPerson)
    }
    /** The lock goes back to the page: this flow's entry ends and the page shows its own code screen. */
    fun giveBack(why:String) {
        if(closed || state==State.GAVE_BACK || claimed)return
        state=State.GAVE_BACK
        log("gives the lock back: $why")
        main.removeCallbacks(late)
        steps.dropPad()
        text.releaseStartEntry(ticket,requestId);steps.releaseKept(requestId);steps.detach()
        ended(this,false)
        // Review S6c (4, 5): the page's own pad only once this flow's entry was released; and whether the line without dialing
        // failed, so the page dials from now on.
        val failed=localFailed
        text.afterFlowRelease { text.tellPageLock("gaveBack($failed)") { } }
    }
    /** The page went (onPageStarted) or a newer lock came: nothing of this flow goes on. */
    fun close() {
        if(closed)return
        if(!claimed && state!=State.GAVE_BACK) { state=State.GAVE_BACK;text.releaseStartEntry(ticket,requestId);steps.releaseKept(requestId) }
        closed=true;main.removeCallbacks(late);steps.detach();calls.close()
    }
}
