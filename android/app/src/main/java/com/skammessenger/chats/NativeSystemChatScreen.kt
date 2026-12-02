package com.skammessenger.chats

import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** «S.K.A.M — system» opened - its messages, no field to write in. A link code shows blurred, only its
 * digits; a tap on the message shows them until the chat is left (every opening starts blurred again). Its own window
 * that follows the app's screenshot setting, the code itself blurred until tapped. [read] gives the messages (Main, from memory); [changed] is
 * asked again every second while the chat is up, so a code that ends here turns into its outcome. Main thread. */
internal class NativeSystemChatScreen private constructor(private val activity:ComponentActivity,
                                                         private val read:()->List<SystemChat.Message>,
                                                         private var onClosed:(()->Unit)?):Closeable {
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private var closed=false
    private var shown:Closeable?=null
    private val revealed=HashSet<String>()
    private var drawn:List<SystemChat.Message>?=null
    private val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),ui.dp(8),ui.dp(12),ui.dp(16)) }
    private val scroll=ScrollView(activity).apply { isFillViewport=true;addView(list) }
    val view:LinearLayout=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL;setBackground(ui.background());isClickable=true
        // The head of a chat - its
        // letter, as in the list - and a field that cannot be typed in where a chat has its own.
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(16),ui.dp(8)) }
        head.addView(ui.iconButton("back",activity.getString(R.string.find_back)) { close() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        head.addView(ChatAvatarView(activity,ui.titleFont).apply { set(SystemChat.NAME.take(1),AvatarTone.colors(SystemChat.KEY),null) },
            LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { leftMargin=ui.dp(4) })
        head.addView(ui.text(SystemChat.NAME,18f,true).apply { setPadding(ui.dp(12),0,0,0);maxLines=1 },LinearLayout.LayoutParams(0,-2,1f))
        addView(head,LinearLayout.LayoutParams(-1,-2))
        addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        addView(ui.text(activity.getString(R.string.system_read_only),15f,secondary=true).apply {
            gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(18),ui.dp(13),ui.dp(18),ui.dp(13));background=ui.card(24,ui.surface2)
            maxLines=2 },LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(10),ui.dp(6),ui.dp(10),ui.dp(12)) })
    }.also { com.skammessenger.history.NativeEntryUi.insetPadding(it,it,0,0,0,0) } // Its own window: under the status bar otherwise (emulator 2026-11-03).
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_STOP || event==Lifecycle.Event.ON_DESTROY)close() }
    private val tick=object:Runnable { override fun run() { if(closed)return;render();main.postDelayed(this,1_000) } }

    private fun render() {
        val now=System.currentTimeMillis()
        val messages=SystemChat.current(runCatching(read).getOrDefault(emptyList()),now)
        if(messages==drawn)return
        val atEnd=!scroll.canScrollVertically(1)
        drawn=messages;list.removeAllViews()
        // Read: the list's count goes - the codes and the thanks alike, and for good.
        load(activity);messages.forEach { if(it.state==SystemChat.State.WAITING || it.state==SystemChat.State.THANKS || it.state==SystemChat.State.DELETE)seen.add(it.id) };save(activity)
        // The day in a pill before its first message, as a chat has (UI audit 2026-11-05: «22:17» then «01:16» read as one day);
        // the time in the phone's 12 or 24 hours (ChatTime.clock), as everywhere else.
        val zone=java.util.TimeZone.getDefault();val locale=java.util.Locale.getDefault()
        val dayLocale=if(locale.language=="en" && locale.country.isEmpty())java.util.Locale.UK else locale
        val patterns=runCatching { android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMM") to
            android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMMy") }.getOrNull()
        val clock=ChatTime.clock(activity,locale,zone)
        var day=""
        for(m in messages) {
            val key=ChatLayout.dayKey(m.ts,zone)
            if(key!=day) { day=key
                list.addView(dayPill(ChatLayout.dayLabel(m.ts,now,zone,activity.getString(R.string.chats_today),activity.getString(R.string.chats_yesterday),locale,patterns)),
                    LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(12) }) }
            list.addView(bubble(m,clock),LinearLayout.LayoutParams(-2,-2).apply { topMargin=ui.dp(8);rightMargin=ui.dp(48) })
        }
        if(atEnd)scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
    /** A chat's day pill (NativeChatView's ChatLine.Day). */
    private fun dayPill(label:String)=TextView(activity).apply { typeface=ui.bodyFont;textSize=12.5f;setTextColor(ui.ink);gravity=Gravity.CENTER
        setPadding(ui.dp(12),ui.dp(5),ui.dp(12),ui.dp(5))
        background=android.graphics.drawable.GradientDrawable().apply { setColor(android.graphics.Color.argb(210,30,30,33));cornerRadius=ui.dp(12).toFloat() }
        text=label }
    private fun bubble(m:SystemChat.Message,clock:java.text.SimpleDateFormat):View {
        val text=TextView(activity).apply {
            textSize=16f;setTextColor(ui.ink);typeface=ui.bodyFont;setLineSpacing(0f,1.15f)
            setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10));background=ui.card(18,ui.surface2)
            setTextIsSelectable(false);isLongClickable=false
            // The blur is drawn through a layer of the view's whole box: clipped to the bubble, its corners stay the chat's ground.
            outlineProvider=android.view.ViewOutlineProvider.BACKGROUND;clipToOutline=true
            // A blur drawn on a hardware canvas needs Android 9; before it, this view draws in software.
            if(Build.VERSION.SDK_INT<28)setLayerType(View.LAYER_TYPE_SOFTWARE,null)
        }
        val time=clock.format(java.util.Date(m.ts))
        val s=SpannableStringBuilder()
        when(m.state) {
            SystemChat.State.WAITING,SystemChat.State.DELETE -> {
                val template=activity.getString(if(m.state==SystemChat.State.DELETE)R.string.system_delete_code else R.string.system_link_code)
                val at=template.indexOf("%1\$s")
                val code=m.code.orEmpty()
                val shownNow=m.id in revealed
                // The text holds bullets, never the digits (a screen reader or a copy says nothing of the code); the span
                // draws the digits, blurred until the tap.
                if(at<0) s.append(template) else {
                    s.append(template.substring(0,at))
                    val start=s.length;s.append("••••••")
                    s.setSpan(CodeSpan(code,shownNow,ui.ink),start,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    s.append(template.substring(at+4))
                }
                // Review 2026-11-03: the real risk is a QR someone else shows - the code is never to be told to anyone.
                val warn=s.length+2;s.append("\n\n").append(activity.getString(R.string.system_code_warning))
                s.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD),warn,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                if(!shownNow) s.append("\n\n").append(activity.getString(R.string.system_tap_code))
                text.setOnClickListener { if(m.id !in revealed) { revealed.add(m.id);drawn=null;render() } }
            }
            SystemChat.State.DONE -> s.append(activity.getString(R.string.system_link_done))
            SystemChat.State.REFUSED -> s.append(activity.getString(R.string.system_link_refused))
            SystemChat.State.ENDED -> s.append(activity.getString(R.string.system_link_ended))
            SystemChat.State.THANKS -> s.append(activity.getString(R.string.system_frame_thanks))
            SystemChat.State.DELETE_ENDED -> s.append(activity.getString(R.string.system_delete_ended))
        }
        val stamp=s.length;s.append("  ").append(time)
        s.setSpan(android.text.style.ForegroundColorSpan(ui.muted),stamp,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(android.text.style.RelativeSizeSpan(0.75f),stamp,s.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.text=s
        return text
    }
    /** The code's six digits in place of its bullets: blurred, or plain once tapped. */
    private class CodeSpan(private val code:String,private val plain:Boolean,private val color:Int):ReplacementSpan() {
        private fun digits(paint:Paint)=Paint(paint).apply { this.color=color;isFakeBoldText=true;letterSpacing=0.25f }
        override fun getSize(paint:Paint,text:CharSequence?,start:Int,end:Int,fm:Paint.FontMetricsInt?):Int {
            fm?.let { paint.getFontMetricsInt(it) }
            // The digits as drawn (their spacing and weight) and a margin each side for the blur.
            return (digits(paint).measureText(code)+paint.textSize*0.5f).toInt()
        }
        override fun draw(canvas:Canvas,text:CharSequence?,start:Int,end:Int,x:Float,top:Int,y:Int,bottom:Int,paint:Paint) {
            val p=digits(paint).apply { if(!plain)maskFilter=BlurMaskFilter(textSize*0.32f,BlurMaskFilter.Blur.NORMAL) }
            canvas.drawText(code,x+paint.textSize*0.25f,y.toFloat(),p)
        }
    }
    override fun close() {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post { close() };return }
        if(closed)return
        closed=true;revealed.clear()
        main.removeCallbacks(tick)
        val window=shown;shown=null;val done=onClosed;onClosed=null
        listOf<()->Unit>({ list.removeAllViews() },{ window?.close() },{ activity.lifecycle.removeObserver(observer) },{ done?.invoke() })
            .forEach { try { it() } catch(_:Exception) { } }
    }

    companion object {
        /** The waiting codes and the thanks this chat has shown, kept on the phone: the list counts the others as unread. */
        val seen:MutableSet<String> =java.util.Collections.synchronizedSet(HashSet())
        @Volatile private var loaded=false
        private fun prefs(c:android.content.Context)=c.getSharedPreferences("skam-system-chat",android.content.Context.MODE_PRIVATE)
        fun load(c:android.content.Context) { if(loaded)return;loaded=true;runCatching { prefs(c).getStringSet("seen",null)?.let { seen.addAll(it) } } }
        private fun save(c:android.content.Context) { runCatching { prefs(c).edit().putStringSet("seen",HashSet(synchronized(seen) { seen.toList() }.takeLast(300))).apply() } }
        /** The marks, read from the phone once per run. */
        fun seenIn(c:android.content.Context):Set<String> { load(c);return seen }
        fun show(activity:ComponentActivity,read:()->List<SystemChat.Message>,onClosed:()->Unit):NativeSystemChatScreen? {
            if(Looper.myLooper()!=Looper.getMainLooper() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))return null
            val s=NativeSystemChatScreen(activity,read,onClosed)
            return try {
                activity.lifecycle.addObserver(s.observer)
                // This chat follows the app's own «Разрешить скриншоты», as every other screen (it was always closed
                // to them).
                s.shown=com.skammessenger.history.NativeSecureWindow.forList(activity).show(s.view) { s.close() }
                s.render();s.main.postDelayed(s.tick,1_000);s
            } catch(_:Exception) { s.close();null }
        }
    }
}
