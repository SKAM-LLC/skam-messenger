package com.skammessenger

import com.skammessenger.host.*

import android.os.Handler
import android.os.Looper
import com.skammessenger.host.JSObject
import org.json.JSONObject
import com.skammessenger.history.NativeAccountEntryNativeTextIngress
import com.skammessenger.history.VaultException
import java.security.SecureRandom

/** The WebView plan's S6a: the ways a person opens the vault at the app's own pad - the pad with the vault's retries and
 * pauses, the fingerprint prompt, the recovery phrase in its own window, «Открыть без кода» (the device key again) - taken out
 * of the hybrid start (S5a, S5b, S6b; the start itself went 2026-11-24) so that the lock (S6c) asks the same way. Only through the page's own typed calls
 * (NativeSessionCalls); a code or a phrase never passes here (the pad and the phrase window hand them to the vault and wipe
 * them). The [host] owns the opening: it says whether it still asks, keeps the request ids it must release, takes the open
 * entry and gives the start back. Main thread. */
internal class OpenSteps(private val activity:MainActivity,private val text:NativeTextPlugin,private val calls:NativeSessionCalls,private val host:Host) {
    interface Host {
        /** The owner still asks (not closed, not given back, still its page). */
        fun live():Boolean
        /** An open with this request went out: the owner ends it at its own end. */
        fun asking(requestId:String)
        /** The vault opened ({ticket, pubkey, server}); [byPerson]: a code, the fingerprint or the phrase, not the device key. */
        fun opened(o:JSONObject,byPerson:Boolean)
        fun giveBack(why:String)
        /** «Отмена» on a pad that may be left ([cancelable]). */
        fun padCancelled() {}
    }
    companion object {
        fun code(error:Throwable?)=(error as? VaultException)?.code?.name
            ?: (error as? com.skammessenger.history.NativeAccountEntryNetIngress.PublicNetFailure)?.code ?: error?.javaClass?.simpleName ?: "?"
        fun nonce()=com.skammessenger.ratchet.DmV2Wire.base64Url(ByteArray(16).also { SecureRandom().nextBytes(it) })
        private fun cancelled(e:Throwable)=(e as? NativeAccountEntryNativeTextIngress.PublicFailure)?.outcome==NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED
        private fun waitOf(o:JSONObject?)=(o?.opt("waitMs") as? Number)?.toLong()?.coerceIn(0L,86_400_000L) ?: 0L
    }
    private val main=Handler(Looper.getMainLooper())

    /** The request of the pad shown now (NativeTextPlugin typedOpenPad routes its keys to the owner, never to the page). */
    @Volatile var padRequest:String?=null; private set
    /** S5a: the code retry's kept request, the last refusal's words and the vault's pause for the next pad. */
    private var kept:String?=null
    var message:String?=null
    var padWait=0L
    /** The first pad may take a code typed at the app's start (the start's code route only). */
    var earlyFirst=false
    private var firstPad=true
    /** S5b: the fingerprint sign-in is on - its prompt first; the pad's fingerprint key brings it again. */
    var bioOn=false
    /** S6b: the device account's ways on the pad - «Открыть без кода» and the recovery phrase. */
    var deviceWays=false
    /** The pad may be left («Отмена», Back): the welcome's «Войти по коду» only. The owner hears [Host.padCancelled]. */
    var cancelable=false
    /** «Войти по коду»: the account is the code's, so the pad has no fingerprint key (2026-11-19). */
    var noFinger=false
    private var pendingAction:String?=null
    /** The phrase's own kept retry (never the pad's: a code never continues a phrase's reservation). */
    private var phraseKept:String?=null
    private var promptAgain=false
    /** The prompt is up, and SKAM left the screen meanwhile (stopped, as the page's visibilityState «hidden»: its cancel then is
     * the system's, never the person's). [reprompted]: one automatic prompt per return - a second cancel brings the pad. */
    private var prompting=false;private var promptInterrupted=false;private var reprompted=false
    private val back=object:androidx.lifecycle.DefaultLifecycleObserver {
        override fun onStop(owner:androidx.lifecycle.LifecycleOwner) { if(prompting)promptInterrupted=true }
        override fun onResume(owner:androidx.lifecycle.LifecycleOwner) { if(promptAgain && host.live()) { promptAgain=false;reprompted=true;prompt() } }
    }

    private fun foreground()=activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    /** An answer for an owner that no longer asks: its open is ended here. */
    private fun orphan(r:Result<JSObject>,id:String) {
        r.getOrNull()?.takeIf { it.optString("phase")=="pending" }?.optString("ticket")?.takeIf { it.isNotEmpty() }?.let { text.releaseStartEntry(it,id) }
    }
    private fun ask(id:String) { host.asking(id) }

    /** The pad's key (NativeTextPlugin typedOpenPad): the fingerprint, and on the device ways «Открыть без кода» and the phrase. */
    fun padAction(kind:String) { if(kind=="biometric" || (deviceWays && (kind=="device" || kind=="phrase")))pendingAction=kind }
    /** The pad shown now is gone with its owner. */
    fun dropPad() { padRequest=null }

    /** One pad: a wrong code comes back as a retry of the same request (the vault counts it and keeps its pause), so the next
     * pad goes on with it. */
    fun pad() {
        if(!host.live())return
        pendingAction=null // Review 4: a tap is for the pad it came from only.
        val id=kept ?: nonce();ask(id);padRequest=id
        val ways=listOfNotNull("biometric".takeIf { bioOn })+(if(deviceWays)listOf("device","phrase") else emptyList())
        val ask=NativeTextPlugin.PadAsk(id,message=message,actions=ways,early=firstPad && padWait==0L && earlyFirst,
            waitMs=maxOf(padWait,0L),stay=!cancelable,noFinger=noFinger && !bioOn)
        firstPad=false
        calls.direct("openPad",{ p,c -> p.openPadDirect(c,ask) }) { r ->
            if(padRequest==id)padRequest=null
            if(!host.live()) { orphan(r,id);return@direct }
            r.onFailure { e -> when(pendingAction.also { pendingAction=null }) {
                "biometric" -> prompt()
                "device" -> openDeviceAgain()
                "phrase" -> phrase()
                else -> if(cancelable && cancelled(e))host.padCancelled() else host.giveBack("pad "+code(e))
            } }.onSuccess { o ->
                when(o.optString("phase")) {
                    "retry" -> {
                        if(o.optString("requestId")!=id) { host.giveBack("pad retry");return@onSuccess }
                        kept=id;padWait=waitOf(o)
                        message=if(padWait>0)null else NativeStartWords.refusal(activity,(o.opt("failures") as? Number)?.toInt() ?: 0)
                        main.postDelayed({ pad() },60)
                    }
                    "pending" -> opened(o,byPerson=true)
                    else -> host.giveBack("pad phase")
                }
            }
        }
    }
    /** S5b, as the page's offerBiometric: the system prompt in the foreground only. Closed by the system as SKAM went away: again
     * on return; closed by the person: the pad (with the vault's pause read again); failed: the pad says so. */
    fun prompt() {
        if(!host.live())return
        if(!foreground()) { waitForReturn();return }
        kept=null // a new open: the vault keeps its count, the kept retry's loan ends
        val id=nonce();ask(id)
        prompting=true;promptInterrupted=false
        runCatching { activity.lifecycle.removeObserver(back);activity.lifecycle.addObserver(back) }
        calls.direct("openBiometric",{ p,c -> p.openBiometricDirect(c,id) }) { r ->
            prompting=false
            if(!host.live()) { orphan(r,id);return@direct }
            r.onSuccess { o -> if(o.optString("phase")=="pending")opened(o,byPerson=true) else host.giveBack("prompt phase") }.onFailure { e ->
                val cancelled=cancelled(e)
                when {
                    // Closed by the system as SKAM went away (the page's offerBiometric: not the person choosing the PIN) - once per
                    // return; a cancel of the prompt that came back is the person's.
                    cancelled && !reprompted && (promptInterrupted || !foreground()) -> { promptInterrupted=false;if(foreground()) { reprompted=true;prompt() } else waitForReturn() }
                    cancelled -> { reprompted=false;padAfterStatus() }
                    // S5b review: the vault read again - a fingerprint record it dropped turns the pad's key off.
                    else -> { reprompted=false;message=activity.getString(R.string.start_finger_failed);padAfterStatus() }
                }
            }
        }
    }
    private fun waitForReturn() { promptAgain=true;runCatching { activity.lifecycle.removeObserver(back);activity.lifecycle.addObserver(back) } }
    /** The pad after the prompt: the vault's pause read again (a cancel during a pause, review 2026-10-26). */
    private fun padAfterStatus() {
        calls.direct("unlockStatus",{ p,c -> p.unlockStatusDirect(c) }) { r ->
            if(!host.live())return@direct
            padWait=waitOf(r.getOrNull())
            r.getOrNull()?.let { bioOn=it.optBoolean("biometric") }
            pad()
        }
    }
    /** «Открыть без кода» on the pad: the device key again (typedOpenDevice asks for SKAM in front and an unlocked phone). */
    private fun openDeviceAgain() {
        if(!host.live())return
        kept=null
        val id=nonce();ask(id)
        calls.direct("openDevice",{ p,c -> p.openDeviceDirect(c,id) }) { o ->
            if(!host.live()) { orphan(o,id);return@direct }
            o.onFailure { message=activity.getString(R.string.start_device_refused);pad() }
             .onSuccess { j -> if(j.optString("phase")=="pending")opened(j,byPerson=false) else host.giveBack("open phase") }
        }
    }
    /** «Войти по фразе восстановления»: the words typed in their own native window (never here); a wrong phrase is a retry of
     * the same request (the vault counts it and keeps its pause), as applock.js phraseRefusal said it. */
    private fun phrase() {
        if(!host.live())return
        kept=null
        val id=phraseKept ?: nonce();ask(id)
        calls.direct("openPhrase",{ p,c -> p.openPhraseDirect(c,id) }) { r ->
            if(!host.live()) { orphan(r,id);return@direct }
            r.onSuccess { o -> when(o.optString("phase")) {
                "retry" -> { phraseKept=id;val w=waitOf(o)
                    padWait=w;message=activity.getString(if(w>0)R.string.start_phrase_backoff else R.string.start_phrase_wrong);pad() }
                "pending" -> { phraseKept=null;opened(o,byPerson=true) }
                else -> host.giveBack("phrase phase")
            } }.onFailure { e ->
                // Review 7: a failed try ends its reservation - the next one asks anew.
                if(!cancelled(e)) { phraseKept=null;message=activity.getString(R.string.start_phrase_failed) }
                pad()
            }
        }
    }
    private fun opened(o:JSONObject,byPerson:Boolean) {
        kept=null;message=null;promptAgain=false;cancelable=false;runCatching { activity.lifecycle.removeObserver(back) }
        host.opened(o,byPerson)
    }
    /** S6b review (3): a kept retry of another way (the pad's code, the phrase's) is ended too at the owner's end, never left to
     * fail the page's next open. [current]: the request the owner releases itself. */
    fun releaseKept(current:String?) { for(id in setOf(kept,phraseKept))if(id!=null && id!=current)text.releaseStartEntry(null,id);kept=null;phraseKept=null }
    fun detach() { runCatching { activity.lifecycle.removeObserver(back) } }
}
