package com.skammessenger

import com.skammessenger.host.*

import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.skammessenger.host.JSObject
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import com.skammessenger.chats.NativeChoiceSheet
import com.skammessenger.chats.NativeTutorial
import com.skammessenger.history.NativeAccountEntryNativeTextIngress
import com.skammessenger.history.NativeCreatingCover
import com.skammessenger.history.NativeDmBridgeWire
import com.skammessenger.history.NativeStartScreen
import com.skammessenger.history.NativeWelcomeScreen

/** The first steps owed to an account made at the welcome with no page (the page's sm_v2_offer_phrase mark): the tutorial, the
 * error reports' question and the recovery phrase's offer - once, after its first sign-in. Nothing of the account is kept:
 * one flag, the same on a phone with a hidden account beside. Main. */
internal object NativeFirstSteps {
    private fun prefs(context:Context)=context.getSharedPreferences("skam-native-session",Context.MODE_PRIVATE)
    fun mark(context:Context) { prefs(context).edit().putBoolean("first",true).commit() }
    fun clear(context:Context) { val p=prefs(context);if(p.contains("first"))p.edit().remove("first").commit() }
    fun due(context:Context)=prefs(context).getBoolean("first",false)
    /** One run of the steps at a time in this process (review 2026-11-10: a lock and a new sign-in put a second tutorial over
     * the first). */
    private var running=false

    /** The steps in the page's order (app.js remindAboutBackup), once the creation's picture is gone - for the account this
     * run's first setup made only (review 2026-11-10: never a hidden account opened by its code at the new one's pad, never a
     * restored one). [live]: the same account is still open in the same session. The mark goes only when the phrase's window
     * is shown; steps cut short by a lock come again at a later sign-in of this run. */
    fun run(activity:MainActivity,text:NativeTextPlugin,ticket:String,live:()->Boolean,
            entryDirect:(String,(NativeTextPlugin,com.skammessenger.history.NativeAccountEntryNativeTextCall,String)->Unit,(Result<JSObject>)->Unit)->Unit) {
        if(running || !text.sessionMadeNow(ticket))return
        running=true
        val main=Handler(Looper.getMainLooper())
        val phrase={
            if(!live())running=false
            else entryDirect("showRecoveryPhrase",{ p,c,t -> p.showRecoveryPhraseDirect(c,t,com.skammessenger.history.NativeCodePad.Kind.PIN,true) }) { r ->
                if(r.getOrNull()?.optBoolean("shown")==true)clear(activity)
                running=false }
        }
        // No error reports' question any more; a tutorial skipped past the phrase leaves it
        // to the reminder (NativePhraseReminder) and ends on its own «Добро пожаловать!».
        // An account without a code is offered one after the pages. A chosen code
        // ends the steps first - its flow ends the entry and the session starts again (madeInThisRun still holds then) - and
        // with «Записать фразу» the words open by themselves once SKAM opens with the new PIN.
        var device:Boolean?=null
        var covered=true
        val tutorial={
            val protect=device
            if(protect!=null && !covered) {
                if(!live())running=false
                else if(runCatching { NativeTutorial.show(activity,protect) { toPhrase,pin -> main.post {
                    when {
                        // The steps end with the PIN set (just before SKAM starts again) or not: then on «Добро пожаловать!»,
                        // as «Позже» (review 2026-11-24: Back on the pad left the chats with no word and the steps marked done).
                        pin>0 && live() -> text.protectNewAccount(ticket,pin==2,toPhrase) { on ->
                            clear(activity);running=false
                            if(!on && live())(activity as? androidx.activity.ComponentActivity)?.let { a -> com.skammessenger.history.EntryDoneScreen.show(a,back=false) {} } }
                        pin>0 || !toPhrase -> { clear(activity);running=false }
                        else -> phrase()
                    } } } }.isFailure)phrase()
            }
        }
        text.sessionDeviceAccount(ticket) { d -> device=d;tutorial() }
        NativeCreatingCover.afterWhole { covered=false;tutorial() }
    }
    /** One sheet: [picked] once - a choice's index, or -1 for «Нет» and the sheet's dismissal (told after a choice's own
     * answer, so a choice wins). False: it could not be shown. */
    private fun sheet(activity:MainActivity,title:String,body:String?,choices:List<String>,picked:(Int)->Unit):Boolean {
        var answered=false
        val answer={ index:Int -> if(!answered) { answered=true;picked(index) } }
        val made=runCatching { NativeChoiceSheet.show(activity,title,body,choices.mapIndexed { i,label -> label to { answer(i) } },activity.getString(R.string.no_page_no)) }
            .getOrNull() ?: return false
        made.setOnDismissListener { answer(-1) }
        return true
    }
}

/** The welcome of a phone with no visible account with no page - a new account, a restore by
 * the recovery phrase or from another phone, and «Войти по коду» beside a hidden account. The screen is the page's own
 * (history/NativeWelcomeScreen); what the page did around it (app.js nativeWelcomeState, nativeWelcomeCreate, the restore
 * sheet) is done here.
 * The vault's creation and restore stay where they are pinned: CryptoPlugin takes them only as the current document's own
 * call. So the call is relayed - one script in the no-page document makes exactly the call secrets.js made ({randomSeal,
 * name[, add]}, and for a restore the native phrase window's one-time handle). Only the public name crosses the document, as
 * on the page; the phrase never does. The answer is not trusted either: the screen ends when the native first setup takes
 * the page ([entryTaken]), never because the script said so. Main. */
internal class NativeSessionWelcome(private val activity:MainActivity,private val text:NativeTextPlugin,private val calls:NativeSessionCalls,
                                    private val host:Host) {
    interface Host {
        /** The session still asks: not closed, no account open. */
        fun live():Boolean
        /** «Войти по коду»: the session's own pad. */
        fun byCode()
        fun giveBack(why:String)
    }
    private companion object {
        /** NativeRestorePhrase's handle: 32 lower-case hex characters, nothing else goes into the script. */
        val HANDLE=Regex("^[0-9a-f]{32}\$")
        const val TICK=250L
        /** The call's answer is waited for this long; then, once it said yes, the native first setup this long. */
        const val ASKED_MS=30_000L
        const val TAKEN_MS=8_000L
    }
    private val main=Handler(Looper.getMainLooper())
    /** The vault's create/unlock, admitted natively (no document). */
    private val vault=com.skammessenger.history.NativeVaultCalls(activity,activity.nativeEntryPage)
    private var screen:NativeStartScreen?=null
    private var sheet:Dialog?=null
    /** The vault holds an account all the same (a hidden one alone): the page's besideHidden. */
    private var beside=false
    private var busy=false
    /** The phrase's or the other phone's window is up, or the pad of «Войти по коду» was asked for: nothing else starts. */
    private var away=false
    /** The call relayed last was a new account's (its first steps are owed once the entry is taken). */
    private var creating=false
    private var taken=false
    private var closed=false
    /** The call relayed last; a newer number ends an older one's watch. */
    private var relay=java.security.SecureRandom().nextInt(1_000_000_000)

    private fun log(line:String) { android.util.Log.w("SKAM","session welcome: $line") }
    private fun s(id:Int)=activity.getString(id)
    private fun language():String { val now=activity.resources.configuration.locales[0].language;return if(text.appLanguages.any { it.first==now })now else "en" }
    /** The screen's whole state, as the page gave it (the screen keeps nothing between two of them). */
    private fun state(error:String?=null):JSONObject {
        val code=language()
        val langs=JSONArray();for((c,label) in text.appLanguages)langs.put(JSONObject().put("code",c).put("label",label))
        // «Войти по коду» only beside a hidden account alone (never on a phone without accounts).
        val state=JSONObject().put("adding",false).put("langCode",code).put("lang",text.appLanguages.firstOrNull { it.first==code }?.second ?: code)
            .put("langs",langs).put("busy",busy).put("byCode",beside)
        if(!NativeLegal.accepted(activity))state.put("legal",JSONObject().put("terms",NativeLegal.TERMS).put("privacy",NativeLegal.PRIVACY))
        if(error!=null)state.put("error",error)
        return state
    }

    /** The welcome of a phone with no visible account. [beside]: the vault holds one all the same - «Войти по коду» is there
     * and the new account is added beside it, exactly as the page does. */
    fun open(beside:Boolean) {
        if(closed || !host.live())return
        this.beside=beside;busy=false;creating=false;taken=false;relay++
        // A mark left by a creation that never came to its first sign-in is nobody's.
        NativeFirstSteps.clear(activity)
        show()
    }
    private fun show() {
        closeSheet();closeScreen();away=false
        runCatching { text.sessionWelcomeOpens() }
        screen=runCatching { NativeWelcomeScreen.show(activity,state(),::act) { } }.getOrNull()
        // A window that could not be shown is never waited for.
        if(screen==null)host.giveBack("welcome window")
    }
    /** The pad of «Войти по коду» comes instead; [back] after its «Отмена». */
    fun hide() { closeSheet();closeScreen() }
    fun back() { if(!closed && !taken && host.live())show() }
    fun close() { closed=true;relay++;closeSheet();closeScreen() }
    /** The vault took the call and the native first setup holds the page now (NativeTextPlugin.cancelForNativeEntry). The
     * screen goes - also one that already said it failed; the whole app's picture stays until the new account's chats. Only
     * now are the new account's first steps owed (the page set its mark after the vault's yes; review 2026-11-10: a slow
     * creation that outlived the wait still gets them). */
    fun entryTaken() {
        if(closed)return
        if(creating && !taken)NativeFirstSteps.mark(activity)
        taken=true;relay++;closeSheet();closeScreen()
    }
    private fun closeScreen() { screen?.let { runCatching { it.close() } };screen=null }
    private fun closeSheet() { sheet?.let { runCatching { it.dismiss() } };sheet=null }

    private fun act(kind:String,data:JSONObject) {
        if(closed || taken || !host.live())return
        when(kind) {
            "create" -> create(data)
            "lang" -> if(!busy && !away)language(data.optString("code"))
            // «Вход в аккаунт» is the welcome's own page; its way comes with the tap.
            "restore" -> if(!busy && !away) { if(data.optString("way")=="link")collect("collectDeviceLink") { p,c -> p.collectDeviceLinkDirect(c) }
                else collect("collectRestorePhrase") { p,c -> p.collectRestorePhraseDirect(c) } }
            // Review 2026-11-10: the welcome is spoken for at the tap itself - the pad's status is read first, and a creation
            // tapped meanwhile would run under the pad.
            "code" -> if(!busy && !away && beside) { away=true;host.byCode() }
        }
    }
    /** Refused before anything was asked of the vault: the form is free again. */
    private fun refuse(words:Int) { busy=false;screen?.update(state(s(words))) }
    /** An account whose 12 words' entropy waits for its vault (NativeTwelve) is marked one of 12 words. */
    private fun markTwelveOf(handle:String) {
        val account=runCatching { com.skammessenger.history.NativeRestorePhrase.account(handle) }.getOrNull() ?: return
        if(com.skammessenger.history.NativePhrasePending.waiting(account))com.skammessenger.history.NativePhraseReminder.markTwelve(activity,account)
    }
    /** The call was made and the entry was not taken. As on the page the screen stays busy under its error: the vault may
     * hold a half-made account, and only a new start of SKAM sorts that out. Never asked a second time. */
    private fun failAsked(words:Int,code:String) {
        // Review 2026-11-22: no seed left waiting under its handle after a refusal.
        runCatching { com.skammessenger.history.NativeRestorePhrase.drop() }
        relay++
        log("call not taken "+code.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it=='_' }.take(24))
        busy=true;screen?.update(state(s(words)))
    }

    /** A name as the vault takes it (CryptoPlugin guardIdentityLoader): trimmed, no control characters, 40 at most. */
    private fun clean(raw:String):String {
        val kept=raw.filter { it>=' ' && it!='\u007f' }.trim().take(40)
        return (if(kept.isNotEmpty() && Character.isHighSurrogate(kept.last()))kept.dropLast(1) else kept).trim()
    }

    private fun create(data:JSONObject) {
        if(busy)return
        // The screen made itself busy at the tap: while something else is up it is simply free again.
        if(away) { screen?.update(state());return }
        val name=clean(data.optString("name"))
        if(name.isEmpty()) { refuse(R.string.welcome_name_empty);return }
        // The page's own order (nativeWelcomeCreate): the consent given on the screen is kept first; without one nothing is made.
        if(data.optBoolean("accepted") && !NativeLegal.accepted(activity)) NativeLegal.accept(activity)
        else if(!NativeLegal.accepted(activity)) { refuse(R.string.welcome_consent_needed);return }
        // The new account's key comes from 12 fresh words (NativePhraseSeed),
        // and its wallet later from the same words. The vault's own restore call seals it exactly as createAndSeal seals a
        // random key (CryptoPlugin unlockByPhrase); what follows is a new account's, as before (creation, its first steps).
        val handle=try { val entropy=com.skammessenger.history.NativePhraseSeed.fresh()
            try { com.skammessenger.history.NativeRestorePhrase.put(com.skammessenger.history.NativeTwelve.prepare(entropy)) } finally { entropy.fill(0) }
        } catch(_:Throwable) { refuse(R.string.no_page_create_failed);return }
        markTwelveOf(handle)
        ask("unlock",JSObject().put("phrase",handle).put("randomSeal",true).put("name",name).apply { if(beside)put("add",true) },R.string.no_page_create_failed,creation=true)
    }
    /** The page's restore sheet: the phrase typed in the app's own window, or brought from another phone by its QR. */
    private fun restore() {
        closeSheet()
        sheet=runCatching { NativeChoiceSheet.show(activity,s(R.string.entry_phrase_title),null,listOf(
            s(R.string.no_page_restore_words) to { collect("collectRestorePhrase") { p,c -> p.collectRestorePhraseDirect(c) } },
            s(R.string.no_page_restore_phone) to { collect("collectDeviceLink") { p,c -> p.collectDeviceLinkDirect(c) } }),s(R.string.chats_cancel)) }.getOrNull()
    }
    private fun collect(method:String,run:(NativeTextPlugin,com.skammessenger.history.NativeAccountEntryNativeTextCall)->Unit) {
        if(closed || taken || busy || away || !host.live())return
        away=true
        calls.direct(method,run) { r ->
            away=false
            if(closed || taken || !host.live())return@direct
            val got=r.getOrNull()
            if(got==null) {
                // The window's own «Отмена» is silent.
                val left=(r.exceptionOrNull() as? NativeAccountEntryNativeTextIngress.PublicFailure)?.outcome==NativeAccountEntryNativeTextIngress.PublicOutcome.CANCELLED
                if(!left)refuse(R.string.no_page_restore_window_failed)
                return@direct
            }
            val handle=got.optString("handle")
            if(!HANDLE.matches(handle)) { refuse(R.string.no_page_restore_again);return@direct }
            // No name is asked; the one the other phone brought, otherwise «SKAM» (an account the server
            // knows keeps its own). No first steps: a restored account has its words.
            val name=clean(got.optString("name")).ifEmpty { "SKAM" }
            val restore={
                // An account brought back by its 12 words makes its wallet from them too.
                markTwelveOf(handle)
                ask("unlock",JSObject().put("phrase",handle).put("randomSeal",true).put("name",name).apply { if(beside)put("add",true) },R.string.no_page_restore_failed,creation=false)
            }
            if(method=="collectRestorePhrase")probeThen(handle,restore) else restore()
        }
    }
    /** Typed words with a typo can still be a valid phrase - of another,
     * unknown key - and its restore made a new empty account. Their key signs in once first (PhraseAccountProbe); only an
     * account the server has is restored. The screen stays busy meanwhile. */
    private fun probeThen(handle:String,restore:()->Unit) {
        busy=true;screen?.update(state())
        val seed=runCatching { com.skammessenger.history.NativeRestorePhrase.seedCopy(handle) }.getOrNull()
        if(seed==null) { refuse(R.string.no_page_restore_again);return }
        Thread({
            val outcome=try { com.skammessenger.history.PhraseAccountProbe.check(seed) }
                catch(_:Throwable) { com.skammessenger.history.PhraseAccountProbe.Outcome.UNREACHABLE } finally { seed.fill(0) }
            main.post {
                if(closed || taken || !host.live()) { runCatching { com.skammessenger.history.NativeRestorePhrase.drop() };return@post }
                when(outcome) {
                    com.skammessenger.history.PhraseAccountProbe.Outcome.FOUND -> { busy=false;restore() }
                    com.skammessenger.history.PhraseAccountProbe.Outcome.NOT_FOUND -> {
                        runCatching { com.skammessenger.history.NativeRestorePhrase.drop() };refuse(R.string.no_page_restore_not_found) }
                    else -> { runCatching { com.skammessenger.history.NativeRestorePhrase.drop() };refuse(R.string.no_page_restore_offline) }
                }
            }
        },"skam-phrase-probe").apply { isDaemon=true }.start()
    }

    /** One call of the vault's pinned plugin. Only its outcome is read back - yes, or a refusal's code -
     * and neither decides anything but the words of a failure: the screen ends when the native first setup takes over
     * ([entryTaken]), never because the answer said so. */
    private fun ask(method:String,data:JSObject,failed:Int,creation:Boolean) {
        val crypto=activity.module(CryptoPlugin::class.java)
        if(crypto==null) { refuse(failed);return }
        val id=++relay
        busy=true;creating=creation;screen?.update(state())
        // The wait ends by the clock too: a first setup that never takes over never leaves the screen busy.
        main.postDelayed({ if(!closed && !taken && relay==id)failAsked(failed,"DEADLINE") },ASKED_MS+TAKEN_MS+2_000)
        try {
            vault.ask(crypto,method,data) { r ->
                if(closed || taken || relay!=id)return@ask
                val v=r.getOrNull()
                if(v==null) { failAsked(failed,((r.exceptionOrNull() as? com.skammessenger.history.VaultException)?.code?.name ?: "REFUSED").take(40));return@ask }
                if(v.optBoolean("nativeEntryRequired"))
                    main.postDelayed({ if(!closed && !taken && relay==id)failAsked(failed,"NOT_TAKEN") },TAKEN_MS)
                else failAsked(failed,"REFUSED")
            }
        } catch(error:Throwable) { failAsked(failed,"THROWN") }
    }

    /** The app's language, the native screens' and this one's (the page reloaded itself; here the screen is drawn again once
     * the phone has given the app its new language). */
    private fun language(code:String) {
        if(text.appLanguages.none { it.first==code } || code==language())return
        runCatching { AppLanguage.apply(activity,code) }
        awaitLanguage(code,0)
    }
    private fun awaitLanguage(code:String,tries:Int) {
        main.postDelayed({
            if(closed || taken || busy || away || screen==null || !host.live())return@postDelayed
            if(language()==code || tries>=30)show() else awaitLanguage(code,tries+1)
        },50)
    }
}
