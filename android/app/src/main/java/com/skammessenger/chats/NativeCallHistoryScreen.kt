package com.skammessenger.chats

import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import com.skammessenger.R

/** One call as «Недавние звонки» lists it: with whom, when, which way and how it ended. */
internal data class CallEntry(val peer:String,val name:String,val ts:Long,val direction:String,val outcome:String,val seconds:Int?)

internal interface CallHistorySource {
    fun alive():Boolean
    /** Runs [task] off Main; false when it could not start. */
    fun run(task:Runnable):Boolean
    /** Off Main: the calls of the direct chats from this phone's history, newest first. */
    fun calls():List<CallEntry>
    /** Main: the chat with [peer]. */
    fun openChat(peer:String)
    /** Main: a call to [peer]. */
    fun call(peer:String)
}

/** «Недавние звонки» - every call of the direct chats on this phone, newest first; a
 * missed one in red; a tap opens the chat, the phone at the row's end calls back. Main thread. */
internal class NativeCallHistoryScreen private constructor(activity:ComponentActivity,private val source:CallHistorySource,onClosed:()->Unit):
    NativeSettingsCover(activity,R.string.calls_title,onClosed) {
    companion object {
        fun show(activity:ComponentActivity,source:CallHistorySource,onClosed:()->Unit)=NativeCallHistoryScreen(activity,source,onClosed).also { it.mount() }
    }
    override fun alive()=source.alive()
    override fun run(task:Runnable)=source.run(task)
    private var calls:List<CallEntry>?=null
    private var reading=false
    override fun start() { render();read() }
    override fun resumed() { read() }
    private fun read() {
        if(reading)return
        reading=true
        if(!source.run(Runnable { val r=runCatching { source.calls() }.getOrNull()
            main.post { reading=false;if(isClosed)return@post;if(r!=null)calls=r;render() } }))close()
    }
    override fun render() {
        body.removeAllViews()
        val all=calls
        if(all==null) { note(s(R.string.group_new_loading));return }
        if(all.isEmpty()) { note(s(R.string.calls_empty));return }
        val zone=java.util.TimeZone.getDefault();val now=System.currentTimeMillis()
        val days=activity.resources.getStringArray(R.array.chats_weekdays).toList()
        val fmt=ChatTime.clock(activity,zone=zone);val clock:(Long)->String={ t -> fmt.format(java.util.Date(t)) }
        val card=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            background=android.graphics.drawable.GradientDrawable().apply { setColor(ui.surface);cornerRadius=ui.dp(18).toFloat() } }
        for((i,c) in all.withIndex()) {
            val missed=c.outcome=="missed" || (c.direction=="in" && c.outcome!="answered")
            val what=s(when { c.direction=="in" && missed -> R.string.calls_missed;c.direction=="in" -> R.string.calls_in
                c.outcome=="answered" -> R.string.calls_out;else -> R.string.calls_out_none })+
                (c.seconds?.takeIf { it>0 }?.let { " · "+String.format(java.util.Locale.ROOT,"%d:%02d",it/60,it%60) } ?: "")
            val time=ChatTime.format(c.ts,now,zone,s(R.string.chats_yesterday_short),days,clock)
            card.addView(LinearLayout(activity).apply {
                orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(14),ui.dp(10),ui.dp(6),ui.dp(10))
                background=ui.pressable(18,android.graphics.Color.TRANSPARENT);isClickable=true
                contentDescription=c.name+". "+what+". "+time
                setOnClickListener { if(!isClosed)source.openChat(c.peer) }
                addView(ChatAvatarView(activity,ui.titleFont).apply { set(c.name.trim().take(1).uppercase(),AvatarTone.colors(c.peer),null) },
                    LinearLayout.LayoutParams(ui.dp(42),ui.dp(42)).apply { rightMargin=ui.dp(12) })
                addView(LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
                    addView(ui.text(c.name,16f).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END;if(missed)setTextColor(ui.danger) })
                    addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
                        addView(ImageView(activity).apply { setImageDrawable(ui.icon(if(c.direction=="in")"down" else "send",if(missed)ui.danger else ui.muted)) },
                            LinearLayout.LayoutParams(ui.dp(14),ui.dp(14)).apply { rightMargin=ui.dp(4) })
                        addView(ui.text(what+" · "+time,13f,secondary=true).apply { maxLines=1 }) }) },LinearLayout.LayoutParams(0,-2,1f))
                addView(ImageView(activity).apply { setImageDrawable(ui.icon("phone",ui.accent));scaleType=ImageView.ScaleType.CENTER_INSIDE
                    setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12));contentDescription=s(R.string.contact_call);isClickable=true
                    background=ui.pressable(24,android.graphics.Color.TRANSPARENT)
                    setOnClickListener { if(!isClosed)source.call(c.peer) } },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
            })
            if(i<all.lastIndex)card.addView(android.view.View(activity).apply { setBackgroundColor(NativeChatListView.SEP) },
                LinearLayout.LayoutParams(-1,maxOf(1,ui.dp(1)/2)).apply { leftMargin=ui.dp(68) })
        }
        body.addView(card)
    }
}
