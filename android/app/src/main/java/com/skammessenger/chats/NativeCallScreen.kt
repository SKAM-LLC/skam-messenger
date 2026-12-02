package com.skammessenger.chats

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import com.skammessenger.R
import com.skammessenger.wallet.WalletUi

/** What the native call screen reads and does (NativeTextPlugin; main thread unless said). */
internal interface CallScreenSource {
    val me:String
    fun alive():Boolean
    /** The page's call screen: {name, status, peer, buttons:[{kind, label, pressed}]}, or null when there is none. */
    fun mirror(done:(JSONObject?)->Unit)
    /** A tap on the page's button of [kind] (accept, reject, hangup, mute, speaker). */
    fun tap(kind:String)
    /** «Свернуть»: the call goes on, the page shows its bar. */
    fun collapse()
    /** The minimised bar tapped: the call screen again. */
    fun expand()
    /** Text thread: the caller's photo, or null. */
    fun photo(peer:String):ByteArray?
    fun run(task:Runnable)
    /** The room (dp, the status bar included; 0: none) the page leaves at its top for the call's own small bar shown over it. */
    fun pageRoom(dp:Int) {}
}

/** The voice call screen natively (public/js/call-presentation.js renderCallScreen): the
 * person's photo and name, the call's state or its time, the end-to-end line and the buttons - accept and decline for an
 * incoming call, speaker, microphone and hang up otherwise. Signalling, the microphone and the audio stay the call logic's:
 * each button is its own. Read again every 0.5 s while shown.
 * An incoming call rises from the
 * bottom, a call made opens as a circle out of the phone button tapped, and the app under it draws back and darkens
 * ([CallDepth]). Minimised, the screen shrinks into the mint bar under the header of the screen on top ([CallBar]; a screen
 * without a place for it gets the call's own small bar at the top) and opens out of it again. An ended call says so for a
 * moment and goes; with SKAM in the background a call goes on as a circle over the other apps ([CallBubble]). */
internal class NativeCallScreen private constructor(private val activity:ComponentActivity,private val source:CallScreenSource,
                                                     private val onClosed:()->Unit,
                                                     /** Back collapses the full screen (the native call logic's own screen). */
                                                     private val backCollapses:Boolean=false):Closeable {
    companion object {
        fun show(activity:ComponentActivity,source:CallScreenSource,backCollapses:Boolean=false,onClosed:()->Unit):NativeCallScreen {
            require(Looper.myLooper()==Looper.getMainLooper())
            return NativeCallScreen(activity,source,onClosed,backCollapses).also { it.mount() }
        }
        // The tone skin's call (tone-v2.css #call-overlay): the discs, the hang-up red, the accept green, the type colours.
        private const val GREEN=0xFF3F9A6E.toInt()
        private const val RED=0xFFD8483D.toInt()
        private const val DISC=0x24FFFFFF
        private const val INK=0xFFF5F5F7.toInt()
        private const val INK_DARK=0xFF111113.toInt()
        private const val INK_SOFT=0xB8F5F5F7.toInt()
        private const val LABEL=0xC7F5F5F7.toInt()
        /** radial-gradient(ellipse 130% 75% at 50% 18%, #3E5A50 0%, #1B2522 46%, #0B0C0C 100%) - the call's ground. UI audit
         * 2026-11-01: another theme glows in its own colours - accentB at 35 % over its middle, the middle, its ground. */
        private class CallGround(private val p:SkamTheme.Palette):android.graphics.drawable.Drawable() {
            private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val colors=if(!p.gradient)intArrayOf(0xFF3E5A50.toInt(),0xFF1B2522.toInt(),0xFF0B0C0C.toInt())
                else intArrayOf(androidx.core.graphics.ColorUtils.compositeColors(SkamTheme.alpha(p.accentB,.35f),p.mid),p.mid,p.ground)
            override fun onBoundsChange(b:android.graphics.Rect) {
                val shader=android.graphics.RadialGradient(0f,0f,1f,colors,
                    floatArrayOf(0f,.46f,1f),android.graphics.Shader.TileMode.CLAMP)
                // A unit circle stretched to the ellipse (CSS: the farthest-corner size of 130 % by 75 % of the box), at 50 % / 18 %.
                shader.setLocalMatrix(android.graphics.Matrix().apply { setScale(b.width()*1.3f,b.height()*.75f);postTranslate(b.left+b.width()*.5f,b.top+b.height()*.18f) })
                paint.shader=shader
            }
            override fun draw(canvas:android.graphics.Canvas) { canvas.drawRect(bounds,paint) }
            override fun setAlpha(alpha:Int) { paint.alpha=alpha }
            override fun setColorFilter(filter:android.graphics.ColorFilter?) { paint.colorFilter=filter }
            @Deprecated("Deprecated in Java") override fun getOpacity()=android.graphics.PixelFormat.OPAQUE
        }
        // Times of the spec (ms).
        private const val RISE_MS=380L
        private const val CIRCLE_MS=460L
        private const val MORPH_MS=340L
        private const val DEPTH_MS=380L
        private const val ENDED_HOLD_MS=900L
        private const val BAR_ENDED_HOLD_MS=700L
        private const val LEAVE_MS=260L
    }
    private val ui=WalletUi(activity)
    private val main=Handler(Looper.getMainLooper())
    private val closed=AtomicBoolean(false)
    /** Shown now over the page (a page toast is then shown natively: the page's own is under this). */
    fun onTop()=!closed.get() && shown && !mini && cover.visibility==View.VISIBLE
    private var stopInsets:()->Unit={}
    private val ground=CallGround(ui.theme)
    // The cover's clip while it changes shape: a round rectangle (the bar's) or a circle (out of a button or the floating circle).
    private val clip=RectF()
    private var clipRadius=0f
    private var clipCircle=false
    private val cover=FrameLayout(activity).apply { isSaveEnabled=false;background=ground;isClickable=true
        outlineProvider=object:ViewOutlineProvider() {
            override fun getOutline(view:View,outline:Outline) {
                if(clipCircle) { val r=clipRadius;val cx=clip.centerX();val cy=clip.centerY()
                    outline.setOval((cx-r).toInt(),(cy-r).toInt(),(cx+r).toInt(),(cy+r).toInt()) }
                else outline.setRoundRect(clip.left.toInt(),clip.top.toInt(),clip.right.toInt(),clip.bottom.toInt(),clipRadius)
                outline.alpha=0f // no shadow: it only clips
            }
        } }
    private val depth=CallDepth(cover)
    private val column=LinearLayout(activity).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;clipChildren=false;clipToPadding=false }
    /** The mint the screen turns into on its way into the bar (and out of it). */
    private val tint=View(activity).apply { setBackgroundColor(CallMotion.MINT);alpha=0f;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
    private val halo=CallHalo(activity)
    private val avatar=ChatAvatarView(activity,ui.titleFont)
    private val nameView=ui.text("",34f).apply { gravity=Gravity.CENTER;maxLines=2;typeface=ui.mediumFont;setTextColor(INK);letterSpacing=-.03f;setLineSpacing(0f,1.0f) }
    private val statusView=ui.text("",17f).apply { gravity=Gravity.CENTER;setTextColor(INK_SOFT);fontFeatureSettings="tnum"
        isFocusable=true;accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val buttons=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;clipChildren=false;clipToPadding=false }
    private var shownButtons="";private var shownKinds="";private var shownPeer:String?=null;private var photo:android.graphics.Bitmap?=null
    private var reading=false
    /** The call logic or the page wants the call shown. */
    private var shown=true
    /** Minimised: the bar carries the call, the screens under it stay usable. */
    private var mini=false
    /** The first look came and the screen came in. */
    private var entered=false
    /** The call is over: its last moment is on screen. */
    private var ending=false
    private var model:JSONObject?=null
    private var lastName=""
    /** The call's last running time (for «Звонок завершён · 03:12»). */
    private var lastClock=""
    /** The floating circle was tapped there (on the screen): the screen opens out of it once SKAM is back. */
    private var revealAt:PointF?=null
    private var bubble:CallBubble?=null
    private var morph:ValueAnimator?=null
    private var hideToken=0
    /** The call's own small bar: the screen on top has no place for the bar under its header. */
    private val pill=CallBarView(activity,compact=true).apply { visibility=View.GONE;elevation=ui.dp(6).toFloat()
        onTap={ expandTapped() };onEnd={ hangupTapped() } }
    private val poll=object:Runnable { override fun run() {
        if(closed.get() || ending)return
        if(!source.alive()) { close();return }
        if(shown) { read();if(mini && morph==null)placeMini() }
        main.postDelayed(this,500)
    } }
    private var observer:ViewTreeObserver?=null
    /** A screen opened or closed while minimised: the bar goes where the screen on top has its place. */
    private val relayout=ViewTreeObserver.OnGlobalLayoutListener { if(!closed.get() && shown && mini && !ending && morph==null)placeMini() }
    private val lifecycle=LifecycleEventObserver { _,event ->
        when(event) { Lifecycle.Event.ON_STOP -> { releaseEar();leftApp() };Lifecycle.Event.ON_START -> cameBack();else -> Unit } }

    private fun mount() {
        val top=LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL;setPadding(ui.dp(8),ui.dp(6),ui.dp(16),ui.dp(6)) }
        top.addView(ImageView(activity).apply { setImageDrawable(ui.icon("back",INK));rotation=-90f;setPadding(ui.dp(10),ui.dp(10),ui.dp(10),ui.dp(10))
            contentDescription=activity.getString(R.string.chats_call_collapse);isClickable=true
            background=ui.pressable(22,Color.TRANSPARENT);setOnClickListener { collapseTapped() } },LinearLayout.LayoutParams(ui.dp(44),ui.dp(44)))
        top.addView(LinearLayout(activity).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
            addView(ImageView(activity).apply { setImageDrawable(ui.icon("lock",INK_SOFT)) },LinearLayout.LayoutParams(ui.dp(14),ui.dp(14)).apply { rightMargin=ui.dp(6) })
            addView(ui.text(activity.getString(R.string.chats_call_e2e),13f).apply { setTextColor(INK_SOFT);typeface=ui.mediumFont }) },LinearLayout.LayoutParams(0,-2,1f))
        top.addView(View(activity),LinearLayout.LayoutParams(ui.dp(44),1))
        column.addView(top,LinearLayout.LayoutParams(-1,-2))
        column.addView(View(activity),LinearLayout.LayoutParams(1,0,1f))
        // The avatar with its rings (drawn past its edges: nothing up to the column clips them).
        column.addView(FrameLayout(activity).apply { clipChildren=false;clipToPadding=false
            addView(halo,FrameLayout.LayoutParams(-1,-1));addView(avatar,FrameLayout.LayoutParams(-1,-1)) },LinearLayout.LayoutParams(ui.dp(120),ui.dp(120)))
        column.addView(nameView,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(24),ui.dp(24),ui.dp(24),0) })
        column.addView(statusView,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(24),ui.dp(12),ui.dp(24),0) })
        column.addView(View(activity),LinearLayout.LayoutParams(1,0,1.4f))
        column.addView(buttons,LinearLayout.LayoutParams(-1,-2).apply { setMargins(ui.dp(28),0,ui.dp(28),ui.dp(72)) })
        cover.addView(column,FrameLayout.LayoutParams(-1,-1))
        cover.addView(tint,FrameLayout.LayoutParams(-1,-1))
        cover.addView(pill,FrameLayout.LayoutParams(-2,ui.dp(44),Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        // Unseen until its first look is read: then it comes in.
        cover.visibility=View.INVISIBLE
        cover.translationZ=Motion.OVER_TABS;activity.addContentView(cover,FrameLayout.LayoutParams(-1,-1))
        stopInsets=ChatInsets.keep(cover,column)

        cover.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v:View)=Unit
            override fun onViewDetachedFromWindow(v:View) { main.post { close() } }
        })
        if(backCollapses)back=object:androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { collapseTapped() } }
            .also { activity.onBackPressedDispatcher.addCallback(activity,it) }
        syncBack()
        observer=cover.viewTreeObserver.also { it.addOnGlobalLayoutListener(relayout) }
        activity.lifecycle.addObserver(lifecycle)
        main.post(poll)
    }
    private var back:androidx.activity.OnBackPressedCallback?=null
    private fun syncBack() { back?.isEnabled=!closed.get() && shown && entered && !mini && !ending && cover.visibility==View.VISIBLE }
    fun raise() { if(closed.get())return;cover.bringToFront();depth.follow() }
    /** The call's own small bar is shown at the top (a banner goes below it). */
    fun pillShown()=!closed.get() && shown && mini && cover.visibility==View.VISIBLE && pill.visibility==View.VISIBLE
    fun setShown(value:Boolean) {
        if(closed.get() || ending)return
        if(value==shown) { if(value)raise();return }
        shown=value
        if(value) {
            hideToken++
            cover.animate().cancel();cover.translationY=0f;cover.alpha=1f
            entered=false;mini=false;cover.visibility=View.INVISIBLE
            column.visibility=View.VISIBLE;cover.background=ground;cover.isClickable=true
            raise();read()
        } else {
            val token=++hideToken
            releaseEar()
            val wasMini=mini
            mini=false
            CallBar.hide(this,animated=true);pill.visibility=View.GONE;syncPageRoom()
            // Nothing of this call stays to be seen at the next one before it is read.
            val wipe={ if(hideToken==token && !closed.get()) {
                cover.visibility=View.GONE;cover.translationY=0f;cover.alpha=1f;depth.reset();endMorph()
                stopNudge();halo.mode=CallHalo.Mode.NONE
                nameView.text="";statusView.text="";buttons.removeAllViews();shownButtons="";shownKinds="";shownPeer=null;photo=null;model=null
                avatar.set("",AvatarTone.colors(source.me),null) } }
            if(!wasMini && entered && Motion.enabled() && cover.visibility==View.VISIBLE && cover.height>0) {
                cover.isClickable=false
                cover.animate().translationY(cover.height*.06f).alpha(0f).setDuration(LEAVE_MS).setInterpolator(CallMotion.leave).withEndAction { wipe() }.start()
                depth.to(0f,DEPTH_MS)
            } else wipe()
            entered=false
        }
        syncBack()
    }
    private fun read() {
        if(reading)return
        reading=true
        source.mirror { m ->
            reading=false
            if(closed.get() || ending || !shown || m==null)return@mirror
            render(m)
        }
    }

    // ---------- what the call is now ----------
    private fun hasKind(m:JSONObject?,kind:String):Boolean { val a=m?.optJSONArray("buttons") ?: return false
        return (0 until a.length()).any { a.optJSONObject(it)?.optString("kind")==kind } }
    private fun muted(m:JSONObject):Boolean {
        if(m.has("muted"))return m.optBoolean("muted")
        val a=m.optJSONArray("buttons") ?: return false
        return (0 until a.length()).any { a.optJSONObject(it)?.let { b -> b.optString("kind")=="mute" && b.optBoolean("pressed") }==true }
    }
    /** "incoming", "calling" or "active" (the call logic says; a page's look is read from its buttons and time). */
    private fun phase(m:JSONObject):String {
        m.optString("phase").takeIf { it.isNotEmpty() }?.let { return it }
        return when { hasKind(m,"accept") -> "incoming";CallMotion.isTime(m.optString("status")) -> "active";else -> "calling" }
    }
    private fun look(m:JSONObject):CallLook {
        val name=m.optString("name");val status=m.optString("status")
        val text=when { CallMotion.isTime(status) -> "$name · $status";status.isEmpty() -> name;else -> "$status · $name" }
        return CallLook(text,activity.getString(R.string.call_bar_label,name,status),muted(m),false)
    }
    private fun endedText()=if(lastClock.isNotEmpty())activity.getString(R.string.call_ended_at,lastClock) else activity.getString(R.string.ncall_ended)

    private fun render(m:JSONObject) {
        model=m
        lastName=m.optString("name")
        m.optString("status").takeIf { CallMotion.isTime(it) }?.let { lastClock=it }
        val wantMini=m.optBoolean("mini")
        if(!entered) { entered=true;enter(m,wantMini) }
        else if(wantMini!=mini) { if(wantMini)collapse() else expand() }
        if(mini) { val l=look(m);pill.set(l,true);CallBar.update(this,l) } else fill(m)
        bubble?.takeIf { it.isShown }?.update(lastName,m.optString("peer").ifEmpty { source.me },photo,m.optString("status"))
        syncEar(m)
    }

    /** The full screen's contents: the photo and name, the state or time, the rings, the buttons. */
    private fun fill(m:JSONObject) {
        val name=m.optString("name");val peer=m.optString("peer")
        nameView.text=name
        if(statusView.text.toString()!=m.optString("status"))statusView.text=m.optString("status")
        if(peer!=shownPeer) { shownPeer=peer;photo=null
            if(Regex("[A-Za-z0-9_-]{16,64}").matches(peer)) source.run(Runnable {
                val bytes=runCatching { source.photo(peer) }.getOrNull()
                val p=try { runCatching { ChatAvatar.decode(bytes,ui.dp(128)) }.getOrNull() } finally { bytes?.fill(0) }
                main.post { if(!closed.get() && shownPeer==peer) { photo=p;avatar.set(name.trim().take(1).uppercase(),AvatarTone.colors(peer),p) } } }) }
        avatar.set(name.trim().take(1).uppercase(),AvatarTone.colors(peer.ifEmpty { source.me }),photo)
        halo.mode=when { phase(m)!="active" -> CallHalo.Mode.RING;muted(m) || !CallMotion.isTime(m.optString("status")) -> CallHalo.Mode.NONE;else -> CallHalo.Mode.TALK }
        // The buttons are made again only when they change (a timer tick never replaces one under a finger).
        val list=m.optJSONArray("buttons") ?: return
        val key=list.toString()+"|"+routeKey()
        if(key==shownButtons)return
        shownButtons=key
        stopNudge()
        buttons.removeAllViews();buttons.animate().cancel();buttons.alpha=1f;buttons.scaleX=1f;buttons.scaleY=1f;buttons.translationY=0f
        val kinds=StringBuilder()
        for(i in 0 until list.length()) {
            val b=list.optJSONObject(i) ?: continue
            kinds.append(b.optString("kind")).append(',')
            buttons.addView(button(b.optString("kind"),b.optString("label"),b.optBoolean("pressed")),LinearLayout.LayoutParams(0,-2,1f))
        }
        // Other buttons (accepted: decline and accept give way to speaker, microphone and end) rise 16 dp into place, 240 ms.
        if(kinds.toString()!=shownKinds) {
            shownKinds=kinds.toString()
            if(Motion.enabled()) { buttons.alpha=0f;buttons.translationY=ui.dp(16).toFloat()
                buttons.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(CallMotion.ease).start() }
        }
    }

    // ---------- coming in ----------
    private fun enter(m:JSONObject,wantMini:Boolean) {
        if(wantMini) { mini=true;fill(m);toMini();syncBack();return }
        fill(m)
        cover.visibility=View.VISIBLE;raise();syncBack();dropKeyboard()
        if(!Motion.enabled()) { depth.now(1f);return }
        val at=revealAt;revealAt=null
        val incoming=phase(m)=="incoming"
        // Hidden for the frame before it is laid out; then it starts from its first state.
        cover.alpha=0f
        val origin=if(at==null && !incoming)CallOrigin.take(cover) else null
        CallMotion.beforeDraw(cover) {
            if(closed.get() || ending)return@beforeDraw
            cover.alpha=1f
            when {
                at!=null -> reveal(screenPoint(at))
                !incoming -> reveal(origin ?: PointF(cover.width/2f,cover.height*.3f))
                else -> {
                    cover.translationY=cover.height.toFloat()
                    cover.animate().translationY(0f).setDuration(RISE_MS).setInterpolator(CallMotion.ease).start()
                    depth.to(1f,DEPTH_MS)
                }
            }
        }
    }
    private fun screenPoint(p:PointF):PointF { val loc=IntArray(2);cover.getLocationOnScreen(loc);return PointF(p.x-loc[0],p.y-loc[1]) }
    /** The screen opens as a circle out of [p] (its own coordinates), 460 ms. */
    private fun reveal(p:PointF) {
        val w=cover.width.toFloat();val h=cover.height.toFloat()
        val far=maxOf(Math.hypot(p.x.toDouble(),p.y.toDouble()),Math.hypot((w-p.x).toDouble(),p.y.toDouble()),
            Math.hypot(p.x.toDouble(),(h-p.y).toDouble()),Math.hypot((w-p.x).toDouble(),(h-p.y).toDouble())).toFloat()
        val old=morph;morph=null;old?.cancel()
        clipCircle=true;clip.set(p.x,p.y,p.x,p.y);clipRadius=0f;cover.clipToOutline=true;cover.invalidateOutline()
        tint.animate().cancel();tint.alpha=0f;column.animate().cancel();column.alpha=1f
        morph=ValueAnimator.ofFloat(0f,1f).apply {
            duration=CIRCLE_MS;interpolator=CallMotion.ease
            addUpdateListener { clipRadius=far*(it.animatedValue as Float);cover.invalidateOutline() }
            addListener(object:AnimatorListenerAdapter() { override fun onAnimationEnd(a:Animator) { if(morph===a) { morph=null;endMorph() } } })
            start()
        }
        depth.to(1f,DEPTH_MS)
    }
    /** No clip: the cover is a plain full screen again. */
    private fun endMorph() { clipCircle=false;cover.clipToOutline=false }
    /** The cover's clip from [from] (round [fromR]) to [to] (round [toR]) in [ms]; [done] at the end (not when cut short). */
    private fun morphRect(from:RectF,fromR:Float,to:RectF,toR:Float,ms:Long,done:()->Unit) {
        val old=morph;morph=null;old?.cancel()
        clipCircle=false;clip.set(from);clipRadius=fromR;cover.clipToOutline=true;cover.invalidateOutline()
        morph=ValueAnimator.ofFloat(0f,1f).apply {
            duration=ms;interpolator=CallMotion.ease
            addUpdateListener { val f=it.animatedValue as Float
                clip.set(CallMotion.lerp(from.left,to.left,f),CallMotion.lerp(from.top,to.top,f),CallMotion.lerp(from.right,to.right,f),CallMotion.lerp(from.bottom,to.bottom,f))
                clipRadius=CallMotion.lerp(fromR,toR,f);cover.invalidateOutline() }
            addListener(object:AnimatorListenerAdapter() { override fun onAnimationEnd(a:Animator) { if(morph===a) { morph=null;done() } } })
            start()
        }
    }
    private fun fullRect()=RectF(0f,0f,cover.width.toFloat(),cover.height.toFloat())

    // ---------- minimised ----------
    private fun collapseTapped() {
        if(closed.get() || ending || mini || !entered)return
        source.collapse();read()
    }
    private fun expandTapped() { if(!closed.get() && !ending && mini) { source.expand();read() } }
    private fun hangupTapped() { if(!closed.get() && !ending) { source.tap("mini-hangup");main.postDelayed({ if(!closed.get() && !ending)read() },120) } }
    private fun barTarget():CallSlot? { val content=cover.parent as? ViewGroup ?: return null;return CallBar.target(content) { it===cover } }
    private fun statusTop()=androidx.core.view.ViewCompat.getRootWindowInsets(cover)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.statusBars() or
        androidx.core.view.WindowInsetsCompat.Type.displayCutout())?.top ?: ui.dp(24)
    private var pageRoomShown=0
    /** The page under the small bar moves its panels down by the bar's room, as for its own bar (2026-10-27: the bar lay over
     * the page wallet's title); 0 once the bar is gone. */
    private fun syncPageRoom() {
        val want=if(!closed.get() && shown && mini && cover.visibility==View.VISIBLE && pill.visibility==View.VISIBLE)
            Math.round((statusTop()+ui.dp(56))/activity.resources.displayMetrics.density) else 0
        if(want==pageRoomShown)return
        pageRoomShown=want;runCatching { source.pageRoom(want) }
    }
    /** The call's own small bar, at the top under the status bar. */
    private fun placePill() {
        val top=statusTop()+ui.dp(6)
        (pill.layoutParams as? FrameLayout.LayoutParams)?.let { lp -> if(lp.topMargin!=top) { lp.topMargin=top;pill.layoutParams=lp } }
    }
    private fun pillRect():RectF {
        pill.measure(View.MeasureSpec.makeMeasureSpec(cover.width,View.MeasureSpec.AT_MOST),View.MeasureSpec.makeMeasureSpec(ui.dp(44),View.MeasureSpec.EXACTLY))
        val w=pill.measuredWidth.toFloat();val left=(cover.width-w)/2f;val top=(statusTop()+ui.dp(6)).toFloat()
        return RectF(left,top,left+w,top+ui.dp(44))
    }
    /** Full screen -> the bar: the screen shrinks into the bar's place turning mint (340 ms), its contents gone in 110 ms,
     * while the place under the header opens (CallBar) and the app comes forward again. */
    private fun collapse() {
        mini=true;syncBack();stopNudge()
        val m=model
        val l=m?.let { look(it) } ?: CallLook(lastName,lastName,false,false)
        val slot=barTarget()
        CallBar.show(this,l,::expandTapped,::hangupTapped,animated=true)
        if(slot==null)pill.set(l,false)
        if(!Motion.enabled() || cover.width==0 || cover.visibility!=View.VISIBLE) { toMini();return }
        val from=if(cover.clipToOutline && !clipCircle)RectF(clip) else fullRect()
        val fromR=if(cover.clipToOutline && !clipCircle)clipRadius else 0f
        val to=slot?.barRectIn(cover) ?: pillRect()
        cover.isClickable=false
        column.animate().cancel();column.animate().alpha(0f).setStartDelay(0).setDuration(110).start()
        tint.animate().cancel();tint.animate().alpha(1f).setDuration(300).start()
        depth.to(0f,DEPTH_MS)
        morphRect(from,fromR,to,ui.dp(14).toFloat(),MORPH_MS) { toMini() }
    }
    /** The bar carries the call now: the cover lets everything through (or shows only the small bar). */
    private fun toMini() {
        val old=morph;morph=null;old?.cancel();endMorph()
        tint.animate().cancel();tint.alpha=0f
        column.animate().cancel();column.alpha=1f;column.visibility=View.GONE
        cover.animate().cancel();cover.translationY=0f;cover.alpha=1f
        cover.background=null;cover.isClickable=false
        depth.now(0f)
        model?.let { m -> CallBar.show(this,look(m),::expandTapped,::hangupTapped,animated=false) }
        placeMini()
        syncBack()
    }
    /** The slot of the screen on top shows the bar; a screen without one gets the small bar at the top. */
    private fun placeMini() {
        if(barTarget()!=null) {
            if(pill.visibility!=View.GONE) { pill.animate().cancel();pill.visibility=View.GONE }
            if(cover.visibility!=View.GONE)cover.visibility=View.GONE
        } else {
            if(cover.visibility!=View.VISIBLE)cover.visibility=View.VISIBLE
            // A screen opened over the call (one the app did not raise the call over): the small bar stays on top of it.
            if(underScreen())raise()
            if(pill.visibility!=View.VISIBLE) {
                model?.let { pill.set(look(it),false) }
                placePill();pill.visibility=View.VISIBLE
                if(Motion.enabled()) { pill.alpha=0f;pill.animate().alpha(1f).setDuration(120).start() } else pill.alpha=1f
            }
        }
        syncPageRoom()
    }
    /** A full opaque screen stands over the cover. */
    private fun underScreen():Boolean {
        val p=cover.parent as? ViewGroup ?: return false
        for(i in p.indexOfChild(cover)+1 until p.childCount) { val v=p.getChildAt(i)
            if(v.visibility==View.VISIBLE && v.width>=p.width*.9f && v.height>=p.height*.6f && v.z>=cover.z &&
                ((v.background as? android.graphics.drawable.ColorDrawable)?.alpha==255))return true }
        return false
    }
    /** Emulators 2026-11-04: a call started from a chat kept the chat's keyboard over the call's buttons, and after it. The full
     * screen covers the page, so the field under it lets its keyboard go (the small bar leaves typing alone). */
    private fun dropKeyboard() { activity.currentFocus?.let { ChatInsets.hideKeyboard(it.rootView) } }
    /** The bar -> full screen: out of the bar's place (340 ms), the mint fading off; the place closes (CallBar). From the
     * floating circle: a circle out of it. */
    private fun expand() {
        mini=false
        dropKeyboard()
        val pillUp=cover.visibility==View.VISIBLE && pill.visibility==View.VISIBLE
        val from=if(pillUp)pillRect() else barTarget()?.barRectIn(cover)
        CallBar.hide(this,animated=true)
        pill.animate().cancel();pill.visibility=View.GONE;syncPageRoom()
        model?.let { fill(it) }
        cover.background=ground;cover.isClickable=true;column.visibility=View.VISIBLE;cover.visibility=View.VISIBLE
        cover.translationY=0f;cover.alpha=1f
        raise()
        // Expanded again: its Back goes on top of the screens opened meanwhile (a chat opened under the minimised call).
        back?.let { b -> b.remove();activity.onBackPressedDispatcher.addCallback(activity,b) }
        syncBack()
        val at=revealAt;revealAt=null
        if(!Motion.enabled()) { endMorph();tint.alpha=0f;column.alpha=1f;depth.now(1f);return }
        if(at!=null) {
            // SKAM is coming back: the screen stays shut until its first frame, then opens out of the circle.
            clipCircle=true;clip.set(0f,0f,0f,0f);clipRadius=0f;cover.clipToOutline=true;cover.invalidateOutline()
            CallMotion.beforeDraw(cover) { if(!closed.get() && !ending && !mini)reveal(screenPoint(at)) }
            return
        }
        if(from==null || cover.width==0) {
            endMorph();tint.alpha=0f
            column.alpha=0f;column.animate().alpha(1f).setDuration(200).start()
            depth.to(1f,DEPTH_MS);return
        }
        tint.animate().cancel();tint.alpha=1f
        column.animate().cancel();column.alpha=0f
        morphRect(from,ui.dp(14).toFloat(),fullRect(),0f,MORPH_MS) { endMorph() }
        tint.animate().alpha(0f).setDuration(300).setInterpolator(CallMotion.ease).start()
        column.animate().alpha(1f).setStartDelay(80).setDuration(160).setInterpolator(CallMotion.ease).start()
        depth.to(1f,DEPTH_MS)
    }

    // ---------- over ----------
    /** The call ended: «Звонок завершён · 03:12» for a moment, then the screen (or the bar) goes and this closes. */
    fun finish() {
        if(closed.get() || ending)return
        ending=true;main.removeCallbacks(poll);syncBack();releaseEar()
        val text=endedText()
        val b=bubble;bubble=null
        if(b!=null && b.isShown) { b.vanish();CallBar.hide(this,false);main.postDelayed({ close() },260);return }
        b?.dismiss()
        val seen=activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        if(!shown || !entered || !seen) { CallBar.hide(this,false);close();return }
        if(mini) {
            val l=CallLook(text,text,false,true)
            if(cover.visibility==View.VISIBLE && pill.visibility==View.VISIBLE) {
                pill.set(l,true)
                main.postDelayed({ if(closed.get())return@postDelayed
                    if(Motion.enabled())pill.animate().alpha(0f).setDuration(200).withEndAction { close() }.start() else close() },BAR_ENDED_HOLD_MS)
            } else {
                CallBar.update(this,l)
                main.postDelayed({ if(closed.get())return@postDelayed
                    CallBar.hide(this,animated=true);main.postDelayed({ close() },260) },BAR_ENDED_HOLD_MS)
            }
            return
        }
        // The full screen: its words change, the buttons fade and shrink a little; a moment; it slides down and goes.
        if(morph!=null) { val old=morph;morph=null;old?.cancel();endMorph();tint.alpha=0f;column.alpha=1f }
        stopNudge();halo.mode=CallHalo.Mode.NONE
        statusView.text=text
        for(i in 0 until buttons.childCount)buttons.getChildAt(i).isEnabled=false
        buttons.animate().cancel()
        if(Motion.enabled())buttons.animate().alpha(0f).scaleX(.92f).scaleY(.92f).translationY(0f).setDuration(200).start() else buttons.alpha=0f
        main.postDelayed({
            if(closed.get())return@postDelayed
            if(Motion.enabled() && cover.height>0) {
                cover.animate().translationY(cover.height*.06f).alpha(0f).setDuration(LEAVE_MS).setInterpolator(CallMotion.leave).start()
                depth.to(0f,DEPTH_MS)
                main.postDelayed({ close() },DEPTH_MS)
            } else close()
        },ENDED_HOLD_MS)
    }

    // ---------- outside SKAM ----------
    private fun leftApp() {
        if(closed.get() || ending || !shown || !entered)return
        val m=model ?: return
        // A call still ringing in is answered from its notification.
        if(phase(m)=="incoming" || !CallBubble.allowed(activity))return
        val made=bubble ?: CallBubble(activity,onTap={ x,y -> bubbleTapped(x,y) },onEnd={ if(!closed.get() && !ending)source.tap("hangup") }).also { bubble=it }
        made.show(lastName,m.optString("peer").ifEmpty { source.me },photo,m.optString("status"))
    }
    private fun cameBack() { bubble?.dismiss();bubble=null }
    private fun bubbleTapped(x:Float,y:Float) {
        bubble=null
        if(closed.get() || ending)return
        revealAt=PointF(x,y)
        if(mini) { source.expand();read() }
        else {
            val at=revealAt;revealAt=null
            if(at!=null && Motion.enabled()) {
                clipCircle=true;clip.set(0f,0f,0f,0f);clipRadius=0f;cover.clipToOutline=true;cover.invalidateOutline()
                CallMotion.beforeDraw(cover) { if(!closed.get() && !ending && !mini)reveal(screenPoint(at)) }
            }
        }
        runCatching { activity.startActivity(Intent(activity,activity.javaClass).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
    }

    // ---------- the buttons ----------
    /** The accept button's nudge while it rings (up 6 dp and back, every 1.4 s). */
    private var stopNudge:()->Unit={}

    // ---- At the ear: the screen goes dark by the proximity sensor, so a cheek never
    // ends the call or turns the microphone off - while the full screen of a call made or talking is up on the earpiece:
    // not ringing in, not on the speaker or a headset, not minimised, not with SKAM in the background. ----
    private val ear:android.os.PowerManager.WakeLock?=runCatching {
        activity.getSystemService(android.os.PowerManager::class.java)
            ?.takeIf { it.isWakeLockLevelSupported(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(android.os.PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,"skam:call-ear")?.apply { setReferenceCounted(false) }
    }.getOrNull()
    private fun onEarpiece(m:JSONObject):Boolean {
        val route=runCatching { com.skammessenger.calls.AudioRoutes.current(activity) }.getOrNull()
        if(route!=null)return route==com.skammessenger.calls.AudioRoutes.Kind.EARPIECE
        val speaker=m.optJSONArray("buttons")?.let { a -> (0 until a.length()).any { a.optJSONObject(it)?.let { b -> b.optString("kind")=="speaker" && b.optBoolean("pressed") }==true } } ?: false
        return !speaker && !runCatching { com.skammessenger.calls.AudioRoutes.headset(activity) }.getOrDefault(false)
    }
    private fun syncEar(m:JSONObject) {
        val lock=ear ?: return
        val want=!closed.get() && !ending && shown && entered && !mini && phase(m)!="incoming" &&
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && onEarpiece(m)
        runCatching { if(want && !lock.isHeld)lock.acquire(60*60*1000L) else if(!want && lock.isHeld)lock.release(android.os.PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
    }
    /** The screen is the person's again (moved from the ear first when it is there now). */
    private fun releaseEar() { val lock=ear ?: return;runCatching { if(lock.isHeld)lock.release(android.os.PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) } }
    private fun button(kind:String,label:String,pressed:Boolean):View {
        val (icon,disc,ink)=when(kind) {
            "accept" -> Triple("phone",GREEN,Color.WHITE)
            "reject","hangup" -> Triple("phone-end",RED,Color.WHITE)
            "mute" -> Triple(if(pressed)"mic-off" else "mic",if(pressed)INK else DISC,if(pressed)INK_DARK else INK)
            "speaker" -> routeFace(pressed)
            else -> Triple("phone",DISC,INK)
        }
        val face=FrameLayout(activity)
        return LinearLayout(activity).apply {
            orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;clipChildren=false;clipToPadding=false
            addView(face,LinearLayout.LayoutParams(ui.dp(72),ui.dp(72)))
            face.addView(ImageView(activity).apply {
                setImageDrawable(runCatching { ui.icon(icon,ink) }.getOrNull());setPadding(ui.dp(22),ui.dp(22),ui.dp(22),ui.dp(22))
                background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(disc) }
                contentDescription=label;isClickable=true
                if((kind=="mute" || kind=="speaker") && android.os.Build.VERSION.SDK_INT>=30)stateDescription=if(pressed)activity.getString(R.string.chats_call_on) else activity.getString(R.string.chats_call_off)
                setOnClickListener { if(closed.get() || ending)return@setOnClickListener
                    if(kind=="accept" || kind=="hangup" || kind=="reject")CallOrigin.forget()
                    if(kind=="speaker" && com.skammessenger.calls.AudioRoutes.headset(activity)) { chooseRoute();return@setOnClickListener }
                    source.tap(kind);main.postDelayed({ if(!closed.get() && !ending)read() },120) }
            },FrameLayout.LayoutParams(-1,-1))
            addView(ui.text(if(kind=="speaker")routeLabel(label) else label,12.5f).apply { gravity=Gravity.CENTER;setTextColor(LABEL);typeface=ui.mediumFont;importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                LinearLayout.LayoutParams(-2,-2).apply { topMargin=ui.dp(8) })
            if(kind=="accept" && Motion.enabled()) {
                val lift=ui.dp(6).toFloat()
                val a=ValueAnimator.ofFloat(0f,1f).apply { duration=1400;repeatCount=ValueAnimator.INFINITE
                    addUpdateListener { val p=it.animatedValue as Float
                        // 0-70 % still, up by 80 %, back by 90 %, still to the end (each step eased in and out).
                        face.translationY=when { p<.7f -> 0f
                            p<.8f -> -lift*CallMotion.ease.getInterpolation((p-.7f)/.1f)
                            p<.9f -> -lift*(1f-CallMotion.ease.getInterpolation((p-.8f)/.1f))
                            else -> 0f } }
                    start() }
                stopNudge={ a.cancel();face.translationY=0f }
            }
        }
    }
    // ---- Where the sound goes: with a headset there, the speaker button shows the route and chooses it ----
    private fun routeKey()=runCatching { com.skammessenger.calls.AudioRoutes.current(activity)?.name+":"+com.skammessenger.calls.AudioRoutes.headset(activity) }.getOrDefault("")
    private fun routeFace(pressed:Boolean):Triple<String,Int,Int> {
        val now=if(com.skammessenger.calls.AudioRoutes.headset(activity))com.skammessenger.calls.AudioRoutes.current(activity) else null
        return when(now) {
            com.skammessenger.calls.AudioRoutes.Kind.BLUETOOTH -> Triple("bluetooth",INK,INK_DARK)
            com.skammessenger.calls.AudioRoutes.Kind.WIRED -> Triple("headphones",INK,INK_DARK)
            com.skammessenger.calls.AudioRoutes.Kind.EARPIECE -> Triple("phone",DISC,INK)
            else -> Triple("speaker",if(pressed)INK else DISC,if(pressed)INK_DARK else INK)
        }
    }
    private fun routeLabel(label:String):String {
        if(!com.skammessenger.calls.AudioRoutes.headset(activity))return label
        return when(com.skammessenger.calls.AudioRoutes.current(activity)) {
            com.skammessenger.calls.AudioRoutes.Kind.BLUETOOTH -> activity.getString(R.string.route_bluetooth)
            com.skammessenger.calls.AudioRoutes.Kind.WIRED -> activity.getString(R.string.route_wired)
            com.skammessenger.calls.AudioRoutes.Kind.EARPIECE -> activity.getString(R.string.route_earpiece)
            else -> label
        }
    }
    private fun chooseRoute() {
        val routes=com.skammessenger.calls.AudioRoutes.routes(activity);if(routes.isEmpty())return
        val now=com.skammessenger.calls.AudioRoutes.current(activity)
        RouteChooser.show(activity,ui,routes,now) { kind ->
            if(closed.get() || ending)return@show
            if(kind==com.skammessenger.calls.AudioRoutes.Kind.SPEAKER)source.tap("speaker-on")
            else { com.skammessenger.calls.AudioRoutes.select(activity,kind);source.tap("speaker-off") }
            main.postDelayed({ if(!closed.get())read() },150)
        }
    }
    override fun close() {
        if(!closed.compareAndSet(false,true))return
        val finish={
            stopNudge();stopNudge={};halo.mode=CallHalo.Mode.NONE;releaseEar()
            val old=morph;morph=null;old?.cancel()
            main.removeCallbacks(poll);stopInsets();back?.remove();back=null
            observer?.let { o -> if(o.isAlive)o.removeOnGlobalLayoutListener(relayout) };observer=null
            activity.lifecycle.removeObserver(lifecycle)
            bubble?.dismiss();bubble=null
            CallBar.hide(this,false);depth.reset();syncPageRoom()
            (cover.parent as? ViewGroup)?.removeView(cover);photo=null;onClosed()
        }
        if(Looper.myLooper()==Looper.getMainLooper())finish() else main.post { finish() }
    }
}
