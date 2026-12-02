package com.skammessenger.chats

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.R

/** One phone of this account as its signed device list names it. */
internal data class OwnPhone(val device:String,val active:Boolean,val thisDevice:Boolean,val issued:Long?)

/** What «Безопасность» reads and does (NativeTextPlugin). The account's codes and its hiding stay the page's flows (the codes
 * typed on the native pad): [action] starts them; [ask] reads what takes a moment (the page answers later). Main thread but
 * [phones] and [revoke], off Main ([run]). */
internal interface SecuritySource {
    /** The open account (the facts kept between openings are its own). */
    val me:String get()=""
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    /** "securityFacts", "setAutoLock" (seconds), "screenshots", "setScreenshots" (on): {ok, v} or {ok:false, e}; null: no answer. */
    fun ask(name:String,arg:Any?,done:(JSONObject?)->Unit)
    /** "entry", "code", "hide", "logout", "erase" (this phone only) or "delete". */
    fun action(name:String)
    fun phones():List<OwnPhone>
    fun revoke(device:String)
    /** «Подключить телефон по QR» (the account's code first, then the camera). */
    fun link() {}
    /** «Резервная копия» stands here - the recovery phrase's own secure window (the PIN first). */
    fun showPhrase() {}
    /** Off Main: how many months unused before the server deletes the account (1, 3 or 6); [months] set first when given.
     * Null: no answer. */
    fun away(months:Int?):Int?=null
}

/** Settings → «Безопасность» of a V2 account natively (screens.js organizeSettings
 * "security", native-security.js rows, screen-capture.js, own-devices.js and the «Управление аккаунтом» page): the entry, the
 * code, auto-lock, hiding the account, screenshots, the phones of the account, and sign-out / deletion. Main thread. */
internal class NativeSecurityScreen private constructor(activity:ComponentActivity,private val source:SecuritySource,onClosed:()->Unit,
                                                        /** Opened from «Устройства» on the
                                                         * settings home - its devices page at once, Back closes it. */
                                                        private val devicesOnly:Boolean=false):
    NativeSettingsCover(activity,R.string.settings_security,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:SecuritySource,onClosed:()->Unit,devicesOnly:Boolean=false)=NativeSecurityScreen(activity,source,onClosed,devicesOnly).also { it.mount() }
        /** The last facts read in this run: a
         * screen opened again shows them at once and reads them anew behind. Dropped with the account (lock). */
        @Volatile private var lastFacts:Pair<String,JSONObject>?=null
        fun forget() { lastFacts=null }
        /** The facts read before the screen is opened. */
        fun keep(me:String,v:JSONObject) { if(me.isNotEmpty())lastFacts=me to v }
        fun known(me:String)=lastFacts?.first==me
        /** «Приватность» shows its hiding row
         * from the facts already read (warmSecurity, «Безопасность») and reads them anew behind. */
        fun kept(me:String):JSONObject?=lastFacts?.takeIf { me.isNotEmpty() && it.first==me }?.second
    }
    private enum class Page { HOME,DEVICES,KEY,SESSION }
    private var page=Page.HOME
    private var facts:JSONObject?=lastFacts?.takeIf { it.first==source.me }?.second
    private var factTries=0
    private var phones:List<OwnPhone>?=null
    private var phonesFailed=false
    private var startedAt=0L
    private var factsFailed=false

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    // The phone's value is the open account's.
    override fun start() {
        if(devicesOnly) { page=Page.DEVICES;retitle(s(R.string.sec_devices));readPhones();main.postDelayed(phonesTick,15_000) }
        render();read() }
    // Back from a flow (the pad, a sheet): what it changed is read again.
    override fun resumed() { read() }
    private fun read() {
        source.ask("securityFacts",null) { r -> if(isClosed)return@ask
            val v=if(r?.optBoolean("ok")==true)r.optJSONObject("v") else null
            if(v!=null) { facts=v;factsFailed=false;factTries=0;lastFacts=source.me to v;render();return@ask }
            // A read that failed (the page busy at the start) is asked again by itself - 1, 2, 4, then every 8 s while the screen
            // is open; nothing says it failed.
            factTries++
            body.postDelayed({ if(!isClosed && facts==null)read() },minOf(8000L,1000L shl minOf(factTries-1,3)))
            render() }
    }
    override fun back():Boolean { if(page==Page.HOME || (devicesOnly && page==Page.DEVICES))return false;show(if(devicesOnly)Page.DEVICES else Page.HOME);return true }
    private fun show(p:Page) {
        val back=p==Page.HOME;page=p
        retitle(s(when(p) { Page.HOME -> R.string.settings_security;Page.DEVICES -> R.string.sec_devices;Page.KEY -> R.string.sec_key;Page.SESSION -> R.string.sec_session }))
        if(p==Page.DEVICES) { readPhones();main.removeCallbacks(phonesTick);main.postDelayed(phonesTick,15_000) }
        render();Motion.contentIn(body,back)
    }
    /** While the devices page is open its list is read again every 15 s, quietly - shown anew only when it changed. */
    private val phonesTick=object:Runnable { override fun run() {
        if(isClosed || page!=Page.DEVICES)return
        if(!busy)this@NativeSecurityScreen.run(Runnable { val r=runCatching { source.phones() }.getOrNull()
            main.post { if(isClosed || page!=Page.DEVICES || busy || r==null || r==phones)return@post;phones=r;phonesFailed=false;render() } })
        main.postDelayed(this,15_000) } }
    private var phraseAt=0L
    /** The phrase's window asked for a moment ago: a second tap does not ask for another. */
    private fun phraseOnce() { val now=android.os.SystemClock.elapsedRealtime();if(now-phraseAt<1500)return;phraseAt=now;source.showPhrase() }
    /** A flow of the page, not twice in a row. */
    private fun start(name:String) { val now=android.os.SystemClock.elapsedRealtime();if(now-startedAt<1500)return;startedAt=now;source.action(name)
        // The flow's sheet or pad may not pause the app (a fingerprint turned off asks nothing): read again a few times.
        // The fingerprint's system prompt is a window over the app, not a pause: the reads come often in the first seconds.
        for(ms in listOf(1200L,2500L,4000L,5500L,8000L,15000L,30000L))main.postDelayed({ if(!isClosed)read() },ms) }
    override fun render() {
        body.removeAllViews()
        when(page) { Page.HOME -> home();Page.DEVICES -> devices();Page.KEY -> note(s(R.string.sec_key_note));Page.SESSION -> session() }
    }
    private fun autoLockLabel(f:JSONObject,v:Int?):String { val a=f.optJSONArray("choices") ?: return ""
        return (0 until a.length()).map { a.optJSONObject(it) }.firstOrNull { it?.optInt("value")==v }?.optString("label").orEmpty() }
    private fun home() {
        val f=facts
        val guard=group(R.string.sec_guard)
        if(f==null) { row(guard,s(R.string.sec_entry),s(if(factsFailed)R.string.sec_facts_failed else R.string.mod_loading),null,enabled=factsFailed) {
            factsFailed=false;render();read() } }
        else {
            val device=f.optBoolean("device")
            val kind=f.optString("kindLabel")
            row(guard,s(R.string.sec_entry),if(device)s(R.string.sec_no_code) else if(f.optBoolean("finger"))s(R.string.sec_finger_pin) else kind,null) { pickEntry(f) }
            if(!device) {
                row(guard,s(R.string.sec_code),kind,null) { start("code") }
                val v=if(f.isNull("autoLock"))null else f.optInt("autoLock")
                row(guard,s(R.string.sec_autolock),if(v==null)s(R.string.sec_unavailable) else autoLockLabel(f,v),null,enabled=v!=null) { pickAutoLock(f,v) }
            }
        }
        // «Скрыть аккаунт» and «Разрешить снимки экрана» stand in «Приватность» now (NativePrivacyScreen).
        val more=group(R.string.sec_more)
        row(more,s(R.string.sec_devices),null,null) { show(Page.DEVICES) } // No description.
        // No page of its own any more -
        // the row opens the phrase's window at once (its PIN asked there), with no words under it.
        row(more,s(R.string.settings_backup),null,null) { phraseOnce() }
        // No «Приватный ключ» page - the account's key is its recovery phrase (Резервная копия).
        row(more,s(R.string.sec_session),null,null) { show(Page.SESSION) }
    }
    /** «Вход в приложение» natively (the page's sheet came through the mirror): the choice goes to the page's own flow, whose
     * PIN steps are on the native pad (native-security.js applyEntry). */
    private fun pickEntry(f:JSONObject) {
        val current=if(f.optBoolean("device"))0 else if(f.optBoolean("finger"))2 else 1
        val values=listOf("none","pin","finger")
        // The names say it all - no explanation under each choice and no note below.
        val items=arrayOf<CharSequence>(s(R.string.sec_no_code),f.optString("kindLabel").ifEmpty { s(R.string.sec_entry_pin) },s(R.string.sec_finger_pin))
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.sec_entry)).setSingleChoiceItems(items,current) { d,i ->
            d.dismiss();if(isClosed || !alive() || i==current)return@setSingleChoiceItems
            start("entry:"+values[i])
        }.setNegativeButton(s(R.string.notif_cancel),null).create())
    }
    private fun pickAutoLock(f:JSONObject,now:Int?) {
        val a=f.optJSONArray("choices") ?: return
        val values=(0 until a.length()).map { a.optJSONObject(it).optInt("value") };val labels=(0 until a.length()).map { a.optJSONObject(it).optString("label") }
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.sec_autolock)).setMessage(null).setSingleChoiceItems(labels.toTypedArray(),values.indexOf(now)) { d,i ->
            d.dismiss();if(isClosed || !alive() || values[i]==now || busy)return@setSingleChoiceItems
            busy=true;render()
            source.ask("setAutoLock",values[i]) { r -> if(isClosed)return@ask;busy=false
                if(r?.optBoolean("ok")!=true)toast(r?.optString("e")?.ifEmpty { null } ?: s(R.string.sp_save_failed));read() }
        }.create())
    }
    private fun readPhones() {
        phones=null;phonesFailed=false
        if(!run(Runnable { val r=runCatching { source.phones() }
                main.post { if(isClosed)return@post;phones=r.getOrNull();phonesFailed=r.isFailure;render() } }))close()
    }
    private fun day(ms:Long)=java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms))
    private fun added(p:OwnPhone)=p.issued?.let { s(R.string.sec_added,day(it)) } ?: s(R.string.sec_added_unknown)
    private fun devices() {
        val list=phones
        if(list==null) { note(if(phonesFailed)s(R.string.sec_devices_failed) else s(R.string.sec_devices_loading))
            if(phonesFailed)group(null).also { row(it,s(R.string.privacy_retry),null,null) { readPhones() } } }
        else { val card=group(null)
            // This phone first, then the others that are on, then the ones removed earlier.
            val gone=forgotten()
            for(p in list.filter { it.active || it.thisDevice || it.device !in gone }
                    .sortedWith(compareBy<OwnPhone> { if(it.thisDevice)0 else if(it.active)1 else 2 }.thenByDescending { it.issued ?: 0L })) {
                val sub=if(p.active)added(p) else added(p)+" · "+s(R.string.sec_off)
                val revocable=p.active && !p.thisDevice
                // A removed phone's
                // record goes off this list with its bin. Only from the list on this phone: the server keeps the account's signed
                // removal (the other people's apps refuse that phone by it); a phone that is on is switched off first.
                val bin=if(!p.active && !p.thisDevice)Triple("trash",s(R.string.sec_device_forget)) { forget(p.device);render() } else null
                row(card,s(if(p.thisDevice)R.string.sec_this_phone else R.string.sec_other_phone),sub,null,
                    enabled=!busy,danger=revocable,end=bin) {
                    if(!revocable)return@row
                    confirm(s(R.string.sec_off_title),p.issued?.let { s(R.string.sec_off_text_date,day(it)) } ?: s(R.string.sec_off_text),s(R.string.sec_off_go)) {
                        if(busy)return@confirm
                        busy=true;render()
                        if(!run(Runnable { val r=runCatching { source.revoke(p.device) }
                                main.post { if(isClosed)return@post;busy=false
                                    toast(s(if(r.isSuccess)R.string.sec_off_done else if((r.exceptionOrNull() as? com.skammessenger.history.VaultException)?.code==com.skammessenger.history.VaultError.LOCKED)R.string.sec_open_again else R.string.sec_off_failed))
                                    readPhones() } })) { busy=false;render() }
                    } } } }
        // The new phone shows a QR, this one reads it; the code comes to «S.K.A.M — system».
        group(null).also { row(it,s(R.string.sec_link),null,null,enabled=!busy) { source.link() } }
    }
    /** The removed phones this account took off its list here (device ids, per account). */
    private fun prefs()=activity.getSharedPreferences("skam-forgotten-devices",android.content.Context.MODE_PRIVATE)
    private fun forgotten():Set<String> = prefs().getStringSet(source.me,null)?.toSet() ?: emptySet()
    private fun forget(device:String) { prefs().edit().putStringSet(source.me,forgotten()+device).apply() }
    private fun session() {
        val card=group(null)
        // No way to sign out as such - deleting was the only way out.
        // Leaving this phone only - the account and
        // its messages are erased here (its own confirmation), the server and the other phones keep it.
        row(card,s(R.string.sec_sign_out_here),null,null) { start("erase") }
        // Deleted by the server when unused this long (server/account-away.js).
        row(card,s(R.string.sec_away),awayMonths?.let { awayLabel(it) } ?: "…",null) { pickAway() }
        row(card,s(R.string.sec_delete),null,null,danger=true) { start("delete") }
        if(awayMonths==null && !awayAsked) { awayAsked=true;run(Runnable { val m=source.away(null);main.post { if(!isClosed && m!=null) { awayMonths=m;render() } } }) }
    }
    private var awayMonths:Int?=null
    private var awayAsked=false
    private fun awayLabel(m:Int)=s(when(m) { 1 -> R.string.sec_away_1;3 -> R.string.sec_away_3;else -> R.string.sec_away_6 })
    private fun pickAway() {
        fun set(m:Int)=run(Runnable { val got=source.away(m)
            main.post { if(isClosed)return@post;if(got!=null) { awayMonths=got;render() } else toast(s(R.string.safety_offline)) } })
        // A shorter time is confirmed: the account goes for good when it is not opened that long.
        val choices=listOf(1,3,6).map { m -> awayLabel(m) to { if(m!=awayMonths) { if(m<6)confirm(s(R.string.sec_away_confirm,awayLabel(m)),
            s(R.string.sec_away_confirm_text),s(R.string.sec_away_confirm_yes,awayLabel(m))) { set(m) } else set(m) } } }
        NativeChoiceSheet.show(activity,s(R.string.sec_away),null,choices,s(R.string.chats_cancel))
    }
}
