package com.skammessenger.chats

import com.skammessenger.R

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import org.json.JSONObject
import com.skammessenger.wallet.WalletUi
import java.io.Closeable

/** What the native tab bar reads and does (NativeTextPlugin; main thread). */
internal interface TabBarSource {
    /** The page's tab bar: {active, unread, at:{x,y,w,h,vw}, items:[{id, label}]}, or null. */
    fun mirror(done:(JSONObject?)->Unit)
    /** The tab [id] chosen: the page's own tab button. */
    fun tap(id:String)
    /** The page's view on screen: [x, y, width] in pixels, or null. */
    fun page():IntArray?
    fun alive():Boolean
}

/** The bottom tab bar natively - «Чаты», «Контакты», «Кошелёк»,
 * «Настройки» - over the page's own, at its place, as the Tone design draws it (a 32 round bar, the chosen tab on the
 * accent's shade, the unread count on «Чаты»). Shown with the native tab screens; a tap is the page's tab button for now.
 * «Пространства» second, native only - the page's bar does not have it; its tab is
 * the native spaces list, lit while it is on screen ([lit]). Main thread. */
internal class NativeTabBar private constructor(private val activity:ComponentActivity,private val source:TabBarSource,
                                                private val onClosed:()->Unit):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:TabBarSource,onClosed:()->Unit):NativeTabBar {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeTabBar(activity,source,onClosed).also { it.mount() }
        }
        private val ICONS=mapOf("chats" to "chats","contacts" to "contacts","wallet" to "wallet","settings" to "settings","spaces" to "grid","profile" to "profile")
        /** The tab in the wallet's place while it is hidden (WalletTab): the account's own page. */
        const val PROFILE="profile"
        /** The native tab the page's bar does not have, and where it goes among the page's. */
        const val SPACES="spaces"
        /** The tabs whose screen keeps the left column on a wide window (TwoPane). */
        private val PANE_TABS=setOf("chats","contacts","settings","profile")
        private const val SPACES_AT=1
        /** The safety net's read (the events read at once). */
        private const val SAFETY_MS=2000L
        /** The bar is solid - the
         * tint the liquid glass had over the plain ground, made opaque; nothing under it shows through and
         * nothing is blurred (S23: the glass cost the list ~5 ms of GPU a frame). A light hairline rim as before. */
        private val TINT_TOP=Color.argb(96,60,64,68);private val TINT_BOTTOM=Color.argb(128,22,24,27)
        /** A gradient theme tints it with its own surfaces. */
        private fun pillTop(t:SkamTheme.Palette)=solid(if(!t.gradient)TINT_TOP else androidx.core.graphics.ColorUtils.setAlphaComponent(
            androidx.core.graphics.ColorUtils.blendARGB(t.surface2,Color.WHITE,.12f),Color.alpha(TINT_TOP)),t)
        private fun pillBottom(t:SkamTheme.Palette)=solid(if(!t.gradient)TINT_BOTTOM else androidx.core.graphics.ColorUtils.setAlphaComponent(t.surfaceB,Color.alpha(TINT_BOTTOM)),t)
        private fun solid(tint:Int,t:SkamTheme.Palette)=androidx.core.graphics.ColorUtils.compositeColors(tint,
            androidx.core.graphics.ColorUtils.setAlphaComponent(t.ground,255))
        private val RIM=Color.argb(56,255,255,255)
    }
    private val ui=WalletUi(activity)
    private val space=SpaceUi(activity,ui)
    /** A native tab shown now over the page's own choice (null: the page's). */
    private var litId:String?=null
    /** Main: [id] lit while its native screen is on screen (null: the page's tab again). */
    fun lit(id:String?) { if(closed || litId==id)return;litId=id;lastMirror?.let { render(it) } }
    /** Main: [id] no longer lit, if it was (the profile page put away). */
    fun unlit(id:String) { if(litId==id)lit(null) }
    private val main=Handler(Looper.getMainLooper())
    private var closed=false
    // Not clickable: a touch outside the bar goes on to the screen under it.
    private val layer=FrameLayout(activity).apply { isSaveEnabled=false }
    private val bar=LinearLayout(activity).apply {
        orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;isClickable=true
        background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,intArrayOf(pillTop(ui.theme),pillBottom(ui.theme))).apply { setStroke(maxOf(1,ui.dp(1)),RIM) }
        elevation=ui.dp(10).toFloat()
        // The outline keeps the shadow to the pill's own rounded edge.
        outlineProvider=android.view.ViewOutlineProvider.BACKGROUND
    }
    private var shownText=""
    /** The page wants the bar (setShown): read on while it is stepped away for a keyboard, so it comes back when that goes
     * (emulator 2026-11-03: a keyboard of another window of the app hid it for good - only the page's next change re-read it). */
    private var wanted=false
    // TECH-AUDIT-2026-11-24 (owner's pick «События вместо опроса»): the bar is read again on its events - a tab chosen
    // ([update] from the session), the window laid out anew (a turn, two panes, a resize for the keyboard), the keyboard
    // shown or hidden; this read every 2 s (400 ms before) only catches what no event told.
    private val poll=object:Runnable { override fun run() {
        if(closed)return
        if(!source.alive()) { close();return }
        update()
        main.postDelayed(this,SAFETY_MS) } }
    /** Main: something the bar shows may have changed (the tab chosen): it reads its state now. */
    fun update() { if(!closed && (wanted || layer.visibility==View.VISIBLE))read() }

    private fun css(v:Float)=NativeChatListView.css(activity,v)

    private var stopWalletTab:()->Unit={}
    private fun mount() {
        stopWalletTab=WalletTab.listen { if(!closed)lastMirror?.let { render(it) } }
        layer.addView(bar,FrameLayout.LayoutParams(0,0))
        layer.visibility=View.GONE
        layer.translationZ=Motion.OVER_TABS;activity.addContentView(layer,ViewGroup.LayoutParams(-1,-1))
        // The window laid out anew, or the keyboard coming or going: read on the next frame (not inside the layout pass).
        layer.addOnLayoutChangeListener { _,l,t,r,b,ol,ot,or_,ob -> if(r-l!=or_-ol || b-t!=ob-ot)main.post { update() } }
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(layer) { _,insets -> main.post { update() };insets }
        main.post(poll)
    }
    fun setShown(shown:Boolean) {
        if(closed)return
        wanted=shown
        if(shown) { read();return } // Shown once it has its place (the page's bar read).
        layer.visibility=View.GONE
    }
    fun raise() { if(!closed)Motion.raise(layer) }

    private fun read() {
        source.mirror { m ->
            if(closed)return@mirror
            if(m==null) { layer.visibility=View.GONE;return@mirror }
            val text=m.toString()
            // Just tapped: the page's answer that still names the tab before is not drawn (it was in flight).
            if(System.currentTimeMillis()<tappedUntil && m.optString("active")!=tappedId)return@mirror
            if(text!=shownText) { shownText=text;shownMirror=m;render(m) }
            // Under a whole screen pushed over it the bar is not drawn (Motion.park): it comes back with what uncovers it.
            if(Motion.isParked(layer))return@mirror
            // With the keyboard up the bar steps away (the page hides its own then: data-keyboard-open), so the field's
            // results are not covered (Fold5 2026-10-20: the bar rose over the search results).
            val keyboard=androidx.core.view.ViewCompat.getRootWindowInsets(layer)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true
            if(keyboard) { layer.visibility=View.GONE;return@mirror }
            // Never over the start's mark (its letter, then its fade) - the bar comes with the screen it serves.
            if(StartSnapshot.brandUp) { layer.visibility=View.GONE;main.removeCallbacks(again);main.postDelayed(again,120);return@mirror }
            if(layer.visibility!=View.VISIBLE && (bar.layoutParams?.width ?: 0)>0) {
                layer.visibility=View.VISIBLE
                if(Motion.enabled()) { layer.alpha=0f;layer.animate().alpha(1f).setDuration(180).start() } else layer.alpha=1f
            }
            // Another tab than «Чаты» on screen after the code: the mark finishes over it (the list finishes it itself).
            // Only while the bar is shown (review 2026-10-26: a mirror kept from before the lock finished it over the lock card).
            // «Настройки» and «Контакты» finish it themselves once drawn
            // (NativeSettingsHome, NativeContactsScreen) - a mirror still naming the tab of before a reload must not end it early.
            val active=litId ?: m.optString("active")
            if(layer.visibility==View.VISIBLE && active !in setOf("chats","settings","contacts")) { StartSnapshot.finishBrand();com.skammessenger.history.NativeCreatingCover.finishWhole() }
        }
    }
    private var shownMirror:JSONObject?=null
    /** Read again soon while the start's mark is still up (the poll's 400 ms would show the list bare for a moment). */
    private val again=Runnable { if(!closed && wanted)read() }
    /** The tab lights up at once (2026-10-21: not at the next read); the page's own answer is read a moment later. */
    private var tappedId="";private var tappedUntil=0L
    private fun tapped(id:String) {
        // «Кошелёк» opens the wallet's window and never becomes the page's tab: it is not lit; «Пространства» lights itself.
        if(id!=SPACES && litId!=null) { litId=null }
        if(id!="wallet" && id!=SPACES && id!=PROFILE) { tappedId=id;tappedUntil=System.currentTimeMillis()+500 }
        if(id!="wallet" && id!=SPACES && id!=PROFILE)shownMirror?.let { m -> if(m.optString("active")!=id || litId==null) main.post { if(closed)return@post
            val lit=JSONObject(m.toString()).put("active",id);shownText=lit.toString();shownMirror=lit;render(lit) } }
        source.tap(id)
        main.postDelayed({ if(!closed)read() },120)
    }
    /** The unread count native counts itself (the native list), over the page's; null until it has. */
    private var nativeUnread:Int?=null
    private var lastMirror:JSONObject?=null
    /** Main: the native list's count of unread messages in all chats. */
    fun setUnread(count:Int) { if(nativeUnread==count)return;nativeUnread=count;lastMirror?.let { render(it) } }
    private fun render(m:JSONObject) {
        lastMirror=m
        val at=m.optJSONObject("at");val page=source.page()
        val items=m.optJSONArray("items")
        if(at==null || page==null || items==null || at.optDouble("vw",0.0)<=0) { layer.visibility=View.GONE;return }
        // The page's place for its bar, in pixels.
        val k=page[2]/at.getDouble("vw")
        val lp=bar.layoutParams as FrameLayout.LayoutParams
        lp.width=(at.optDouble("w")*k).toInt();lp.height=(at.optDouble("h")*k).toInt()
        lp.leftMargin=page[0]+(at.optDouble("x")*k).toInt();lp.topMargin=page[1]+(at.optDouble("y")*k).toInt()
        // Two panes (TwoPane, a wide window): the bar stands under the left column on «Чаты», «Контакты» and «Настройки» alike, what is open on the right keeps its own bottom.
        val pane=if((litId ?: m.optString("active")) in PANE_TABS)TwoPane.listWidth(activity,page[2]) else 0
        if(pane>0) { val side=css(10f).toInt();val cut=(at.optDouble("left",0.0)*k).toInt()
            lp.leftMargin=page[0]+cut+side;lp.width=pane-cut-2*side }
        lp.gravity=Gravity.TOP or Gravity.START;bar.layoutParams=lp
        (bar.background as GradientDrawable).cornerRadius=lp.height/2f
        val pad=css(if(lp.height<css(60f)) 4f else 6f).toInt();bar.setPadding(pad,pad,pad,pad)
        bar.removeAllViews()
        val active=litId ?: m.optString("active");val unread=nativeUnread ?: m.optInt("unread")
        val list=ArrayList<Pair<String,String>>()
        for(i in 0 until items.length()) { val o=items.optJSONObject(i) ?: continue;list.add(o.optString("id") to o.optString("label")) }
        // Not in the Google Play build.
        if(list.none { it.first==SPACES } && !com.skammessenger.Store.play(activity))list.add(minOf(SPACES_AT,list.size),SPACES to activity.getString(R.string.settings_spaces))
        // Nor «Кошелёк»; hidden by its owner, «Профиль» comes after «Настройки» instead.
        if(!com.skammessenger.Store.wallet(activity))list.removeAll { it.first=="wallet" }
        else if(WalletTab.hidden(activity) && list.removeAll { it.first=="wallet" })list.add(PROFILE to activity.getString(R.string.tab_profile))
        val five=list.size>=5
        // The compact bar of a low window (landscape) - the icons alone, their names for TalkBack.
        // The thinner bar (51) keeps its names; only a low window's bar is compact (the mirror says so).
        val compact=at.optBoolean("compact",at.optDouble("h")<50.5)
        val slim=lp.height<css(60f)
        for((id,label) in list) {
            val on=id==active
            val color=if(on)ui.accent else ui.muted
            val tab=FrameLayout(activity).apply {
                background=if(on)android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(SkamTheme.alpha(ui.accent,.2f)),
                    ui.softFill(ui.dp(26).toFloat()),null) else ui.pressable(26,Color.TRANSPARENT)
                isClickable=true;isFocusable=true;isSelected=on
                contentDescription=if(id=="chats" && unread>0)label+", "+activity.resources.getQuantityString(R.plurals.tabs_unread,unread,unread) else label
                setOnClickListener { if(!closed && source.alive())tapped(id) }
            }
            val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER }
            column.addView(ImageView(activity).apply { ICONS[id]?.let { n -> runCatching { space.icon(n,color) }.getOrNull() }?.let(::setImageDrawable) },
                LinearLayout.LayoutParams(css(if(slim && !compact) 24f else 26f).toInt(),css(if(slim && !compact) 24f else 26f).toInt()))
            if(!compact)column.addView(TextView(activity).apply {
                text=label;setTextColor(color);typeface=ui.bodyFont;setTextSize(TypedValue.COMPLEX_UNIT_SP,if(five) 11f else 12f);maxLines=1
                gravity=Gravity.CENTER;letterSpacing=if(five) 0f else .01f;setPadding(0,css(3f).toInt(),0,0)
                // A long word shrinks to fit rather than being cut: «Пространства» among five tabs, and among four on a narrow
                // screen too (UI audit 2026-10-31: «Налаштуван» on the S23 at 720 px).
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this,8,if(five) 11 else 12,1,TypedValue.COMPLEX_UNIT_SP) },
                LinearLayout.LayoutParams(-1,-2))
            tab.addView(column,FrameLayout.LayoutParams(-1,-1,Gravity.CENTER))
            if(id=="chats" && unread>0) {
                val badge=TextView(activity).apply {
                    text=if(unread>999)"999+" else unread.toString();setTextColor(NativeChatListView.ACCENT_INK);typeface=ui.titleFont
                    setTextSize(TypedValue.COMPLEX_UNIT_SP,10.5f*NativeChatListView.SCALE);gravity=Gravity.CENTER;minWidth=css(17f).toInt()
                    setPadding(css(5f).toInt(),0,css(5f).toInt(),0)
                    background=ui.accentFill(css(8.5f))
                }
                // The page's: its left edge 7 right of the tab's middle.
                tab.addView(badge,FrameLayout.LayoutParams(-2,css(17f).toInt(),Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin=css(3f).toInt() })
                // Its width measured now, not after the first frame: the bar is made anew at every tab, and the badge stood on
                // the icon for a frame each time (S23 2026-12-01).
                badge.measure(View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED),View.MeasureSpec.makeMeasureSpec(css(17f).toInt(),View.MeasureSpec.EXACTLY))
                badge.translationX=css(7f)+badge.measuredWidth/2f
            }
            bar.addView(tab,LinearLayout.LayoutParams(0,-1,1f))
        }
    }
    override fun close() {
        if(closed)return
        closed=true
        stopWalletTab()
        main.removeCallbacks(poll)
        (layer.parent as? ViewGroup)?.removeView(layer)
        onClosed()
    }
}
