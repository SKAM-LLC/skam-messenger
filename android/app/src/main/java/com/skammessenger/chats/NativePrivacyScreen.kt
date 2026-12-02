package com.skammessenger.chats

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.R

/** What «Приватность» reads and does (NativeTextPlugin). Off Main ([run]): [receipts], [incoming], [setIncoming], [blocked],
 * [unblock]; the rest Main. The account's own choices the page still keeps go through it ([setReceipts], [setGroupJoin],
 * [removePhoto]). */
internal interface PrivacySource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun receipts():Boolean
    fun setReceipts(on:Boolean)
    /** "auto", "contacts" or "invite" (group-join.js), or null when it could not be read. */
    fun groupJoin(done:(String?)->Unit)
    /** False: it was not kept. */
    fun setGroupJoin(mode:String,done:(Boolean)->Unit)
    /** The server's privacy_state (null: no answer). */
    fun incoming():IncomingPolicy?
    /** The server's set_privacy; the choice it keeps now. Throws when it did not answer. */
    fun setIncoming(messages:String,media:String,voice:String):IncomingPolicy
    /** The accounts this one blocked (account → the name shown), or null with no answer. */
    fun blocked():List<Pair<String,String>>?
    fun unblock(peer:String)
    /** The page removes this account's photo (native-profile-photos.js) and tells how it went. */
    fun removePhoto()
    /** Off Main: who gets the photo - mode 0 contacts, 1 everyone, 2 everyone but the listed. */
    fun photoAudience():Pair<Int,List<String>> = 0 to emptyList()
    /** Off Main: a new choice kept (throws when it was not). */
    fun setPhotoAudience(mode:Int,except:List<String>) {}
    /** Off Main: the added contacts and everyone with a chat, each with the name shown. */
    fun photoPeople():List<Pair<String,String>> = emptyList()
    /** Off Main: who sees that this account is online - "all", "contacts" or "nobody";
     * null without an answer (an older server says nothing of it). */
    fun presenceWho():String? = null
    /** Off Main: the new choice kept (throws when it was not). */
    fun setPresenceWho(who:String) {}
}

/** Settings → «Приватность» natively, with the page section's pages
 * (screens.js organizeSettings "privacy" and its children): «Фото профиля», «Входящие сообщения», «Группы», read receipts
 * and the blocked accounts. Main thread. */
internal class NativePrivacyScreen private constructor(activity:ComponentActivity,private val source:PrivacySource,onClosed:()->Unit,
    private val photoOnly:Boolean=false,private val security:SecuritySource?=null):
    NativeSettingsCover(activity,R.string.settings_privacy,onClosed) {
    companion object {
        /** [photoOnly]: «Кто видит фото» from the account page - the photo page alone, Back closes it. */
        fun show(activity:ComponentActivity,source:PrivacySource,onClosed:()->Unit,photoOnly:Boolean=false,security:SecuritySource?=null)=
            NativePrivacyScreen(activity,source,onClosed,photoOnly,security).also { it.mount() }
        private val VALUES=listOf("all","mutual","none")
        private val JOIN=listOf("auto","contacts","invite")
    }
    private enum class Page { HOME,PHOTO,PHOTO_EXCEPT,INCOMING,BLOCKED }
    /** The photo's audience as kept (null: not read yet) and, on «Все, кроме…», the people and who is out. */
    private var audience:Pair<Int,List<String>>?=null
    private var people:List<Pair<String,String>>?=null
    private var picked:MutableSet<String>?=null
    /** Something was switched on «Все, кроме…» (review 2026-10-26: just looking and Back must not change the choice). */
    private var pickedChanged=false
    private var page=Page.HOME
    private var receipts:Boolean?=null
    private var join:String?=null
    /** «Кто видит, что я в сети» as the server keeps it (null: not read, or an older server). */
    private var presence:String?=null
    /** null with [incomingRead]: no answer. */
    private var policy:IncomingPolicy?=null
    private var incomingRead=false
    private var blocked:List<Pair<String,String>>?=null
    private var blockedRead=false
    /** «Убрать фото» was confirmed a moment ago: one removal at a time (review 2026-10-21; the page disabled its button). */
    private var removingUntil=0L
    /** The account's entry
     * facts (whether it can be hidden) and the app-wide screenshot switch, as «Безопасность» read them. */
    private var guardFacts:JSONObject?=security?.let { NativeSecurityScreen.kept(it.me) }
    private var shots:Boolean?=null
    private var settingShots=false
    /** «Быстрый приём (24 ч)» (on by default); null until read. */
    private var fast:Boolean?=null
    private var settingFast=false
    private var flowAt=0L

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start() {
        if(security!=null && !photoOnly) { shots=com.skammessenger.ScreenCapturePolicy.allowed(activity);readGuard() }
        if(photoOnly)show(Page.PHOTO) else render()
        load({ source.receipts() }) { r -> receipts=r ?: true;render() }
        source.groupJoin { m -> if(isClosed)return@groupJoin;join=m;render() }
        load({ source.presenceWho() }) { r -> presence=r;render() }
    }
    override fun back():Boolean {
        if(page==Page.PHOTO_EXCEPT) { if(pickedChanged)saveExcept() else picked=null;show(Page.PHOTO);return true }
        if(page==Page.HOME || photoOnly)return false
        show(Page.HOME);return true
    }
    private fun show(p:Page) {
        val back=p==Page.HOME && page!=Page.HOME
        val moved=p!=page
        page=p
        retitle(s(when(p) { Page.HOME -> R.string.settings_privacy;Page.PHOTO -> R.string.privacy_photos;Page.PHOTO_EXCEPT -> R.string.privacy_photo_except_title
            Page.INCOMING -> R.string.privacy_incoming
            Page.BLOCKED -> R.string.privacy_blocked }))
        when(p) {
            Page.INCOMING -> { incomingRead=false;policy=null;load({ source.incoming() }) { r -> incomingRead=true;policy=r;render() } }
            Page.BLOCKED -> readBlocked()
            Page.PHOTO -> if(audience==null)load({ source.photoAudience() }) { r -> audience=r ?: (0 to emptyList());render() }
            Page.PHOTO_EXCEPT -> { people=null;pickedChanged=false;picked=audience?.second?.toMutableSet() ?: mutableSetOf()
                load({ source.photoPeople() }) { r -> people=r ?: emptyList();render() } }
            else -> {}
        }
        render()
        // The page's settings slide between sections (screens.js renderSettingsView): an inner page comes in from the right.
        if(moved)Motion.contentIn(body,back)
    }
    private fun readBlocked() { blockedRead=false;blocked=null;load({ source.blocked() }) { r -> blockedRead=true;blocked=r;render() } }
    override fun render() {
        body.removeAllViews()
        when(page) { Page.HOME -> home();Page.PHOTO -> photo();Page.PHOTO_EXCEPT -> photoExcept();Page.INCOMING -> incoming();Page.BLOCKED -> blockedList() }
    }
    private fun valueLabel(v:String)=s(when(v) { "all" -> R.string.privacy_all;"mutual" -> R.string.privacy_mutual;else -> R.string.privacy_none })
    private fun joinLabel(v:String?)=when(v) { "auto" -> s(R.string.privacy_join_auto);"contacts" -> s(R.string.privacy_join_contacts);"invite" -> s(R.string.privacy_join_invite);else -> "" }
    private fun home() {
        val who=group(R.string.privacy_who)
        row(who,s(R.string.privacy_photos),null,null) { show(Page.PHOTO) }
        row(who,s(R.string.privacy_incoming),null,null) { show(Page.INCOMING) }
        row(who,s(R.string.privacy_groups),joinLabel(join).ifEmpty { null },null,enabled=join!=null) { pickJoin() }
        // «в сети» in a chat's header only for whom this account allows.
        if(presence!=null)row(who,s(R.string.privacy_presence),presenceLabel(presence),null) { pickPresence() }
        // Read receipts are always sent - no row.
        val safety=group(null)
        row(safety,s(R.string.privacy_blocked),null,null) { show(Page.BLOCKED) }
        hidingAndShots()
        // Where the law asks for the ad consent (UMP), it can be changed here.
    }
    /** «Скрыть аккаунт» (an account with a code) and «Разрешить снимки экрана» - moved here from «Безопасность». */
    private fun hidingAndShots() {
        val sec=security ?: return
        val card=group(null)
        val f=guardFacts
        if(f!=null && !f.optBoolean("device"))
            row(card,s(R.string.sec_hide),null,null) { if(f.optBoolean("hideable") && !f.optBoolean("hidden"))hideIntro() else flow("hide") }
        row(card,s(R.string.sec_shots),null,shots ?: false,enabled=shots!=null) { on ->
            val want=on==true;shots=want;settingShots=true;render()
            sec.ask("setScreenshots",want) { r -> if(isClosed)return@ask;settingShots=false
                when {
                    r==null -> readGuard()
                    !r.optBoolean("ok") -> { toast(s(R.string.sec_shots_failed));shots=!want;render() }
                } } }
        // This phone carries the envelopes of its contacts nearby for the contacts they cannot
        // reach (sealed - neither the words nor whom they are for are seen here). Off until turned on.
        row(card,s(R.string.link_relay_title),null,com.skammessenger.link.LinkRelay.enabled(activity)) { on ->
            com.skammessenger.link.LinkRelay.setEnabled(activity,on==true);render() }
        // The closed app receives by itself for 24 h after an opening.
        row(card,s(R.string.background_intake_title),null,fast ?: true,enabled=fast!=null) { on ->
            val want=on==true;fast=want;settingFast=true;render()
            sec.ask("setFastIntake",want) { r -> if(isClosed)return@ask;settingFast=false
                if(r==null || !r.optBoolean("ok")) { toast(s(R.string.nps_failed));fast=!want;render() } } }
    }
    private fun readGuard() {
        val sec=security ?: return
        sec.ask("securityFacts",null) { r -> if(isClosed)return@ask
            (if(r?.optBoolean("ok")==true)r.optJSONObject("v") else null)?.let { guardFacts=it;NativeSecurityScreen.keep(sec.me,it);if(page==Page.HOME)render() } }
        if(!settingShots)sec.ask("screenshots",null) { r -> if(isClosed || settingShots)return@ask
            r?.optJSONObject("v")?.let { shots=it.optBoolean("on");if(page==Page.HOME)render() } }
        if(!settingFast)sec.ask("fastIntake",null) { r -> if(isClosed || settingFast)return@ask
            r?.optJSONObject("v")?.let { fast=it.optBoolean("on");if(page==Page.HOME)render() } }
    }
    /** Back from a flow (the hiding's pad): what it changed is read again. */
    override fun resumed() { readGuard() }
    private fun flow(name:String) {
        val now=android.os.SystemClock.elapsedRealtime();if(now-flowAt<1500)return;flowAt=now
        security?.action(name)
        for(ms in listOf(1200L,4000L,8000L))main.postDelayed({ if(!isClosed)readGuard() },ms)
    }
    private fun hideIntro() {
        val text=listOf(s(R.string.sec_hide_intro),s(R.string.sec_hide_then),s(R.string.sec_hide_finger)).joinToString("\n\n")
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.sec_hide)).setMessage(text).setNegativeButton(s(R.string.notif_cancel),null)
            .setPositiveButton(s(R.string.sec_hide_next)) { _,_ -> if(!isClosed && alive())flow("hide:go") }.create())
    }
    private fun presenceLabel(v:String?)=s(when(v) { "all" -> R.string.privacy_presence_all;"nobody" -> R.string.privacy_presence_nobody;else -> R.string.privacy_presence_contacts })
    private fun pickPresence() {
        val modes=listOf("all","contacts","nobody")
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.privacy_presence)).setSingleChoiceItems(modes.map { presenceLabel(it) }.toTypedArray(),modes.indexOf(presence)) { d,i ->
            d.dismiss();if(isClosed || !alive())return@setSingleChoiceItems
            val mode=modes[i];if(mode==presence)return@setSingleChoiceItems
            load({ runCatching { source.setPresenceWho(mode);true }.getOrDefault(false) }) { ok -> if(isClosed)return@load
                if(ok==true) { presence=mode;render() } else toast(s(R.string.privacy_save_failed)) }
        }.create())
    }
    private fun pickJoin() {
        val labels=JOIN.map { joinLabel(it) }
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.privacy_join_title)).setSingleChoiceItems(labels.toTypedArray(),JOIN.indexOf(join)) { d,i ->
            d.dismiss();if(isClosed || !alive())return@setSingleChoiceItems
            val mode=JOIN[i];if(mode==join)return@setSingleChoiceItems
            source.setGroupJoin(mode) { ok -> if(isClosed)return@setGroupJoin
                if(ok) { join=mode;render() } else toast(s(R.string.privacy_save_failed)) }
        }.create())
    }
    private fun photo() {
        // «всем / контактам / всем, кроме» - the people to leave out picked from everyone with a chat too.
        val card=group(R.string.privacy_photo_who)
        val a=audience
        fun choice(mode:Int,title:Int,sub:String?) = pick(card,s(title),sub,a?.first==mode,enabled=a!=null) {
            if(mode==2) { show(Page.PHOTO_EXCEPT);return@pick }
            if(a?.first==mode)return@pick
            saveAudience(mode,emptyList())
        }
        choice(1,R.string.privacy_photo_all,null)
        choice(0,R.string.privacy_photo_contacts,null)
        choice(2,R.string.privacy_photo_except,if(a?.first==2)s(R.string.privacy_photo_except_count,a.second.size) else null)
        val actions=group(null)
        val removing=android.os.SystemClock.elapsedRealtime()<removingUntil
        row(actions,s(R.string.privacy_photo_remove),null,null,enabled=!removing,danger=true) {
            confirm(s(R.string.privacy_photo_remove_title),s(R.string.privacy_photo_remove_text),s(R.string.privacy_photo_remove)) {
                if(android.os.SystemClock.elapsedRealtime()<removingUntil)return@confirm
                removingUntil=android.os.SystemClock.elapsedRealtime()+8_000L;source.removePhoto();render()
                main.postDelayed({ if(!isClosed && page==Page.PHOTO)render() },8_100L)
            }
        }
    }
    private fun saveAudience(mode:Int,except:List<String>) {
        change({ source.setPhotoAudience(mode,except) },R.string.privacy_saved,R.string.privacy_save_failed) {
            load({ source.photoAudience() }) { r -> if(r!=null)audience=r;render() } }
    }
    /** «Все, кроме…»: everyone with a chat and every added contact, a switch each (on: does not see the photo). */
    private fun photoExcept() {
        val list=people
        if(list==null) { note(s(R.string.privacy_photo_people_loading));return }
        if(list.isEmpty()) { note(s(R.string.privacy_photo_people_none));return }
        val out=picked ?: mutableSetOf<String>().also { picked=it }
        val card=group(null)
        for((peer,name) in list.sortedBy { it.second.lowercase() })
            row(card,name,null,peer in out) { on -> if(on==true)out.add(peer) else out.remove(peer);pickedChanged=true;render() }
        val save=group(null)
        row(save,s(R.string.privacy_photo_except_save),null,null) { saveExcept();show(Page.PHOTO) }
    }
    private fun saveExcept() {
        val out=picked ?: return;picked=null
        val now=audience
        if(now!=null && now.first==2 && now.second.toSet()==out)return
        saveAudience(2,out.sorted())
    }
    private fun incoming() {
        val card=group(R.string.privacy_who_may)
        val p=policy
        val fields=listOf(Triple("messages",R.string.privacy_messages,p?.messages),Triple("media",R.string.privacy_media,p?.media),Triple("voice",R.string.privacy_voice,p?.voice))
        // A stricter «Кто может мне писать» holds for the attachments and voice messages too (the note below says so): their rows
        // say what holds (2026-11-19: «Никто» for messages, «Все» under photos and voice).
        fun strict(v:String)=VALUES.indexOf(v).coerceAtLeast(0)
        for((key,title,value) in fields)
            row(card,s(title),value?.let { v -> if(key!="messages" && p!=null && strict(p.messages)>strict(v))s(R.string.privacy_as_messages,valueLabel(p.messages)) else valueLabel(v) } ?: "",
                null,enabled=p!=null) { pickIncoming(key,title) }
        if(incomingRead && p==null) { note(s(R.string.privacy_settings_offline));group(null).also { row(it,s(R.string.privacy_retry),null,null) { show(Page.INCOMING) } } }
    }
    private fun pickIncoming(key:String,title:Int) {
        val p=policy ?: return
        val now=when(key) { "messages" -> p.messages;"media" -> p.media;else -> p.voice }
        val labels=VALUES.map { valueLabel(it) }
        dialog(AlertDialog.Builder(activity).setTitle(s(title)).setSingleChoiceItems(labels.toTypedArray(),VALUES.indexOf(now)) { d,i ->
            d.dismiss();if(isClosed || !alive())return@setSingleChoiceItems
            val v=VALUES[i];if(v==now)return@setSingleChoiceItems
            var saved:IncomingPolicy?=null
            change({ saved=source.setIncoming(if(key=="messages")v else p.messages,if(key=="media")v else p.media,if(key=="voice")v else p.voice) },
                R.string.privacy_saved,R.string.privacy_save_unconfirmed) {
                    // Not confirmed: read again, only while that page is still the one shown (review 2026-10-21).
                    val got=saved
                    if(got!=null)policy=got else if(page==Page.INCOMING)show(Page.INCOMING) else policy=null
                    render() }
        }.create())
    }
    private fun blockedList() {
        val list=blocked
        if(!blockedRead)return
        if(list==null) { note(s(R.string.safety_offline));group(null).also { row(it,s(R.string.privacy_retry),null,null) { readBlocked() } };return }
        if(list.isEmpty()) { note(s(R.string.privacy_blocked_none));return }
        val card=group(null)
        for((peer,name) in list) row(card,name,null,null) {
            confirm(s(R.string.safety_unblock_title),s(R.string.safety_unblock_text),s(R.string.contact_unblock)) {
                change({ source.unblock(peer) },R.string.safety_unblocked,R.string.safety_offline,::readBlocked) }
        }
    }
}
