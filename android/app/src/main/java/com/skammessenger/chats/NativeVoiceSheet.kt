package com.skammessenger.chats

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** What the voice channel's sheet reads and does (NativeTextPlugin over calls/NativeVoiceChannel). Main thread. */
internal interface VoiceSheetSource {
    val me:String
    /** This account's own name: its photo's letter (the row says «Вы»; 2026-11-19 the letter read «В»). */
    val ownName:String get()=""
    /** Off Main: how this account names [account]. */
    fun name(account:String):String
    fun run(task:Runnable)
    fun mute(muted:Boolean)
    fun leave()
    /** The «Вывод звука» chooser (the channel's mesh routes it). */
    fun sound()
}

/** The channel's sheet natively instead of the
 * page's (voice-channel.js openVoiceSheet) - who is in it and how each is connected, the microphone, the sound output and
 * leaving; drawn again from every state the channel publishes ([update]). A sheet from the bottom. Main thread. */
internal class NativeVoiceSheet(private val activity:Activity,private val source:VoiceSheetSource,private val onClosed:()->Unit) {
    private val ui=WalletUi(activity)
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private val dialog=Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
    private val body=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(18),ui.dp(16),ui.dp(18),ui.dp(18)) }
    private val names=HashMap<String,String>()
    private var state:JSONObject?=null
    private var closed=false

    fun show(first:JSONObject?) {
        state=first
        val sheet=ScrollView(activity).apply { isVerticalScrollBarEnabled=false;overScrollMode=android.view.View.OVER_SCROLL_NEVER;addView(body)
            background=GradientDrawable().apply { setColor(ui.surface);cornerRadii=floatArrayOf(ui.dp(24).toFloat(),ui.dp(24).toFloat(),ui.dp(24).toFloat(),ui.dp(24).toFloat(),0f,0f,0f,0f) } }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT));setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT)
            com.skammessenger.ScreenCapturePolicy.follow(activity,this);setWindowAnimations(R.style.SkamSheetWindow)
        }
        dialog.setOnDismissListener { if(!closed) { closed=true;onClosed() } }
        render();dialog.show();Motion.sheetUp(sheet,dialog)
    }
    /** The channel's new state (null: this phone is out of it). */
    fun update(next:JSONObject?) { if(closed)return;state=next;render() }
    fun close() { if(closed)return;closed=true;runCatching { dialog.dismiss() };onClosed() }

    private fun nameOf(account:String):String {
        names[account]?.let { return it }
        names[account]=account.take(9)+"…"
        source.run(Runnable { val n=runCatching { source.name(account) }.getOrNull()
            main.post { if(closed || n==null)return@post;names[account]=n;render() } })
        return names[account]!!
    }
    private fun render() {
        body.removeAllViews();body.addView(SheetLook.handle(activity,ui),SheetLook.handleParams(ui,body.paddingTop+((body.parent as? android.view.View)?.paddingTop ?: 0)))
        val st=state
        if(st==null) {
            body.addView(ui.text(activity.getString(R.string.voice_title),20f,true))
            body.addView(ui.text(activity.getString(R.string.voice_left),15f,secondary=true).apply { setPadding(0,ui.dp(6),0,ui.dp(12)) })
            body.addView(ui.button(activity.getString(R.string.voice_close)) { close() })
            return
        }
        body.addView(ui.text(st.optString("title").ifEmpty { activity.getString(R.string.voice_title) },20f,true))
        if(st.optBoolean("joining")) {
            body.addView(ui.text(activity.getString(R.string.voice_connecting),15f,secondary=true).apply { setPadding(0,ui.dp(6),0,ui.dp(12)) })
            action("phone-end",activity.getString(R.string.voice_leave),true) { source.leave();close() }
            return
        }
        val people=st.optJSONArray("people")
        val count=1+(people?.length() ?: 0)
        body.addView(ui.text(activity.getString(R.string.voice_count,count,st.optInt("max",8)),14f,secondary=true).apply { setPadding(0,ui.dp(4),0,ui.dp(10)) })
        val muted=st.optBoolean("muted")
        person(source.me,activity.getString(R.string.chats_you),activity.getString(if(muted)R.string.voice_me_muted else R.string.voice_me_on),muted,true,
            letterOf=source.ownName.ifBlank { activity.getString(R.string.chats_you) })
        for(i in 0 until (people?.length() ?: 0)) {
            val p=people!!.optJSONObject(i) ?: continue
            val peer=p.optString("peer")
            person(peer,nameOf(peer),activity.getString(when(p.optString("state")) { "connected" -> R.string.voice_connected;"failing" -> R.string.voice_failing;else -> R.string.voice_connecting }),false,
                p.optString("state")=="connected")
        }
        body.addView(ui.text(activity.getString(R.string.voice_note),13f,secondary=true).apply { setPadding(0,ui.dp(12),0,ui.dp(6)) })
        // The controls as the call screen's: the microphone, the sound, leaving.
        body.addView(LinearLayout(activity).apply {
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(0,ui.dp(8),0,0)
            addView(control(if(muted)"mic-off" else "mic",activity.getString(if(muted)R.string.voice_unmute else R.string.voice_mute),muted) { source.mute(!muted) },LinearLayout.LayoutParams(0,-2,1f))
            addView(control(soundIcon(),activity.getString(R.string.voice_sound),false) { source.sound() },LinearLayout.LayoutParams(0,-2,1f))
            addView(control("phone-end",activity.getString(R.string.voice_leave),false,danger=true) { source.leave();close() },LinearLayout.LayoutParams(0,-2,1f))
        })
    }
    private fun soundIcon()=when(runCatching { com.skammessenger.calls.AudioRoutes.current(activity) }.getOrNull()) {
        com.skammessenger.calls.AudioRoutes.Kind.BLUETOOTH -> "bluetooth";com.skammessenger.calls.AudioRoutes.Kind.WIRED -> "headphones"
        com.skammessenger.calls.AudioRoutes.Kind.EARPIECE -> "phone";else -> "speaker"
    }
    private fun person(account:String,name:String,status:String,off:Boolean,live:Boolean,letterOf:String=name) = body.addView(LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(6),0,ui.dp(6));minimumHeight=ui.dp(56)
        addView(ChatAvatarView(activity,ui.titleFont).apply { set(letterOf.trim().take(1).uppercase(),AvatarTone.colors(account),null) },LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)))
        addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0)
            addView(ui.text(name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
            addView(ui.text(status,13f,secondary=!live).apply { if(live)setTextColor(ui.accent) }) },LinearLayout.LayoutParams(0,-2,1f))
        addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(off)"mic-off" else "mic",if(off)ui.danger else ui.muted)) },LinearLayout.LayoutParams(ui.dp(20),ui.dp(20)))
        contentDescription="$name. $status"
    })
    private fun control(icon:String,label:String,pressed:Boolean,danger:Boolean=false,tap:()->Unit)=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;isClickable=true;contentDescription=label
        setOnClickListener { if(!closed)tap() }
        addView(ImageView(activity).apply {
            setImageDrawable(ui.icon(icon,if(danger || pressed)Color.WHITE else ui.ink));setPadding(ui.dp(16),ui.dp(16),ui.dp(16),ui.dp(16))
            background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(if(danger)ui.danger else if(pressed)ui.muted else ui.surface2) }
        },LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)))
        addView(ui.text(label,12f,secondary=true).apply { gravity=Gravity.CENTER;setPadding(0,ui.dp(6),0,0);maxLines=2 },LinearLayout.LayoutParams(-2,-2))
    }
    private fun action(icon:String,label:String,danger:Boolean,tap:()->Unit)=body.addView(control(icon,label,false,danger,tap),LinearLayout.LayoutParams(-1,-2))
}
