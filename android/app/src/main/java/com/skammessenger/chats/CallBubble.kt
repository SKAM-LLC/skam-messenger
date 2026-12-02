package com.skammessenger.chats

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.skammessenger.wallet.WalletUi
import kotlin.math.hypot

/** A call going on while SKAM is in the background stays on screen as a circle over the other apps (with
 * Android's «Поверх других приложений» allowed; without it the call's notification is all there is). The circle can be
 * dragged and settles at the nearer side; dragged down, a red target appears and a circle let go on it ends the call; a tap
 * opens SKAM on the call screen, which opens as a circle out of it. Main thread. */
internal class CallBubble(private val activity:Activity,private val onTap:(Float,Float)->Unit,private val onEnd:()->Unit) {
    companion object {
        fun allowed(activity:Activity)=Build.VERSION.SDK_INT>=26 && runCatching { Settings.canDrawOverlays(activity) }.getOrDefault(false)
        /** Where the circle stood last (its disc's top left on the screen), for the next call. */
        private var lastX=-1;private var lastY=-1
    }
    private val ui=WalletUi(activity)
    private val wm=activity.applicationContext.getSystemService(WindowManager::class.java)
    private val dp=activity.resources.displayMetrics.density
    private fun px(v:Float)=(v*dp).toInt()
    private val disc=px(64f);private val pad=px(14f);private val edge=px(12f)
    private val winW=disc+2*pad;private val winH=pad+disc+px(8f)+px(22f)+px(4f)
    private val secure=(activity.window?.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE!=0

    private val halo=CallHalo(activity).apply { mode=CallHalo.Mode.TALK }
    private val avatar=ChatAvatarView(activity,ui.titleFont)
    private val face=FrameLayout(activity).apply {
        background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(CallMotion.MINT) }
        elevation=8f*dp;clipChildren=false
        addView(avatar,FrameLayout.LayoutParams(disc-px(6f),disc-px(6f),Gravity.CENTER))
    }
    private val time=TextView(activity).apply {
        typeface=ui.titleFont;textSize=12f;setTextColor(CallMotion.MINT_INK);gravity=Gravity.CENTER;fontFeatureSettings="tnum"
        background=GradientDrawable().apply { setColor(CallMotion.MINT);cornerRadius=10f*dp };setPadding(px(8f),px(2f),px(8f),px(2f))
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val root=FrameLayout(activity).apply {
        clipChildren=false;clipToPadding=false;isClickable=true;isFocusable=true
        addView(halo,FrameLayout.LayoutParams(disc,disc).apply { leftMargin=pad;topMargin=pad })
        addView(face,FrameLayout.LayoutParams(disc,disc).apply { leftMargin=pad;topMargin=pad })
        addView(time,FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin=pad+disc+px(8f) })
    }
    private val targetSide=px(80f)
    private val targetDisc=View(activity).apply { background=GradientDrawable().apply { shape=GradientDrawable.OVAL;setColor(0x38FF6A5E) } }
    private val target=FrameLayout(activity).apply {
        importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS;alpha=0f;scaleX=.8f;scaleY=.8f
        addView(targetDisc,FrameLayout.LayoutParams(px(64f),px(64f),Gravity.CENTER))
        addView(ImageView(activity).apply { setImageDrawable(runCatching { ui.icon("phone-end",CallMotion.DANGER) }.getOrNull()) },
            FrameLayout.LayoutParams(px(26f),px(26f),Gravity.CENTER))
    }
    private val params=overlay(winW,winH,touchable=true)
    private val targetParams=overlay(targetSide,targetSide,touchable=false)
    private var shown=false;private var targetShown=false
    private var slide:ValueAnimator?=null

    private fun overlay(w:Int,h:Int,touchable:Boolean)=WindowManager.LayoutParams(w,h,
        if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if(touchable)0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) or (if(secure)WindowManager.LayoutParams.FLAG_SECURE else 0),
        PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.START;title="SKAM call" }

    private fun screen():Pair<Int,Int> {
        if(Build.VERSION.SDK_INT>=30)return wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
        val m=android.util.DisplayMetrics();@Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m);return m.widthPixels to m.heightPixels
    }
    /** The disc's top left -> the window's. */
    private fun place(discX:Int,discY:Int) { params.x=discX-pad;params.y=discY-pad;if(shown)runCatching { wm.updateViewLayout(root,params) } }
    private fun discX()=params.x+pad
    private fun discY()=params.y+pad
    private fun yRange():IntRange { val (_,h)=screen();return px(40f)..maxOf(px(40f),h-px(220f)) }
    private fun targetCenter():Pair<Int,Int> { val (w,h)=screen();return w/2 to h-px(104f) }

    fun show(name:String,peer:String,photo:android.graphics.Bitmap?,clock:String) {
        if(shown || !allowed(activity))return
        update(name,peer,photo,clock)
        val (w,_)=screen()
        val x=if(lastX>=0)lastX else w-disc-edge
        val y=(if(lastY>=0)lastY else px(150f)).coerceIn(yRange())
        params.x=x-pad;params.y=y-pad
        if(runCatching { wm.addView(root,params) }.isFailure)return
        shown=true
        root.setOnTouchListener(drag)
        root.setOnClickListener { tapped() } // TalkBack's double tap
        if(Motion.enabled()) {
            face.scaleX=.4f;face.scaleY=.4f;face.alpha=0f;time.alpha=0f
            face.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(280).setInterpolator(CallMotion.ease).start()
            time.animate().alpha(1f).setDuration(280).start()
        }
    }
    fun update(name:String,peer:String,photo:android.graphics.Bitmap?,clock:String) {
        avatar.set(name.trim().take(1).uppercase(),AvatarTone.colors(peer),photo)
        time.text=clock;time.visibility=if(clock.isEmpty())View.GONE else View.VISIBLE
        root.contentDescription=activity.getString(com.skammessenger.R.string.call_bubble_label,name,clock)
    }
    val isShown get()=shown
    /** Gone at once. */
    fun dismiss() {
        slide?.cancel();slide=null
        hideTarget(false)
        if(!shown)return
        shown=false
        lastX=discX();lastY=discY()
        runCatching { wm.removeViewImmediate(root) }
    }
    /** The circle shrinks away (220 ms) and is gone. */
    fun vanish() {
        if(!shown)return
        hideTarget(true)
        if(!Motion.enabled()) { dismiss();return }
        root.setOnTouchListener(null);root.isClickable=false
        face.animate().scaleX(0f).scaleY(0f).setDuration(220).setInterpolator(CallMotion.leave).withEndAction { dismiss() }.start()
        time.animate().alpha(0f).setDuration(160).start()
    }
    private fun tapped() {
        val x=discX()+disc/2f;val y=discY()+disc/2f
        dismiss()
        onTap(x,y)
    }

    private fun showTarget() {
        if(targetShown)return
        targetShown=true
        val (cx,cy)=targetCenter()
        targetParams.x=cx-targetSide/2;targetParams.y=cy-targetSide/2
        if(runCatching { wm.addView(target,targetParams) }.isFailure) { targetShown=false;return }
        target.animate().cancel()
        if(Motion.enabled())target.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start() else { target.alpha=1f;target.scaleX=1f;target.scaleY=1f }
    }
    private fun hideTarget(animated:Boolean) {
        if(!targetShown)return
        targetShown=false
        target.animate().cancel()
        val gone={ runCatching { wm.removeViewImmediate(target) };target.alpha=0f;target.scaleX=.8f;target.scaleY=.8f }
        if(animated && Motion.enabled())target.animate().alpha(0f).scaleX(.8f).scaleY(.8f).setDuration(160).withEndAction { gone() }.start() else gone()
    }
    private fun setHot(on:Boolean) {
        if(hot==on)return
        hot=on
        val s=if(on).9f else 1.08f
        face.animate().scaleX(s).scaleY(s).setDuration(120).start()
        target.animate().scaleX(if(on)1.18f else 1f).scaleY(if(on)1.18f else 1f).setDuration(120).start()
        (targetDisc.background as? GradientDrawable)?.setColor(if(on)0x61FF6A5E else 0x38FF6A5E)
    }
    private var hot=false
    private val drag=object:View.OnTouchListener {
        private var downX=0f;private var downY=0f;private var startX=0;private var startY=0;private var moved=false
        private val slop=ViewConfiguration.get(activity).scaledTouchSlop
        override fun onTouch(v:View,e:MotionEvent):Boolean {
            when(e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    slide?.cancel();slide=null
                    downX=e.rawX;downY=e.rawY;startX=discX();startY=discY();moved=false;hot=false
                    face.animate().scaleX(1.08f).scaleY(1.08f).setDuration(120).start()
                }
                MotionEvent.ACTION_MOVE -> {
                    if(!moved && hypot(e.rawX-downX,e.rawY-downY)>slop) { moved=true;showTarget() }
                    if(!moved)return true
                    val (w,h)=screen()
                    val x=(startX+(e.rawX-downX)).toInt().coerceIn(px(4f),w-disc-px(4f))
                    val y=(startY+(e.rawY-downY)).toInt().coerceIn(px(8f),h-disc-px(8f))
                    val (tx,ty)=targetCenter()
                    val near=hypot((x+disc/2f-tx).toDouble(),(y+disc/2f-ty).toDouble())<px(70f)
                    setHot(near)
                    if(near)place(tx-disc/2,ty-disc/2) else place(x,y)
                }
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                    face.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if(!moved) { if(e.actionMasked==MotionEvent.ACTION_UP)v.performClick();return true }
                    if(hot && e.actionMasked==MotionEvent.ACTION_UP) { hot=false;onEnd();vanish();return true }
                    hot=false;hideTarget(true);settle()
                }
            }
            return true
        }
    }
    /** To the nearer side, 12 dp from it, with a slight overshoot (320 ms). */
    private fun settle() {
        val (w,_)=screen()
        val fromX=discX();val fromY=discY()
        val toX=if(fromX+disc/2<w/2)edge else w-disc-edge
        val toY=fromY.coerceIn(yRange())
        lastX=toX;lastY=toY
        if(!Motion.enabled()) { place(toX,toY);return }
        slide=ValueAnimator.ofFloat(0f,1f).apply { duration=320;interpolator=CallMotion.spring
            addUpdateListener { val f=it.animatedValue as Float
                place(CallMotion.lerp(fromX.toFloat(),toX.toFloat(),f).toInt(),CallMotion.lerp(fromY.toFloat(),toY.toFloat(),f).toInt()) }
            start() }
    }
}
