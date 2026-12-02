package com.skammessenger.chats

import android.app.AlertDialog
import androidx.activity.ComponentActivity
import com.skammessenger.R

/** What «Уведомления» shows: the phone's permission, this account's closed-app notifications (null: not known), the phone's
 * always-on connection, the account's choices and «Не беспокоить» (null: off, -1: until turned on, else until that ms). */
internal data class NotificationsState(val permitted:Boolean,val push:Boolean?,val keepAlive:Boolean,val showContent:Boolean,
                                       val msgSound:Boolean,val callSound:Boolean,val snoozeUntil:Long?)

/** What «Уведомления» reads and does (NativeTextPlugin). [state], [setPush] and [setKeepAlive] off Main ([run]); the rest Main.
 * The account's choices are still kept by the page (its settings copy): [setChoice] and [setSnooze] go through it. */
internal interface NotificationsSource {
    fun alive():Boolean
    fun run(task:Runnable):Boolean
    fun state():NotificationsState
    /** Android's question (or its notification settings after a refusal); [done] with the state after it, or null when
     * Android's settings were opened instead (read again on the way back). */
    fun requestPermission(done:(Boolean?)->Unit)
    fun setPush(on:Boolean)
    fun setKeepAlive(on:Boolean):Boolean
    /** "showContent", "msgSound" or "callSound". */
    fun setChoice(name:String,on:Boolean)
    /** "on", "60", "480", "1440" or "-1" (the page's MUTE_CHOICES values). */
    fun setSnooze(value:String)
}

/** Settings → «Уведомления» natively, with the page section's rows and words
 * (screens.js renderSettingsContent + organizeSettings "notifications"): the permission, «Уведомления, когда SKAM закрыт»,
 * «Постоянное соединение», the text in notifications, the message and call sounds and «Не беспокоить». Read receipts are
 * the privacy section's, as on the page. Main thread. */
internal class NativeNotificationsScreen private constructor(activity:ComponentActivity,private val source:NotificationsSource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.settings_notifications,onClosed) { // the title of the row it opens from (UI audit 2026-11-04)
    companion object {
        fun show(activity:ComponentActivity,source:NotificationsSource,onClosed:()->Unit)=NativeNotificationsScreen(activity,source,onClosed).also { it.mount() }
    }
    private var state:NotificationsState?=null
    private var read=false
    /** Android's question is on screen: a second tap asks nothing (review 2026-10-21). */
    private var asking=false
    /** What was chosen here: the page keeps it a moment later (300 ms), so a read in between still shows it (review 2026-10-21). */
    private val chosen=HashMap<String,Boolean>()
    private var chosenSnooze:Pair<Long?,Boolean>?=null

    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    override fun start()=reload()
    override fun resumed() { if(read && !asking && !busy)reload() }
    private fun reload()=load({ source.state() }) { r -> read=true
        state=r?.let { st -> st.copy(showContent=chosen["showContent"] ?: st.showContent,msgSound=chosen["msgSound"] ?: st.msgSound,
            callSound=chosen["callSound"] ?: st.callSound,snoozeUntil=chosenSnooze?.first ?: st.snoozeUntil.takeIf { chosenSnooze==null }) }
        render() }
    private var keepAliveDropped=false
    private fun choose(name:String,on:Boolean,st:NotificationsState) {
        source.setChoice(name,on);chosen[name]=on
        state=when(name) { "showContent" -> st.copy(showContent=on);"msgSound" -> st.copy(msgSound=on);else -> st.copy(callSound=on) };render()
    }
    override fun render() {
        body.removeAllViews()
        if(!read)return
        val st=state
        if(st==null) { note(s(R.string.notif_read_failed));return }
        val notifications=group(null)
        // No row while Android allows them - only a way to allow them while it
        // does not (turning them off is «Не беспокоить» below, or Android's own switch).
        if(!st.permitted)row(notifications,s(R.string.notif_title),s(R.string.notif_denied),null,enabled=!asking) {
            asking=true;render()
            source.requestPermission { ok -> asking=false;if(isClosed)return@requestPermission
                if(ok==false)toast(s(R.string.notif_denied_toast));reload() } }
        // The per-kind switches mean nothing while notifications are off: dimmed, still changeable (UI audit 2026-10-11 F-15).
        val dim=if(st.permitted)1f else 0.55f
        // Notifications of a closed SKAM are always on - no switch here (Android's own switch above turns
        // all of them off). The always-on connection is offered only where push cannot be had.
        if(st.push==true && st.keepAlive && !keepAliveDropped) { keepAliveDropped=true;source.run { runCatching { source.setKeepAlive(false) };main.post { if(!isClosed)reload() } } }
        // No always-on connection row - the channel is gone (KeepAlive.retire).
        // No description.
        row(notifications,s(R.string.notif_content),null,st.showContent) { on -> choose("showContent",on==true,st) }
        row(notifications,s(R.string.notif_msg_sound),null,st.msgSound) { on -> choose("msgSound",on==true,st) }
        row(notifications,s(R.string.notif_call_sound),null,st.callSound) { on -> choose("callSound",on==true,st) }
        for(i in 1 until notifications.childCount)notifications.getChildAt(i).alpha=dim
        // A call goes on as a circle over the other apps (CallBubble) once Android allows SKAM to draw over
        // them; the row opens Android's own switch, and the state is read again on the way back.
        if(android.os.Build.VERSION.SDK_INT>=26) {
            val over=CallBubble.allowed(activity)
            row(notifications,s(R.string.notif_call_overlay),s(if(over)R.string.notif_call_overlay_on else R.string.notif_call_overlay_off),over) { _ ->
                runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:"+activity.packageName))) } }
        }
        // Google Play 2026-10-28: from Android 14 an incoming call's full screen over the lock screen needs Android's own
        // permission, which Google Play may not give by itself; without it the call comes as a banner. The row shows only while
        // it is missing and opens Android's switch (read again on the way back).
        if(android.os.Build.VERSION.SDK_INT>=34 && activity.getSystemService(android.app.NotificationManager::class.java)?.canUseFullScreenIntent()==false)
            row(notifications,s(R.string.notif_call_fullscreen),s(R.string.notif_call_fullscreen_off),false) { _ ->
                runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    android.net.Uri.parse("package:"+activity.packageName))) } }
        val dnd=group(R.string.notif_dnd)
        val now=System.currentTimeMillis()
        val until=st.snoozeUntil
        val status=when {
            until==null || (until!=-1L && until<=now) -> s(R.string.notif_dnd_off)
            until==-1L -> s(R.string.notif_dnd_forever)
            else -> ((until-now+59_999)/60000).coerceAtLeast(1).let { m -> if(m<60)s(R.string.notif_dnd_minutes,m.toInt()) else s(R.string.notif_dnd_hours,((m+30)/60).toInt()) }
        }
        row(dnd,s(R.string.notif_dnd_all),status,null) { pickSnooze() }
    }
    private fun pickSnooze() {
        val choices=listOf("on" to R.string.mute_on,"60" to R.string.mute_hour,"480" to R.string.mute_8h,"1440" to R.string.mute_day,"-1" to R.string.mute_forever)
        // What holds now is marked (2026-11-19: nothing was): «Со звуком» or «Навсегда»; a time still running is none of the
        // choices (its row says how long is left).
        val until=state?.snoozeUntil;val now=System.currentTimeMillis()
        val current=when { until==null || (until!=-1L && until<=now) -> 0;until==-1L -> 4;else -> -1 }
        dialog(AlertDialog.Builder(activity).setTitle(s(R.string.notif_dnd)).setSingleChoiceItems(choices.map { s(it.second) }.toTypedArray(),current) { d,i ->
            d.dismiss();if(isClosed || !alive())return@setSingleChoiceItems
            val v=choices[i].first;if(i==current)return@setSingleChoiceItems
            source.setSnooze(v)
            val next=when(v) { "on" -> null;"-1" -> -1L;else -> System.currentTimeMillis()+v.toLong()*60_000 }
            chosenSnooze=next to true;state=state?.copy(snoozeUntil=next);render()
        }.create())
    }
}
