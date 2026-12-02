package com.skammessenger.chats

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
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

/** What the channel's screen reads and asks (NativeTextPlugin; main thread). */
internal interface ChannelSource {
    fun alive():Boolean
    /** This account's place in it as last known (left, notifications). */
    fun state():OfficialChannel.State
    /** Its member count as the server said it last; -1: not known yet. */
    fun members():Int
    /** Leave or join ([left]), notifications on or off ([notify]) - asked of the server; [done] on Main: kept or not. */
    fun change(left:Boolean?,notify:Boolean?,done:(Boolean)->Unit)
    /** A post's reactions ({emoji: count}) and this account's own, as the server said them last. */
    fun reactions(post:String):Map<String,Int> = emptyMap()
    fun mine(post:String):String? = null
    /** This account's reaction on [post] set ([emoji]) or taken away (""); [done] on Main: kept or not. */
    fun react(post:String,emoji:String,done:(Boolean)->Unit) { done(false) }
}

/** «S.K.A.M - news» opened - SKAM's channel: its head (the mark, the name, its member count, «⋮» to turn
 * notifications off or leave it), its posts as a channel shows them (a wide card each: the picture, the title, the text, the
 * time), and where a chat has its field the channel's one step: «Вступить» when left, «Включить уведомления» while they are
 * off, nothing once they are on. Its first opening on an account plays the show over it ([ChannelShowView]: fireworks, then
 * the confetti and its heart); taps go through the show to the channel. Its own window (screenshots as the user's choice).
 * Main thread. */
internal class NativeChannelScreen private constructor(private val activity:ComponentActivity,play:Boolean,
                                                       private val posts:List<OfficialChannel.Post>,private val source:ChannelSource,
                                                       private var onClosed:(()->Unit)?):Closeable {
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private var closed=false
    private var shown:Closeable?=null
    private var show:ChannelShowView?=null
    // The posts sit at the bottom while they are fewer than a screen, as a chat's messages do.
    private val list=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.BOTTOM;setPadding(ui.dp(10),ui.dp(8),ui.dp(10),ui.dp(16)) }
    private val scroll=ScrollView(activity).apply { isFillViewport=true;addView(list) }
    private val membersLine=ui.text("",13f,secondary=true).apply { maxLines=1 }
    private val foot=FrameLayout(activity)
    private var busy=false
    private val column=LinearLayout(activity).apply {
        orientation=LinearLayout.VERTICAL
        val head=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(4),ui.dp(8),ui.dp(16),ui.dp(8)) }
        head.addView(ui.iconButton("back",activity.getString(R.string.find_back)) { close() },LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)))
        head.addView(ChatAvatarView(activity,ui.titleFont).apply { set("S",AvatarTone.colors(OfficialChannel.KEY),OfficialChannel.avatar(activity,ui.dp(40))) },
            LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)).apply { leftMargin=ui.dp(4) })
        val names=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;setPadding(ui.dp(12),0,0,0) }
        names.addView(ui.text(OfficialChannel.NAME,17f,true).apply { maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END })
        names.addView(membersLine)
        head.addView(names,LinearLayout.LayoutParams(0,-2,1f))
        lateinit var more:View
        more=ui.iconButton("menu",activity.getString(R.string.channel_menu)) { menu(more) }
        head.addView(more,LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
        addView(head,LinearLayout.LayoutParams(-1,-2))
        addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        addView(foot,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(10),ui.dp(6),ui.dp(10),ui.dp(12)) })
    }
    val view:FrameLayout=FrameLayout(activity).apply {
        background=ui.background();isClickable=true
        addView(column,FrameLayout.LayoutParams(-1,-1))
        // The show over everything (the status bar's strip too); it takes no touches.
        if(play)addView(newShow().also { show=it },FrameLayout.LayoutParams(-1,-1))
    }.also { com.skammessenger.history.NativeEntryUi.insetPadding(it,column,0,0,0,0) } // Its own window: under the status bar otherwise.
    private val observer=LifecycleEventObserver { _,event -> if(event==Lifecycle.Event.ON_DESTROY)close() }

    /** The member count and the foot's step, as this account's place in the channel is now. */
    private fun paint() {
        val n=source.members()
        membersLine.text=if(n<0)"" else activity.resources.getQuantityString(R.plurals.channel_members,n,java.text.NumberFormat.getIntegerInstance().format(n))
        foot.removeAllViews()
        val step=when(OfficialChannel.foot(source.state())) {
            OfficialChannel.Foot.JOIN -> R.string.channel_join to { change(left=false,notify=null) }
            OfficialChannel.Foot.NOTIFY -> R.string.channel_notify_on to { change(left=null,notify=true);askSystemNotifications() }
            OfficialChannel.Foot.NONE -> null
        }
        foot.visibility=if(step==null)View.GONE else View.VISIBLE
        if(step!=null)foot.addView(ui.button(activity.getString(step.first)) { step.second() },FrameLayout.LayoutParams(-1,-2))
    }
    /** 2026-11-18: «Turn on notifications» turned the channel's on while Android's own permission stayed off, so nothing
     * would ever arrive. Android 13+ asks its question; after a refusal it no longer asks about (and below 13), the app's
     * notification settings open instead - as NativeTextPlugin.notifications does. */
    private fun askSystemNotifications() {
        val context=activity.applicationContext
        val allowed=androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (android.os.Build.VERSION.SDK_INT<33 || androidx.core.content.ContextCompat.checkSelfPermission(context,
                android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED)
        if(allowed || closed)return
        val settings={ runCatching { activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,activity.packageName)) } }
        if(android.os.Build.VERSION.SDK_INT<33) { settings();return }
        var launcher:androidx.activity.result.ActivityResultLauncher<String>?=null
        launcher=activity.activityResultRegistry.register("skam-channel-notifications-"+System.nanoTime(),
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
            launcher?.unregister()
            if(!ok && !activity.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS))settings()
        }
        try { launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch(_:Throwable) { launcher.unregister();settings() }
    }
    private fun change(left:Boolean?,notify:Boolean?) {
        if(busy || closed || !source.alive())return
        busy=true
        source.change(left,notify) { ok -> busy=false;if(closed)return@change
            if(!ok)com.skammessenger.chats.AppNotice.show(activity,R.string.channel_failed)
            paint() }
    }
    /** «⋮»: notifications off while on; leave while in it (asked first). In the app's own menu style
     * (NativeActionMenu, as the chat list's compose menu), and without «Replay the animation». */
    private var openMenu:NativeActionMenu?=null
    private fun menu(anchor:View) {
        if(closed || busy || openMenu!=null)return
        val st=source.state()
        val items=org.json.JSONArray()
        if(!st.left && st.notify)items.put(org.json.JSONObject().put("ref","mute").put("label",activity.getString(R.string.channel_notify_off)).put("icon","bell-off"))
        if(!st.left)items.put(org.json.JSONObject().put("ref","leave").put("label",activity.getString(R.string.channel_leave)).put("icon","cross").put("danger",true))
        if(items.length()==0)return
        val screen=activity.resources.displayMetrics.widthPixels
        val at=anchor.takeIf { it.isAttachedToWindow && it.width>0 }?.let { v -> IntArray(2).also { v.getLocationOnScreen(it) }.let { p ->
            org.json.JSONObject().put("x",p[0]).put("y",p[1]+v.height+ui.dp(4)).put("w",v.width).put("vw",screen) } }
        val menuSource=object:ActionMenuSource {
            override fun mirror(done:(org.json.JSONObject?)->Unit)=done(org.json.JSONObject().put("label","").put("items",items).apply { if(at!=null)put("at",at) })
            override fun tap(ref:String,label:String) { if(closed)return
                when(ref) { "mute" -> change(left=null,notify=false);"leave" -> askLeave() } }
            override fun dismissed() {}
            override fun page():IntArray = intArrayOf(0,0,screen)
        }
        var made:NativeActionMenu?=null
        made=NativeActionMenu.show(activity,menuSource) { if(openMenu===made)openMenu=null }
        openMenu=made
    }
    /** A show that takes itself away when it ends (only itself: a replay's newer one stays). */
    private fun newShow():ChannelShowView {
        var made:ChannelShowView?=null
        made=ChannelShowView(activity) { main.post { val m=made ?: return@post;(m.parent as? android.view.ViewGroup)?.removeView(m);if(show===m)show=null } }
        return made
    }
    private fun askLeave() {
        val d=android.app.AlertDialog.Builder(activity).setTitle(R.string.channel_leave_title).setMessage(R.string.channel_leave_text)
            .setNegativeButton(R.string.find_back,null).setPositiveButton(R.string.channel_leave) { _,_ -> change(left=true,notify=null) }.create()
        ui.showSteady(d)
    }
    private fun render() {
        paint()
        list.removeAllViews()
        val now=System.currentTimeMillis()
        // The day in a pill before its first post, as a chat has; the time in the phone's 12 or 24 hours (ChatTime.clock).
        val zone=java.util.TimeZone.getDefault();val locale=java.util.Locale.getDefault()
        val dayLocale=if(locale.language=="en" && locale.country.isEmpty())java.util.Locale.UK else locale
        val patterns=runCatching { android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMM") to
            android.text.format.DateFormat.getBestDateTimePattern(dayLocale,"dMMMMy") }.getOrNull()
        val clock=ChatTime.clock(activity,locale,zone)
        var day=""
        for(p in posts) {
            val key=ChatLayout.dayKey(p.ts,zone)
            if(key!=day) { day=key
                list.addView(dayPill(ChatLayout.dayLabel(p.ts,now,zone,activity.getString(R.string.chats_today),activity.getString(R.string.chats_yesterday),locale,patterns)),
                    LinearLayout.LayoutParams(-2,-2).apply { gravity=Gravity.CENTER_HORIZONTAL;topMargin=ui.dp(12) }) }
            list.addView(post(p,clock.format(java.util.Date(p.ts))),LinearLayout.LayoutParams(-1,-2).apply { topMargin=ui.dp(10);rightMargin=ui.dp(28) })
        }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }
    /** A chat's day pill (NativeChatView's ChatLine.Day). */
    private fun dayPill(label:String)=TextView(activity).apply { typeface=ui.bodyFont;textSize=12.5f;setTextColor(ui.ink);gravity=Gravity.CENTER
        setPadding(ui.dp(12),ui.dp(5),ui.dp(12),ui.dp(5))
        background=GradientDrawable().apply { setColor(android.graphics.Color.argb(210,30,30,33));cornerRadius=ui.dp(12).toFloat() }
        text=label }
    /** One post: a wide card as an incoming bubble (its top-left corner small), the picture, the title, the text, the time. */
    private fun post(p:OfficialChannel.Post,time:String):View {
        val th=ui.theme
        val card=LinearLayout(activity).apply {
            // The frames as thin as they can be while still seen.
            orientation=LinearLayout.VERTICAL;setPadding(ui.dp(9),ui.dp(7),ui.dp(9),ui.dp(6))
            // Under its picture the frame has no small corner (the picture heads the post).
            val r=ui.dp(18).toFloat();val small=if(p.cover)r else ui.dp(6).toFloat()
            background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(th.bubbleIn,th.bubbleInB)).apply {
                cornerRadii=floatArrayOf(small,small,r,r,r,r,r,r) }
        }
        // The picture stands on its own, rounded, over the frame; the frame,
        // right under it, holds only the words.
        val cover=if(!p.cover)null else TextView(activity).apply {
            // «S.K.A.M 2.0» on the theme's colours: its own bubble's green (or hue) fading to the ground and a far tint.
            text=activity.getString(R.string.channel_cover);typeface=ui.titleFont;textSize=15f;letterSpacing=0.04f
            setTextColor(ui.accent);gravity=Gravity.CENTER;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(th.out,th.mid,th.outB)).apply { cornerRadius=ui.dp(14).toFloat() }
        }
        card.addView(ui.text(p.title,15.5f,true).apply { setPadding(0,0,0,ui.dp(4)) })
        card.addView(TextView(activity).apply { text=p.text;typeface=ui.bodyFont;textSize=14.5f;setTextColor(ui.ink)
            setLineSpacing(0f,1.15f);setPadding(0,0,0,ui.dp(4)) })
        card.addView(TextView(activity).apply { text=time;typeface=ui.bodyFont;textSize=12f;setTextColor(ui.muted);gravity=Gravity.END },
            LinearLayout.LayoutParams(-1,-2))
        // A tap on a post offers the reactions; under it, its reactions as a chat's messages show them.
        card.setOnClickListener { react(p) };cover?.setOnClickListener { react(p) }
        val counts=source.reactions(p.id);val mine=source.mine(p.id)
        val reactions=if(counts.isEmpty())null else TextView(activity).apply {
            typeface=ui.bodyFont;textSize=14f;setTextColor(ui.ink);setPadding(ui.dp(9),ui.dp(3),ui.dp(9),ui.dp(3))
            background=GradientDrawable().apply { setColor(ui.surface2);cornerRadius=ui.dp(12).toFloat() }
            text=android.text.SpannableStringBuilder().apply { for((e,n) in counts.entries.sortedByDescending { it.value }) {
                if(isNotEmpty())append("  ");val from=length;append(if(n>1)"$e $n" else e)
                if(e==mine)setSpan(android.text.style.ForegroundColorSpan(ui.accent),from,length,0) } }
            setOnClickListener { react(p) } }
        if(cover==null && reactions==null)return card
        return LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL
            if(cover!=null)addView(cover,LinearLayout.LayoutParams(-1,ui.dp(132)).apply { bottomMargin=ui.dp(3) })
            addView(card,LinearLayout.LayoutParams(-1,-2))
            if(reactions!=null)addView(reactions,LinearLayout.LayoutParams(-2,-2).apply { topMargin=-ui.dp(6);leftMargin=ui.dp(8) }) }
    }
    /** The six reactions of a chat's menu over the channel; the one already chosen is taken away when tapped again. */
    private fun react(p:OfficialChannel.Post) {
        if(closed || !source.alive())return
        val mine=source.mine(p.id)
        val d=android.app.Dialog(activity,android.R.style.Theme_DeviceDefault_Dialog_NoActionBar)
        val row=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
            setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10));background=ui.card(24,ui.surface) }
        for(emoji in listOf("👍","❤️","😂","😮","😢","🔥")) row.addView(TextView(activity).apply {
            text=emoji;textSize=26f;typeface=ui.bodyFont;gravity=Gravity.CENTER;setPadding(ui.dp(7),ui.dp(6),ui.dp(7),ui.dp(6))
            if(emoji==mine)background=ui.card(18,ui.surface2)
            contentDescription=emoji
            setOnClickListener { d.dismiss()
                source.react(p.id,if(emoji==mine)"" else emoji) { ok -> if(closed)return@react
                    if(ok)render() else AppNotice.show(activity,activity.getString(R.string.chats_send_failed)) } }
        })
        d.setContentView(row)
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        d.show()
    }
    /** The server's word came (a refresh): the count and the step again. */
    fun refresh() { if(!closed)paint() }
    override fun close() {
        if(Looper.myLooper()!=Looper.getMainLooper()) { main.post { close() };return }
        if(closed)return
        closed=true
        val window=shown;shown=null;val done=onClosed;onClosed=null
        listOf<()->Unit>({ show?.stop();show=null },{ window?.close() },{ activity.lifecycle.removeObserver(observer) },{ done?.invoke() })
            .forEach { try { it() } catch(_:Exception) { } }
    }

    companion object {
        /** [play]: this account's first entry - the show plays over it once the window is in. [posts]: the server's, oldest first. */
        fun show(activity:ComponentActivity,play:Boolean,posts:List<OfficialChannel.Post>,source:ChannelSource,onClosed:()->Unit):NativeChannelScreen? {
            if(Looper.myLooper()!=Looper.getMainLooper() || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))return null
            val s=NativeChannelScreen(activity,play,posts,source,onClosed)
            return try {
                activity.lifecycle.addObserver(s.observer)
                s.shown=com.skammessenger.history.NativeSecureWindow.forList(activity).show(s.view) { s.close() }
                s.render()
                // After the window's way in (about a third of a second), so the first shell is not lost in it.
                s.show?.let { v -> s.main.postDelayed({ if(!s.closed)v.start() },380) }
                s
            } catch(_:Exception) { s.close();null }
        }
    }
}
