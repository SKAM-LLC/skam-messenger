package com.skammessenger

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** The WebView plan's stage S0:
 * who carries the start. PAGE - the page, as now, the default of every build until a stage is checked on the owner's
 * phones; HYBRID - the native start, the page adopting the open entry (QA only, stage S4 on). A native start counts as
 * failed until it ends in a live list ([ended]); two in a row give the next start back to the page. */
internal object StartOwner {
    private const val PREFS="skam-start-owner"
    enum class Mode { PAGE, HYBRID }
    private fun prefs(c:Context)=c.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
    /** What was chosen. The native session carries every start, so the QA switch («Native
     * Start» in «О приложении») is gone and a choice made with it earlier no longer counts. */
    @Suppress("UNUSED_PARAMETER")
    fun chosen(c:Context):Mode = Mode.PAGE
    fun choose(c:Context,hybrid:Boolean) { prefs(c).edit().putBoolean("hybrid",hybrid).putInt("fails",0).putInt("lockFails",0).commit() }
    /** What this start uses: the chosen one, unless the native start failed twice in a row. */
    fun effective(c:Context):Mode = if(chosen(c)==Mode.HYBRID && prefs(c).getInt("fails",0)<2) Mode.HYBRID else Mode.PAGE
    /** A native start begins: a failure until [ended] says otherwise (a crash or a hang counts too). */
    fun started(c:Context) { prefs(c).edit().putInt("fails",prefs(c).getInt("fails",0)+1).commit() }
    /** The native start reached a live list. */
    fun ended(c:Context) { prefs(c).edit().putInt("fails",0).commit() }
    /** S6c: native reopenings after a lock that opened the vault and were not taken by the page; two in a row and the next
     * page carries its locks itself again. Counted at the open (a pad left waiting never counts), cleared when taken. */
    fun lockFails(c:Context)=prefs(c).getInt("lockFails",0)
    fun lockOpened(c:Context) { prefs(c).edit().putInt("lockFails",lockFails(c)+1).commit() }
    fun lockTaken(c:Context) { prefs(c).edit().putInt("lockFails",0).commit() }
    /** That reopening ended where nothing native was wrong (the server refused the account, the phone was removed). */
    fun lockWithdrawn(c:Context) { prefs(c).edit().putInt("lockFails",maxOf(0,lockFails(c)-1)).commit() }
    /** The page epoch whose start was counted ([startedOnce]): the start flow and the early list count one start once. */
    private var countedEpoch=-1L
    @Synchronized fun startedOnce(c:Context,epoch:Long) { if(countedEpoch==epoch)return;countedEpoch=epoch;started(c) }
    /** That start ended where nothing native was wrong (another route, the page's flags, the app sent away): not a failure. */
    @Synchronized fun withdrawn(c:Context,epoch:Long) {
        if(countedEpoch!=epoch)return
        countedEpoch=-1L;prefs(c).edit().putInt("fails",maxOf(0,prefs(c).getInt("fails",0)-1)).commit()
    }
}

/** The page's top-level route (app.js) as the vault's status alone says it: the device route - the phone's one account
 * opened without a code - when the vault opens one by its device key, at most one card shows and none of them, nor the
 * phone, is signed out of. The page's own flags (the accounts page, registration) are its own decision on top. */
internal object NativeStartRoute {
    fun device(status:JSONObject):Boolean {
        val cards=status.optJSONArray("accounts")
        val signedOutCard=cards?.let { a -> (0 until a.length()).any { a.optJSONObject(it)?.optBoolean("signedOut")==true } } ?: false
        val signedOut=status.has("signedOut") && !status.isNull("signedOut")
        return status.optBoolean("device") && (cards?.length() ?: 0)<=1 && !signedOutCard && !signedOut
    }
    /** The WebView plan's S5: the page's plain code start - the one visible account opens by its PIN (not by the device key),
     * nobody signed out; with the fingerprint sign-in on its prompt comes first (S5b). A hidden account beside it changes
     * nothing here (its card never shows). */
    fun code(status:JSONObject):Boolean {
        val cards=status.optJSONArray("accounts")
        val signedOutCard=cards?.let { a -> (0 until a.length()).any { a.optJSONObject(it)?.optBoolean("signedOut")==true } } ?: false
        val signedOut=status.has("signedOut") && !status.isNull("signedOut")
        return !status.optBoolean("device") && (cards?.length() ?: 0)==1 && !signedOutCard && !signedOut
    }
}

/** The pad's words after a wrong code at the native start (lockcode-rules.js refusalText): the wrong code, and the attempts
 * left before the vault's pause when one or two are. During a pause the pad counts it down itself (no words). */
internal object NativeStartWords {
    fun refusal(context:Context,failures:Int):String {
        val wrong=context.getString(R.string.start_code_wrong)
        return when(5-failures) { 1 -> wrong+context.getString(R.string.start_code_more_one);2 -> wrong+context.getString(R.string.start_code_more_two);else -> wrong }
    }
}

/** The page's own flags in its localStorage, read - never written - once it has loaded (the native start's route needs
 * them while the page still writes them). Nothing of them is logged. Main thread. */
internal object PageFlags {
    val KEYS=listOf("sm_accepted_policy","sm_local_start_off","sm_force_accounts","sm_create_account","sm_native_reconnect",
        "sm_native_chats","sm_v2_offer_phrase","sm_lang","sm_code_tries","sm_native_frames")
    @Volatile var values:Map<String,String?> = emptyMap(); private set
    /** Uptime of the last read (0: never). */
    @Volatile var readAt=0L; private set
    /** No page's storage to read any more - the start goes on with none of its flags (the terms' own
     * acceptance is kept natively, NativeLegal). */
    fun settle() { if(readAt==0L)readAt=SystemClock.uptimeMillis() }
    fun get(key:String):String? = values[key]
}

/** The page's sm_local_start_off kept natively (review 2026-11-13: with no page nothing kept it any more). A start on the
 * line without dialing (openLocal) is used until it fails once on this phone; from then on every open dials first. */
internal object LocalStart {
    private fun prefs(context:android.content.Context)=context.applicationContext.getSharedPreferences("skam-local-start",android.content.Context.MODE_PRIVATE)
    fun off(context:android.content.Context)=prefs(context).getBoolean("off",false) || PageFlags.get("sm_local_start_off")=="1"
    fun failed(context:android.content.Context) { prefs(context).edit().putBoolean("off",true).apply() }
}

/** The start's steps in the log: milliseconds since the process started (durations only, never content). */
internal object StartTiming {
    private val origin=runCatching { android.os.Process.getStartUptimeMillis() }.getOrDefault(SystemClock.uptimeMillis())
    private val marked=java.util.concurrent.ConcurrentHashMap<String,Long>()
    /** [step] once per process (a later one of the same name is a new session's: logged with its own time again). */
    fun mark(step:String,again:Boolean=false) {
        val now=SystemClock.uptimeMillis()-origin
        if(!again && marked.putIfAbsent(step,now)!=null)return
        if(again)marked[step]=now
        try { android.util.Log.w("SKAM","start: $step at $now ms") } catch(_:Throwable) { }
    }
}
