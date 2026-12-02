package com.skammessenger

import com.skammessenger.host.*

import android.widget.Toast
import com.skammessenger.host.JSObject
import org.json.JSONArray
import org.json.JSONObject
import com.skammessenger.history.NativeAccountEntryNativeTextIngress

/** Settings → «Безопасность» with no page: what native-security.js gave the
 * native screen - its facts, the auto-lock, the PIN on and off, the fingerprint, the code change and «Скрыть аккаунт» -
 * through the same typed calls. Every code is typed on the native pad (collectCode hands back one-time references, never the code). A PIN turned on
 * or off or a changed code ends the entry: [restart] starts the session again, which asks the new way in (the page's
 * showAppLockOverlay). Main thread. */
internal class NoPageSecurity(private val activity:MainActivity,private val session:NativeSession,private val restart:()->Unit,
                               /** The PIN turned on ([enablePin]) told: true just before the entry starts again with it, false when
                                * the flow ended without it (cancelled, refused, the session gone) - review 2026-11-24: what waits
                                * for the PIN (the phrase or wallet opening next, the first steps) is decided only then. */
                               private val pinOn:((Boolean)->Unit)?=null) {
    private companion object {
        val CHOICES=listOf(0 to R.string.nps_lock_now,30 to R.string.nps_lock_30,60 to R.string.nps_lock_60,300 to R.string.nps_lock_300)
        /** Whether a second
         * account fits (roomForAccount, a walk over the vault's positions, ~1 s) as last read, for [ROOM_KEEP_MS] - it shows
         * «Скрыть аккаунт» only; the hiding itself asks it again. Main thread; the open account's, in memory only. */
        var roomRead:Triple<String,Boolean,Long>?=null // the session's ticket (a new entry, an account made or gone: asked again)
        // S23 2026-11-24 (881 ms, every «Безопасность» opened a minute apart): 10 minutes - the room moves only when an account
        // is made or erased, and «Скрыть аккаунт» asks it again before hiding.
        const val ROOM_KEEP_MS=600_000L
    }
    /** The way in as last read: no code, and the fingerprint with the PIN. */
    private var device=true
    private var finger=false
    /** One hide at a time (the page's hidingNow): a second tap while its pads are up starts nothing. */
    private var hiding=false
    private fun s(id:Int)=activity.getString(id)
    private fun toast(id:Int) { runCatching { com.skammessenger.chats.AppNotice.show(activity,id) } }
    private fun why(e:Throwable?)=(e as? NativeAccountEntryNativeTextIngress.PublicFailure)?.outcome?.name ?: OpenSteps.code(e)
    private fun drop() { session.freeDirect("dropCodes",{ p,c -> p.dropCodesDirect(c) }) { } }

    /** {ok, v} as the page's securityFacts answered. */
    fun facts(done:(JSONObject)->Unit) {
        // The five reads asked at once, not one
        // after another - each waited its turn on the vault's lane behind the chats' work. All read only; the answer comes
        // when the last one has.
        val names=listOf("unlockStatus","biometric","autoLock","roomForAccount","accountHidden")
        val got=arrayOfNulls<Result<JSObject>>(names.size)
        var left=names.size
        val finish={
            val st=got[0]!!;val b=got[1]!!;val a=got[2]!!;val room=got[3]!!;val hidden=got[4]!!
            when {
                st.getOrNull()?.optBoolean("device")==true -> { device=true;finger=false;done(answer(null)) }
                st.isFailure || (a.isFailure && b.isFailure) -> done(JSONObject().put("ok",false))
                else -> {
                    device=false;finger=b.getOrNull()?.optBoolean("enabled")==true
                    val autoLock=(a.getOrNull()?.opt("seconds") as? Number)?.toInt()
                    // «Скрыть аккаунт» is offered only to the phone's one account (the page asked the same two).
                    done(answer(autoLock,room.getOrNull()?.optBoolean("room")==true,hidden.getOrNull()?.optBoolean("hidden")==true))
                }
            }
        }
        val me=session.ticket
        val kept=roomRead?.takeIf { it.first==me && android.os.SystemClock.elapsedRealtime()-it.third<ROOM_KEEP_MS }
        names.forEachIndexed { i,name ->
            val heard={ r:Result<JSObject> -> activity.runOnUiThread { if(got[i]==null) { got[i]=r
                if(name=="roomForAccount" && me!=null && kept==null)r.getOrNull()?.let { roomRead=Triple(me,it.optBoolean("room"),android.os.SystemClock.elapsedRealtime()) }
                if(--left==0)finish() } } }
            if(name=="roomForAccount" && kept!=null)heard(Result.success(JSObject().put("room",kept.second)))
            else if(i==0)session.freeDirect(name,{ p,c -> p.unlockStatusDirect(c) },heard)
            else session.entryDirect(name,{ p,c,t -> when(name) { "biometric" -> p.biometricDirect(c,t);"autoLock" -> p.autoLockDirect(c,t)
                "roomForAccount" -> p.roomForAccountDirect(c,t);else -> p.accountHiddenDirect(c,t) } },heard)
        }
    }
    private fun answer(autoLock:Int?,room:Boolean=false,hidden:Boolean=false)=JSONObject().put("ok",true).put("v",JSONObject()
        .put("device",device).put("kind","pin")
        .put("kindLabel",s(R.string.sec_entry_pin)).put("finger",finger).put("autoLock",autoLock ?: JSONObject.NULL)
        .put("hideable",room).put("hidden",hidden)
        .put("choices",JSONArray().apply { for((v,l) in CHOICES)put(JSONObject().put("value",v).put("label",s(l))) }))
    /** The auto-lock delay ({ok, v}). */
    fun setAutoLock(seconds:Any?,done:(JSONObject)->Unit) {
        val v=(seconds as? Number)?.toInt()?.takeIf { s -> CHOICES.any { it.first==s } } ?: run { done(JSONObject().put("ok",false));return }
        session.entryDirect("setAutoLock",{ p,c,t -> p.setAutoLockDirect(c,t,v) }) { r ->
            done(if(r.isSuccess)JSONObject().put("ok",true).put("v",true) else JSONObject().put("ok",false)) }
    }
    /** The screen's choice: "entry:none", "entry:pin", "entry:finger", "code", "hide". */
    fun action(name:String) {
        if(!session.live)return
        when(name) {
            "entry:none" -> if(!device)disablePin()
            "entry:pin" -> if(device)enablePin(false) else if(finger)setFinger(false)
            "entry:finger" -> if(device)enablePin(true) else if(!finger)setFinger(true)
            "code" -> if(!device)changeCode()
            "hide","hide:go" -> hide()
        }
    }
    /** «Скрыть аккаунт» (native-security.js hideAccount; the screen showed its three lines first): the current code checked
     * before anything else is asked, the secret code twice (as long as the PIN, never the PIN itself), the emergency wipe
     * offered, and only then the account hidden and its code changed to the secret one, which ends the entry. The phone then
     * has no visible account: the restarted session hands the start to the page, whose new-phone welcome registers the
     * account beside the hidden one (registration is not native yet). */
    private fun hide() {
        if(hiding)return
        hiding=true;roomRead=null
        session.entryDirect("accountHidden",{ p,c,t -> p.accountHiddenDirect(c,t) }) { h ->
            session.entryDirect("roomForAccount",{ p,c,t -> p.roomForAccountDirect(c,t) }) { r ->
                hiding=false
                when {
                    !session.live -> Unit
                    h.isFailure || r.getOrNull()?.optBoolean("room")!=true -> toast(R.string.nps_hide_later)
                    // Already hidden and alone on the phone: on to the new account (the page's resumeAfterHide).
                    h.getOrNull()?.optBoolean("hidden")==true -> restart()
                    device -> toast(R.string.nps_hide_need_pin)
                    else -> { hiding=true;hideCurrent(null) }
                }
            }
        }
    }
    /** The hide stopped: its code references dropped and, when given, what to say. */
    private fun hideStop(said:Int?=null) { hiding=false;drop();said?.let { toast(it) } }
    /** The current code (verifyOpenCode, so a wrong one is said before a secret code is made up); its spare reference
     * goes on to the change. */
    private fun hideCurrent(problem:String?) {
        val ask=NativeTextPlugin.CodeAsk(title=s(R.string.nps_pin_current),spare=1,message=problem)
        session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,ask) }) { r ->
            r.onFailure { e -> hideStop(if(why(e)=="CANCELLED")null else R.string.nps_hide_failed) }.onSuccess { o ->
                val old=o.optString("spare")
                if(!session.live || old.isEmpty()) { hideStop();return@onSuccess }
                val handle=o.optString("handle")
                session.entryDirect("verifyOpenCode",{ p,c,t -> p.verifyOpenCodeDirect(c,t,handle) }) { v ->
                    when {
                        v.isFailure -> hideStop(if(why(v.exceptionOrNull())=="BACKOFF")R.string.nps_hide_wait else R.string.nps_hide_check_failed)
                        v.getOrNull()?.optBoolean("ok")!=true -> { drop();hideCurrent(s(R.string.nps_hide_wrong_pin)) }
                        else -> hideSecret(old)
                    }
                }
            }
        }
    }
    private fun hideSecret(old:String) {
        if(!session.live) { hideStop();return }
        val ask=NativeTextPlugin.CodeAsk(title=s(R.string.nps_hide_secret),matchLength=true,
            short=s(R.string.nps_hide_secret_short),differentFrom=old,same=s(R.string.nps_hide_secret_same),
            repeat=s(R.string.nps_hide_secret_repeat),mismatch=s(R.string.nps_pin_mismatch))
        session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,ask) }) { r ->
            r.onFailure { e -> hideStop(if(why(e)=="CANCELLED")null else R.string.nps_hide_failed) }
                .onSuccess { o -> hideWipe(old,o.optString("handle")) }
        }
    }
    /** The emergency wipe offered (offerWipe); the sheet closed any other way stops the hide with nothing changed. */
    private fun hideWipe(old:String,code:String) {
        if(!session.live) { hideStop();return }
        var chosen=false
        val go={ wipe:Boolean -> chosen=true;hideCommit(old,code,wipe) }
        val sheet=runCatching { com.skammessenger.chats.NativeChoiceSheet.show(activity,s(R.string.nps_hide_wipe_title),
            s(R.string.nps_hide_wipe_text),listOf<Pair<String,()->Unit>>(s(R.string.nps_hide_wipe_on) to { go(true) },
                s(R.string.nps_hide_wipe_off) to { go(false) }),s(R.string.chats_cancel)) }.getOrNull()
            ?: run { hideStop(R.string.nps_hide_failed);return }
        sheet.setOnDismissListener { if(!chosen)hideStop() }
    }
    /** The hide itself (commit): the hidden mark (its start card goes with it), the wipe when chosen, then the code change that
     * closes the entry. A refusal after the mark puts the account back in the list - with the card read before the mark - and
     * asks the current code again: the change used the references up. */
    private fun hideCommit(old:String,code:String,wipe:Boolean) {
        if(!session.live) { hideStop();return }
        toast(R.string.nps_hide_going)
        val card=session.me?.let { me -> runCatching { com.skammessenger.history.NativeSignedOut.card(activity,me) }.getOrNull() }
        session.entryDirect("hideAccount",{ p,c,t -> p.hideAccountDirect(c,t) }) { h ->
            if(h.isFailure) {
                hideStop(if(why(h.exceptionOrNull())=="CONFLICT")R.string.nps_hide_need_pin else R.string.nps_hide_failed);return@entryDirect }
            val undo={ failed:String ->
                drop()
                session.entryDirect("unhideAccount",{ p,c,t -> p.unhideAccountDirect(c,t) }) {
                    val again={
                        hiding=false
                        if(session.live) {
                            hiding=true
                            hideCurrent(s(when(failed) {
                                "WRONG_CODE" -> R.string.nps_wrong_code
                                "CONFLICT" -> R.string.nps_code_unfit
                                else -> R.string.nps_hide_failed
                            }))
                        }
                    }
                    if(card==null)again()
                    else session.entryDirect("rememberAccount",{ p,c,t -> p.rememberAccountDirect(c,t,card.name,card.handle) }) { again() }
                }
            }
            val change={
                session.entryDirect("changeCode",{ p,c,t -> p.changeCodeDirect(c,t,old,code) }) { c ->
                    val failed=c.exceptionOrNull()?.let { why(it) ?: "?" }
                    // LOCKED: the entry ended with the change (the page reloaded on it too).
                    if(failed==null || failed=="LOCKED") { hiding=false;restart() } else undo(failed)
                }
            }
            if(wipe)session.entryDirect("enableHiddenWipe",{ p,c,t -> p.enableHiddenWipeDirect(c,t) }) { w -> if(w.isSuccess)change() else undo("?") } else change()
        }
    }
    /** The PIN on (enablePinNative): the new one twice; [thenFinger] turns the fingerprint on after the next opening. */
    private fun enablePin(thenFinger:Boolean,problem:String?=null) {
        val ask=NativeTextPlugin.CodeAsk(title=s(R.string.nps_pin_new),repeat=s(R.string.nps_pin_repeat),
            mismatch=s(R.string.nps_pin_mismatch),message=problem)
        session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,ask) }) { r ->
            r.onFailure { e -> drop();if(why(e)!="CANCELLED")toast(R.string.nps_failed);pinOn?.invoke(false) }.onSuccess { o ->
                if(!session.live) { drop();pinOn?.invoke(false);return@onSuccess }
                val handle=o.optString("handle")
                session.entryDirect("setPin",{ p,c,t -> p.setPinDirect(c,t,true,handle) }) { p ->
                    p.onSuccess { toast(R.string.nps_pin_on);if(thenFinger)NativeSession.fingerNext=session.me;pinOn?.invoke(true);restart() }.onFailure { e ->
                        drop()
                        when(why(e)) {
                            "CONFLICT" -> enablePin(thenFinger,s(R.string.nps_code_unfit))
                            "LOCKED" -> { pinOn?.invoke(false);restart() }
                            else -> { toast(R.string.nps_failed);pinOn?.invoke(false) }
                        }
                    }
                }
            }
        }
    }
    /** The PIN off (disablePinNative): the current one; the fingerprint goes with it. */
    private fun disablePin(problem:String?=null) {
        val ask=NativeTextPlugin.CodeAsk(title=s(R.string.nps_pin_current),message=problem)
        session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,ask) }) { r ->
            r.onFailure { e -> if(why(e)!="CANCELLED")toast(R.string.nps_failed) }.onSuccess { o ->
                if(!session.live) { drop();return@onSuccess }
                val handle=o.optString("handle")
                session.entryDirect("setPin",{ p,c,t -> p.setPinDirect(c,t,false,handle) }) { p ->
                    p.onSuccess { toast(R.string.nps_pin_off);restart() }.onFailure { e ->
                        when(why(e)) {
                            "WRONG_CODE" -> disablePin(s(R.string.nps_wrong_code))
                            "LOCKED" -> restart()
                            else -> toast(R.string.nps_off_failed)
                        }
                    }
                }
            }
        }
    }
    /** The code change (changeCodeNative): the current one, then the new one twice (never the same as the current). */
    private fun changeCode(problem:String?=null) {
        val first=NativeTextPlugin.CodeAsk(title=s(R.string.nps_pin_current),message=problem)
        session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,first) }) { r ->
            r.onFailure { e -> if(why(e)!="CANCELLED")toast(R.string.nps_failed) }.onSuccess { o ->
                val old=o.optString("handle")
                if(!session.live) { drop();return@onSuccess }
                val next=NativeTextPlugin.CodeAsk(title=s(R.string.nps_pin_new_one),differentFrom=old,
                    same=s(R.string.nps_same_code),repeat=s(R.string.nps_pin_repeat_new),mismatch=s(R.string.nps_pin_mismatch))
                session.freeDirect("collectCode",{ p,c -> p.collectCodeDirect(c,next) }) { n ->
                    n.onFailure { e -> drop();if(why(e)!="CANCELLED")toast(R.string.nps_failed) }.onSuccess { m ->
                        if(!session.live) { drop();return@onSuccess }
                        session.entryDirect("changeCode",{ p,c,t -> p.changeCodeDirect(c,t,old,m.optString("handle")) }) { c ->
                            c.onSuccess { toast(R.string.nps_code_changed);restart() }.onFailure { e ->
                                drop()
                                when(why(e)) {
                                    "WRONG_CODE" -> changeCode(s(R.string.nps_wrong_code))
                                    "CONFLICT" -> changeCode(s(R.string.nps_code_unfit))
                                    "LOCKED" -> restart()
                                    else -> toast(R.string.nps_failed)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    /** The fingerprint with the PIN on (it asks the finger once) or off. */
    private fun setFinger(on:Boolean) {
        session.entryDirect("setBiometric",{ p,c,t -> p.setBiometricDirect(c,t,on) }) { r ->
            r.onSuccess { finger=on;toast(if(on)R.string.nps_finger_on else R.string.nps_finger_off) }
                .onFailure { e -> if(why(e)!="CANCELLED")toast(R.string.nps_failed) }
        }
    }
}
